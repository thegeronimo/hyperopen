(ns hyperopen.views.subaccounts-view-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.default :as api]
            [hyperopen.runtime.effect-adapters :as effect-adapters]
            [hyperopen.subaccounts.actions :as actions]
            [hyperopen.subaccounts.effects :as effects]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.subaccounts-view :as view]))

(def ^:private owner-address
  "0x1234567890abcdef1234567890abcdef12345678")

(def ^:private stranger-address
  "0x5555555555555555555555555555555555555555")

(def ^:private subaccount-address
  "0xabcdefabcdefabcdefabcdefabcdefabcdefabcd")

(def ^:private usdc-spot-meta
  {:tokens [{:name "USDC" :index 0 :tokenId "0x6d1e7cde53ba9467b783cb7c530ce054"}]})

(defn- group-thousands
  [whole]
  (let [digits (str whole)]
    (->> (reverse digits)
         (partition-all 3)
         (map #(apply str (reverse %)))
         reverse
         (str/join ","))))

(defn- two-digit-fraction
  [cents]
  (let [frac (mod cents 100)]
    (str (when (< frac 10) "0") frac)))

(defn- cents->plain
  [cents]
  (str (quot cents 100) "." (two-digit-fraction cents)))

(defn- cents->max-text
  [cents]
  (let [frac (two-digit-fraction cents)
        trimmed (str/replace frac #"0+$" "")]
    (str (group-thousands (quot cents 100))
         (when (seq trimmed) (str "." trimmed)))))

(defn- cents->usd-text
  [cents]
  (str "$" (group-thousands (quot cents 100)) "." (two-digit-fraction cents)))

(def ^:private cents-gen
  (gen/one-of [(gen/return 0)
               (gen/choose 1 5000)
               (gen/choose 0 500000000)]))

(def ^:private amounts-gen
  (gen/let [owner-withdrawable cents-gen
            owner-equity cents-gen
            owner-spot cents-gen
            row-withdrawable cents-gen
            row-equity cents-gen
            row-spot cents-gen
            decoy-extra (gen/choose 1 1000000)
            decoy-withdrawable cents-gen]
    (let [decoy (+ 1 decoy-extra (max owner-equity row-equity owner-spot row-spot
                                      owner-withdrawable row-withdrawable))]
      {:owner-withdrawable owner-withdrawable
       :owner-equity owner-equity
       :owner-spot owner-spot
       :row-withdrawable row-withdrawable
       :row-equity row-equity
       :row-spot row-spot
       :decoy-equity decoy
       :decoy-spot (+ decoy 7)
       :decoy-withdrawable decoy-withdrawable})))

(def ^:private scenario-gen
  (gen/hash-map :amounts amounts-gen
                :mode (gen/elements [:trading :spot :unified])
                :direction (gen/elements [:deposit :withdraw])
                :snapshot-owner-matches? (gen/frequency [[4 (gen/return true)]
                                                         [1 (gen/return false)]])))

(defn- usdc-spot-state
  [cents]
  {:balances [{:coin "USDC" :token 0 :total (cents->plain cents) :hold "0"}]})

(defn- state-for
  [{:keys [amounts mode direction snapshot-owner-matches?]}]
  (let [{:keys [owner-withdrawable owner-equity owner-spot row-withdrawable
                row-equity row-spot decoy-equity decoy-spot decoy-withdrawable]} amounts]
    {:wallet {:address owner-address}
     :webdata2 {:clearinghouseState
                {:marginSummary {:accountValue (cents->plain decoy-equity)}
                 :withdrawable (cents->plain decoy-withdrawable)}}
     :spot {:meta usdc-spot-meta
            :clearinghouse-state (usdc-spot-state decoy-spot)}
     :account-context
     {:subaccounts
      {:status :loaded
       :loaded-for-owner owner-address
       :owner-mode {:owner owner-address
                    :mode (if (= :unified mode) :unified :classic)}
       :owner-snapshot {:owner (if snapshot-owner-matches? owner-address stranger-address)
                        :clearinghouse-state
                        {:marginSummary {:accountValue (cents->plain owner-equity)}
                         :withdrawable (cents->plain owner-withdrawable)}
                        :spot-state (usdc-spot-state owner-spot)
                        :loading? false
                        :error nil}
       :rows [{:name "Desk"
               :master owner-address
               :sub-account-user subaccount-address
               :clearinghouse-state
               {:marginSummary {:accountValue (cents->plain row-equity)}
                :withdrawable (cents->plain row-withdrawable)}
               :spot-state (usdc-spot-state row-spot)}]
       :error nil
       :selected-address subaccount-address
       :selection-loaded? true
       :transfer-direction direction
       :transfer-account (if (= :spot mode) :spot :trading)
       :transferring-address subaccount-address}}}))

(defn- expected-source-cents
  [{:keys [amounts mode direction snapshot-owner-matches?]}]
  (let [trading? (= :trading mode)]
    (if (= :withdraw direction)
      (if trading? (:row-withdrawable amounts) (:row-spot amounts))
      (cond
        (not snapshot-owner-matches?) 0
        trading? (:owner-withdrawable amounts)
        :else (:owner-spot amounts)))))

(defn- role-node
  [view-node role]
  (hiccup/find-first-node view-node #(= role (get-in % [1 :data-role]))))

(defn- max-text
  [view-node]
  (str/join " " (hiccup/collect-strings
                 (role-node view-node (str "subaccounts-transfer-max-" subaccount-address)))))

(defn- submit-disabled?
  [view-node]
  (true? (get-in (role-node view-node (str "subaccounts-transfer-submit-" subaccount-address))
                 [1 :disabled])))

(deftest transfer-max-reads-the-source-account-own-balance-for-every-account-kind-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario scenario-gen]
                  (let [node (view/subaccounts-view (state-for scenario))]
                    (= (str "MAX: " (cents->max-text (expected-source-cents scenario)) " USDC")
                       (max-text node)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest send-is-disabled-exactly-when-the-source-max-is-zero-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario scenario-gen]
                  (let [node (view/subaccounts-view (state-for scenario))]
                    (= (zero? (expected-source-cents scenario)) (submit-disabled? node)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest master-row-shows-only-the-matching-owner-snapshot-never-the-active-account-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario scenario-gen]
                  (let [{:keys [amounts snapshot-owner-matches?]} scenario
                        node (view/subaccounts-view (state-for scenario))
                        master-strings (set (hiccup/collect-strings
                                             (role-node node "subaccounts-master-row")))
                        owner-texts [(cents->usd-text (:owner-equity amounts))
                                     (cents->usd-text (:owner-spot amounts))]
                        decoy-texts [(cents->usd-text (:decoy-equity amounts))
                                     (cents->usd-text (:decoy-spot amounts))]]
                    (and (= snapshot-owner-matches?
                            (every? #(contains? master-strings %) owner-texts))
                         (not-any? #(contains? master-strings %) decoy-texts)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private hex-address-gen
  (gen/fmap #(str "0x" (apply str %))
            (gen/vector (gen/elements (seq "0123456789abcdef")) 40)))

(def ^:private clearinghouse-state-gen
  (gen/fmap (fn [cents]
              {:marginSummary {:accountValue (cents->plain (* 2 cents))}
               :withdrawable (cents->plain cents)})
            cents-gen))

(def ^:private spot-state-gen
  (gen/fmap usdc-spot-state cents-gen))

(def ^:private prior-snapshot-gen
  (gen/let [kind (gen/elements [:none :same-owner :other-owner])
            clearinghouse-state clearinghouse-state-gen
            spot-state spot-state-gen]
    (case kind
      :none nil
      :same-owner {:owner owner-address
                   :clearinghouse-state clearinghouse-state
                   :spot-state spot-state
                   :loading? false
                   :error "stale"}
      :other-owner {:owner stranger-address
                    :clearinghouse-state clearinghouse-state
                    :spot-state spot-state
                    :loading? false
                    :error nil})))

(defn- owner-store
  [prior]
  (atom {:router {:path "/subAccounts"}
         :wallet {:address owner-address}
         :account-context {:subaccounts {:status :idle
                                         :owner-snapshot prior}}}))

(deftest fetched-owner-snapshot-is-stored-only-for-the-viewed-master-property-test
  (let [apply! @#'effects/apply-owner-snapshot!
        result (tc/quick-check
                150
                (prop/for-all [prior prior-snapshot-gen
                               fetched-for (gen/elements [owner-address stranger-address])
                               clearinghouse-state clearinghouse-state-gen
                               spot-state spot-state-gen]
                  (let [store (owner-store prior)
                        before @store]
                    (apply! store fetched-for clearinghouse-state spot-state)
                    (if (= fetched-for owner-address)
                      (= {:owner owner-address
                          :clearinghouse-state clearinghouse-state
                          :spot-state spot-state
                          :loading? false
                          :error nil}
                         (get-in @store [:account-context :subaccounts :owner-snapshot]))
                      (= before @store)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- never-settles
  [& _]
  (js/Promise. (fn [_ _])))

(defn- owner-snapshot-requests
  [load-deps viewed-master force-refresh? token]
  (let [calls (atom [])
        store (atom {:router {:path "/subAccounts"}
                     :wallet {:address viewed-master}
                     :account-context {:subaccounts {:status :idle}}})]
    (with-redefs [api/request-clearinghouse-state!
                  (fn
                    ([address dex]
                     (swap! calls conj [:clearinghouse address dex nil])
                     (never-settles))
                    ([address dex opts]
                     (swap! calls conj [:clearinghouse address dex opts])
                     (never-settles)))
                  api/request-spot-clearinghouse-state!
                  (fn
                    ([address]
                     (swap! calls conj [:spot address nil nil])
                     (never-settles))
                    ([address opts]
                     (swap! calls conj [:spot address nil opts])
                     (never-settles)))]
      (effects/load-subaccounts!
       (merge (load-deps store)
              {:request-sub-accounts! never-settles
               :request-owner-mode! never-settles
               :local-storage-get (constantly nil)
               :now-ms-fn (constantly token)
               :force-refresh? force-refresh?})))
    {:calls @calls
     :snapshot (get-in @store [:account-context :subaccounts :owner-snapshot])}))

(defn- opts-by-request-kind
  [calls]
  (into {} (map (fn [[request-kind _ _ opts]] [request-kind opts])) calls))

(defn- bypasses-cache?
  [opts]
  (and (true? (:force-refresh? opts))
       (some? (:cache-key opts))
       (some? (:dedupe-key opts))))

(defn- shares-cache?
  [opts]
  (not-any? #(contains? opts %) [:force-refresh? :cache-key :dedupe-key]))

(deftest subaccounts-load-fetches-owner-snapshot-through-runtime-api-for-viewed-master-property-test
  (let [load-deps @#'effect-adapters/subaccounts-load-deps
        result (tc/quick-check
                100
                (prop/for-all [viewed-master hex-address-gen
                               force-refresh? gen/boolean
                               first-token (gen/choose 1 1000000000000)
                               token-gap (gen/choose 1 100000)]
                  (let [first-load (owner-snapshot-requests load-deps viewed-master force-refresh? first-token)
                        later-load (owner-snapshot-requests load-deps viewed-master force-refresh?
                                                            (+ first-token token-gap))
                        first-opts (opts-by-request-kind (:calls first-load))
                        later-opts (opts-by-request-kind (:calls later-load))]
                    (and (= [[:clearinghouse viewed-master nil] [:spot viewed-master nil]]
                            (sort (map #(subvec % 0 3) (:calls first-load))))
                         (= {:owner viewed-master
                             :clearinghouse-state nil
                             :spot-state nil
                             :loading? true
                             :error nil}
                            (:snapshot first-load))
                         (if force-refresh?
                           (and (every? bypasses-cache? (vals first-opts))
                                (every? bypasses-cache? (vals later-opts))
                                (= 4 (count (set (map :cache-key (concat (vals first-opts)
                                                                         (vals later-opts))))))
                                (= 4 (count (set (map :dedupe-key (concat (vals first-opts)
                                                                          (vals later-opts)))))))
                           (and (every? shares-cache? (vals first-opts))
                                (every? shares-cache? (vals later-opts))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private owner-fetch-failure-case-gen
  (gen/hash-map :prior prior-snapshot-gen
                :failing-request (gen/elements [:clearinghouse :spot])
                :message (gen/fmap #(str "fetch failed " %) gen/nat)
                :still-viewed? gen/boolean
                :clearinghouse-state clearinghouse-state-gen
                :spot-state spot-state-gen))

(defn- rejectable-request
  [rejecters request-kind]
  (fn [& _]
    (js/Promise. (fn [_ reject] (swap! rejecters assoc request-kind reject)))))

(defn- start-owner-fetch-failure!
  [{:keys [prior failing-request message still-viewed? clearinghouse-state spot-state] :as failure-case}]
  (let [store (owner-store prior)
        rejecters (atom {})
        succeeding-request (if (= :clearinghouse failing-request)
                             {:request-owner-spot-state!
                              (fn [& _] (js/Promise.resolve spot-state))}
                             {:request-owner-clearinghouse-state!
                              (fn [& _] (js/Promise.resolve clearinghouse-state))})
        failing-request-key (if (= :clearinghouse failing-request)
                              :request-owner-clearinghouse-state!
                              :request-owner-spot-state!)]
    (effects/load-subaccounts!
     (merge {:store store
             :request-sub-accounts! never-settles
             :request-owner-mode! never-settles
             :local-storage-get (constantly nil)
             :force-refresh? false
             failing-request-key (rejectable-request rejecters failing-request)}
            succeeding-request))
    (when-not still-viewed?
      (swap! store assoc-in [:wallet :address] stranger-address))
    (let [before-rejection @store]
      ((get @rejecters failing-request) (js/Error. message))
      {:failure-case failure-case
       :store store
       :before-rejection before-rejection})))

(defn- owner-fetch-failure-recorded?
  [{:keys [failure-case store before-rejection]}]
  (let [{:keys [prior message still-viewed?]} failure-case
        same-owner? (= owner-address (:owner prior))]
    (if still-viewed?
      (= (assoc-in before-rejection
                   [:account-context :subaccounts :owner-snapshot]
                   {:owner owner-address
                    :clearinghouse-state (when same-owner? (:clearinghouse-state prior))
                    :spot-state (when same-owner? (:spot-state prior))
                    :loading? false
                    :error message})
         @store)
      (= before-rejection @store))))

(defn- observed-owner-fetch-failure
  [{:keys [failure-case store]}]
  {:failure-case (select-keys failure-case [:failing-request :message :still-viewed?])
   :prior-owner (get-in failure-case [:prior :owner])
   :observed (select-keys (get-in @store [:account-context :subaccounts :owner-snapshot])
                          [:owner :loading? :error])})

(deftest rejected-owner-snapshot-fetch-records-the-error-only-for-the-viewed-master-property-test
  (async done
    (let [trials (mapv start-owner-fetch-failure!
                       (gen/sample owner-fetch-failure-case-gen 120))]
      (js/setTimeout
       (fn []
         (let [violations (mapv observed-owner-fetch-failure
                                (take 2 (remove owner-fetch-failure-recorded? trials)))]
           (is (= #{true false} (set (map (comp :still-viewed? :failure-case) trials))))
           (is (empty? violations) (pr-str violations)))
         (done))
       0))))

(defn- saved-owner-snapshot
  [effects]
  (some (fn [[effect-id pairs]]
          (when (= :effects/save-many effect-id)
            (some (fn [[path value]]
                    (when (= [:account-context :subaccounts :owner-snapshot] path)
                      [value]))
                  pairs)))
        effects))

(deftest route-load-and-refresh-mark-owner-snapshot-loading-for-the-viewed-master-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [prior prior-snapshot-gen
                               entry (gen/elements [:route-load :refresh])
                               master-connected? gen/boolean]
                  (let [state (cond-> @(owner-store prior)
                                (not master-connected?) (dissoc :wallet))
                        effects (if (= :route-load entry)
                                  (actions/load-subaccounts-route state "/subAccounts")
                                  (actions/refresh-subaccounts state))
                        expected (cond
                                   (and (not master-connected?) (= :route-load entry))
                                   [nil]

                                   (not master-connected?)
                                   nil

                                   (= owner-address (:owner prior))
                                   [(assoc prior :loading? true :error nil)]

                                   :else
                                   [{:owner owner-address
                                     :clearinghouse-state nil
                                     :spot-state nil
                                     :loading? true
                                     :error nil}])]
                    (= expected (saved-owner-snapshot effects)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
