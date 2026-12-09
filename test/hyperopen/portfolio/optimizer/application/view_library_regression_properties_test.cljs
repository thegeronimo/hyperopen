(ns hyperopen.portfolio.optimizer.application.view-library-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.actions :as actions]
            [hyperopen.portfolio.optimizer.application.view-library :as view-library]
            [hyperopen.portfolio.optimizer.infrastructure.draft-autosave :as draft-autosave]
            [hyperopen.runtime.app-effects :as app-effects]
            [hyperopen.portfolio.optimizer.runtime-catalog :as runtime-catalog]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer :as optimizer-effects]
            [hyperopen.schema.runtime-registration.portfolio :as portfolio-registration]))

(def ^:private id-pool
  ["perp:BTC" "perp:ETH" "perp:SOL" "spot:PURR" "vault:0xabc" "perp:DOGE"])

(def ^:private instrument-id-gen
  (gen/elements id-pool))

(def ^:private id-set-gen
  (gen/fmap vec (gen/set instrument-id-gen)))

(def ^:private return-gen
  (gen/fmap #(/ % 100) (gen/choose -50 100)))

(def ^:private confidence-gen
  (gen/elements [:low :medium :high :unknown nil]))

(def ^:private library-gen
  (gen/fmap (fn [rows]
              (into {}
                    (map (fn [[id return confidence-level updated-at-ms]]
                           [id {:instrument-id id
                                :return return
                                :confidence-level confidence-level
                                :updated-at-ms updated-at-ms}]))
                    rows))
            (gen/vector (gen/tuple instrument-id-gen
                                   return-gen
                                   confidence-gen
                                   (gen/choose 0 1000000))
                        0 8)))

(def ^:private universe-gen
  (gen/fmap (fn [ids] (mapv (fn [id] {:instrument-id id}) ids))
            id-set-gen))

(def ^:private views-gen
  (gen/fmap (fn [[absolute-ids relative-ids returns]]
              (vec
               (concat
                (map-indexed (fn [idx id]
                               {:id (str "bl_view_" (inc idx))
                                :kind :absolute
                                :instrument-id id
                                :return (nth returns (mod idx (count returns)))
                                :confidence-level :high})
                             absolute-ids)
                (map-indexed (fn [idx id]
                               {:id (str "rel_" idx)
                                :kind :relative
                                :instrument-id id
                                :return 0.01})
                             relative-ids))))
            (gen/tuple id-set-gen id-set-gen (gen/vector return-gen 1 6))))

(def ^:private hydration-case-gen
  (gen/tuple views-gen library-gen universe-gen))

(defn- absolute-ids
  [views]
  (set (keep #(when (= :absolute (:kind %)) (:instrument-id %)) views)))

(defn- property-result
  [property]
  (let [result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest hydrate-views-gives-every-remembered-universe-instrument-exactly-one-absolute-view-property-test
  (property-result
   (prop/for-all [[views library universe] hydration-case-gen]
     (let [hydrated (view-library/hydrate-views views library universe)
           universe-ids (set (map :instrument-id universe))
           expected-ids (into (absolute-ids views)
                              (filter #(contains? library %))
                              universe-ids)
           absolute-after (filter #(= :absolute (:kind %)) hydrated)]
       (and (= expected-ids (set (map :instrument-id absolute-after)))
            (= (count absolute-after)
               (count (set (map :instrument-id absolute-after)))))))))

(deftest hydrate-views-preserves-existing-views-and-never-adds-out-of-universe-ids-property-test
  (property-result
   (prop/for-all [[views library universe] hydration-case-gen]
     (let [hydrated (view-library/hydrate-views views library universe)
           added (drop (count views) hydrated)
           universe-ids (set (map :instrument-id universe))]
       (and (= views (vec (take (count views) hydrated)))
            (every? #(contains? universe-ids (:instrument-id %)) added)
            (every? #(contains? library (:instrument-id %)) added)
            (every? (fn [view]
                      (= (:return view)
                         (get-in library [(:instrument-id view) :return])))
                    added)
            (= (count hydrated)
               (count (set (map :id hydrated)))))))))

(deftest hydrate-views-is-idempotent-property-test
  (property-result
   (prop/for-all [[views library universe] hydration-case-gen]
     (let [once (view-library/hydrate-views views library universe)]
       (= once (view-library/hydrate-views once library universe))))))

(deftest hydration-gap-holds-exactly-when-hydrating-changes-the-views-property-test
  (property-result
   (prop/for-all [[views library universe] hydration-case-gen]
     (= (view-library/hydration-gap? views library universe)
        (not= views (view-library/hydrate-views views library universe))))))

(defn- hydration-state
  [kind views library universe]
  {:portfolio {:optimizer {:draft {:universe universe
                                   :return-model {:kind kind :views views}
                                   :metadata {:dirty? false}}
                           :view-library library}}})

(deftest hydrate-action-emits-save-only-under-black-litterman-with-a-gap-property-test
  (property-result
   (prop/for-all [[views library universe] hydration-case-gen
                  kind (gen/elements [:black-litterman :historical-mean])]
     (let [state (hydration-state kind views library universe)
           effects (actions/hydrate-portfolio-optimizer-view-library state)
           hydrated (view-library/hydrate-views views library universe)]
       (if (and (= :black-litterman kind)
                (view-library/hydration-gap? views library universe))
         (= [[:effects/save-many
              [[[:portfolio :optimizer :draft :return-model :views] hydrated]]]]
            effects)
         (= [] effects))))))

(def ^:private views-path
  [:portfolio :optimizer :draft :return-model :views])

(def ^:private library-path
  [:portfolio :optimizer :view-library])

(defn- absolute-view-present?
  [state id]
  (contains? (absolute-ids (get-in state views-path)) id))

(def ^:private hydrate-action
  [:actions/hydrate-portfolio-optimizer-view-library])

(defn- run-effect!
  [store [effect-id & args]]
  (case effect-id
    :effects/save-many
    (app-effects/save-many! store (first args))

    :effects/save
    (app-effects/save! store (first args) (second args))

    :effects/sync-portfolio-optimizer-view-library
    (optimizer-effects/sync-portfolio-optimizer-view-library-effect nil store (first args))

    nil))

(defn- inert-watcher-deps
  [store dispatch!]
  {:store store
   :dispatch! dispatch!
   :save-draft! (fn [_ _] (js/Promise.resolve true))
   :save-history-cache! (fn [_ _] (js/Promise.resolve true))
   :now-ms-fn (constantly 1)
   :set-timeout-fn (fn [_ _] nil)
   :clear-timeout-fn (fn [_] nil)})

(defn- recording-store
  [state]
  (let [store (atom state)
        dispatched (atom [])]
    (draft-autosave/note-persisted! nil)
    (draft-autosave/install-optimizer-draft-watchers!
     (inert-watcher-deps store
                         (fn [_ _ action-vectors]
                           (swap! dispatched into action-vectors))))
    {:store store
     :hydrate-dispatch-count #(count (filter #{hydrate-action} @dispatched))}))

(defn- registered-action-handler
  [action-id]
  (when-let [handler-key (some (fn [[registered-id handler-key]]
                                 (when (= action-id registered-id) handler-key))
                               portfolio-registration/action-binding-rows)]
    (get-in (runtime-catalog/action-deps) [:portfolio-optimizer handler-key])))

(defn- hydrating-store
  [state]
  (let [store (atom state)]
    (draft-autosave/note-persisted! nil)
    (draft-autosave/install-optimizer-draft-watchers!
     (inert-watcher-deps store
                         (fn [store* _ action-vectors]
                           (doseq [[action-id & args] action-vectors
                                   :when (= hydrate-action [action-id])]
                             (when-let [handler (registered-action-handler action-id)]
                               (doseq [effect (apply handler @store* args)]
                                 (run-effect! store* effect)))))))
    store))

(defn- hydrate-inputs
  [state]
  [(get-in state [:portfolio :optimizer :draft :universe])
   (get-in state [:portfolio :optimizer :draft :return-model])
   (get-in state library-path)])

(def ^:private watcher-edit-gen
  (gen/one-of [(gen/fmap (fn [universe] [:universe universe]) universe-gen)
               (gen/fmap (fn [views] [:views views]) views-gen)
               (gen/fmap (fn [library] [:library library]) library-gen)
               (gen/fmap (fn [kind] [:kind kind])
                         (gen/elements [:black-litterman :historical-mean]))
               (gen/return [:unrelated nil])]))

(defn- apply-watcher-edit
  [state [field value]]
  (case field
    :universe (assoc-in state [:portfolio :optimizer :draft :universe] value)
    :views (assoc-in state views-path value)
    :library (assoc-in state library-path value)
    :kind (assoc-in state [:portfolio :optimizer :draft :return-model :kind] value)
    :unrelated (update state :unrelated-counter (fnil inc 0))))

(defn- gap-under-black-litterman?
  [state]
  (and (= :black-litterman (get-in state [:portfolio :optimizer :draft :return-model :kind]))
       (view-library/hydration-gap? (get-in state views-path)
                                    (get-in state library-path)
                                    (get-in state [:portfolio :optimizer :draft :universe]))))

(deftest installed-draft-watchers-dispatch-hydrate-exactly-when-an-edit-leaves-a-black-litterman-gap-property-test
  (property-result
   (prop/for-all [[views library universe] hydration-case-gen
                  kind (gen/elements [:black-litterman :historical-mean])
                  edit watcher-edit-gen]
     (let [before (hydration-state kind views library universe)
           after (apply-watcher-edit before edit)
           {:keys [store hydrate-dispatch-count]} (recording-store before)]
       (reset! store after)
       (= (if (and (not= (hydrate-inputs before) (hydrate-inputs after))
                   (gap-under-black-litterman? after))
            1
            0)
          (hydrate-dispatch-count))))))

(def ^:private remove-and-readd-gen
  (gen/bind
   (gen/such-that seq id-set-gen)
   (fn [ids]
     (gen/fmap (fn [[target returns]]
                 {:target target
                  :universe (mapv (fn [id] {:instrument-id id}) ids)
                  :views (vec (map-indexed (fn [idx id]
                                             {:id (str "bl_view_" (inc idx))
                                              :kind :absolute
                                              :instrument-id id
                                              :return (nth returns idx)
                                              :confidence-level :high})
                                           ids))
                  :library (into {}
                                 (map (fn [id return]
                                        [id {:instrument-id id
                                             :return return
                                             :confidence-level :high
                                             :updated-at-ms 1}])
                                      ids
                                      returns))})
               (gen/tuple (gen/elements ids)
                          (gen/vector return-gen (count ids)))))))

(defn- remove-instrument
  [state target]
  (-> state
      (update-in [:portfolio :optimizer :draft :universe]
                 (fn [universe] (vec (remove #(= target (:instrument-id %)) universe))))
      (update-in views-path
                 (fn [views] (vec (remove #(= target (:instrument-id %)) views))))))

(deftest re-adding-a-removed-asset-restores-its-remembered-view-through-the-installed-watchers-property-test
  (property-result
   (prop/for-all [{:keys [target universe views library]} remove-and-readd-gen]
     (let [store (hydrating-store (hydration-state :black-litterman views library universe))]
       (swap! store remove-instrument target)
       (let [removed-state @store]
         (swap! store update-in [:portfolio :optimizer :draft :universe]
                conj {:instrument-id target})
         (let [restored (filter #(and (= :absolute (:kind %))
                                      (= target (:instrument-id %)))
                                (get-in @store views-path))]
           (and (not (absolute-view-present? removed-state target))
                (= 1 (count restored))
                (= (get-in library [target :return])
                   (:return (first restored))))))))))

(def ^:private clear-case-gen
  (gen/bind
   (gen/such-that seq id-set-gen)
   (fn [ids]
     (gen/fmap (fn [[target extra-library extra-ids]]
                 {:target target
                  :views (vec (map-indexed (fn [idx id]
                                             {:id (str "bl_view_" (inc idx))
                                              :kind :absolute
                                              :instrument-id id
                                              :return 0.1
                                              :confidence-level :high})
                                           ids))
                  :library (into extra-library
                                 (map (fn [id]
                                        [id {:instrument-id id
                                             :return 0.1
                                             :confidence-level :high
                                             :updated-at-ms 1}]))
                                 ids)
                  :universe (mapv (fn [id] {:instrument-id id})
                                  (distinct (concat ids extra-ids)))})
               (gen/tuple (gen/elements ids)
                          library-gen
                          id-set-gen)))))

(defn- cleared-state
  [{:keys [views library universe]} effects]
  (let [store (hydrating-store (hydration-state :black-litterman views library universe))]
    (doseq [effect effects]
      (run-effect! store effect))
    @store))

(deftest clearing-a-view-by-blank-text-is-never-resurrected-by-the-hydrate-watcher-property-test
  (property-result
   (prop/for-all [{:keys [target views library universe] :as clear-case} clear-case-gen]
     (let [state (hydration-state :black-litterman views library universe)
           effects (actions/set-portfolio-optimizer-objective-menu-view-return
                    state
                    target
                    "")
           final-state (cleared-state clear-case effects)]
       (and (not (absolute-view-present? final-state target))
            (not (contains? (get-in final-state library-path) target)))))))

(deftest removing-a-view-row-is-never-resurrected-by-the-hydrate-watcher-property-test
  (property-result
   (prop/for-all [{:keys [target views library universe] :as clear-case} clear-case-gen]
     (let [state (hydration-state :black-litterman views library universe)
           effects (actions/remove-portfolio-optimizer-objective-menu-view
                    state
                    target)
           final-state (cleared-state clear-case effects)]
       (and (not (absolute-view-present? final-state target))
            (not (contains? (get-in final-state library-path) target)))))))
