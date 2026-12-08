(ns hyperopen.views.subaccounts-view-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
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

(deftest subaccounts-load-fetches-owner-snapshot-through-runtime-api-for-viewed-master-property-test
  (let [load-deps @#'effect-adapters/subaccounts-load-deps
        result (tc/quick-check
                100
                (prop/for-all [viewed-master hex-address-gen
                               force-refresh? gen/boolean]
                  (let [calls (atom [])
                        store (atom {:router {:path "/subAccounts"}
                                     :wallet {:address viewed-master}
                                     :account-context {:subaccounts {:status :idle}}})]
                    (with-redefs [api/request-clearinghouse-state!
                                  (fn
                                    ([address dex]
                                     (swap! calls conj [:clearinghouse address dex])
                                     (never-settles))
                                    ([address dex _opts]
                                     (swap! calls conj [:clearinghouse address dex])
                                     (never-settles)))
                                  api/request-spot-clearinghouse-state!
                                  (fn
                                    ([address]
                                     (swap! calls conj [:spot address])
                                     (never-settles))
                                    ([address _opts]
                                     (swap! calls conj [:spot address])
                                     (never-settles)))]
                      (effects/load-subaccounts!
                       (merge (load-deps store)
                              {:request-sub-accounts! never-settles
                               :request-owner-mode! never-settles
                               :local-storage-get (constantly nil)
                               :force-refresh? force-refresh?})))
                    (and (= #{[:clearinghouse viewed-master nil] [:spot viewed-master]}
                            (set @calls))
                         (= {:owner viewed-master
                             :clearinghouse-state nil
                             :spot-state nil
                             :loading? true
                             :error nil}
                            (get-in @store [:account-context :subaccounts :owner-snapshot]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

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
                               entry (gen/elements [:route-load :refresh])]
                  (let [state @(owner-store prior)
                        effects (if (= :route-load entry)
                                  (actions/load-subaccounts-route state "/subAccounts")
                                  (actions/refresh-subaccounts state))
                        expected (if (= owner-address (:owner prior))
                                   (assoc prior :loading? true :error nil)
                                   {:owner owner-address
                                    :clearinghouse-state nil
                                    :spot-state nil
                                    :loading? true
                                    :error nil})]
                    (= [expected] (saved-owner-snapshot effects)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
