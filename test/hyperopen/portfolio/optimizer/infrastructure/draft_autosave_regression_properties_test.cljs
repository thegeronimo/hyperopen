(ns hyperopen.portfolio.optimizer.infrastructure.draft-autosave-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.view-model :as optimizer-view-model]
            [hyperopen.portfolio.optimizer.arrived-holdings :as arrived-holdings]
            [hyperopen.portfolio.optimizer.defaults :as optimizer-defaults]
            [hyperopen.portfolio.optimizer.infrastructure.draft-autosave :as draft-autosave]
            [hyperopen.views.portfolio.optimize.setup-universe :as setup-universe]))

(def ^:private restore-action
  :actions/restore-or-preseed-portfolio-optimizer-draft)

(def ^:private address-a
  "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")

(def ^:private address-b
  "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

(def ^:private trader-address
  "0xcccccccccccccccccccccccccccccccccccccccc")

(def ^:private raw-address-by-tag
  {:none nil
   :a address-a
   :a-upper (str "0x" (str/upper-case (subs address-a 2)))
   :b address-b
   :invalid "0xnot-an-address"})

(def ^:private identity-by-tag
  {:none nil
   :a :a
   :a-upper :a
   :b :b
   :invalid nil})

(def ^:private path-by-route
  {:new "/portfolio/optimize/new"
   :root "/portfolio/optimize"
   :scenario "/portfolio/optimize/scn-1"
   :trade "/trade"
   :trader (str "/portfolio/trader/" trader-address)})

(def ^:private restore-routes
  #{:new :root})

(def ^:private btc-instrument
  {:instrument-id "perp:BTC"
   :market-type :perp
   :coin "BTC"
   :shortable? true
   :position-side :long})

(defn- draft-for-tag
  [draft-tag]
  (case draft-tag
    :none nil
    :default (optimizer-defaults/default-draft)
    :touched (assoc (optimizer-defaults/default-draft) :universe [btc-instrument])))

(defn- model-identity
  [{:keys [wallet spectate route]}]
  (cond
    (= :trader route) :trader
    (and spectate (identity-by-tag spectate)) (identity-by-tag spectate)
    :else (identity-by-tag wallet)))

(defn- model-dispatches
  [before after]
  (let [identity-after (model-identity after)]
    (if (and (some? identity-after)
             (not= (model-identity before) identity-after)
             (contains? #{:none :default} (:draft after))
             (contains? restore-routes (:route after)))
      [[[restore-action (path-by-route (:route after))]]]
      [])))

(defn- apply-op
  [model [kind a b c]]
  (case kind
    :wallet (assoc model :wallet a)
    :spectate-on (assoc model :spectate a)
    :spectate-off (assoc model :spectate nil)
    :route (assoc model :route a)
    :draft (assoc model :draft a)
    :unrelated (assoc model :unrelated a)
    :batch (assoc model :wallet a :route b :draft c)))

(defn- model->state
  [{:keys [wallet spectate route draft unrelated]}]
  (cond-> {:router {:path (path-by-route route)}
           :portfolio {:optimizer {:draft (draft-for-tag draft)}}
           :unrelated unrelated}
    (some? (raw-address-by-tag wallet))
    (assoc :wallet {:address (raw-address-by-tag wallet)})

    spectate
    (assoc :account-context {:spectate-mode {:active? true
                                             :address (raw-address-by-tag spectate)}})))

(def ^:private address-tag-gen
  (gen/elements (keys raw-address-by-tag)))

(def ^:private route-gen
  (gen/elements (keys path-by-route)))

(def ^:private draft-tag-gen
  (gen/elements [:none :default :touched]))

(def ^:private op-gen
  (gen/one-of [(gen/fmap (fn [a] [:wallet a]) address-tag-gen)
               (gen/fmap (fn [a] [:spectate-on a]) address-tag-gen)
               (gen/return [:spectate-off])
               (gen/fmap (fn [r] [:route r]) route-gen)
               (gen/fmap (fn [d] [:draft d]) draft-tag-gen)
               (gen/fmap (fn [n] [:unrelated n]) gen/small-integer)
               (gen/fmap (fn [[a r d]] [:batch a r d])
                         (gen/tuple address-tag-gen route-gen draft-tag-gen))]))

(def ^:private initial-model-gen
  (gen/fmap (fn [[wallet route draft]]
              {:wallet wallet :spectate nil :route route :draft draft :unrelated 0})
            (gen/tuple address-tag-gen route-gen draft-tag-gen)))

(def ^:private original-failing-scenario
  [{:wallet :none :spectate nil :route :new :draft :none :unrelated 0}
   [[:wallet :a]]])

(def ^:private scenario-gen
  (gen/frequency [[1 (gen/return original-failing-scenario)]
                  [9 (gen/tuple initial-model-gen (gen/vector op-gen 1 10))]]))

(defn- run-scenario
  [install! [initial-model ops]]
  (let [dispatches (atom [])
        store (atom (model->state initial-model))]
    (install! store (fn [_store _event actions]
                      (swap! dispatches conj actions)))
    (loop [model initial-model
           remaining ops
           observed []
           expected []]
      (if-let [op (first remaining)]
        (let [next-model (apply-op model op)]
          (reset! dispatches [])
          (reset! store (model->state next-model))
          (recur next-model
                 (rest remaining)
                 (conj observed (filterv #(= restore-action (ffirst %)) @dispatches))
                 (conj expected (model-dispatches model next-model))))
        {:observed observed :expected expected}))))

(defn- install-identity-watcher-only!
  [store dispatch!]
  (draft-autosave/install-identity-restore-watcher! {:store store
                                                     :dispatch! dispatch!}))

(defn- install-all-optimizer-watchers!
  [store dispatch!]
  (draft-autosave/note-persisted! nil)
  (draft-autosave/install-optimizer-draft-watchers!
   {:store store
    :dispatch! dispatch!
    :save-draft! (fn [_ _] (js/Promise.resolve true))
    :save-history-cache! (fn [_ _] (js/Promise.resolve true))
    :now-ms-fn (constantly 1700000000000)
    :set-timeout-fn (fn [_f _ms] ::timer)
    :clear-timeout-fn (fn [_timer] nil)}))

(deftest identity-restore-dispatches-exactly-when-a-new-identity-lands-on-an-untouched-new-draft-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario scenario-gen]
                  (let [{:keys [observed expected]} (run-scenario install-identity-watcher-only!
                                                                  scenario)]
                    (= expected observed))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest optimizer-draft-watchers-restore-the-draft-when-identity-resolves-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario scenario-gen]
                  (let [{:keys [observed expected]} (run-scenario install-all-optimizer-watchers!
                                                                  scenario)]
                    (= expected observed))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private purr-market
  {:key "spot:PURR/USDC"
   :market-type :spot
   :coin "PURR/USDC"
   :symbol "PURR/USDC"
   :base "PURR"
   :quote "USDC"
   :mark "0.5"})

(def ^:private holdings-gen
  (gen/hash-map
   :missing-part (gen/elements (into [nil nil nil] arrived-holdings/awaited-parts))
   :perp-sizes (gen/vector (gen/elements ["0" "1" "-2"]) 0 3)
   :usdc-total (gen/elements [nil "0" "250"])
   :purr-total (gen/elements [nil "0" "10"])
   :include-spot? gen/boolean
   :universe-empty? (gen/frequency [[3 (gen/return true)] [1 (gen/return false)]])))

(defn- holdings-state
  [{:keys [missing-part perp-sizes usdc-total purr-total include-spot? universe-empty?]}]
  (let [draft (cond-> (assoc-in (optimizer-defaults/default-draft)
                                [:constraints :include-spot?]
                                include-spot?)
                (not universe-empty?) (assoc :universe [btc-instrument]))
        balances (vec (concat (when usdc-total [{:coin "USDC" :total usdc-total :hold "0"}])
                              (when purr-total [{:coin "PURR" :total purr-total :hold "0"}])))]
    {:draft draft
     :state (cond-> (arrived-holdings/with-arrived-holdings
                     {:router {:path "/portfolio/optimize/new"}
                      :wallet {:address address-a}
                      :portfolio {:optimizer {:draft draft}}
                      :asset-selector {:market-by-key {"spot:PURR/USDC" purr-market}}
                      :webdata2 {:clearinghouseState
                                 {:marginSummary {:accountValue "1000"}
                                  :assetPositions (mapv (fn [size coin]
                                                          {:position {:coin coin
                                                                      :szi size
                                                                      :positionValue "100"
                                                                      :markPx "10"}})
                                                        perp-sizes
                                                        ["BTC" "ETH" "SOL"])}}
                      :spot {:clearinghouse-state {:balances balances}}})
              missing-part (arrived-holdings/without-part missing-part))}))

(defn- expected-nothing-to-import?
  [{:keys [missing-part perp-sizes purr-total include-spot?]}]
  (and (nil? missing-part)
       (not-any? #(not= "0" %) perp-sizes)
       (not (and include-spot? (= "10" purr-total)))))

(defn- hiccup-nodes
  [node]
  (tree-seq (fn [x] (or (vector? x) (seq? x)))
            (fn [x] (if (vector? x) (rest x) x))
            node))

(defn- has-role?
  [node role]
  (boolean (some (fn [x]
                   (and (vector? x)
                        (map? (second x))
                        (= role (:data-role (second x)))))
                 (hiccup-nodes node))))

(def ^:private holdings-empty-role
  "portfolio-optimizer-universe-holdings-empty")

(deftest universe-reports-nothing-to-import-only-for-an-arrived-empty-account-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [holdings holdings-gen]
                  (let [{:keys [state draft]} (holdings-state holdings)
                        expected (when (:universe-empty? holdings)
                                   (expected-nothing-to-import? holdings))
                        model (optimizer-view-model/universe-section-model state draft)]
                    (and (= expected (:no-importable-holdings? model))
                         (= (boolean expected)
                            (has-role? (setup-universe/universe-section state draft)
                                       holdings-empty-role))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest selected-table-shows-nothing-to-import-only-below-rows-and-loading-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [universe-empty? gen/boolean
                               holdings-loading? gen/boolean
                               no-importable? gen/boolean]
                  (let [universe (if universe-empty? [] [btc-instrument])
                        node (#'setup-universe/selected-table [] universe holdings-loading?
                                                              no-importable? #{})]
                    (= (and universe-empty? (not holdings-loading?) no-importable?)
                       (has-role? node holdings-empty-role)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
