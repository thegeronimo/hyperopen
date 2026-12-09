(ns hyperopen.funding.domain.preview-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.funding.actions :as funding-actions]
            [hyperopen.funding.application.submit-effects :as submit-effects]
            [hyperopen.funding.domain.preview :as preview]
            [hyperopen.funding.test-support.effects :as effects-support]))

(def ^:private usdc-wire-token
  "USDC:0x6d1e7cde53ba9467b783cb7c530ce054")

(def ^:private hex-address-gen
  (gen/fmap #(apply str "0x" %)
            (gen/vector (gen/elements (seq "0123456789abcdef")) 40)))

(defn- spelled-address-gen
  [address]
  (gen/elements [address
                 (str/upper-case address)
                 (str "0x" (str/upper-case (subs address 2)))
                 (str " " address " ")]))

(def ^:private account-gen
  (gen/let [mode (gen/elements [:unified :classic nil])
            abstraction-raw (gen/elements [nil "dexAbstraction" " DexAbstraction " "DEXABSTRACTION"
                                           "unifiedAccount" "default" "disabled" ""])]
    {:mode mode :abstraction-raw abstraction-raw}))

(def ^:private transfer-dex-gen
  (gen/elements [nil "" "  " "spot" "SPOT" "xyz" " flx " "xyz"]))

(defn- funded-state
  [wallet account]
  {:wallet {:address wallet}
   :account account
   :spot {:meta {:tokens [{:index 0
                           :name "USDC"
                           :tokenId "0x6d1e7cde53ba9467b783cb7c530ce054"}]}
          :clearinghouse-state {:balances [{:coin "USDC"
                                            :available "1000000"
                                            :total "1000000"
                                            :hold "0"}]}}
   :webdata2 {:clearinghouseState {:withdrawable "1000000"}}
   :perp-dex-clearinghouse {"xyz" {:withdrawable "1000000"}
                            "flx" {:withdrawable "1000000"}}})

(defn- pooled-account?
  [{:keys [mode abstraction-raw]}]
  (or (= :unified mode)
      (= "dexabstraction" (some-> abstraction-raw str/trim str/lower-case))))

(defn- named-dex
  [transfer-dex]
  (let [dex (some-> transfer-dex str/trim)]
    (when (and (seq dex) (not= "spot" (str/lower-case dex)))
      dex)))

(def ^:private transfer-case-gen
  (gen/let [wallet hex-address-gen
            subaccount hex-address-gen
            account account-gen
            transfer-dex transfer-dex-gen
            to-perp? gen/boolean
            amount (gen/choose 1 5000)
            from-subaccount? gen/boolean
            spelled-subaccount (spelled-address-gen subaccount)
            blank-source (gen/elements [nil "" "  "])]
    {:wallet wallet
     :subaccount (when from-subaccount? subaccount)
     :account account
     :modal {:amount-input (str amount)
             :to-perp? to-perp?
             :transfer-dex transfer-dex
             :transfer-from-subaccount (if from-subaccount? spelled-subaccount blank-source)
             :transfer-destination-address (if from-subaccount? spelled-subaccount wallet)}}))

(defn- transfer-preview-for
  [{:keys [wallet account modal]}]
  (preview/transfer-preview (funded-state wallet account) modal))

(deftest usd-class-transfer-only-for-plain-master-default-perps-transfers-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [case* transfer-case-gen]
                  (let [{:keys [ok? request]} (transfer-preview-for case*)
                        plain-master? (and (nil? (:subaccount case*))
                                           (not (pooled-account? (:account case*)))
                                           (nil? (named-dex (get-in case* [:modal :transfer-dex]))))
                        action-type (get-in request [:action :type])]
                    (and ok?
                         (if plain-master?
                           (= "usdClassTransfer" action-type)
                           (= "sendAsset" action-type))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest subaccount-sourced-transfers-send-from-and-to-that-subaccount-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [case* transfer-case-gen]
                  (let [{:keys [request]} (transfer-preview-for case*)
                        action (:action request)]
                    (or (= "usdClassTransfer" (:type action))
                        (if-let [subaccount (:subaccount case*)]
                          (and (= subaccount (:fromSubAccount action))
                               (= subaccount (:destination action)))
                          (and (= "" (:fromSubAccount action))
                               (= (:wallet case*) (:destination action))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest send-asset-dexes-follow-pooled-collateral-and-direction-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [case* transfer-case-gen]
                  (let [{:keys [request]} (transfer-preview-for case*)
                        {:keys [type sourceDex destinationDex token]} (:action request)
                        to-perp? (get-in case* [:modal :to-perp?])
                        perps-side (if to-perp? destinationDex sourceDex)
                        spot-side (if to-perp? sourceDex destinationDex)
                        expected-perps-dex (if (pooled-account? (:account case*))
                                             ""
                                             (or (named-dex (get-in case* [:modal :transfer-dex])) ""))]
                    (or (= "usdClassTransfer" type)
                        (and (= "spot" spot-side)
                             (= expected-perps-dex perps-side)
                             (= usdc-wire-token token))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- saved-funding-modal
  [effects]
  (some (fn [effect]
          (when (and (vector? effect)
                     (= :effects/save (first effect))
                     (= [:funding-ui :modal] (second effect)))
            (nth effect 2)))
        effects))

(def ^:private opener-case-gen
  (gen/let [owner hex-address-gen
            subaccount hex-address-gen
            other-master hex-address-gen
            owned-by-owner? gen/boolean
            selected? gen/boolean
            spelled-selection (spelled-address-gen subaccount)
            dex transfer-dex-gen
            to-perp? gen/boolean]
    {:owner owner
     :subaccount subaccount
     :owned? (or owned-by-owner? (= other-master owner))
     :selected? selected?
     :state {:wallet {:address owner}
             :funding-ui {:modal (funding-actions/default-funding-modal-state)}
             :account-context {:subaccounts {:selected-address (when selected? spelled-selection)
                                             :rows [{:sub-account-user subaccount
                                                     :master (if owned-by-owner? owner other-master)}]}}}
     :context {:dex dex :to-perp? to-perp?}}))

(deftest transfer-modal-opener-sources-from-selected-owned-subaccount-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [owner subaccount owned? selected? state context]} opener-case-gen]
                  (let [saved (saved-funding-modal
                               (funding-actions/open-funding-transfer-modal state nil nil context))
                        sources-from-subaccount? (and owned? selected?)]
                    (if sources-from-subaccount?
                      (and (= subaccount (:transfer-from-subaccount saved))
                           (= subaccount (:transfer-destination-address saved)))
                      (and (= "" (:transfer-from-subaccount saved))
                           (= owner (:transfer-destination-address saved)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest opened-transfer-modal-previews-a-subaccount-send-for-a-selected-owned-subaccount-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [subaccount owned? selected? state context]} opener-case-gen
                               account account-gen]
                  (let [modal (assoc (saved-funding-modal
                                      (funding-actions/open-funding-transfer-modal state nil nil context))
                                     :amount-input "10")
                        state* (merge (funded-state (get-in state [:wallet :address]) account)
                                      (select-keys state [:account-context]))
                        action (get-in (preview/transfer-preview state* modal) [:request :action])]
                    (if (and owned? selected?)
                      (and (= "sendAsset" (:type action))
                           (= subaccount (:fromSubAccount action)))
                      (not= subaccount (:fromSubAccount action))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private explicit-context-case-gen
  (gen/let [opener-case opener-case-gen
            account account-gen
            ctx-from hex-address-gen
            ctx-dest hex-address-gen
            spelled-from (spelled-address-gen ctx-from)
            spelled-dest (spelled-address-gen ctx-dest)
            from-given? gen/boolean
            dest-given? gen/boolean]
    (-> opener-case
        (assoc :account account
               :ctx-from (when from-given? ctx-from)
               :ctx-dest (when dest-given? ctx-dest))
        (update :context merge
                (cond-> {}
                  from-given? (assoc :from-subaccount spelled-from)
                  dest-given? (assoc :destination spelled-dest))))))

(deftest transfer-modal-opener-prefers-explicit-context-addresses-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [owner subaccount owned? selected? state context account ctx-from ctx-dest]}
                               explicit-context-case-gen]
                  (let [vault (when (and owned? selected?) subaccount)
                        expected-from (or ctx-from vault "")
                        expected-dest (or ctx-dest vault owner)
                        saved (saved-funding-modal
                               (funding-actions/open-funding-transfer-modal state nil nil context))
                        state* (merge (funded-state owner account)
                                      (select-keys state [:account-context]))
                        action (get-in (preview/transfer-preview state* (assoc saved :amount-input "10"))
                                       [:request :action])]
                    (and (= expected-from (:transfer-from-subaccount saved))
                         (= expected-dest (:transfer-destination-address saved))
                         (= expected-from (or (:fromSubAccount action) ""))
                         (or (= "usdClassTransfer" (:type action))
                             (= expected-dest (:destination action)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private submit-case-gen
  (gen/let [{:keys [state context] :as opener-case} opener-case-gen
            account account-gen]
    (assoc opener-case
           :store-state (merge (funded-state (get-in state [:wallet :address]) account)
                               (select-keys state [:account-context]))
           :context context)))

(defn- submit-sampled-transfer!
  [{:keys [owner subaccount owned? selected? store-state state context] :as case*}]
  (let [modal (assoc (saved-funding-modal
                      (funding-actions/open-funding-transfer-modal state nil nil context))
                     :amount-input "10")
        store (atom (assoc-in store-state [:funding-ui :modal] modal))
        request (:request (preview/transfer-preview store-state modal))
        signed-by (atom [])
        refreshed (atom [])
        record-signer (fn [_store address _action]
                        (swap! signed-by conj address)
                        (js/Promise.resolve {:status "ok"}))]
    (-> (js/Promise.resolve
         (submit-effects/api-submit-funding-transfer!
          (merge (effects-support/base-submit-effect-deps)
                 {:store store
                  :request request
                  :dispatch! (fn [_ _ _] nil)
                  :show-toast! (fn [_ _ _] nil)
                  :submit-send-asset! record-signer
                  :submit-usd-class-transfer! record-signer
                  :refresh-after-funding-submit! (fn [_store _dispatch! address]
                                                   (swap! refreshed conj address))})))
        (.then (fn [_]
                 (let [unavailable-selection? (and selected? (not owned?))
                       expected-refresh (if (and owned? selected?) subaccount owner)]
                   (when-not (if unavailable-selection?
                               (and (empty? @signed-by) (empty? @refreshed))
                               (and (= [owner] @signed-by)
                                    (= [expected-refresh] @refreshed)))
                     {:case (dissoc case* :state :store-state)
                      :signed-by @signed-by
                      :refreshed @refreshed
                      :error (get-in @store [:funding-ui :modal :error])})))))))

(deftest transfer-submit-signs-with-owner-and-refreshes-the-effective-account-property-test
  (async done
    (let [cases (gen/sample submit-case-gen 120)]
      (-> (js/Promise.all (into-array (map submit-sampled-transfer! cases)))
          (.then (fn [outcomes]
                   (let [failures (remove nil? (array-seq outcomes))]
                     (is (empty? failures) (pr-str (first failures))))
                   (done)))
          (.catch (fn [err]
                    (is false (str "Unexpected transfer submit error: " err))
                    (done)))))))
