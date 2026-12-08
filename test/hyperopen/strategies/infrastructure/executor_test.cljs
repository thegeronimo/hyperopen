(ns hyperopen.strategies.infrastructure.executor-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.api.trading.agent-actions :as agent-actions]
            [hyperopen.api.trading.delivery :as delivery]
            [hyperopen.api.trading.nonce-coordinator :as nonce-coordinator]
            [hyperopen.strategies.infrastructure.executor :as executor]
            [hyperopen.strategies.infrastructure.reads :as reads]))

(def account {:address "0xOwner" :kind :main :vault-address nil})
(def sub-account {:address "0xsub" :kind :subaccount :vault-address "0xsub"})

(def live-on
  {:execution-enabled? true :read-only? false :agent-ready? true
   :owner-address "0xowner" :subaccounts ["0xsub"]})

(deftest refusal-seam-test
  (is (nil? (executor/refusal live-on account false)))
  (is (nil? (executor/refusal live-on sub-account false)))
  (is (= :gate/off (executor/refusal (assoc live-on :execution-enabled? false) account false)))
  (is (nil? (executor/refusal (assoc live-on :execution-enabled? false) account true))
      "reduce-only sends never consult the gate")
  (is (= :capability/read-only (executor/refusal (assoc live-on :read-only? true) account true)))
  (is (= :signer/agent-not-ready (executor/refusal (assoc live-on :agent-ready? false) account true)))
  (is (= :account/not-owned (executor/refusal live-on {:address "0xstranger"} true)))
  (is (= :account/missing (executor/refusal live-on {:address ""} true))))

(def intents
  [{:coin "xyz:A" :side :buy :size 1 :limit-px 100 :cloid "0xa1" :kind :entry :reduce-only? false}
   {:coin "xyz:B" :side :sell :size 2 :limit-px 50 :cloid "0xb1" :kind :entry :reduce-only? false}])

(deftest the-gate-is-skipped-only-for-intents-that-are-all-reduce-only-test
  (is (true? (executor/closes-only? true (mapv #(assoc % :reduce-only? true) intents))))
  (is (not (executor/closes-only? true intents)) "a caller's word does not make an opening order a close")
  (is (not (executor/closes-only? true [])))
  (is (not (executor/closes-only? false (mapv #(assoc % :reduce-only? true) intents)))))

(deftest entry-guard-test
  (let [entering {:id "r" :state :entering :orders {}}]
    (is (nil? (executor/entry-guard {:run entering :attempted-cloids #{}} intents)))
    (is (nil? (executor/entry-guard {:run (assoc entering :state :entry-approved)} intents)))
    (is (= :run/missing (executor/entry-guard {:run nil} intents)))
    (is (= :run/stale (executor/entry-guard {:run (assoc entering :state :holding)} intents)))
    (is (= :run/flattening (executor/entry-guard {:run (assoc entering :flatten-requested-at-ms 5)} intents)))
    (is (= :run/already-sent (executor/entry-guard {:run (assoc-in entering [:orders "0xb1"] {:status :unknown})} intents)))
    (is (= :run/already-sent (executor/entry-guard {:run entering :attempted-cloids #{"0xa1"}} intents))
        "a committed attempt without an outcome is never re-sent")))

(def markets {"xyz:A" {:idx 0 :sz-decimals 3} "xyz:B" {:idx 1 :sz-decimals 3}})
(def books {"xyz:A" {:mid 100.0} "xyz:B" {:mid 50.0}})

(defn- info-stub [{:keys [positions open-orders]}]
  (fn [body _opts]
    (js/Promise.resolve
     (case (get body "type")
       "perpDexs" [nil {:name "xyz"}]
       "clearinghouseState" {:assetPositions (mapv (fn [[coin szi]] {:position {:coin coin :szi (str szi)}}) positions)}
       "frontendOpenOrders" (or open-orders [])
       nil))))

(defn- deps [{:keys [live send! info]}]
  (let [sent (atom [])
        attempts (atom [])]
    {:deps {:post-info! (info-stub (or info {}))
            :send! (fn [action opts]
                     (swap! sent conj action)
                     (-> (js/Promise.resolve nil)
                         (.then (fn [_] (when-let [f (:on-send-attempt! opts)] (f {:nonce 1 :expires-after (:expires-after opts)}))))
                         (.then (fn [_] (if send! (send! action opts) {:delivery :response :body {:status "ok"}})))))
            :live! (fn [] (or live live-on))
            :commit-attempt! (fn [a] (swap! attempts conj a) (js/Promise.resolve a))
            :now-ms! (fn [] 1000)}
     :sent sent
     :attempts attempts}))

(defn- with-books [f]
  (let [orig reads/read-step!]
    (set! reads/read-step! (fn ([_] (js/Promise.resolve {:markets markets :snapshots books}))
                             ([_ _] (js/Promise.resolve {:markets markets :snapshots books}))))
    (-> (js/Promise.resolve nil)
        (.then (fn [_] (f)))
        (.finally (fn [] (set! reads/read-step! orig))))))

(deftest gate-off-sends-nothing-that-opens-test
  (async done
    (let [{:keys [deps sent]} (deps {:live (assoc live-on :execution-enabled? false)})]
      (-> (with-books
            (fn []
              (-> (executor/execute-entry! deps {:intents intents :account account :dex "xyz" :cap-bps 10 :run-id "r" :kind :entry})
                  (.then (fn [r]
                           (is (= :gate/off (:refused r)))
                           (is (empty? (:outcomes r)))
                           (is (empty? @sent) "no action reaches the delivery path")))
                  (.then (fn [_] (executor/execute-entry! deps {:intents intents :account account :dex "xyz" :cap-bps 10 :run-id "r" :kind :trim :reduce-only? true})))
                  (.then (fn [r]
                           (is (= :gate/off (:refused r)) "a trim call whose intents are not reduce-only still meets the gate")
                           (is (empty? @sent))))
                  (.then (fn [_] (executor/execute-exit! deps {:document {} :run {:id "r" :markets markets :parameters {}} :account account :dex "xyz"})))
                  (.then (fn [r]
                           (is (nil? (:refused r)) "closes pass the seam with the gate off")
                           (is (some? (:read r))))))))
          (.finally done)))))

(deftest flatten-only-cancels-and-closes-test
  (async done
    (let [{:keys [deps sent]} (deps {:live (assoc live-on :execution-enabled? false)
                                     :info {:positions {"xyz:A" 1.5 "xyz:B" -2}
                                            :open-orders [{:coin "xyz:A" :oid 9 :side "B" :sz "1"}]}
                                     :send! (fn [action _]
                                              {:delivery :response
                                               :body (if (= "cancel" (:type action))
                                                       {:status "ok" :response {:type "cancel" :data {:statuses ["success"]}}}
                                                       {:status "ok" :response {:type "order" :data {:statuses (mapv (fn [o] {:filled {:oid 1 :cloid (:c o) :totalSz (:s o) :avgPx (:p o)}}) (:orders action))}}})})})]
      (-> (with-books
            (fn []
              (-> (executor/flatten! deps {:run {:id "r" :markets markets :parameters {}} :account account :dex "xyz" :cap-bps 50})
                  (.then (fn [r]
                           (is (= 2 (count @sent)))
                           (is (= ["cancel" "order"] (mapv :type @sent)))
                           (is (every? #(true? (:r %)) (:orders (second @sent))) "every close is reduce-only")
                           (is (= 2 (count (:intents r))))
                           (is (= 2 (count (:outcomes r))))
                           (is (every? #(= :filled (:status %)) (:outcomes r))))))))
          (.finally done)))))

(deftest outcomes-follow-the-venue-answer-test
  (async done
    (let [{:keys [deps attempts]} (deps {:send! (fn [action _]
                                                  {:delivery :response
                                                   :body {:status "ok"
                                                          :response {:type "order"
                                                                     :data {:statuses [{:filled {:oid 11 :cloid "0xa1" :totalSz "1" :avgPx "100.1"}}
                                                                                       {:error "Insufficient margin"}]}}}})})]
      (-> (with-books
            (fn []
              (-> (executor/execute-entry! deps {:intents intents :account account :dex "xyz" :cap-bps 10 :run-id "r" :kind :entry})
                  (.then (fn [{:keys [outcomes]}]
                           (is (= [:filled :rejected] (mapv :status outcomes)))
                           (is (= 1 (:filled-size (first outcomes))))
                           (is (= 100.1 (:avg-px (first outcomes))))
                           (is (= 100.0 (:mid-at-send (first outcomes))))
                           (is (= "Insufficient margin" (:error (second outcomes))))
                           (is (= 1 (count @attempts)) "the attempt was committed before the send")
                           (is (= ["0xa1" "0xb1"] (:cloids (first @attempts)))))))))
          (.finally done)))))

(deftest unknown-delivery-marks-every-intent-unknown-test
  (async done
    (let [{:keys [deps]} (deps {:send! (fn [_ _] {:delivery :unknown :error "No exchange response before the timeout"})})]
      (-> (with-books
            (fn []
              (-> (executor/execute-entry! deps {:intents intents :account account :dex "xyz" :cap-bps 10 :run-id "r" :kind :entry})
                  (.then (fn [{:keys [outcomes]}]
                           (is (= [:unknown :unknown] (mapv :status outcomes)) "never re-sent without a venue read"))))))
          (.finally done)))))

(deftest a-failed-read-after-the-closes-keeps-their-outcomes-test
  (async done
    (let [reads (atom 0)
          info (info-stub {:positions {"xyz:A" 1.5}})
          {:keys [deps]} (deps {:live (assoc live-on :execution-enabled? false)
                                :send! (fn [action _]
                                         {:delivery :response
                                          :body {:status "ok" :response {:type "order" :data {:statuses (mapv (fn [o] {:filled {:oid 1 :cloid (:c o) :totalSz (:s o) :avgPx (:p o)}}) (:orders action))}}}})})
          deps (assoc deps :post-info! (fn [body opts]
                                         (if (and (= "clearinghouseState" (get body "type")) (= 2 (swap! reads inc)))
                                           (js/Promise.reject (js/Error. "info down"))
                                           (info body opts))))]
      (-> (with-books
            (fn []
              (-> (executor/execute-exit! deps {:document {} :run {:id "r" :markets markets :parameters {}} :account account :dex "xyz"})
                  (.then (fn [r]
                           (is (= 1 (count (:outcomes r))) "the close that was sent is reported")
                           (is (= 1 (count (:intents r))))
                           (is (nil? (:read r)))
                           (is (= "info down" (:read-error r))))))))
          (.finally done)))))

(deftest degraded-nonce-refuses-through-the-delivery-path-test
  (async done
    (let [fetches (atom 0)
          orig-fetch (.-fetch js/globalThis)
          orig-reserve nonce-coordinator/reserve-nonce!
          orig-context agent-actions/resolve-signing-context!
          orig-signer agent-actions/signer-address
          orig-floor agent-actions/session-nonce-floor
          store (atom {})
          {:keys [deps]} (deps {:send! nil})
          deps (assoc deps :send! (fn [action opts]
                                    (delivery/sign-and-post-with-delivery! store "0xowner" action opts)))]
      (set! (.-fetch js/globalThis) (fn [& _] (swap! fetches inc) (js/Promise.reject (js/Error. "must not be called"))))
      (set! nonce-coordinator/reserve-nonce! (fn [_] (js/Promise.resolve {:nonce 1 :coordination :degraded})))
      (set! agent-actions/resolve-signing-context! (fn [_ _] (js/Promise.resolve {:crypto nil :session {}})))
      (set! agent-actions/signer-address (fn [_ _] "0xsigner"))
      (set! agent-actions/session-nonce-floor (fn [_ _] nil))
      (-> (executor/send-intents! deps {:intents (mapv #(assoc % :mid-at-send 1) intents)
                                        :asset-ids {"xyz:A" 110000 "xyz:B" 110001}
                                        :account account :reduce-only? false :run-id "r" :kind :entry})
          (.then (fn [{:keys [delivery phase outcomes]}]
                   (is (= :not-sent delivery))
                   (is (= :coordination-unavailable phase))
                   (is (empty? outcomes) "the intents stay unattempted")
                   (is (zero? @fetches) "nothing was signed or posted")))
          (.finally (fn []
                      (set! (.-fetch js/globalThis) orig-fetch)
                      (set! nonce-coordinator/reserve-nonce! orig-reserve)
                      (set! agent-actions/resolve-signing-context! orig-context)
                      (set! agent-actions/signer-address orig-signer)
                      (set! agent-actions/session-nonce-floor orig-floor)
                      (done)))))))

(deftest guards-for-closing-passes-test
  (is (nil? (executor/exit-guard {:run {:state :exit-submitted}})))
  (is (= :run/stale (executor/exit-guard {:run {:state :holding}})))
  (is (= :run/missing (executor/exit-guard {:run nil})))
  (is (= :run/held (executor/exit-guard {:run {:state :exit-submitted :held-step {:step-id :exit}}})) "a held run sends no closes until confirmed")
  (is (nil? (executor/flatten-guard {:run {:state :holding :flatten-requested-at-ms 1}})))
  (is (= :run/not-requested (executor/flatten-guard {:run {:state :holding}})))
  (is (= :run/ended (executor/flatten-guard {:run {:state :aborted :flatten-requested-at-ms 1}}))))

(deftest the-before-send-check-ignores-this-sends-own-attempt-test
  (let [entering {:id "r" :state :entering :orders {}}]
    (is (nil? (executor/entry-send-guard {:run entering :attempted-cloids #{"0xa1" "0xb1"}}))
        "delivery has committed the attempt row by then, so cloids are not judged")
    (is (= :run/flattening (executor/entry-send-guard {:run (assoc entering :flatten-requested-at-ms 1)})))
    (is (= :run/stale (executor/entry-send-guard {:run (assoc entering :state :holding)})))
    (is (= :run/missing (executor/entry-send-guard {:run nil})))))

(deftest malformed-account-reads-fail-closed-test
  (is (thrown? js/Error (executor/positions-of nil "xyz")))
  (is (thrown? js/Error (executor/positions-of {:assetPositions "nope"} "xyz")))
  (is (thrown? js/Error (executor/open-orders-of nil "xyz")))
  (is (= {} (executor/positions-of {:assetPositions []} "xyz")))
  (is (= [] (executor/open-orders-of [] "xyz"))))

(deftest the-before-send-guard-stops-a-send-that-passed-the-first-check-test
  (async done
    (let [{:keys [deps sent]} (deps {:send! (fn [action opts]
                                              (-> ((:before-send! opts) {})
                                                  (.then (fn [ok]
                                                           (if ok
                                                             {:delivery :response :body {:status "ok" :response {:type "order" :data {:statuses (mapv (fn [o] {:resting {:oid 1 :cloid (:c o)}}) (:orders action))}}}}
                                                             {:delivery :not-sent :phase :final-guard})))))})]
      (-> (with-books
            (fn []
              (-> (executor/execute-entry! deps {:intents intents :account account :dex "xyz" :cap-bps 10 :run-id "r" :kind :entry
                                                 :before-send-guard! (fn [] (js/Promise.resolve :run/flattening))})
                  (.then (fn [{:keys [delivery outcomes phase]}]
                           (is (= :not-sent delivery))
                           (is (= :final-guard phase))
                           (is (empty? outcomes))
                           (is (= 1 (count @sent)) "the action reached delivery, which refused it at the final guard"))))))
          (.finally done)))))

(deftest flatten-cloids-follow-the-committed-attempt-count-test
  (async done
    (let [cloids (atom [])
          send! (fn [action _]
                  (when (= "order" (:type action)) (swap! cloids conj (mapv :c (:orders action))))
                  {:delivery :response :body {:status "ok" :response {:type "order" :data {:statuses (mapv (fn [o] {:filled {:oid 1 :cloid (:c o) :totalSz (:s o) :avgPx (:p o)}}) (:orders action))}}}})
          {:keys [deps]} (deps {:live (assoc live-on :execution-enabled? false) :info {:positions {"xyz:A" 1.5}} :send! send!})
          run {:id "r" :markets markets :parameters {}}]
      (-> (with-books
            (fn []
              (-> (executor/flatten! deps {:run run :account account :dex "xyz" :cap-bps 50 :now-ms 5})
                  (.then (fn [_] (executor/flatten! deps {:run run :account account :dex "xyz" :cap-bps 50 :now-ms 5})))
                  (.then (fn [_] (executor/flatten! deps {:run run :cloid-index 1 :account account :dex "xyz" :cap-bps 50 :now-ms 5})))
                  (.then (fn [_]
                           (is (= 3 (count @cloids)))
                           (is (= (first @cloids) (second @cloids)) "the same pass count at the same instant repeats the cloid")
                           (is (not= (first @cloids) (nth @cloids 2)) "a new pass takes a new cloid"))))))
          (.finally done)))))

(deftest account-reads-test
  (is (= {"xyz:A" 1.5 "xyz:B" -2}
         (executor/positions-of {:assetPositions [{:position {:coin "A" :szi "1.5"}}
                                                  {:position {:coin "xyz:B" :szi "-2"}}
                                                  {:position {:coin "C" :szi "0"}}]} "xyz")))
  (is (= [{:coin "xyz:A" :oid 9 :cloid "0x1" :side :buy :size 1}]
         (executor/open-orders-of [{:coin "A" :oid 9 :cloid "0x1" :side "B" :sz "1"}] "xyz")))
  (is (= [{:coin "xyz:A" :side :buy :size 1 :limit-px 100.1 :mid-at-send 100.0}]
         (mapv #(select-keys % [:coin :side :size :limit-px :mid-at-send])
               (executor/reprice [{:coin "xyz:A" :side :buy :size 1} {:coin "xyz:Z" :side :buy :size 1}]
                                 books 10 markets)))
      "a coin without a fresh mid is never sent"))
