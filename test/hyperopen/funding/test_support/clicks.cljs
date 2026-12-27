(ns hyperopen.funding.test-support.clicks
  "Plays clicks in the funding dialogs: the real action, its saves, then the real effect.
  Between two clicks only the saves of the first one are in the store, as in the app."
  (:require [hyperopen.funding.actions :as funding-actions]
            [hyperopen.funding.effects :as funding-effects]
            [hyperopen.platform :as platform]))

(def owner "0x1111111111111111111111111111111111111111")
(def other-owner "0x2222222222222222222222222222222222222222")
(def recipient "0x3333333333333333333333333333333333333333")

(def funded-state
  "100 USDC and 2 BTC on Spot, 80 USDC to withdraw from Perps."
  {:wallet {:address owner :connected? true :chain-id "0xa4b1"}
   :spot {:meta {:tokens [{:name "USDC" :index 0 :tokenId "0x6d1e7cde53ba9467b783cb7c530ce054"}
                          {:name "UBTC" :index 197 :tokenId "0x8f254b963e8468305d409b33aa137c67"}]}
          :clearinghouse-state {:balances [{:coin "USDC" :token 0 :available "100" :total "100" :hold "0"}
                                           {:coin "UBTC" :token 197 :available "2" :total "2" :hold "0"}]}}
   :webdata2 {:clearinghouseState {:availableToWithdraw "80"
                                   :marginSummary {:accountValue "80" :totalMarginUsed "0"}}}
   :funding-ui {:modal (funding-actions/default-funding-modal-state)}})

(defn after
  "`state` after the saves among `effects`."
  [state effects]
  (reduce (fn [state* [effect-id a b]]
            (case effect-id
              :effects/save (assoc-in state* a b)
              :effects/save-many (reduce (fn [acc [path value]] (assoc-in acc path value)) state* a)
              state*))
          state
          effects))

(def ^:private submit-effects
  {:effects/api-submit-funding-send funding-effects/api-submit-funding-send!
   :effects/api-submit-funding-transfer funding-effects/api-submit-funding-transfer!
   :effects/api-submit-funding-withdraw funding-effects/api-submit-funding-withdraw!
   :effects/api-submit-funding-deposit funding-effects/api-submit-funding-deposit!})

(defn sending
  "The effects among `effects` that send something."
  [effects]
  (filterv #(contains? submit-effects (first %)) effects))

(defn lasting-toast
  "What is told of `message` when no dialog shows it."
  [message]
  [:error {:headline "Your last request"
           :detail message
           :message message
           :auto-timeout? false}])

(defn user
  "Someone in front of `store`. `deps` replace collaborators of the effects."
  ([store]
   (user store {}))
  ([store deps]
   {:store store :deps deps :toasts (atom []) :dispatched (atom [])}))

(defn click!
  "Handles one click on `action`, a function of the state. Resolves when everything it
  sent has been answered."
  [{:keys [store deps toasts dispatched]} action]
  (let [effects (action @store)]
    (swap! store after effects)
    (js/Promise.all
     (into-array
      (for [[effect-id request] (sending effects)]
        ((get submit-effects effect-id)
         (merge {:dispatch! (fn [_ _ actions] (swap! dispatched into actions))
                 :show-toast! (fn [_ kind message] (swap! toasts conj [kind message]))}
                deps
                {:store store :request request})))))))

(defn modal
  [{:keys [store]}]
  (get-in @store [:funding-ui :modal]))

(defn- field
  [path value]
  #(funding-actions/set-funding-modal-field % path value))

(def dialogs
  "How to fill in each dialog, and its submit button."
  {:send {:steps [#(funding-actions/open-funding-send-modal
                    % {:token "USDC" :symbol "USDC" :max-amount "100"
                       :max-display "100" :max-input "100"})
                  (field [:destination-input] recipient)
                  (field [:amount-input] "25")]
          :submit funding-actions/submit-funding-send}
   :transfer {:steps [funding-actions/open-funding-transfer-modal
                      #(funding-actions/enter-funding-transfer-amount % "25")]
              :submit funding-actions/submit-funding-transfer}
   :withdraw {:steps [funding-actions/open-funding-withdraw-modal
                      #(funding-actions/select-funding-withdraw-asset % :usdc)
                      (field [:destination-input] recipient)
                      #(funding-actions/enter-funding-withdraw-amount % "25")]
              :submit funding-actions/submit-funding-withdraw}
   :withdraw-btc {:steps [funding-actions/open-funding-withdraw-modal
                          #(funding-actions/select-funding-withdraw-asset % :btc)
                          (field [:destination-input] "bc1qexamplexyz0p4y0p4y0p4y0p4y0p4y0p4y0p")
                          #(funding-actions/enter-funding-withdraw-amount % "0.5")]
                  :submit funding-actions/submit-funding-withdraw}
   :deposit-usdc {:steps [funding-actions/open-funding-deposit-modal
                          #(funding-actions/select-funding-deposit-asset % :usdc)
                          #(funding-actions/enter-funding-deposit-amount % "1000")]
                  :submit funding-actions/submit-funding-deposit}
   :deposit-usdt {:steps [funding-actions/open-funding-deposit-modal
                          #(funding-actions/select-funding-deposit-asset % :usdt)
                          #(funding-actions/enter-funding-deposit-amount % "1000")]
                  :submit funding-actions/submit-funding-deposit}
   :deposit-usdh {:steps [funding-actions/open-funding-deposit-modal
                          #(funding-actions/select-funding-deposit-asset % :usdh)
                          #(funding-actions/enter-funding-deposit-amount % "1000")]
                  :submit funding-actions/submit-funding-deposit}
   :deposit-btc {:steps [funding-actions/open-funding-deposit-modal
                         #(funding-actions/select-funding-deposit-asset % :btc)]
                 :submit funding-actions/submit-funding-deposit}})

(defn open-filled!
  "Opens the dialog `id` and fills it in."
  [user* id]
  (doseq [step (get-in dialogs [id :steps])]
    (click! user* step))
  user*)

(defn submit!
  "Presses the submit button of the dialog `id`."
  [user* id]
  (click! user* (get-in dialogs [id :submit])))

(defn close!
  [user*]
  (click! user* funding-actions/close-funding-modal))

(defn while-offline
  "Runs `f`, which returns a promise, in a browser that has no network."
  [f]
  (let [offline? platform/offline?]
    (set! platform/offline? (constantly true))
    (.finally (f) #(set! platform/offline? offline?))))
