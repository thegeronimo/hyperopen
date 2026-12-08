(ns hyperopen.asset-selector.actions-regression-properties-list-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.set :as set]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.asset-selector.actions :as actions]
            [hyperopen.asset-selector.icon-status-runtime :as icon-status-runtime]
            [hyperopen.asset-selector.list-metrics :as list-metrics]
            [hyperopen.asset-selector.markets :as markets]
            [hyperopen.asset-selector.markets-cache :as markets-cache]
            [hyperopen.asset-selector.query :as query]
            [hyperopen.system :as app-system]
            [hyperopen.views.active-asset.vm :as active-asset-vm]
            [hyperopen.views.asset-selector.runtime :as selector-runtime]
            [nexus.registry :as nxr]))

(defn- apply-effects
  [state effects]
  (reduce (fn [acc [effect-id & args]]
            (case effect-id
              :effects/save (assoc-in acc (first args) (second args))
              :effects/save-many (reduce (fn [inner [path value]]
                                           (assoc-in inner path value))
                                         acc
                                         (first args))
              acc))
          state
          effects))

(defn- markets-of
  [total]
  (mapv (fn [idx] {:key (str "perp:M" idx) :coin (str "M" idx)}) (range total)))

(defn- effective-limit
  [render-limit total]
  (if (pos? total)
    (-> (cond
          (number? render-limit) render-limit
          (string? render-limit) (js/parseInt render-limit 10)
          :else actions/asset-selector-default-render-limit)
        (max 1)
        (min total))
    0))

(def ^:private render-limit-input-gen
  (gen/one-of [(gen/return nil)
               (gen/choose -50 700)
               (gen/fmap str (gen/choose 1 700))]))

(def ^:private key-alphabet
  ["a" "b" "c" "d" "e"])

(def ^:private icon-update-gen
  (gen/tuple (gen/elements key-alphabet)
             (gen/elements [:loaded :missing :ignored])))

(def ^:private disjoint-icon-sets-gen
  (gen/let [statuses (gen/vector (gen/elements [:loaded :missing nil]) 5)]
    (let [pick (fn [wanted]
                 (set (keep (fn [[k status]] (when (= wanted status) k))
                            (map vector key-alphabet statuses))))]
      {:loaded (pick :loaded)
       :missing (pick :missing)})))

(defn- model-after-updates
  [{:keys [loaded missing]} updates]
  (let [initial (merge (zipmap loaded (repeat :loaded))
                       (zipmap missing (repeat :missing)))
        final (reduce (fn [acc [k status]]
                        (if (#{:loaded :missing} status)
                          (assoc acc k status)
                          acc))
                      initial
                      updates)]
    {:loaded (set (keep (fn [[k status]] (when (= :loaded status) k)) final))
     :missing (set (keep (fn [[k status]] (when (= :missing status) k)) final))}))

(deftest icon-status-updates-keep-loaded-and-missing-disjoint-property-test
  (let [property
        (prop/for-all [initial disjoint-icon-sets-gen
                       updates (gen/vector icon-update-gen 0 12)]
          (let [state {:asset-selector {:loaded-icons (:loaded initial)
                                        :missing-icons (:missing initial)}}
                {:keys [state-after changed-flags]}
                (reduce (fn [{:keys [state-after changed-flags]} [k status]]
                          (let [{:keys [loaded-icons missing-icons changed?]}
                                (actions/apply-asset-icon-status-updates state-after {k status})]
                            {:state-after {:asset-selector {:loaded-icons loaded-icons
                                                           :missing-icons missing-icons}}
                             :changed-flags (conj changed-flags
                                                  [changed?
                                                   (not= (get-in state-after [:asset-selector :loaded-icons]) loaded-icons)
                                                   (not= (get-in state-after [:asset-selector :missing-icons]) missing-icons)])}))
                        {:state-after state :changed-flags []}
                        updates)
                loaded (get-in state-after [:asset-selector :loaded-icons])
                missing (get-in state-after [:asset-selector :missing-icons])
                model (model-after-updates initial updates)]
            (and (empty? (set/intersection loaded missing))
                 (= (:loaded model) loaded)
                 (= (:missing model) missing)
                 (every? (fn [[changed? loaded-moved? missing-moved?]]
                           (= changed? (or loaded-moved? missing-moved?)))
                         changed-flags))))
        result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest icon-status-batch-update-matches-sequential-model-property-test
  (let [property
        (prop/for-all [initial disjoint-icon-sets-gen
                       statuses (gen/map (gen/elements key-alphabet)
                                         (gen/elements [:loaded :missing :ignored]))]
          (let [state {:asset-selector {:loaded-icons (:loaded initial)
                                        :missing-icons (:missing initial)}}
                {:keys [loaded-icons missing-icons]}
                (actions/apply-asset-icon-status-updates state statuses)
                model (model-after-updates initial (seq statuses))]
            (and (empty? (set/intersection loaded-icons missing-icons))
                 (= (:loaded model) loaded-icons)
                 (= (:missing model) missing-icons))))
        result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest render-limit-growth-stays-within-catalog-property-test
  (let [property
        (prop/for-all [total (gen/choose 0 500)
                       render-limit render-limit-input-gen]
          (let [state {:asset-selector {:markets (markets-of total)
                                        :render-limit render-limit}}
                current (effective-limit render-limit total)
                increase-effects (actions/increase-asset-selector-render-limit state)
                show-all-effects (actions/show-all-asset-selector-markets state)
                increased (get-in (apply-effects state increase-effects)
                                  [:asset-selector :render-limit])
                shown-all (get-in (apply-effects state show-all-effects)
                                  [:asset-selector :render-limit])]
            (and (if (< current total)
                   (and (seq increase-effects)
                        (> increased current)
                        (<= increased total))
                   (empty? increase-effects))
                 (if (< current total)
                   (= total shown-all)
                   (empty? show-all-effects)))))
        result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- reset-state
  [render-limit scroll-top]
  {:asset-selector {:markets (markets-of 300)
                    :render-limit render-limit
                    :scroll-top scroll-top
                    :search-term "stale"
                    :active-tab :all
                    :visible-dropdown :asset-selector}})

(def ^:private reset-action-fns
  [[:search (fn [state] (actions/update-asset-search state "btc"))]
   [:sort (fn [state] (actions/update-asset-selector-sort state :volume))]
   [:strict (fn [state] (actions/toggle-asset-selector-strict state))]
   [:favorites-only (fn [state] (actions/set-asset-selector-favorites-only state true))]
   [:tab (fn [state] (actions/set-asset-selector-tab state :perps))]
   [:close (fn [state] (actions/close-asset-dropdown state))]
   [:favorite (fn [state] (actions/toggle-asset-favorite state "perp:BTC"))]])

(deftest list-changing-actions-reset-render-limit-and-scroll-property-test
  (let [property
        (prop/for-all [[action-id action-fn] (gen/elements reset-action-fns)
                       render-limit (gen/choose 1 300)
                       scroll-top (gen/choose 0 9000)]
          (let [state (reset-state render-limit scroll-top)
                next-state (apply-effects state (action-fn state))]
            (and (= actions/asset-selector-default-render-limit
                    (get-in next-state [:asset-selector :render-limit]))
                 (nil? (get-in next-state [:asset-selector :last-render-limit-increase-ms]))
                 (if (= :favorite action-id)
                   (= scroll-top (get-in next-state [:asset-selector :scroll-top]))
                   (zero? (get-in next-state [:asset-selector :scroll-top]))))))
        result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest opening-the-selector-resets-render-limit-and-scroll-property-test
  (let [property
        (prop/for-all [render-limit (gen/choose 1 300)
                       scroll-top (gen/choose 0 9000)]
          (let [state (assoc-in (reset-state render-limit scroll-top)
                                [:asset-selector :visible-dropdown] nil)
                next-state (apply-effects state (actions/toggle-asset-dropdown state :asset-selector))]
            (and (= :asset-selector (get-in next-state [:asset-selector :visible-dropdown]))
                 (= actions/asset-selector-default-render-limit
                    (get-in next-state [:asset-selector :render-limit]))
                 (zero? (get-in next-state [:asset-selector :scroll-top])))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- row-aligned
  [scroll-top]
  (* list-metrics/row-height-px
     (js/Math.floor (/ scroll-top list-metrics/row-height-px))))

(deftest scroll-always-persists-aligned-scroll-top-property-test
  (let [property
        (prop/for-all [total (gen/choose 1 600)
                       limit-seed (gen/choose 1 600)
                       scroll-top (gen/choose 0 20000)
                       stored-scroll (gen/choose 0 20000)
                       event-time (gen/one-of [(gen/return nil) (gen/choose 0 100000)])
                       last-increase (gen/one-of [(gen/return nil) (gen/choose 0 100000)])]
          (let [limit (min total (max 1 limit-seed))
                state {:asset-selector {:markets (markets-of total)
                                        :render-limit limit
                                        :scroll-top stored-scroll
                                        :last-render-limit-increase-ms last-increase}}
                effects (actions/maybe-increase-asset-selector-render-limit state scroll-top event-time)
                next-state (apply-effects state effects)
                next-limit (get-in next-state [:asset-selector :render-limit])]
            (and (= (row-aligned scroll-top) (get-in next-state [:asset-selector :scroll-top]))
                 (>= next-limit limit)
                 (<= next-limit total)
                 (or (= next-limit limit)
                     (and (= :effects/save-many (ffirst effects))
                          (= (not= (row-aligned scroll-top) stored-scroll)
                             (boolean (some #(= [:asset-selector :scroll-top] (first %))
                                            (second (first effects))))))))))
        result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- scroll-to-bottom-step
  [state event-time]
  (let [total (count (get-in state [:asset-selector :markets]))
        limit (effective-limit (get-in state [:asset-selector :render-limit]) total)
        rendered (* limit list-metrics/row-height-px)
        max-scroll (max 0 (- rendered list-metrics/viewport-height-px))]
    (apply-effects state
                   (actions/maybe-increase-asset-selector-render-limit state max-scroll event-time))))

(def ^:private catalog-size-gen
  (gen/one-of [(gen/choose 0 3000)
               (gen/elements [0 1 119 120 121 199 200 201 320 500 3000])]))

(deftest scrolling-to-the-bottom-eventually-renders-every-market-property-test
  (let [property
        (prop/for-all [total catalog-size-gen
                       gaps (gen/vector (gen/choose 100 500) 100)]
          (let [initial {:asset-selector {:markets (markets-of total)
                                          :render-limit (min total list-metrics/default-render-limit)
                                          :scroll-top 0}}
                times (reductions + 1000 gaps)
                trace (reductions scroll-to-bottom-step initial times)
                limits (map #(get-in % [:asset-selector :render-limit]) trace)]
            (and (= total (last limits))
                 (every? #(<= % total) limits)
                 (apply <= limits))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest rendered-list-limit-is-clamped-to-the-filtered-catalog-property-test
  (let [property
        (prop/for-all [total (gen/choose 1 400)
                       render-limit render-limit-input-gen
                       scroll-top (gen/choose 0 30000)]
          (let [limit (query/normalize-render-limit render-limit total)
                {:keys [start-index end-index bottom-spacer-px]} (query/virtual-window limit scroll-top)
                visible (query/selector-visible-market-coins
                         {:asset-selector {:visible-dropdown :asset-selector
                                           :markets (markets-of total)
                                           :render-limit render-limit
                                           :scroll-top scroll-top}})]
            (and (<= 1 limit total)
                 (= (effective-limit render-limit total) limit)
                 (<= 0 start-index end-index limit)
                 (>= bottom-spacer-px 0)
                 (<= (count visible) limit)
                 (every? (set (map :coin (markets-of total))) visible))))
        result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest truncated-list-schedules-show-all-until-every-market-renders-property-test
  (let [property
        (prop/for-all [total (gen/choose 0 400)
                       render-limit render-limit-input-gen]
          (let [timeouts* (atom [])
                dispatched* (atom [])
                handle* (atom nil)
                props {:assets (markets-of total) :render-limit render-limit}]
            (with-redefs [selector-runtime/asset-list-set-timeout! (fn [f _delay-ms]
                                                                     (swap! timeouts* conj f)
                                                                     ::timeout)
                          app-system/store ::store
                          nxr/dispatch (fn [_store _event dispatched]
                                         (swap! dispatched* into dispatched))]
              (selector-runtime/schedule-asset-list-render-limit-sync! props handle*)
              (doseq [f @timeouts*] (f)))
            (let [truncated? (< (effective-limit render-limit total) total)
                  state {:asset-selector {:markets (markets-of total) :render-limit render-limit}}
                  after (apply-effects state
                                       (mapcat (fn [[action-id]]
                                                 (when (= :actions/show-all-asset-selector-markets action-id)
                                                   (actions/show-all-asset-selector-markets state)))
                                               @dispatched*))]
              (and (= (if truncated? [[:actions/show-all-asset-selector-markets]] []) @dispatched*)
                   (nil? @handle*)
                   (not (selector-runtime/asset-list-render-limit-sync-required?
                         {:assets (markets-of total)
                          :render-limit (get-in after [:asset-selector :render-limit])}))))))
        result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- frame-queue-runtime
  [store]
  (let [pending* (atom {})
        handle* (atom nil)
        frames* (atom [])
        saves* (atom 0)
        flush! (fn [s]
                 (icon-status-runtime/flush-queued-asset-icon-statuses!
                  {:store s
                   :pending-statuses pending*
                   :flush-handle handle*
                   :apply-asset-icon-status-updates-fn actions/apply-asset-icon-status-updates
                   :save-many! (fn [st path-values]
                                 (swap! saves* inc)
                                 (swap! st (fn [state]
                                             (reduce (fn [acc [path value]] (assoc-in acc path value))
                                                     state
                                                     path-values))))}))]
    {:pending* pending*
     :handle* handle*
     :frames* frames*
     :saves* saves*
     :queue! (fn [payload]
               (icon-status-runtime/queue-asset-icon-status!
                {:store store
                 :payload payload
                 :pending-statuses pending*
                 :flush-handle handle*
                 :schedule-animation-frame! (fn [f] (swap! frames* conj f) (count @frames*))
                 :flush-queued-asset-icon-statuses! flush!}))}))

(defn- icon-event-effects
  [state [market-key status]]
  (case status
    :loaded (actions/mark-loaded-asset-icon state market-key)
    :missing (actions/mark-missing-asset-icon state market-key)
    [[:effects/queue-asset-icon-status {:market-key market-key :icon-status status}]]))

(defn- flush-icon-batch
  [{:keys [pending* handle* frames* saves* queue!]} store {:keys [ok? sets]} batch]
  (let [before @store
        saves-before @saves*
        queued (vec (for [event batch
                          [effect-id payload] (icon-event-effects before event)
                          :when (= :effects/queue-asset-icon-status effect-id)]
                      payload))
        _ (doseq [payload queued] (queue! payload))
        frames @frames*
        _ (reset! frames* [])
        _ (doseq [f frames] (f))
        expected (model-after-updates sets (seq batch))
        loaded (get-in @store [:asset-selector :loaded-icons])
        missing (get-in @store [:asset-selector :missing-icons])
        changed? (not= sets expected)]
    {:ok? (and ok?
               (= (if (some #(#{:loaded :missing} (:icon-status %)) queued) 1 0)
                  (count frames))
               (= {} @pending*)
               (nil? @handle*)
               (= (if changed? 1 0) (- @saves* saves-before))
               (empty? (set/intersection loaded missing))
               (= (:loaded expected) loaded)
               (= (:missing expected) missing))
     :sets expected}))

(deftest queued-icon-statuses-flush-once-per-frame-into-disjoint-sets-property-test
  (let [property
        (prop/for-all [initial disjoint-icon-sets-gen
                       batches (gen/vector (gen/map (gen/elements key-alphabet)
                                                    (gen/elements [:loaded :missing :ignored]))
                                           1 5)]
          (let [store (atom {:asset-selector {:loaded-icons (:loaded initial)
                                              :missing-icons (:missing initial)}})
                runtime (frame-queue-runtime store)]
            (:ok? (reduce (partial flush-icon-batch runtime store)
                          {:ok? true :sets initial}
                          batches))))
        result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private cache-markets-gen
  (gen/let [ids (gen/vector-distinct (gen/choose 0 99) {:min-elements 1 :max-elements 15})
            volumes (gen/vector (gen/choose 0 1000) 15)
            marks (gen/vector (gen/choose 1 500) 15)]
    (mapv (fn [id volume mark]
            {:key (str "perp:C" id)
             :coin (str "C" id)
             :symbol (str "C" id "-USDC")
             :base (str "C" id)
             :market-type :perp
             :volume24h volume
             :mark mark})
          ids volumes marks)))

(defn- cache-sort-value
  [sort-by market]
  (case sort-by
    :volume (:volume24h market)
    :price (:mark market)))

(deftest markets-cache-round-trip-restores-the-sorted-catalog-property-test
  (let [property
        (prop/for-all [source-markets cache-markets-gen
                       sort-by (gen/elements [:volume :price])
                       sort-direction (gen/elements [:asc :desc])
                       active-pick (gen/one-of [(gen/return nil) gen/nat])]
          (let [rows (markets-cache/build-asset-selector-markets-cache
                      source-markets
                      {:asset-selector {:sort-by sort-by :sort-direction sort-direction}})
                by-key (into {} (map (juxt :key identity)) source-markets)
                values (map #(cache-sort-value sort-by (by-key (:key %))) rows)
                active-coin (when active-pick
                              (:coin (nth source-markets (mod active-pick (count source-markets)))))
                empty-state (cond-> {:asset-selector {}}
                              active-coin (assoc :active-asset active-coin))
                restored (markets-cache/restore-asset-selector-markets-cache-state
                          empty-state rows markets/resolve-or-infer-market-by-coin)
                populated (assoc-in empty-state [:asset-selector :markets] [{:key "perp:KEEP"}])]
            (and (= (count source-markets) (count rows))
                 (= (range (count rows)) (map :cache-order rows))
                 (= (set (keys by-key)) (set (map :key rows)))
                 (every? (fn [row] (= (:coin (by-key (:key row))) (:coin row))) rows)
                 (apply (if (= :desc sort-direction) >= <=) values)
                 (= rows (get-in restored [:asset-selector :markets]))
                 (= (set (map :key rows)) (set (keys (get-in restored [:asset-selector :market-by-key]))))
                 (= :bootstrap (get-in restored [:asset-selector :phase]))
                 (true? (get-in restored [:asset-selector :cache-hydrated?]))
                 (or (nil? active-coin)
                     (= active-coin (get-in restored [:active-market :coin])))
                 (= populated (markets-cache/restore-asset-selector-markets-cache-state
                               populated rows markets/resolve-or-infer-market-by-coin)))))
        result (tc/quick-check 120 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest selector-props-carry-the-persisted-scroll-anchor-property-test
  (let [property
        (prop/for-all [total (gen/choose 1 400)
                       limit-seed (gen/choose 1 400)
                       stored-scroll (gen/choose 0 20000)
                       scroll-top (gen/choose 0 20000)
                       event-time (gen/one-of [(gen/return nil) (gen/choose 0 100000)])]
          (let [state {:asset-selector {:visible-dropdown :asset-selector
                                        :markets (markets-of total)
                                        :render-limit (min total limit-seed)
                                        :scroll-top stored-scroll}}
                props-before (:asset-selector-props (active-asset-vm/active-asset-panel-vm state))
                next-state (apply-effects state
                                          (actions/maybe-increase-asset-selector-render-limit
                                           state scroll-top event-time))
                props-after (:asset-selector-props (active-asset-vm/active-asset-panel-vm next-state))]
            (and (= stored-scroll (:scroll-top props-before))
                 (= (row-aligned scroll-top) (:scroll-top props-after))
                 (= (get-in next-state [:asset-selector :render-limit]) (:render-limit props-after)))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
