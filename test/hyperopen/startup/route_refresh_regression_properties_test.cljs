(ns hyperopen.startup.route-refresh-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.app.startup :as app-startup]
            [hyperopen.runtime.api-effects :as api-effects]
            [hyperopen.runtime.effect-adapters :as effect-adapters]
            [hyperopen.startup.collaborators :as collaborators]
            [hyperopen.startup.route-refresh :as route-refresh]
            [hyperopen.subaccounts.actions :as subaccounts-actions]
            [hyperopen.test-support.node-env]
            [hyperopen.views.subaccounts-view.transfer-dropdowns :as transfer-dropdowns]))

(def ^:private full-catalog-effect
  [:effects/fetch-asset-selector-markets {:phase :full}])

(def ^:private owner-address
  "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")

(def ^:private alnum-gen
  (gen/elements (vec "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789")))

(def ^:private coin-gen
  (gen/fmap #(apply str %) (gen/vector alnum-gen 1 6)))

(def ^:private trade-route-gen
  (gen/let [coin (gen/one-of [(gen/return nil) coin-gen])
            decoration (gen/elements ["" "?tab=positions" "?market=BTC" "?a=1&b=2"])
            slash? gen/boolean]
    (str "/trade"
         (when coin (str "/" coin))
         (when (and slash? (= "" decoration)) "/")
         decoration)))

(def ^:private portfolio-route-gen
  (gen/let [tail (gen/elements ["" "/trader/0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"])
            decoration (gen/elements ["" "?range=7d"])]
    (str "/portfolio" tail decoration)))

(def ^:private subaccounts-route-gen
  (gen/elements ["/subAccounts" "/subAccounts/" "/subAccounts?x=1"]))

(def ^:private earn-route-gen
  (gen/elements ["/earn" "/earn/"]))

(def ^:private demand-route-gen
  (gen/one-of [trade-route-gen portfolio-route-gen subaccounts-route-gen earn-route-gen]))

(def ^:private trade-or-portfolio-route-gen
  (gen/one-of [trade-route-gen portfolio-route-gen]))

(def ^:private non-demand-route-gen
  (gen/elements ["/leaderboard" "/vaults" "/vaults/0xabc" "/staking"
                 "/funding-comparison" "/join/ABC123" "/api"]))

(def ^:private tagged-route-gen
  (gen/one-of [(gen/tuple (gen/return true) demand-route-gen)
               (gen/tuple (gen/return false) non-demand-route-gen)]))

(def ^:private phase-gen
  (gen/elements [nil :bootstrap :full]))

(def ^:private spot-meta-gen
  (gen/elements [nil nil {} {:universe []} {:tokens [{:name "USDH"}]}]))

(defn- state-for
  [route spot-meta phase loading?]
  {:router {:path route}
   :spot {:meta spot-meta}
   :asset-selector {:phase phase :loading? loading?}})

(defn- needed-model
  [demand-route? spot-meta loading?]
  (boolean (and demand-route? (nil? spot-meta) (not loading?))))

(defn- fetches-full-catalog?
  [effects]
  (boolean (some #{full-catalog-effect} effects)))

(deftest trade-and-portfolio-routes-request-full-catalog-when-spot-meta-missing-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [route trade-or-portfolio-route-gen
                               phase phase-gen]
                  (and (true? (route-refresh/spot-catalog-markets-needed?
                               (state-for route nil phase false) route))
                       (true? (route-refresh/spot-catalog-markets-needed?
                               {:router {:path route}} route)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest spot-catalog-demand-matches-reference-model-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[demand? route] tagged-route-gen
                               spot-meta spot-meta-gen
                               phase phase-gen
                               loading? gen/boolean]
                  (= (needed-model demand? spot-meta loading?)
                     (route-refresh/spot-catalog-markets-needed?
                      (state-for route spot-meta phase loading?) route))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest failed-catalog-load-never-latches-demand-off-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [route demand-route-gen]
                  (true? (route-refresh/spot-catalog-markets-needed?
                          (state-for route nil :full false) route))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest route-change-effects-fetch-full-catalog-exactly-when-needed-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [[demand? route] tagged-route-gen
                               spot-meta spot-meta-gen
                               phase phase-gen
                               loading? gen/boolean]
                  (let [state (state-for route spot-meta phase loading?)
                        needed? (needed-model demand? spot-meta loading?)
                        immediate (#'app-startup/route-change-effects state route)
                        deferred (#'app-startup/route-change-effects
                                  state route {:defer-account-surfaces? true})
                        idle (:idle (#'app-startup/post-render-route-effects state route))]
                    (and (= needed? (fetches-full-catalog? immediate))
                         (not (fetches-full-catalog? deferred))
                         (= needed? (fetches-full-catalog? idle))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private catalog-opts-gen
  (gen/elements [nil {:phase :full} {:phase :bootstrap}]))

(defn- captured-loader-deps
  [invoke!]
  (let [captured (atom nil)]
    (with-redefs [api-effects/fetch-asset-selector-markets! (fn [deps]
                                                             (reset! captured deps)
                                                             nil)]
      (invoke!))
    @captured))

(defn- effect-adapter-loader-deps
  [store opts]
  (captured-loader-deps
   #(effect-adapters/fetch-asset-selector-markets-effect nil store opts)))

(defn- startup-loader-deps
  [store opts]
  (captured-loader-deps
   #(#'collaborators/fetch-asset-selector-markets!
     {:request-asset-selector-markets! (fn [& _] nil)}
     store
     opts)))

(defn- resolved-synchronously
  [value]
  #js {:then (fn [on-success]
               (let [returned (on-success value)]
                 #js {:catch (fn [_] returned)}))})

(def ^:private spot-token-entry-gen
  (gen/let [token-name (gen/elements ["HYPE" "USDH" "KHYPE" "MEOW" "USDC"])
            index gen/nat]
    {:name token-name :index index :tokenId (str "0x" index)}))

(def ^:private fetched-spot-meta-gen
  (gen/one-of [(gen/return nil)
               (gen/return {})
               (gen/fmap (fn [tokens] {:tokens tokens})
                         (gen/vector spot-token-entry-gen 0 4))
               (gen/fmap (fn [tokens] {:tokens tokens :universe []})
                         (gen/vector spot-token-entry-gen 1 4))]))

(deftest effect-adapter-catalog-load-writes-fetched-spot-meta-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [opts catalog-opts-gen
                               spot-meta fetched-spot-meta-gen]
                  (let [store (atom {:spot {:meta nil}})
                        deps (assoc (effect-adapter-loader-deps store opts)
                                    :request-asset-selector-markets-fn
                                    (fn [_ opts*]
                                      (resolved-synchronously
                                       {:phase (if (= :bootstrap (:phase opts*)) :bootstrap :full)
                                        :spot-meta spot-meta
                                        :market-state {:markets [] :loaded-at-ms 1}}))
                                    :after-asset-selector-success! nil)]
                    (api-effects/fetch-asset-selector-markets! deps)
                    (and (= (when (seq spot-meta) spot-meta)
                            (get-in @store [:spot :meta]))
                         (false? (get-in @store [:asset-selector :loading?]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private fetched-market-state-gen
  (gen/let [coins (gen/vector (gen/elements ["BTC" "ETH" "HYPE" "PURR/USDC"]) 0 3)
            loaded-at-ms gen/nat]
    {:markets (mapv (fn [coin] {:key (str "perp:" coin) :coin coin}) (distinct coins))
     :loaded-at-ms loaded-at-ms}))

(def ^:private seed-store-gen
  (gen/let [prior-phase (gen/elements [nil :bootstrap :full])
            cache-hydrated? gen/boolean
            prior-meta (gen/elements [nil {:tokens [{:name "OLD" :index 1 :tokenId "0x1"}]}])]
    {:spot {:meta prior-meta}
     :asset-selector {:phase prior-phase :cache-hydrated? cache-hydrated?}}))

(defn- store-after-catalog-load
  [loader-deps seed opts fetched]
  (let [store (atom seed)
        deps (assoc (loader-deps store opts)
                    :request-asset-selector-markets-fn (fn [_ _] (resolved-synchronously fetched))
                    :after-asset-selector-success! nil)]
    (api-effects/fetch-asset-selector-markets! deps)
    @store))

(deftest effect-adapter-catalog-load-matches-startup-catalog-load-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [opts catalog-opts-gen
                               seed seed-store-gen
                               spot-meta fetched-spot-meta-gen
                               market-state fetched-market-state-gen]
                  (let [fetched {:phase (if (= :bootstrap (:phase opts)) :bootstrap :full)
                                 :spot-meta spot-meta
                                 :market-state market-state}]
                    (= (store-after-catalog-load startup-loader-deps seed opts fetched)
                       (store-after-catalog-load effect-adapter-loader-deps seed opts fetched)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private positive-double-gen
  (gen/double* {:min 0.001 :max 1000 :NaN? false :infinite? false}))

(def ^:private available-gen
  (gen/one-of [(gen/return nil)
               (gen/return 0)
               (gen/return 0.0)
               (gen/fmap - positive-double-gen)
               positive-double-gen]))

(def ^:private transfer-assets-gen
  (gen/fmap (fn [availables]
              (vec (map-indexed (fn [i a] {:token (str "T" i) :available a}) availables)))
            (gen/vector available-gen 0 8)))

(defn- positive-available?
  [asset]
  (let [a (:available asset)]
    (and (number? a) (pos? a))))

(deftest visible-transfer-assets-hide-only-unsendable-rows-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [assets transfer-assets-gen
                               show-zero? gen/boolean]
                  (let [visible (vec (transfer-dropdowns/visible-transfer-assets assets show-zero?))
                        hidden (transfer-dropdowns/hidden-zero-balance-count assets show-zero?)
                        positives (vec (filter positive-available? assets))
                        expected (cond show-zero? assets
                                       (seq positives) positives
                                       :else assets)]
                    (and (= expected visible)
                         (or (empty? assets) (seq visible))
                         (= hidden (- (count assets) (count visible)))
                         (or (seq positives) (zero? hidden))
                         (or (not show-zero?) (zero? hidden))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest refresh-subaccounts-requests-full-catalog-only-when-spot-meta-missing-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [spot-meta spot-meta-gen
                               phase phase-gen]
                  (let [effects (subaccounts-actions/refresh-subaccounts
                                 {:wallet {:address owner-address}
                                  :spot {:meta spot-meta}
                                  :asset-selector {:phase phase}
                                  :account-context {:subaccounts {:status :loaded
                                                                  :loaded-for-owner owner-address}}})]
                    (and (some #{[:effects/api-refresh-subaccounts]} effects)
                         (= (nil? spot-meta) (fetches-full-catalog? effects))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
