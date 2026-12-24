(ns hyperopen.portfolio.optimizer.stand-in-trader
  "For tests that send optimizer orders more than once: a trader who uses the Execution
  tab, and an exchange that keeps positions, a book and every request it received. The
  app only knows of the account what it has read."
  (:require [hyperopen.account.context :as account-context]
            [hyperopen.platform :as platform]
            [hyperopen.platform.locks :as locks]
            [hyperopen.portfolio.optimizer.actions.execution :as execution-actions]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.portfolio.optimizer.application.run-identity :as run-identity]
            [hyperopen.portfolio.optimizer.arrived-holdings :as arrived-holdings]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.runtime.account-requests :as account-requests]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer :as optimizer-adapters]))

(def account "0x1111111111111111111111111111111111111111")
(def other-account "0x2222222222222222222222222222222222222222")

(def token
  "The pair by which the exchange calls the token HYPE. There is a perp of that name too."
  "@107")

(def ^:private perps ["BTC" "ETH" "SOL" "HYPE"])
(def ^:private coins (conj perps token))
(def ^:private token-asset 10107)

(defn- coin-of
  [asset]
  (if (= token-asset asset)
    token
    (nth perps asset)))

(def ^:private token-names
  {:symbol "HYPE/USDC" :base "HYPE" :quote "USDC"})

(def ^:private setup
  (arrived-holdings/with-arrived-holdings
   {:router {:path "/portfolio/optimize/draft"}
    :wallet {:address account
             :agent {:status :ready}}
    :asset-selector
    {:market-by-key
     (into {(str "spot:" token)
            (merge token-names
                   {:key (str "spot:" token) :coin token
                    :market-type :spot :asset-id token-asset :szDecimals 2
                    :mark 100 :markRaw "100"})}
           (map-indexed (fn [asset coin]
                          [(str "perp:" coin)
                           {:key (str "perp:" coin) :coin coin :symbol (str coin "-USDC")
                            :market-type :perp :asset-id asset :szDecimals 4
                            :mark 100 :markRaw "100"}]))
           perps)}
    :spot {:meta {:tokens [{:index 0 :name "USDC"} {:index 150 :name "HYPE"}]
                  :universe [{:name token :index 107 :tokens [150 0]}]}}
    :portfolio {:optimizer
                {:draft {:id "draft-1"
                         :universe (into [(merge token-names
                                                 {:instrument-id (str "spot:" token)
                                                  :market-type :spot
                                                  :coin token})]
                                         (map (fn [coin]
                                                {:instrument-id (str "perp:" coin)
                                                 :market-type :perp
                                                 :coin coin}))
                                         perps)
                         :objective {:kind :minimum-variance}
                         :return-model {:kind :historical-mean}
                         :risk-model {:kind :diagonal-shrink}
                         :constraints {:long-only? true :max-asset-weight 1.0}
                         :execution-assumptions {:default-order-type :market}
                         :metadata {:dirty? false}}
                 :history-data {:candle-history-by-coin
                                (into {}
                                      (map (fn [coin]
                                             [coin [{:time 1000 :close "100"}
                                                    {:time 2000 :close "100"}]]))
                                      coins)
                                :funding-history-by-coin
                                (into {}
                                      (map (fn [coin]
                                             [coin [{:time-ms 1000 :funding-rate-raw 0}]]))
                                      coins)
                                :loaded-at-ms 2100}
                 :runtime {:as-of-ms 3000 :stale-after-ms 60000}}}}))

(defn new-exchange
  "`answers` says by coin what becomes of an order: :fill (also without a word), :rest,
  :reject, :refuse (the request as a whole), :lose-answer (it fills and the answer is
  lost) or :not-sent. Under :cancel it says whether to :refuse the request that cancels
  orders or to :reject each cancel."
  ([]
   (new-exchange {}))
  ([answers]
   (locks/reset-in-tab-state!)
   (atom {:answers answers :positions {} :book {} :twaps {} :twap-history {}
          :requests [] :last-id 100})))

(defn answers!
  "What becomes of orders from now on."
  [exchange answers]
  (swap! exchange assoc :answers answers))

(defn- next-id!
  [exchange]
  (:last-id (swap! exchange update :last-id inc)))

(defn trade!
  "The position of `address` in `coin` changes by `size`."
  [exchange address coin size]
  (swap! exchange update-in [:positions address coin] (fnil + 0) size))

(defn rests!
  "An order of `address` that the optimizer did not place waits on the book. Returns its
  id."
  [exchange address order]
  (let [id (next-id! exchange)]
    (swap! exchange assoc-in [:book address id] (assoc order :oid id))
    id))

(defn- twap-changes!
  [exchange address id twap status]
  (swap! exchange update-in [:twap-history address] conj
         {:twapId id :state twap :status {:status status}}))

(defn runs-twap!
  "A TWAP starts for `address`. Returns its id."
  [exchange address twap]
  (let [id (next-id! exchange)
        twap (assoc twap :executedSz "0")]
    (swap! exchange assoc-in [:twaps address id] twap)
    (twap-changes! exchange address id twap "activated")
    id))

(defn ends-twap!
  [exchange address id status]
  (let [twap (get-in @exchange [:twaps address id])]
    (swap! exchange update-in [:twaps address] dissoc id)
    (twap-changes! exchange address id twap status)))

(defn fills!
  "`size` of the order `oid` on the book trades."
  [exchange address oid size]
  (let [{:keys [coin side sz]} (get-in @exchange [:book address oid])
        left (- (js/parseFloat sz) size)]
    (trade! exchange address coin (if (= "B" side) size (- size)))
    (if (pos? left)
      (swap! exchange assoc-in [:book address oid :sz] (str left))
      (swap! exchange update-in [:book address] dissoc oid))))

(defn- order-answer!
  [exchange address answer {:keys [a b s p] :as order}]
  (let [coin (coin-of a)
        size (* (if b 1 -1) (js/parseFloat s))
        id (next-id! exchange)]
    (case answer
      (:fill :lose-answer)
      (do (trade! exchange address coin size)
          {:filled {:oid id :totalSz s :avgPx p}})

      :rest
      (do (swap! exchange assoc-in [:book address id]
                 {:oid id :coin coin :side (if b "B" "A") :sz s :origSz s :limitPx p
                  :cloid (:c order)})
          {:resting {:oid id}})

      :reject
      {:error "Insufficient margin to place order."})))

(defn- cancel-answer!
  [exchange address {:keys [o]}]
  (cond
    (= :reject (get-in @exchange [:answers :cancel]))
    {:error "Cannot cancel now."}

    (get-in @exchange [:book address o])
    (do (swap! exchange update-in [:book address] dissoc o)
        "success")

    :else
    {:error "Order was never placed, already canceled, or filled."}))

(defn- ok
  [statuses]
  {:status "ok" :response {:data {:statuses statuses}}})

(defn- receive!
  [exchange address action]
  (let [asset (or (get-in action [:orders 0 :a]) (get-in action [:twap :a]))
        answer (get-in @exchange [:answers (some-> asset coin-of)] :fill)]
    (if (and (some? asset) (= :not-sent answer))
      (js/Promise.reject (ex-info "You are offline." {:delivery :not-sent}))
      (do
        (swap! exchange update :requests conj (assoc action :address address))
        (case (:type action)
          "order" (if (= :refuse answer)
                    (js/Promise.resolve {:status "err" :response "Too many requests."})
                    (let [status (order-answer! exchange address answer
                                                (first (:orders action)))]
                      (if (= :lose-answer answer)
                        (js/Promise.reject (ex-info "No answer." {:delivery :unknown}))
                        (js/Promise.resolve (ok [status])))))
          "twapOrder" (let [{:keys [a b s]} (:twap action)
                            id (runs-twap! exchange address
                                           {:coin (coin-of a)
                                            :side (if b "B" "A")
                                            :sz s})]
                        (js/Promise.resolve
                         {:status "ok" :response {:data {:status {:running {:twapId id}}}}}))
          "cancel" (js/Promise.resolve
                    (if (= :refuse (get-in @exchange [:answers :cancel]))
                      {:status "err" :response "Too many requests."}
                      (ok (mapv #(cancel-answer! exchange address %) (:cancels action)))))
          "twapCancel" (js/Promise.resolve
                        (ok [(if (get-in @exchange [:twaps address (:t action)])
                               (do (ends-twap! exchange address (:t action) "terminated")
                                   "success")
                               {:error "TWAP was never placed, already canceled, or filled."})])))))))

(defn requests
  "The requests of a `type` that arrived, as [coin buy? size] for orders."
  [exchange type]
  (into []
        (comp (filter #(= type (:type %)))
              (map (fn [{:keys [orders cancels twap t] :as action}]
                     (cond
                       orders (let [{:keys [a b s]} (first orders)]
                                [(coin-of a) (true? b) s])
                       twap [(coin-of (:a twap)) (true? (:b twap)) (:s twap)]
                       cancels (mapv :o cancels)
                       t t
                       :else action))))
        (:requests @exchange)))

(defn orders
  [exchange]
  (requests exchange "order"))

(defn- clearinghouse
  [exchange address]
  {:marginSummary {:accountValue "1000"}
   :assetPositions (vec (for [[coin size] (get-in @exchange [:positions address])
                              :when (not (or (= token coin) (zero? size)))]
                          {:position {:coin coin
                                      :szi (str size)
                                      :positionValue (str (* 100 (js/Math.abs size)))}}))})

(defn- spot-state
  "What `address` holds of tokens. Here the exchange calls each by its own name."
  [exchange address]
  (let [size (get-in @exchange [:positions address token] 0)]
    {:balances (cond-> [{:coin "USDC" :token 0 :total "1000" :hold "0"}]
                 (not (zero? size)) (conj {:coin "HYPE" :token 150 :total (str size) :hold "0"}))}))

(defn account-data-arrives!
  "The app reads the account it shows."
  [{:keys [store exchange]}]
  (let [address (account-context/effective-account-address @store)]
    (swap! store
           (fn [state]
             (-> state
                 (assoc :account-data-for address)
                 (assoc-in [:webdata2 :clearinghouseState] (clearinghouse exchange address))
                 (assoc-in [:spot :clearinghouse-state] (spot-state exchange address))
                 (assoc-in [:orders :open-orders-hydrated?] true)
                 (assoc-in [:orders :open-orders-snapshot]
                           (vec (vals (get-in @exchange [:book address]))))
                 (assoc-in [:orders :twap-states]
                           (vec (get-in @exchange [:twaps address]))))))))

(defn open-orders-unknown!
  "The app has not read yet what is open on the account it shows."
  [{:keys [store]}]
  (swap! store update :orders dissoc
         :open-orders-hydrated? :open-orders-snapshot :twap-states))

(defn- book-answer
  [exchange address venues]
  (js/Promise.resolve
   {:orders-by-venue (into {}
                           (map (juxt identity
                                      #(if (= "" %)
                                         (vec (vals (get-in @exchange [:book address])))
                                         [])))
                           venues)
    :twap-history (vec (get-in @exchange [:twap-history address]))}))

(defn- holdings-answer
  [exchange address {:keys [venues]}]
  (js/Promise.resolve
   {:spot-state (spot-state exchange address)
    :states-by-venue (into {} (map (juxt identity #(clearinghouse exchange address))) venues)}))

(defn optimizer-finishes!
  "A calculation for the account and the holdings that the app shows, done at `at-ms`."
  [{:keys [store]} at-ms target-weights]
  (swap! store
         (fn [state]
           (let [request (:request (setup-readiness/build-readiness state))
                 signature (run-identity/build-request-signature request)
                 held (into {}
                            (map (juxt :instrument-id :weight))
                            (get-in request [:current-portfolio :exposures]))
                 ids (vec (keys target-weights))]
             (-> state
                 (assoc-in contracts/run-state-path
                           {:status :succeeded :request-signature signature})
                 (assoc-in contracts/last-successful-run-path
                           {:request-signature signature
                            :computed-at-ms at-ms
                            :result {:status :solved
                                     :instrument-ids ids
                                     :current-weights (mapv #(get held % 0) ids)
                                     :target-weights (mapv target-weights ids)}}))))))

(defn new-trader
  ([]
   (new-trader (new-exchange)))
  ([exchange]
   {:store (atom setup)
    :exchange exchange
    :asked (atom [])
    :asked-about-orders (atom [])
    :read-again (atom [])
    :after-unlocking (atom [])
    :database (atom {})
    :clock (atom 10000)}))

(def ^:private guarded-run!
  (account-requests/wrap-effect-handler
   :effects/execute-portfolio-optimizer-plan
   optimizer-adapters/execute-portfolio-optimizer-plan-effect))

(defn- reads!
  "What the database answers when a record is read. Under :reads it can hold a function
  that answers instead."
  [database kind id]
  (if-let [answer (:reads @database)]
    (answer kind id)
    (js/Promise.resolve (get-in @database [kind id]))))

(defn- writes!
  [database kind id value]
  (swap! database assoc-in [kind id] value)
  (js/Promise.resolve nil))

(defn- run-plan!
  [{:keys [store exchange clock asked asked-about-orders read-again database]} plan]
  (with-redefs [optimizer-adapters/*now-ms* #(swap! clock + 1000)
                optimizer-adapters/*submit-order!*
                (fn [_store address action & _]
                  (receive! exchange address action))
                optimizer-adapters/*request-open-orders!*
                (fn [address venues]
                  (swap! asked-about-orders conj [address venues])
                  (if-let [answer (:book-answer @exchange)]
                    (answer)
                    (book-answer exchange address venues)))
                optimizer-adapters/*request-holdings!*
                (fn [address needed]
                  (swap! asked conj needed)
                  (if-let [answer (:holdings-answer @exchange)]
                    (answer)
                    (holdings-answer exchange address needed)))
                optimizer-adapters/*dispatch!*
                (fn [_store _ctx actions]
                  (swap! read-again into (map first) actions))
                optimizer-adapters/*refresh-account-open-orders!*
                (fn [_store]
                  (swap! read-again conj :open-orders))
                optimizer-adapters/*load-scenario!* (partial reads! database :scenarios)
                optimizer-adapters/*load-scenario-index!* (partial reads! database :indexes)
                optimizer-adapters/*save-scenario!* (partial writes! database :scenarios)
                optimizer-adapters/*save-scenario-index!* (partial writes! database :indexes)
                platform/set-timeout! (fn [_ _] nil)]
    (guarded-run! nil store plan)))

(defn does!
  "Carries out what `action` answers to the state. Resolves when the orders it sends are
  settled."
  [{:keys [store after-unlocking] :as trader} action & args]
  (reduce (fn [settled [effect-id & [a b]]]
            (case effect-id
              :effects/save (do (swap! store assoc-in a b) settled)
              :effects/save-many (do (doseq [[path value] a]
                                       (swap! store assoc-in path value))
                                     settled)
              :effects/execute-portfolio-optimizer-plan (run-plan! trader a)
              :effects/unlock-agent-trading (do (reset! after-unlocking
                                                        (:after-success-actions a))
                                                settled)
              settled))
          (js/Promise.resolve nil)
          (apply action @store args)))

(def ^:private action-by-id
  {:actions/confirm-portfolio-optimizer-execution
   execution-actions/confirm-portfolio-optimizer-execution
   :actions/resume-portfolio-optimizer-execution
   execution-actions/resume-portfolio-optimizer-execution
   :actions/revert-portfolio-optimizer-execution-filled
   execution-actions/revert-portfolio-optimizer-execution-filled
   :actions/amend-portfolio-optimizer-execution-order
   execution-actions/amend-portfolio-optimizer-execution-order})

(defn locks-trading!
  [{:keys [store]}]
  (swap! store assoc-in [:wallet :agent :status] :locked))

(defn unlocks!
  "The passkey was accepted. What was pressed before is carried out now."
  [{:keys [store after-unlocking] :as trader}]
  (swap! store assoc-in [:wallet :agent :status] :ready)
  (let [[[action-id & args]] @after-unlocking]
    (reset! after-unlocking [])
    (apply does! trader (get action-by-id action-id) args)))

(defn opens-tab!
  [trader]
  (does! trader execution-actions/open-portfolio-optimizer-execution))

(defn arms!
  [trader]
  (does! trader execution-actions/set-portfolio-optimizer-execution-phase :armed))

(defn confirms!
  [trader]
  (does! trader execution-actions/confirm-portfolio-optimizer-execution))

(defn sends-all!
  "Opens the tab, arms the plan and confirms it."
  [trader]
  (opens-tab! trader)
  (arms! trader)
  (confirms! trader))

(defn shows-account!
  [{:keys [store] :as trader} address]
  (swap! store assoc-in [:wallet :address] address)
  (account-data-arrives! trader))

(defn spectates!
  "Spectate Mode begins for `address`, or ends when it is nil."
  [{:keys [store] :as trader} address]
  (swap! store assoc-in [:account-context :spectate-mode]
         {:active? (some? address) :address address})
  (account-data-arrives! trader))

(defn reloads!
  "Everything that lived only in the page is gone. The recommendation comes back."
  [{:keys [store] :as trader}]
  (let [state @store]
    (reset! store
            (-> setup
                (assoc-in [:wallet :address] (get-in state [:wallet :address]))
                (assoc-in contracts/run-state-path (get-in state contracts/run-state-path))
                (assoc-in contracts/last-successful-run-path
                          (get-in state contracts/last-successful-run-path))))
    (account-data-arrives! trader)))

(defn modal
  [{:keys [store]}]
  (get-in @store contracts/execution-modal-path))

(defn toast
  "The newest notice."
  [{:keys [store]}]
  (last (get-in @store [:ui :toasts])))

(defn run-status
  [{:keys [store]}]
  (get-in @store (conj contracts/execution-path :status)))

(defn row-statuses
  "{coin [status reason]} of the last run on screen."
  [{:keys [store]}]
  (into {}
        (map (juxt :coin (juxt :status :reason)))
        (:rows (last (get-in @store contracts/execution-history-path)))))
