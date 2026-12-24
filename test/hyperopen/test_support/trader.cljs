(ns hyperopen.test-support.trader
  "Someone who trades BTC and ETH in front of the stand-in exchange."
  (:require [hyperopen.account.history.actions :as history-actions]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.order.actions :as order-actions]
            [hyperopen.order.effects :as order-effects]
            [hyperopen.runtime.effect-adapters.order :as order-adapters]
            [hyperopen.runtime.effect-order-contract]
            [hyperopen.runtime.validation :as validation]
            [hyperopen.schema.contracts]
            [hyperopen.state.trading :as trading]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.press :as press]
            [hyperopen.views.account-info.test-support.fixtures :as fixtures]))

(def subaccount "0x2222222222222222222222222222222222222222")

(def markets
  {"BTC" {:coin "BTC" :market-type :perp :asset-id 0 :mark 100 :maxLeverage 20 :szDecimals 3}
   "ETH" {:coin "ETH" :market-type :perp :asset-id 1 :mark 10 :maxLeverage 20 :szDecimals 3}})

(def ready-to-trade
  {:active-asset "BTC"
   :active-market (get markets "BTC")
   :asset-contexts {:BTC {:idx 0} :ETH {:idx 1}}
   :asset-selector {:phase :full
                    :market-by-key (update-keys markets #(str "perp:" %))}
   :trading-settings {:confirm-open-orders? false :confirm-close-position? false}
   :orderbooks {"BTC" {:bids [{:px "99"}] :asks [{:px "101"}]}
                "ETH" {:bids [{:px "9"}] :asks [{:px "11"}]}}
   :order-form (assoc (trading/default-order-form)
                      :type :limit :side :buy :size "1" :price "100")})

(def ^:private actions
  (into {}
        (map (fn [[action-id action]]
               [action-id (validation/wrap-action-handler action-id action)]))
        {:actions/submit-order order-actions/submit-order
         :actions/confirm-order-submission order-actions/confirm-order-submission
         :actions/cancel-order order-actions/cancel-order
         :actions/cancel-visible-open-orders order-actions/cancel-visible-open-orders
         :actions/confirm-cancel-visible-open-orders order-actions/confirm-cancel-visible-open-orders
         :actions/submit-cancel-visible-open-orders-confirmation
         order-actions/submit-cancel-visible-open-orders-confirmation
         :actions/cancel-twap order-actions/cancel-twap
         :actions/open-position-reduce-popover history-actions/open-position-reduce-popover
         :actions/submit-position-reduce-close history-actions/submit-position-reduce-close
         :actions/open-position-tpsl-modal history-actions/open-position-tpsl-modal
         :actions/close-position-tpsl-modal history-actions/close-position-tpsl-modal
         :actions/submit-position-tpsl history-actions/submit-position-tpsl
         :actions/open-position-margin-modal history-actions/open-position-margin-modal
         :actions/close-position-margin-modal history-actions/close-position-margin-modal
         :actions/submit-position-margin-update history-actions/submit-position-margin-update}))

(defn trader
  "Trades on the stand-in exchange `exchange*`, with the checks that the app makes of
  every action and effect. `on-toast` is called for every toast before it shows."
  [{:keys [store] :as exchange*} & [{:keys [on-toast]}]]
  (let [toasts (atom [])
        notices (atom [])
        dispatched (atom [])
        deps {:dispatch! (fn [_ _ actions] (swap! dispatched into actions))
              :exchange-response-error #(or (:response %) (pr-str %))
              :runtime-error-message #(or (some-> % .-message) (str %))
              :prune-canceled-open-orders-fn order-effects/prune-canceled-open-orders
              :show-toast! (fn [_ kind message]
                             (when on-toast (on-toast))
                             (swap! notices conj message)
                             (swap! toasts conj [kind (if (map? message) (:message message) message)]))}
        with-deps (fn [handler] (fn [ctx store* request] (handler deps ctx store* request)))]
    (assoc exchange*
           :toasts toasts
           :notices notices
           :dispatched dispatched
           :handlers (into {}
                           (map (fn [[effect-id handler]]
                                  [effect-id (validation/wrap-effect-handler effect-id handler)]))
                           {:effects/api-submit-order (with-deps order-effects/api-submit-order)
                            :effects/api-cancel-order (with-deps order-effects/api-cancel-order)
                            :effects/api-submit-position-tpsl (with-deps order-effects/api-submit-position-tpsl)
                            :effects/api-submit-position-margin (with-deps order-effects/api-submit-position-margin)
                            :effects/confirm-api-submit-order order-adapters/confirm-api-submit-order}))))

(defn press!
  "Resolves when everything that this press has sent is answered."
  [{:keys [store handlers]} action-id & args]
  (js/Promise.all
   (into-array (apply press/press! store handlers (get actions action-id) args))))

(defn position-row
  [coin]
  (fixtures/sample-position-row coin 10 "0.500"))

(def dialogs
  "Everything on the Trade page that sends for a position or a market."
  {:ticket {:open! (fn [_ _] nil)
            :submit :actions/submit-order
            :error-path [:order-form-runtime :error]
            :sends "order"}
   :close {:open! (fn [{:keys [store] :as trader*} coin]
                    (press! trader* :actions/open-position-reduce-popover (position-row coin))
                    (swap! store update-in [:positions-ui :reduce-popover]
                           assoc :close-type :limit :limit-price "11"))
           :submit :actions/submit-position-reduce-close
           :path [:positions-ui :reduce-popover]
           :error-path [:positions-ui :reduce-popover :error]
           :sends "order"}
   :tpsl {:open! (fn [{:keys [store] :as trader*} coin]
                   (press! trader* :actions/open-position-tpsl-modal (position-row coin))
                   (swap! store assoc-in [:positions-ui :tpsl-modal :tp-price] "11.0"))
          :submit :actions/submit-position-tpsl
          :close :actions/close-position-tpsl-modal
          :path [:positions-ui :tpsl-modal]
          :error-path [:positions-ui :tpsl-modal :error]
          :sends "order"}
   :margin {:open! (fn [{:keys [store] :as trader*} coin]
                     (press! trader* :actions/open-position-margin-modal (position-row coin))
                     (swap! store update-in [:positions-ui :margin-modal]
                            assoc :available-to-add 10 :amount-input "1.25"))
            :submit :actions/submit-position-margin-update
            :close :actions/close-position-margin-modal
            :path [:positions-ui :margin-modal]
            :error-path [:positions-ui :margin-modal :error]
            :sends "updateIsolatedMargin"}})

(defn open!
  [trader* dialog coin]
  ((get-in dialogs [dialog :open!]) trader* coin))

(defn submit!
  [trader* dialog]
  (press! trader* (get-in dialogs [dialog :submit])))

(defn error-of
  [{:keys [store]} dialog]
  (get-in @store (get-in dialogs [dialog :error-path])))

(defn lasting-notice
  "The headline and the text of the last toast when that one can be read whole and stays."
  [{:keys [notices]}]
  (let [{:keys [headline detail auto-timeout?]} (last @notices)]
    (when (false? auto-timeout?)
      [headline detail])))

(defn carried-out
  "How often the exchange has carried out what `dialog` sends."
  [trader* dialog]
  (let [sent (get-in dialogs [dialog :sends])]
    (count (filter #(= sent (get-in % [:action :type])) @(:carried-out trader*)))))

(defn use-subaccount!
  [{:keys [store]}]
  (swap! store assoc :account-context
         {:subaccounts {:selected-address subaccount
                        :rows [{:sub-account-user subaccount
                                :master exchange/owner-address}]}}))

(defn click-on!
  "Clicks the button of `dialog` `times` more, 0.3 seconds after the last click each time."
  [{:keys [now] :as trader*} dialog times]
  (exchange/in-order (fn [_]
                       (swap! now + 300)
                       (submit! trader* dialog))
                     (range times)))

(defn pass-time!
  "Lets a moment pass, so that what is pressed now is not part of an earlier press."
  [{:keys [now]}]
  (swap! now + account-requests/double-press-ms)
  (js/Promise.resolve nil))
