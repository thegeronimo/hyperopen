(ns hyperopen.order.effects.position-requests-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.account.requests :as requests]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.trader :as trader]))

(defn- stories!
  "Runs `f` with a new trader for each of `cases`."
  [done {:keys [cases answer]} f]
  (-> (exchange/in-order
       (fn [case*]
         (exchange/with-exchange
          {:script [:ok] :state trader/ready-to-trade :answer (when answer (answer case*))}
          (fn [exchange*]
            (testing case*
              (f (trader/trader exchange*) case*)))))
       cases)
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(defn- enter!
  [{:keys [store]} path values]
  (swap! store update-in path merge values))

(def ^:private tpsl-path [:positions-ui :tpsl-modal])
(def ^:private margin-path [:positions-ui :margin-modal])

(defn- sent-legs
  "The legs of each request that was carried out."
  [{:keys [carried-out]}]
  (mapv (fn [{:keys [action]}]
          (mapv #(get-in % [:t :trigger :tpsl]) (:orders action)))
        @carried-out))

(def ^:private refused {:error "Invalid TP/SL price."})

(deftest a-leg-that-was-taken-is-not-sent-again-with-the-refused-one-test
  (async done
    (stories!
     done
     {:cases [{:statuses ["waitingForTrigger" refused]
               :left "sl"
               :shown {:tp-price "" :sl-price "9.0"}
               :error "The take profit was placed, but the stop loss was not: Invalid TP/SL price."}
              {:statuses [refused "waitingForTrigger"]
               :left "tp"
               :shown {:tp-price "11.0" :sl-price ""}
               :error "The stop loss was placed, but the take profit was not: Invalid TP/SL price."}]
      :answer (fn [{:keys [statuses]}]
                (constantly {:status "ok" :response {:type "order" :data {:statuses statuses}}}))}
     (fn [{:keys [store] :as t} {:keys [left shown error]}]
       (trader/open! t :tpsl "BTC")
       (enter! t tpsl-path {:sl-price "9.0"})
       (-> (trader/submit! t :tpsl)
           (.then (fn [_]
                    (let [dialog (get-in @store tpsl-path)]
                      (is (= [["tp" "sl"]] (sent-legs t)))
                      (is (= (assoc shown :open? true :submitting? false :error error)
                             (select-keys dialog [:tp-price :sl-price :open? :submitting? :error]))))
                    (trader/submit! t :tpsl)))
           (.then (fn [_]
                    (is (= 1 (count (sent-legs t)))
                        "The second click of a double click comes after a quick answer.")
                    (trader/pass-time! t)))
           (.then (fn [_] (trader/submit! t :tpsl)))
           (.then (fn [_]
                    (is (= [["tp" "sl"] [left]] (sent-legs t))))))))))

(deftest what-was-refused-as-a-whole-stays-filled-in-test
  (async done
    (stories!
     done
     {:cases [[refused refused] [refused]]
      :answer (fn [statuses]
                (constantly {:status "ok" :response {:type "order" :data {:statuses statuses}}}))}
     (fn [{:keys [store] :as t} _]
       (trader/open! t :tpsl "BTC")
       (enter! t tpsl-path {:sl-price "9.0"})
       (-> (trader/submit! t :tpsl)
           (.then (fn [_]
                    (is (= {:tp-price "11.0" :sl-price "9.0" :open? true :submitting? false}
                           (select-keys (get-in @store tpsl-path)
                                        [:tp-price :sl-price :open? :submitting?])))
                    (trader/pass-time! t)))
           (.then (fn [_] (trader/submit! t :tpsl)))
           (.then (fn [_]
                    (is (= [["tp" "sl"] ["tp" "sl"]] (sent-legs t))))))))))

(def ^:private reopened-with
  {:tpsl {:path tpsl-path :close :actions/close-position-tpsl-modal
          :other {:tp-price "12.5"} :field :tp-price}
   :margin {:path margin-path :close :actions/close-position-margin-modal
            :other {:amount-input "2.5"} :field :amount-input}})

(deftest a-late-answer-leaves-other-values-in-the-dialog-alone-test
  (async done
    (stories!
     done
     {:cases [:tpsl :margin]}
     (fn [{:keys [store toasts] :as t} dialog]
       (let [{:keys [path close other field]} (get reopened-with dialog)]
         (trader/open! t dialog "BTC")
         (let [first-press (trader/submit! t dialog)]
           (trader/press! t close)
           (trader/open! t dialog "BTC")
           (enter! t path other)
           (trader/submit! t dialog)
           (is (= requests/under-way-message (trader/error-of t dialog)))
           (-> first-press
               (.then (fn [_]
                        (is (= 1 (trader/carried-out t dialog)))
                        (is (= :success (first (last @toasts))))
                        (is (= (merge other {:open? true :submitting? false :error nil})
                               (select-keys (get-in @store path)
                                            [field :open? :submitting? :error])))
                        (trader/pass-time! t)))
               (.then (fn [_] (trader/submit! t dialog)))
               (.then (fn [_]
                        (is (= 2 (trader/carried-out t dialog)))
                        (is (false? (boolean (get-in @store (conj path :open?))))))))))))))

(deftest a-value-changed-while-its-request-is-sent-does-not-send-it-again-test
  (async done
    (stories!
     done
     {:cases [:tpsl :margin]}
     (fn [{:keys [store toasts] :as t} dialog]
       (let [{:keys [path other]} (get reopened-with dialog)]
         (trader/open! t dialog "BTC")
         (let [press (trader/submit! t dialog)]
           (enter! t path other)
           (-> press
               (.then (fn [_]
                        (is (= [:success] (mapv first @toasts)))
                        (is (false? (boolean (get-in @store (conj path :open?)))))
                        (trader/pass-time! t)))
               (.then (fn [_] (trader/submit! t dialog)))
               (.then (fn [_]
                        (is (= 1 (trader/carried-out t dialog))))))))))))

(deftest a-leg-corrected-while-it-is-refused-is-sent-without-the-other-one-test
  (async done
    (stories!
     done
     {:cases [["waitingForTrigger" refused]]
      :answer (fn [statuses]
                (constantly {:status "ok" :response {:type "order" :data {:statuses statuses}}}))}
     (fn [{:keys [store] :as t} _]
       (trader/open! t :tpsl "BTC")
       (enter! t tpsl-path {:sl-price "9.0"})
       (let [press (trader/submit! t :tpsl)]
         (enter! t tpsl-path {:sl-price "8.5"})
         (-> press
             (.then (fn [_]
                      (is (= {:open? true
                              :submitting? false
                              :tp-price ""
                              :sl-price "8.5"
                              :error (str "The take profit was placed, but the stop loss was not: "
                                          "Invalid TP/SL price.")}
                             (select-keys (get-in @store tpsl-path)
                                          [:open? :submitting? :tp-price :sl-price :error])))
                      (trader/pass-time! t)))
             (.then (fn [_] (trader/submit! t :tpsl)))
             (.then (fn [_]
                      (is (= [["tp" "sl"] ["sl"]] (sent-legs t)))))))))))

(deftest a-late-answer-closes-a-dialog-that-was-opened-again-with-the-same-values-test
  (async done
    (stories!
     done
     {:cases [:tpsl :margin]}
     (fn [{:keys [store] :as t} dialog]
       (let [{:keys [path close]} (get reopened-with dialog)]
         (trader/open! t dialog "BTC")
         (let [first-press (trader/submit! t dialog)]
           (trader/press! t close)
           (trader/open! t dialog "BTC")
           (.then first-press
                  (fn [_]
                    (is (= 1 (trader/carried-out t dialog)))
                    (is (false? (boolean (get-in @store (conj path :open?)))))))))))))
