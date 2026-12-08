(ns hyperopen.api.endpoints.vaults.details-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.endpoints.market :as market]
            [hyperopen.api.endpoints.vaults.details :as details]
            [hyperopen.api.info-client.flow :as flow]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.api-wallets-view :as api-wallets-view]
            [hyperopen.views.api-wallets.vm :as api-wallets-vm]))

(def ^:private small-map-gen
  (gen/map gen/keyword gen/small-integer {:max-elements 5}))

(def ^:private twap-status-gen
  (gen/elements ["activated" "running" "finished" "terminated" "canceled"]))

(def ^:private twap-row-gen
  (gen/let [id (gen/choose 0 1000000)
            status twap-status-gen
            wrapped? gen/boolean]
    {:id id
     :status (if wrapped? {:status status} status)}))

(def ^:private position-gen
  (gen/fmap (fn [n] {:position {:coin (str "C" n) :szi (str n)}})
            (gen/choose 0 1000000)))

(def ^:private order-gen
  (gen/fmap (fn [n] {:oid n}) (gen/choose 0 1000000)))

(def ^:private slice-gen
  (gen/let [clearinghouse (gen/one-of
                           [(gen/return nil)
                            (gen/fmap (fn [positions] {:assetPositions positions
                                                       :marginSummary {:accountValue "1"}})
                                      (gen/vector position-gen 0 4))])
            orders (gen/one-of [(gen/return nil) (gen/vector order-gen 0 4)])
            twaps (gen/one-of [(gen/return nil) (gen/vector twap-row-gen 0 4)])]
    [clearinghouse orders twaps]))

(def ^:private triples-gen
  (gen/vector slice-gen 1 4))

(defn- merge-slices
  [spot-state triples]
  (#'details/merge-vault-account-slices spot-state (mapcat identity triples)))

(deftest merged-vault-slices-conserve-every-slice-position-order-and-twap-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [triples triples-gen]
                  (let [merged (merge-slices {:balances []} triples)
                        expected-positions (vec (mapcat (fn [[c _ _]] (:assetPositions c)) triples))
                        expected-orders (vec (mapcat (fn [[_ o _]] o) triples))
                        expected-twaps (vec (mapcat (fn [[_ _ t]] t) triples))
                        own (ffirst triples)]
                    (and (if (map? own)
                           (= expected-positions
                              (get-in merged [:clearinghouseState :assetPositions]))
                           (nil? (:clearinghouseState merged)))
                         (= expected-orders (:openOrders merged))
                         (= expected-twaps (:twapStates merged))
                         (= {:balances []} (:spotState merged))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest merged-vault-slices-keep-child-positions-under-an-empty-own-book-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [children (gen/vector (gen/vector position-gen 1 4) 1 3)]
                  (let [triples (into [[{:assetPositions []} nil nil]]
                                      (map (fn [positions] [{:assetPositions positions} nil nil]))
                                      children)
                        merged (merge-slices nil triples)]
                    (= (vec (apply concat children))
                       (get-in merged [:clearinghouseState :assetPositions])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest active-twap-rows-keeps-exactly-live-rows-in-order-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows (gen/vector twap-row-gen 0 12)]
                  (let [live? (fn [row]
                                (let [status (:status row)
                                      status* (if (map? status) (:status status) status)]
                                  (contains? #{"activated" "running"} status*)))]
                    (= (filterv live? rows)
                       (details/active-twap-rows rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest active-twap-rows-excludes-finished-and-terminated-rows-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [rows (gen/vector twap-row-gen 0 12)]
                  (let [active (details/active-twap-rows rows)]
                    (every? (fn [row]
                              (let [status (:status row)
                                    status* (if (map? status) (:status status) status)]
                                (not (contains? #{"finished" "terminated" "canceled"} status*))))
                            active))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest active-twap-rows-of-non-sequential-payload-is-empty-property-test
  (let [result (tc/quick-check
                50
                (prop/for-all [payload (gen/one-of [(gen/return nil)
                                                    gen/string
                                                    gen/small-integer
                                                    small-map-gen])]
                  (= [] (details/active-twap-rows payload))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest spot-meta-and-asset-ctxs-tuple-maps-to-consumer-shape-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [spot-meta small-map-gen
                               ctxs (gen/vector small-map-gen 0 4)]
                  (= {:spotMeta spot-meta :spotAssetCtxs ctxs}
                     (market/normalize-spot-meta-and-asset-ctxs [spot-meta ctxs]))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest spot-meta-and-asset-ctxs-non-sequential-payload-is-empty-map-property-test
  (let [result (tc/quick-check
                50
                (prop/for-all [payload (gen/one-of [(gen/return nil)
                                                    gen/string
                                                    gen/small-integer
                                                    small-map-gen])]
                  (= {} (market/normalize-spot-meta-and-asset-ctxs payload))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- run-public-webdata2-case
  [[spot-meta ctxs]]
  (let [bodies (atom [])]
    (-> (market/request-public-webdata2!
         (fn [body _opts]
           (swap! bodies conj body)
           (js/Promise.resolve [spot-meta ctxs]))
         {})
        (.then (fn [snapshot]
                 {:ok? (and (= [{"type" "spotMetaAndAssetCtxs"}] @bodies)
                            (= {:spotMeta spot-meta :spotAssetCtxs ctxs} snapshot))
                  :snapshot (pr-str snapshot)})))))

(deftest public-webdata2-request-delivers-spot-snapshot-in-consumer-shape-property-test
  (async done
    (-> (js/Promise.all
         (clj->js (mapv run-public-webdata2-case
                        (gen/sample (gen/tuple small-map-gen (gen/vector small-map-gen 0 4)) 60))))
        (.then (fn [results]
                 (let [failures (remove :ok? (js->clj results :keywordize-keys true))]
                   (is (empty? failures) (pr-str (first failures)))
                   (done))))
        (.catch (fn [err]
                  (is false (str "Unexpected error: " err))
                  (done))))))

(def ^:private hex-digit-gen
  (gen/elements (vec "0123456789abcdef")))

(def ^:private address-gen
  (gen/fmap #(str "0x" (apply str %)) (gen/vector hex-digit-gen 40)))

(def ^:private fails-gen
  (gen/frequency [[5 (gen/return false)] [1 (gen/return true)]]))

(def ^:private book-gen
  (gen/let [positions (gen/vector position-gen 0 3)
            orders (gen/vector order-gen 0 3)
            twaps (gen/vector twap-row-gen 0 4)
            margin (gen/choose 0 100000)
            clearinghouse-fails? fails-gen
            orders-fail? fails-gen
            twaps-fail? fails-gen]
    {:clearinghouse {:assetPositions positions
                     :marginSummary {:accountValue (str margin)}}
     :orders orders
     :twaps twaps
     :fails (cond-> #{}
              clearinghouse-fails? (conj "clearinghouseState")
              orders-fail? (conj "frontendOpenOrders")
              twaps-fail? (conj "twapHistory"))}))

(def ^:private self-listing-gen
  (gen/elements [:absent :exact :upper-case]))

(def ^:private parent-case-gen
  (gen/let [vault address-gen
            other-children (gen/vector-distinct address-gen {:min-elements 0 :max-elements 3})
            self-listing self-listing-gen
            self-position (gen/choose 0 3)
            books (gen/vector book-gen 4)
            details-fail? fails-gen
            spot-fails? fails-gen
            spot-total (gen/choose 0 100000)]
    (let [children (vec (remove #{vault} other-children))
          listed-self (case self-listing
                        :absent nil
                        :exact vault
                        :upper-case (str/upper-case vault))
          listed-children (if listed-self
                            (let [[before after] (split-at (min self-position (count children)) children)]
                              (vec (concat before [listed-self] after)))
                            children)
          addresses (into [vault] children)]
      {:vault vault
       :children children
       :listed-children listed-children
       :addresses addresses
       :book-by-address (zipmap addresses books)
       :details-fail? details-fail?
       :spot-fails? spot-fails?
       :spot {:balances [{:coin "USDC" :total (str spot-total)}]}})))

(defn- coalescing-info-client
  [post-info! requests]
  (let [in-flight (atom {})]
    (fn [body opts]
      (swap! requests conj {:type (get body "type") :opts opts})
      (let [key* (flow/cache-key-token opts)]
        (if (contains? @in-flight key*)
          (get @in-flight key*)
          (let [response (post-info! body opts)]
            (swap! in-flight assoc key* response)
            response))))))

(defn- every-request-carries-a-cache-ttl?
  [requests]
  (every? #(pos? (get-in % [:opts :cache-ttl-ms] 0)) requests))

(defn- fan-out-post-info
  [{:keys [vault listed-children book-by-address details-fail? spot-fails? spot]}]
  (fn [body _opts]
    (let [type* (get body "type")
          user (some-> (get body "user") str/lower-case)
          book (get book-by-address user)]
      (cond
        (= "vaultDetails" type*)
        (if details-fail?
          (js/Promise.reject (js/Error. "vaultDetails down"))
          (js/Promise.resolve {:relationship {:data {:childAddresses listed-children}}}))

        (= "spotClearinghouseState" type*)
        (if (and spot-fails? (= vault user))
          (js/Promise.reject (js/Error. "spot down"))
          (js/Promise.resolve spot))

        (nil? book)
        (js/Promise.reject (js/Error. (str "unexpected user " (get body "user"))))

        (contains? (:fails book) type*)
        (js/Promise.reject (js/Error. (str type* " down")))

        :else
        (js/Promise.resolve
         (case type*
           "clearinghouseState" (:clearinghouse book)
           "frontendOpenOrders" (:orders book)
           "twapHistory" (:twaps book)
           nil))))))

(defn- live-twap?
  [row]
  (let [status (:status row)
        status* (if (map? status) (:status status) status)]
    (contains? #{"activated" "running"} status*)))

(defn- slice-or-empty
  [book type* value]
  (if (contains? (:fails book) type*) [] value))

(defn- expected-snapshot
  [{:keys [vault addresses book-by-address details-fail? spot-fails? spot]}]
  (let [addresses* (if details-fail? [vault] addresses)
        books (map book-by-address addresses*)
        own (get book-by-address vault)]
    {:clearinghouseState (assoc (:clearinghouse own)
                                :assetPositions
                                (vec (mapcat #(slice-or-empty % "clearinghouseState"
                                                              (get-in % [:clearinghouse :assetPositions]))
                                             books)))
     :openOrders (vec (mapcat #(slice-or-empty % "frontendOpenOrders" (:orders %)) books))
     :twapStates (vec (mapcat #(slice-or-empty % "twapHistory" (filterv live-twap? (:twaps %))) books))
     :spotState (when-not spot-fails? spot)}))

(defn- own-clearinghouse-fails?
  [{:keys [vault book-by-address]}]
  (contains? (:fails (get book-by-address vault)) "clearinghouseState"))

(defn- run-parent-case
  [case*]
  (let [summary (dissoc case* :book-by-address)
        requests (atom [])]
    (-> (js/Promise.resolve nil)
        (.then (fn [_]
                 (details/request-vault-webdata2!
                  (coalescing-info-client (fan-out-post-info case*) requests)
                  (:vault case*)
                  {})))
        (.then (fn [merged]
                 {:case summary
                  :ok? (and (not (own-clearinghouse-fails? case*))
                            (every-request-carries-a-cache-ttl? @requests)
                            (= (expected-snapshot case*) merged))
                  :merged (pr-str merged)}))
        (.catch (fn [err]
                  {:case summary
                   :ok? (own-clearinghouse-fails? case*)
                   :error (str err)})))))

(defn- run-parent-cases-then
  [cases done]
  (-> (js/Promise.all (clj->js (mapv run-parent-case cases)))
      (.then (fn [results]
               (let [failures (remove :ok? (js->clj results :keywordize-keys true))]
                 (is (empty? failures) (pr-str (first failures)))
                 (done))))
      (.catch (fn [err]
                (is false (str "Unexpected error: " err))
                (done)))))

(deftest vault-webdata2-fan-out-merges-parent-and-child-books-and-degrades-non-core-failures-property-test
  (async done
    (run-parent-cases-then (gen/sample parent-case-gen 120) done)))

(def ^:private error-text-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap #(str "err-" %) gen/string-alphanumeric)]))

(def ^:private api-wallets-errors-gen
  (gen/let [extra-error error-text-gen
            default-error error-text-gen
            extras-loaded? gen/boolean]
    {:extra-error extra-error
     :default-error default-error
     :extras-loaded? extras-loaded?}))

(defn- api-wallets-state
  [{:keys [extra-error default-error extras-loaded?]}]
  {:wallet {:address "0x1234567890abcdef1234567890abcdef12345678"}
   :api-wallets {:extra-agents []
                 :default-agent-row nil
                 :loading {:extra-agents? false
                           :default-agent? false}
                 :loaded-at-ms {:extra-agents (when extras-loaded? 1700000000000)}
                 :errors {:extra-agents extra-error
                          :default-agent default-error}}})

(defn- expected-api-wallets-errors
  [{:keys [extra-error default-error extras-loaded?]}]
  (cond
    extra-error {:error extra-error :default-agent-error nil}
    (and default-error extras-loaded?) {:error nil :default-agent-error default-error}
    default-error {:error default-error :default-agent-error nil}
    :else {:error nil :default-agent-error nil}))

(deftest api-wallets-default-agent-failure-degrades-to-inline-notice-once-extra-agents-load-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [spec api-wallets-errors-gen]
                  (let [state (api-wallets-state spec)
                        vm-errors (select-keys (api-wallets-vm/api-wallets-vm state)
                                               [:error :default-agent-error])
                        expected (expected-api-wallets-errors spec)
                        notice (hiccup/find-by-data-role (api-wallets-view/api-wallets-view state)
                                                         "api-wallets-default-agent-notice")]
                    (and (= expected vm-errors)
                         (= (some? (:default-agent-error expected)) (some? notice))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
