(ns hyperopen.subaccounts.actions-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.context :as account-context]
            [hyperopen.api.info-client.flow :as info-flow]
            [hyperopen.subaccounts.actions :as actions]
            [hyperopen.subaccounts.effects :as effects]))

(def ^:private hex-char-gen
  (gen/elements (seq "0123456789abcdef")))

(def ^:private address-gen
  (gen/fmap #(apply str "0x" %) (gen/vector hex-char-gen 40)))

(defn- flip-last-hex-char
  [address]
  (let [last-char (last address)
        replacement (if (= \0 last-char) "1" "0")]
    (str (subs address 0 (dec (count address))) replacement)))

(defn- distinct-from
  [address other]
  (if (= address other)
    (flip-last-hex-char address)
    address))

(def ^:private address-trio-gen
  (gen/fmap (fn [[wallet spectate other]]
              (let [spectate* (distinct-from spectate wallet)
                    other* (-> other
                               (distinct-from wallet)
                               (distinct-from spectate*)
                               (distinct-from wallet))]
                {:wallet wallet
                 :spectate spectate*
                 :other other*}))
            (gen/tuple address-gen address-gen address-gen)))

(def ^:private wallet-spelling-gen
  (gen/elements [identity str/upper-case #(str "  " % " ")]))

(def ^:private status-gen
  (gen/elements [:idle :loading :loaded :error nil]))

(def ^:private route-path-gen
  (gen/elements ["/subaccounts" "/subAccounts" "/SUBACCOUNTS" "/subaccounts/"
                 "/subAccounts//" "/subaccounts?tab=1" " /subAccounts#top"]))

(def ^:private other-path-gen
  (gen/elements ["/trade" "/" "" "/subaccounts/abc" "/vaults" "/portfolio"]))

(def ^:private text-gen
  (gen/one-of [gen/string-alphanumeric
               (gen/elements ["" " " "Desk" "1.23" "0" "-5" "abc" "12345678901234567"])]))

(defn- row-for
  [master sub-address name]
  {:name name
   :master master
   :sub-account-user sub-address})

(def ^:private scenario-gen
  (gen/let [{:keys [wallet spectate other]} address-trio-gen
            wallet-connected? gen/boolean
            spell-wallet wallet-spelling-gen
            spectating? gen/boolean
            status status-gen
            loaded-owner-choice (gen/elements [:viewed :wallet :spectate :other :none])
            row-subs (gen/vector address-gen 0 3)
            row-master-choice (gen/elements [:wallet :spectate :other])
            names (gen/vector text-gen 3)
            refreshing? gen/boolean
            spot-meta (gen/elements [nil {:tokens []}])]
    (let [wallet* (when wallet-connected? wallet)
          viewed-master (cond
                          spectating? spectate
                          wallet-connected? wallet
                          :else nil)
          loaded-for-owner (case loaded-owner-choice
                             :viewed viewed-master
                             :wallet wallet*
                             :spectate spectate
                             :other other
                             :none nil)
          row-master (case row-master-choice
                       :wallet wallet
                       :spectate spectate
                       :other other)
          rows (mapv (fn [sub name] (row-for row-master sub name))
                     row-subs
                     names)]
      {:viewed-master viewed-master
       :wallet wallet*
       :spectate spectate
       :spectating? spectating?
       :status status
       :loaded-for-owner loaded-for-owner
       :state (cond-> {:account-context
                       {:spectate-mode {:active? spectating?
                                        :address spectate}
                        :subaccounts {:status status
                                      :loaded-for-owner loaded-for-owner
                                      :rows rows
                                      :refreshing? refreshing?
                                      :error nil}}
                       :spot {:meta spot-meta}}
                wallet* (assoc :wallet {:address (spell-wallet wallet*)}))})))

(defn- effect-ids
  [effects]
  (set (map first effects)))

(defn- saved-path-values
  [effects]
  (into {}
        (mapcat (fn [[effect-id & args]]
                  (case effect-id
                    :effects/save-many (first args)
                    :effects/save [[(first args) (second args)]]
                    nil)))
        effects))

(def ^:private refreshing-path
  [:account-context :subaccounts :refreshing?])

(defn- route-entry-matches-model?
  [{:keys [viewed-master status loaded-for-owner state]} route? path]
  (let [effects (actions/load-subaccounts-route state path)
        saved (saved-path-values effects)
        already-for-master? (and (some? viewed-master)
                                 (= viewed-master loaded-for-owner)
                                 (contains? #{:loading :loaded} status))]
    (cond
      (not route?)
      (= [] effects)

      (nil? viewed-master)
      (and (not (contains? (effect-ids effects) :effects/api-load-subaccounts))
           (nil? (get saved [:account-context :subaccounts :loaded-for-owner]))
           (false? (get saved refreshing-path)))

      already-for-master?
      (= [] effects)

      :else
      (and (contains? (set effects) [:effects/api-load-subaccounts])
           (= viewed-master
              (get saved [:account-context :subaccounts :loaded-for-owner]))
           (= :loading (get saved [:account-context :subaccounts :status]))
           (false? (get saved refreshing-path))))))

(deftest load-subaccounts-route-is-idempotent-for-the-viewed-master-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario scenario-gen
                               [route? path] (gen/one-of
                                              [(gen/fmap (fn [p] [true p]) route-path-gen)
                                               (gen/fmap (fn [p] [false p]) other-path-gen)])]
                  (route-entry-matches-model? scenario route? path)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private rows-or-status-paths
  #{[:account-context :subaccounts :rows]
    [:account-context :subaccounts :status]})

(defn- refresh-matches-model?
  [{:keys [viewed-master state]}]
  (let [effects (actions/refresh-subaccounts state)
        ids (effect-ids effects)
        saved (saved-path-values effects)]
    (and (not (contains? ids :effects/api-load-subaccounts))
         (not-any? rows-or-status-paths (keys saved))
         (if (some? viewed-master)
           (and (contains? (set effects) [:effects/api-refresh-subaccounts])
                (true? (get saved [:account-context :subaccounts :refreshing?]))
                (= viewed-master
                   (get saved [:account-context :subaccounts :loaded-for-owner])))
           (not (contains? ids :effects/api-refresh-subaccounts))))))

(deftest refresh-subaccounts-keeps-rows-visible-and-forces-a-fresh-load-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario scenario-gen]
                  (refresh-matches-model? scenario)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- run-refresh!
  [store now-ms request-calls fail?]
  (effects/api-refresh-subaccounts!
   {:store store
    :now-ms-fn (fn [] (swap! now-ms inc))
    :local-storage-get (fn [_] nil)
    :request-sub-accounts! (fn [address opts]
                             (swap! request-calls conj [address opts])
                             (if fail?
                               (js/Promise.reject (js/Error. "stalled"))
                               (js/Promise.resolve [])))}))

(defn- settled-refresh-check
  [store promises]
  (-> (js/Promise.all (clj->js promises))
      (.then (fn [_]
               (false? (get-in @store [:account-context :subaccounts :refreshing?]))))))

(defn- unsettled-after-macrotask
  []
  (js/Promise. (fn [resolve _] (js/setTimeout #(resolve :unsettled) 50))))

(defn- settled-or-unsettled
  [check]
  (js/Promise.race #js [check (unsettled-after-macrotask)]))

(defn- finish-async-property!
  [result checks done]
  (is (true? (:pass? result)) (pr-str (:shrunk result)))
  (-> (js/Promise.all (clj->js (map settled-or-unsettled checks)))
      (.then (fn [outcomes]
               (let [failures (keep-indexed (fn [idx ok?] (when-not (true? ok?) idx))
                                            (vec outcomes))]
                 (is (empty? failures) (str "async checks failed at trials " (pr-str failures))))
               (done)))
      (.catch (fn [err]
                (is false (str "Unexpected async error: " err))
                (done)))))

(deftest api-refresh-subaccounts-bypasses-single-flight-and-always-clears-refreshing-property-test
  (async done
    (let [checks (atom [])
          result (tc/quick-check
                  100
                  (prop/for-all [scenario (gen/such-that :viewed-master scenario-gen 50)
                                 start-ms gen/nat
                                 fail? gen/boolean]
                    (let [store (atom (assoc-in (:state scenario)
                                                [:account-context :subaccounts :refreshing?]
                                                true))
                          now-ms (atom start-ms)
                          request-calls (atom [])
                          first-refresh (run-refresh! store now-ms request-calls fail?)
                          second-refresh (run-refresh! store now-ms request-calls fail?)
                          [[first-address first-opts] [second-address second-opts]] @request-calls]
                      (swap! checks conj (settled-refresh-check store [first-refresh second-refresh]))
                      (and (= 2 (count @request-calls))
                           (= (:viewed-master scenario) first-address second-address)
                           (some? (:dedupe-key first-opts))
                           (some? (:dedupe-key second-opts))
                           (not= (:dedupe-key first-opts) (:dedupe-key second-opts))))))]
      (finish-async-property! result @checks done))))

(defn- stalled-attempt!
  [timeout-ms body]
  (let [timer-calls (atom [])
        abort-calls (atom 0)
        fetch-inits (atom [])
        signal #js {:stalled true}
        controller #js {:signal signal
                        :abort (fn [] (swap! abort-calls inc))}
        promise (info-flow/request-attempt!
                 {:enqueue-info-request! (fn [_priority request-fn _meta] (request-fn))
                  :fetch-fn (fn [_url init]
                              (swap! fetch-inits conj init)
                              (js/Promise. (fn [_resolve _reject] nil)))
                  :info-url "https://example.test/info"
                  :max-retries 0
                  :base-retry-ms 1
                  :max-retry-ms 1
                  :sleep-ms-fn (fn [_] (js/Promise.resolve nil))
                  :log-fn (fn [& _] nil)
                  :set-timeout-fn (fn [callback ms]
                                    (swap! timer-calls conj [callback ms])
                                    :timer)
                  :clear-timeout-fn (fn [_] nil)
                  :make-abort-controller (fn [] controller)
                  :request-timeout-ms timeout-ms
                  :track-rate-limit! (fn [& _] nil)
                  :mark-rate-limit-cooldown! (fn [& _] nil)}
                 body
                 {:priority :high}
                 0)]
    {:promise promise
     :timer-calls timer-calls
     :abort-calls abort-calls
     :fetch-inits fetch-inits
     :signal signal}))

(defn- rejects-with-timeout?
  [promise]
  (-> promise
      (.then (fn [_] false)
             (fn [err] (true? (aget err "timeout"))))))

(deftest stalled-info-request-aborts-and-rejects-at-its-deadline-property-test
  (async done
    (let [checks (atom [])
          result (tc/quick-check
                  150
                  (prop/for-all [timeout-ms (gen/choose 1 600000)
                                 request-type (gen/elements ["subAccounts" "clearinghouseState"
                                                             "spotClearinghouseState" "userRole"])]
                    (let [{:keys [promise timer-calls abort-calls fetch-inits signal]}
                          (stalled-attempt! timeout-ms {"type" request-type})
                          scheduled @timer-calls]
                      (swap! checks conj (rejects-with-timeout? promise))
                      (when-let [[callback] (first scheduled)]
                        (callback))
                      (and (= 1 (count @fetch-inits))
                           (identical? signal (aget (first @fetch-inits) "signal"))
                           (= [timeout-ms] (mapv second scheduled))
                           (= 1 @abort-calls)))))]
      (finish-async-property! result @checks done))))

(def ^:private spectate-blocked-effect
  [[:effects/save [:account-context :subaccounts :error]
    account-context/spectate-mode-read-only-message]])

(defn- mutating-action-results
  [state address]
  {:select-subaccount (actions/select-subaccount state address)
   :select-master-account (actions/select-master-account state)
   :open-create-popover (actions/open-create-popover state)
   :submit-create-subaccount (actions/submit-create-subaccount state)
   :start-rename-subaccount (actions/start-rename-subaccount state address)
   :submit-rename-subaccount (actions/submit-rename-subaccount state address)
   :start-transfer-subaccount (actions/start-transfer-subaccount state address)
   :submit-transfer-subaccount (actions/submit-transfer-subaccount state address)})

(def ^:private spectating-form-state-gen
  (gen/let [scenario scenario-gen
            create-name text-gen
            rename-name text-gen
            transfer-amount text-gen
            transfer-direction (gen/elements [:deposit :withdraw "withdraw" nil])
            transfer-account (gen/elements [:trading :spot "spot" nil])
            transfer-token (gen/elements ["USDC" "HYPE" nil ""])
            unified? gen/boolean]
    (-> (:state scenario)
        (assoc-in [:account-context :spectate-mode :active?] true)
        (assoc-in [:account :mode] (if unified? :unified :classic))
        (update-in [:account-context :subaccounts] merge
                   {:create-name create-name
                    :rename-name rename-name
                    :transfer-amount transfer-amount
                    :transfer-direction transfer-direction
                    :transfer-account transfer-account
                    :transfer-token transfer-token}))))

(deftest every-subaccount-mutation-is-read-only-while-spectating-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state spectating-form-state-gen
                               target (gen/one-of [address-gen (gen/return nil)])
                               pick-row? gen/boolean]
                  (let [row-address (some-> state
                                            (get-in [:account-context :subaccounts :rows])
                                            first
                                            :sub-account-user)
                        address (if (and pick-row? row-address) row-address target)
                        results (mutating-action-results state address)]
                    (every? (fn [[_ effects]] (= spectate-blocked-effect effects))
                            results))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest load-subaccounts-requests-the-spectated-master-not-the-wallet-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario scenario-gen
                               force? gen/boolean]
                  (let [store (atom (:state scenario))
                        requested (atom [])
                        mode-requested (atom [])]
                    (effects/load-subaccounts!
                     {:store store
                      :force-refresh? force?
                      :now-ms-fn (fn [] 1)
                      :local-storage-get (fn [_] nil)
                      :request-owner-mode! (fn [address _force?]
                                             (swap! mode-requested conj address)
                                             (js/Promise.resolve nil))
                      :request-sub-accounts! (fn [address _opts]
                                               (swap! requested conj address)
                                               (js/Promise.resolve []))})
                    (if-let [master (:viewed-master scenario)]
                      (and (= [master] @requested)
                           (= [master] @mode-requested)
                           (= master (get-in @store [:account-context :subaccounts
                                                     :owner-mode :owner])))
                      (and (= [] @requested)
                           (= [] @mode-requested))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
