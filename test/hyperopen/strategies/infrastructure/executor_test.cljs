(ns hyperopen.strategies.infrastructure.executor-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.api.trading.agent-actions :as agent-actions]
            [hyperopen.api.trading.delivery :as delivery]
            [hyperopen.api.trading.nonce-coordinator :as nonce-coordinator]
            [hyperopen.strategies.domain.live-cycle :as live-cycle]
            [hyperopen.strategies.infrastructure.executor :as executor]
            [hyperopen.strategies.infrastructure.info-budget :as budget]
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

(deftest nothing-leaves-after-its-window-test
  (let [run {:id "r" :state :entering :orders {} :entry-window-end-ms 1000}
        due (mapv #(assoc % :scheduled-at-ms 500) intents)
        first-check (fn [kind now-ms] (executor/entry-guard {:run run :attempted-cloids #{}} kind due now-ms))
        last-check (fn [kind now-ms] (executor/entry-send-guard {:run run :attempted-cloids #{"0xa1" "0xb1"}} kind due now-ms))]
    (testing "an entry leaves up to the end of its window"
      (is (nil? (first-check :entry 1000)))
      (is (nil? (last-check :entry 1000)))
      (is (= :run/too-late (first-check :entry 1001)))
      (is (= :run/too-late (last-check :entry 1001))))
    (testing "a trim leaves up to its own deadline, also after the entry window"
      (is (nil? (last-check :trim (+ 500 live-cycle/trim-deadline-ms))))
      (is (= :run/too-late (last-check :trim (+ 501 live-cycle/trim-deadline-ms)))))
    (testing "a request to flatten is still named first"
      (is (= :run/flattening (executor/entry-send-guard {:run (assoc run :flatten-requested-at-ms 1)} :entry due 1001))))
    (is (= :run/already-sent (executor/entry-guard {:run run :attempted-cloids #{"0xa1"}} :entry due 900)))))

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

(deftest the-books-of-an-order-do-not-wait-for-replays-test
  (async done
    (let [read-step! reads/read-step!
          params (atom nil)
          note! (fn [read-params]
                  (reset! params read-params)
                  (js/Promise.resolve {}))]
      (set! reads/read-step! (fn ([read-params] (note! read-params))
                               ([_ read-params] (note! read-params))))
      (-> (js/Promise.resolve nil)
          (.then (fn [_]
                   (executor/read-books! (:deps (deps {})) {:dex "xyz" :coins ["xyz:A"] :run-id "r"})))
          (.then (fn [_]
                   (is (identical? budget/acquire-first! (:acquire! @params)))))
          (.finally (fn []
                      (set! reads/read-step! read-step!)
                      (done)))))))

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

(def entered
  "A run whose entry order in xyz:A has filled."
  {:orders {"0xe" {:cloid "0xe" :coin "xyz:A" :side :buy :size 1.5 :kind :entry :status :filled :filled-size 1.5}}})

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
              (-> (executor/execute-exit! deps {:document {} :run (assoc entered :id "r" :markets markets :parameters {}) :account account :dex "xyz"})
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
  (let [exit-guard (fn [attrs] (executor/exit-guard {:run (merge entered {:state :exit-submitted} attrs)}))
        flatten-guard (fn [attrs] (executor/flatten-guard {:run (merge entered {:state :holding :flatten-requested-at-ms 1} attrs)}))]
    (is (nil? (exit-guard {})))
    (is (= :run/stale (exit-guard {:state :holding})))
    (is (= :run/missing (executor/exit-guard {:run nil})))
    (is (= :run/held (exit-guard {:held-step {:step-id :exit}})) "a held run sends no closes until confirmed")
    (is (= :run/nothing-entered (exit-guard {:orders {}})))
    (is (nil? (exit-guard {:orders {} :unreadable-attempts 1})) "records that cannot be read are no proof that nothing was sent")
    (is (nil? (flatten-guard {})))
    (is (= :run/not-requested (flatten-guard {:flatten-requested-at-ms nil})))
    (is (= :run/ended (flatten-guard {:state :aborted})))
    (is (= :run/nothing-held (flatten-guard {:orders {}})))
    (is (= :run/nothing-held (flatten-guard {:orders (assoc-in (:orders entered) ["0xe" :status] :rejected)})))
    (is (nil? (flatten-guard {:orders {} :intents {:flatten [{:coin "xyz:A"}]}})) "one that has begun goes on")
    (is (nil? (flatten-guard {:orders (assoc-in (:orders entered) ["0xe" :status] :unknown)})))))

(deftest the-before-send-check-ignores-this-sends-own-attempt-test
  (let [entering {:id "r" :state :entering :orders {}}]
    (is (nil? (executor/entry-send-guard {:run entering :attempted-cloids #{"0xa1" "0xb1"}}))
        "delivery has committed the attempt row by then, so cloids are not judged")
    (is (= :run/flattening (executor/entry-send-guard {:run (assoc entering :flatten-requested-at-ms 1)})))
    (is (= :run/stale (executor/entry-send-guard {:run (assoc entering :state :holding)})))
    (is (= :run/missing (executor/entry-send-guard {:run nil})))
    (is (= :run/unreadable (executor/entry-send-guard {:run entering :unreadable-attempts 1}))
        "an attempt that cannot be read may have been this order")))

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
                  (.then (fn [{:keys [delivery outcomes phase refused]}]
                           (is (= :not-sent delivery))
                           (is (= :final-guard phase))
                           (is (= :run/flattening refused) "the reason is reported")
                           (is (= [["0xa1" :not-sent 0] ["0xb1" :not-sent 0]] (mapv (juxt :cloid :status :filled-size) outcomes))
                               "the attempt was written down, so its orders are recorded as not sent")
                           (is (= 1 (count @sent)) "the action reached delivery, which refused it at the final guard"))))))
          (.finally done)))))

(deftest only-a-stored-attempt-leaves-a-record-test
  (async done
    (let [send-with (fn [commit-attempt!]
                      (let [{:keys [deps]} (deps {:send! (fn [_ _] {:delivery :not-sent :phase :send-attempt-record})})]
                        (-> (executor/send-intents! (assoc deps
                                                           :commit-attempt! commit-attempt!
                                                           :send! (fn [_ {:keys [on-send-attempt!]}]
                                                                    (-> (js/Promise.resolve nil)
                                                                        (.then (fn [_] (on-send-attempt! {:nonce 1})))
                                                                        (.then (fn [_] {:delivery :not-sent :phase :final-guard}))
                                                                        (.catch (fn [_] {:delivery :not-sent :phase :send-attempt-record})))))
                                                    {:intents (mapv #(assoc % :mid-at-send 1) intents)
                                                     :asset-ids {"xyz:A" 110000 "xyz:B" 110001}
                                                     :account account :reduce-only? false :run-id "r" :kind :entry})
                            (.then (fn [result] (:outcomes result))))))]
      (-> (send-with (fn [attempt] (js/Promise.resolve attempt)))
          (.then (fn [outcomes] (is (= [:not-sent :not-sent] (mapv :status outcomes)))))
          (.then (fn [_] (send-with (fn [_] (js/Promise.reject (js/Error. "journal full"))))))
          (.then (fn [outcomes] (is (empty? outcomes) "without a stored attempt the orders can be tried again")))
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

(deftest fills-are-read-to-the-end-test
  (async done
    (let [fill (fn [oid time] {:coin "xyz:A" :px "2" :sz "1" :side "B" :closedPnl "0" :fee "0" :oid oid :time time})
          stored (vec (concat (map #(fill % %) (range 1 1999))
                              (map #(fill % 1999) [1999 2000 2001])
                              (map #(fill % %) (range 2002 4100))))
          asked (atom [])
          options (atom [])
          read! (fn [rows]
                  (reset! asked [])
                  (reset! options [])
                  (executor/read-fills! {:post-info! (fn [{from "startTime" to "endTime"} opts]
                                                       (swap! asked conj from)
                                                       (swap! options conj opts)
                                                       (js/Promise.resolve (vec (take 2000 (filter #(<= from (:time %) to) rows)))))
                                         :now-ms! (constantly 5000)}
                                        {:address "0xowner" :dex "xyz" :start-ms 1 :end-ms 5000}))]
      (-> (read! stored)
          (.then (fn [fills]
                   (is (= [1 1999 3998] @asked) "the second answer begins with those of the last moment again")
                   (is (= (map :oid stored) (map :oid fills)) "none is missing and none is there twice")
                   (is (= [nil nil nil] (map :cache-ttl-ms @options)) "an answer kept from before may miss the last ones")
                   (is (apply distinct? (map :dedupe-key @options)))
                   (read! (mapv #(fill % 7) (range 2500)))))
          (.then (fn [_] (is false "2,500 fills of one moment cannot be read"))
                 (fn [e] (is (= "the list of fills is not complete" (.-message e)))))
          (.finally done)))))

(deftest fills-that-the-exchange-no-longer-has-are-not-taken-for-none-test
  (async done
    (let [own {:coin "xyz:A" :px "2" :sz "1" :side "B" :closedPnl "0" :fee "0" :oid 1 :cloid "0xa1" :time 2000}
          later (fn [n] (map #(assoc own :oid (+ 2 %) :cloid nil :time (+ 100000 %)) (range n)))
          settle! (fn [fills]
                    (let [kept (take-last 10000 fills)]
                      (executor/read-settled!
                       {:post-info! (fn [{from "startTime" to "endTime"} _]
                                      (js/Promise.resolve (vec (take 2000 (filter #(<= from (:time %) to) kept)))))
                        :now-ms! (constantly 900000)}
                       {:address "0xowner" :dex "xyz"
                        :unsettled [{:cloid "0xa1" :coin "xyz:A" :side :buy :kind :entry :sent-at-ms 1000 :expires-after-ms 31000}]})))]
      (-> (settle! (cons own (later 9998)))
          (.then (fn [records]
                   (is (= [["0xa1" :filled 1]] (map (juxt :cloid :status :filled-size) records)))
                   (settle! (cons own (later 10000)))))
          (.then (fn [_] (is false "its fill is gone, so nobody knows what the order did"))
                 (fn [e] (is (= "It is not certain what the last orders did, their fills could not be read (the list of fills is not complete)"
                                (.-message e)))))
          (.finally done)))))
