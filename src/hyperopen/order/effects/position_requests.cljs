(ns hyperopen.order.effects.position-requests
  "Sends what is asked for a position, its TP/SL orders and its margin, and shows the
  answer in the dialog that asked for it."
  (:require [clojure.string :as str]
            [hyperopen.account.history.position-margin :as position-margin]
            [hyperopen.account.history.position-tpsl :as position-tpsl]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.margin-rec.batch-plan :as margin-rec-batch-plan]
            [hyperopen.margin-rec.sent-topups :as sent-topups]
            [hyperopen.order.toast-payloads :as toast-payloads]
            [hyperopen.platform :as platform]))

(def ^:private tpsl-dialog
  {:path [:positions-ui :tpsl-modal]
   :closed-state position-tpsl/default-modal-state
   :inputs [:size-input :size-percent-input :configure-amount? :limit-price?
            :tp-price :tp-limit :sl-price :sl-limit]})

(def ^:private margin-dialog
  {:path [:positions-ui :margin-modal]
   :closed-state position-margin/default-modal-state
   :inputs [:mode :amount-input :amount-percent-input]})

(defn- shown-position
  [state {:keys [path]}]
  (select-keys (get-in state path) [:position-key :charged-account]))

(def ^:private market
  (juxt :coin :dex))

(defn- asking-position
  "The position whose dialog asks for `request`, or nil. A request that names its
  position can also come from outside the dialog."
  [state {:keys [path] :as dialog} {:keys [position]}]
  (let [shown (get-in state path)]
    (when (or (nil? position)
              (and (true? (:submitting? shown))
                   (= (market position) (market shown))))
      (shown-position state dialog))))

(defn- update-dialog!
  "Changes the dialog as long as it shows the position that asked, also when it was
  closed and opened again since."
  [store {:keys [path] :as dialog} position f]
  (swap! store
         (fn [state]
           (if (and (some? position)
                    (= position (shown-position state dialog)))
             (update-in state path f)
             state))))

(defn- show-error-in-dialog!
  [store dialog position error-text]
  (update-dialog! store dialog position
                  #(assoc % :submitting? false :error error-text)))

(defn- settle-sent-values!
  "Changes the dialog with `f` when it is the one that waits for the answer, also when a
  value was changed since, or when it holds the values that were sent. One that was opened
  again with other values keeps them and can send again."
  [store {:keys [inputs] :as dialog} position sent f]
  (update-dialog! store dialog position
                  #(if (or (true? (:submitting? %))
                           (= sent (select-keys % inputs)))
                     (f %)
                     (assoc % :submitting? false :error nil))))

(defn- submit!
  "Sends `request`, unless `refusal` says why not. `on-answer` gets a function that shows
  an error in the dialog, one that changes the values that were sent and one that closes
  the dialog, and `failure-toast` the text of an error and the error. `on-nothing-sent!` is
  called when the request certainly did not reach the exchange."
  [{:keys [store request refusal send! refresh! show-toast! runtime-error-message]}
   {:keys [path inputs closed-state] :as dialog}
   {:keys [on-answer failure-toast on-nothing-sent!]
    :or {on-nothing-sent! (fn [])}}]
  (let [position (asking-position @store dialog request)
        sent (select-keys (get-in @store path) inputs)
        show-error! #(show-error-in-dialog! store dialog position %)
        settle! #(settle-sent-values! store dialog position sent %)]
    (if refusal
      (do
        (show-error! refusal)
        (show-toast! store :error refusal))
      (.then (js/Promise. (fn [resolve _reject] (resolve (send! request))))
             (fn [resp]
               (on-answer resp {:show-error! show-error!
                                :settle! settle!
                                :close! #(settle! (fn [_] (closed-state)))}))
             (fn [err]
               (let [error-text (runtime-error-message err)]
                 (show-error! error-text)
                 (show-toast! store :error (failure-toast error-text err))
                 (if (account-requests/outcome-unknown? err)
                   (do
                     (refresh!)
                     account-requests/unconfirmed)
                   (do
                     (on-nothing-sent!)
                     nil))))))))

(def ^:private legs
  {"tp" {:label "take profit"
         :emptied {:tp-price "" :tp-limit "" :tp-price-from-pnl? false}}
   "sl" {:label "stop loss"
         :emptied {:sl-price "" :sl-limit "" :sl-price-from-pnl? false}}})

(defn- keep-refused-leg
  "The dialog after the exchange took `placed` and refused the other leg, so that pressing
  again sends only that one."
  [placed error-text]
  (let [refused (if (= "tp" placed) "sl" "tp")
        label #(get-in legs [% :label])]
    (fn [shown]
      (merge shown
             (get-in legs [placed :emptied])
             {:submitting? false
              :error (str "The " (label placed) " was placed, but the " (label refused)
                          " was not: " (str/replace error-text #"^Order \d+: " ""))}))))

(defn- placed-leg
  "The leg that was taken when the exchange took one of two."
  [request accepted]
  (let [sent (mapv #(get-in % [:t :trigger :tpsl]) (get-in request [:action :orders]))
        placed (keep-indexed (fn [idx leg] (when (contains? accepted idx) leg)) sent)]
    (when (and (= #{"tp" "sl"} (set sent))
               (= 1 (count placed)))
      (first placed))))

(defn submit-tpsl!
  "`outcome-of` reads the exchange's answer to the orders."
  [{:keys [store request outcome-of refresh! show-toast!] :as deps}]
  (submit! deps
           tpsl-dialog
           {:on-answer
            (fn [resp {:keys [show-error! settle! close!]}]
              (let [{:keys [ok? accepted success-count error-text toast-message]} (outcome-of resp)]
                (if ok?
                  (do
                    (close!)
                    (show-toast! store :success "TP/SL orders submitted.")
                    (refresh!))
                  (do
                    (if-let [placed (placed-leg request accepted)]
                      (settle! (keep-refused-leg placed error-text))
                      (show-error! error-text))
                    (show-toast! store :error toast-message)
                    (when (pos? success-count)
                      (refresh!))))
                nil))
            :failure-toast
            (fn [error-text err]
              (account-requests/failure-notice
               "TP/SL orders"
               (account-requests/failure-text "Order placement failed: " error-text err)
               err))}))

(defn submit-margin!
  "A position that gets margin is held back from other top-ups until the account data
  include it, or until it is certain that nothing was added."
  [{:keys [store request refusal refresh! show-toast! exchange-response-error] :as deps}]
  (let [[before after] (if refusal
                         [@store @store]
                         (swap-vals! store margin-rec-batch-plan/note-sent request (platform/now-ms)))
        nothing-was-added! #(swap! store sent-topups/take-back before after)]
    (submit! deps
             margin-dialog
             {:on-answer
              (fn [resp {:keys [show-error! close!]}]
                (if (= "ok" (:status resp))
                  (do
                    (close!)
                    (show-toast! store :success
                                 (toast-payloads/position-margin-success-toast-payload request))
                    (refresh!))
                  (let [error-text (str (exchange-response-error resp))]
                    (nothing-was-added!)
                    (show-error! error-text)
                    (show-toast! store :error
                                 (toast-payloads/position-margin-failure-toast-payload request error-text))))
                nil)
              :on-nothing-sent! nothing-was-added!
              :failure-toast
              (fn [error-text err]
                (toast-payloads/position-margin-failure-toast-payload
                 request error-text (account-requests/outcome-unknown? err)))})))
