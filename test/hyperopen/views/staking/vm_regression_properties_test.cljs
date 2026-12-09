(ns hyperopen.views.staking.vm-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.runtime.collaborators :as collaborators]
            [hyperopen.runtime.registry-composition :as registry-composition]
            [hyperopen.schema.contracts :as contracts]
            [hyperopen.schema.runtime-registration-catalog :as runtime-registration-catalog]
            [hyperopen.staking.actions :as staking-actions]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.staking-view :as staking-view]
            [hyperopen.views.staking.vm :as staking-vm]))

(defn- address-for
  [idx]
  (let [hex (.toString idx 16)]
    (str "0x" (apply str (repeat (- 40 (count hex)) "0")) hex)))

(defn- summaries
  [n]
  (mapv (fn [idx] {:validator (address-for (inc idx)) :stake (* 1000 (inc idx))})
        (range n)))

(defn- vm-for
  [n show-all? page]
  (staking-vm/staking-vm
   {:staking {:validator-summaries (summaries n)}
    :staking-ui {:validator-show-all? show-all?
                 :validator-page page}}
   0))

(def ^:private page-request-gen
  (gen/one-of [gen/small-integer
               (gen/choose -1000000 1000000)
               (gen/elements [nil 0 1 2 1.7 -3.2])]))

(def ^:private validator-count-gen
  (gen/one-of [(gen/choose 0 200) (gen/elements [0 1 24 25 26 40 50 51])]))

(defn- addresses
  [vm]
  (mapv :validator (:validators vm)))

(deftest show-all-renders-every-validator-on-a-single-page-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [n validator-count-gen
                               page page-request-gen]
                  (let [vm (vm-for n true page)]
                    (and (= n (count (:validators vm)))
                         (= 1 (:validator-page-count vm))
                         (= 0 (:validator-page vm))
                         (true? (:validator-show-all? vm))
                         (= (set (map :validator (summaries n)))
                            (set (addresses vm)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest paged-validator-slices-are-bounded-clamped-and-partition-the-list-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [n validator-count-gen
                               page page-request-gen]
                  (let [vm (vm-for n false page)
                        page-count (:validator-page-count vm)
                        expected-pages (max 1 (int (js/Math.ceil (/ n 25))))
                        all-pages (mapv #(vm-for n false %) (range page-count))
                        concatenated (vec (mapcat addresses all-pages))
                        full (addresses (vm-for n true 0))]
                    (and (= expected-pages page-count)
                         (<= 0 (:validator-page vm) (dec page-count))
                         (<= (count (:validators vm)) 25)
                         (= concatenated full)
                         (= n (count (set concatenated)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest show-all-action-always-saves-boolean-flag-and-resets-page-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [flag (gen/one-of [gen/boolean gen/any-printable])
                               page gen/small-integer]
                  (= [[:effects/save-many
                       [[[:staking-ui :validator-show-all?] (true? flag)]
                        [[:staking-ui :validator-page] 0]]]]
                     (staking-actions/set-staking-validator-show-all
                      {:staking-ui {:validator-page page}}
                      flag))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- rendered-staking-view
  [n show-all? page]
  (staking-view/staking-view
   {:wallet {:connected? false}
    :staking {:validator-summaries (summaries n)}
    :staking-ui {:validator-show-all? show-all?
                 :validator-page page}}))

(defn- expected-range-text
  [n show-all? page]
  (let [vm (vm-for n show-all? page)
        page-size (if show-all? (max 1 n) 25)
        start (* page-size (:validator-page vm))]
    (str (inc start) "-" (+ start (count (:validators vm))) " of " n)))

(deftest view-all-toggle-flips-the-show-all-flag-and-labels-the-current-mode-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [n (gen/choose 1 80)
                               show-all? gen/boolean
                               page page-request-gen]
                  (let [view (rendered-staking-view n show-all? page)
                        toggle (hiccup/find-by-data-role view "staking-validator-toggle-view-all")
                        pagination (hiccup/find-by-data-role view "staking-validator-pagination")]
                    (and (some? toggle)
                         (= [[:actions/set-staking-validator-show-all (not show-all?)]]
                            (get-in toggle [1 :on :click]))
                         (= (if show-all? "Paginated View" "View All")
                            (hiccup/node-text toggle))
                         (some #{(expected-range-text n show-all? page)}
                               (hiccup/collect-strings pagination))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))


(defn- registered-action-handler
  [action-id]
  (let [handler-key (some (fn [[bound-id bound-key]]
                            (when (= bound-id action-id) bound-key))
                          (runtime-registration-catalog/action-binding-rows))
        handlers (registry-composition/runtime-action-handlers
                  (collaborators/runtime-action-deps {}))]
    (when handler-key
      (get handlers handler-key))))

(defn- apply-save-many-effects
  [state effects]
  (reduce (fn [acc [effect-id path-values]]
            (if (= :effects/save-many effect-id)
              (reduce (fn [inner [path value]] (assoc-in inner path value))
                      acc
                      path-values)
              acc))
          state
          effects))

(defn- accepts-action-args?
  [action-id args]
  (try
    (contracts/assert-action-args! action-id args {:phase :test})
    true
    (catch :default _
      false)))

(deftest view-all-click-dispatched-through-the-runtime-registry-shows-the-other-mode-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [n (gen/choose 1 120)
                               show-all? gen/boolean
                               page page-request-gen
                               junk-arg (gen/one-of [gen/small-integer
                                                     gen/string-alphanumeric
                                                     (gen/return nil)])]
                  (let [state {:wallet {:connected? false}
                               :staking {:validator-summaries (summaries n)}
                               :staking-ui {:validator-show-all? show-all?
                                            :validator-page page}}
                        toggle (hiccup/find-by-data-role (staking-view/staking-view state)
                                                         "staking-validator-toggle-view-all")
                        [action-id & args] (first (get-in toggle [1 :on :click]))
                        handler (registered-action-handler action-id)
                        next-state (when handler
                                     (apply-save-many-effects state (apply handler state args)))
                        vm (staking-vm/staking-vm next-state 0)
                        now-show-all? (not show-all?)]
                    (and (contains? (contracts/contracted-action-ids) action-id)
                         (accepts-action-args? action-id (vec args))
                         (not (accepts-action-args? action-id [junk-arg]))
                         (not (accepts-action-args? action-id []))
                         (some? handler)
                         (= now-show-all? (:validator-show-all? vm))
                         (= 0 (:validator-page vm))
                         (= (if now-show-all? n (min n 25)) (count (:validators vm)))
                         (= (if now-show-all? 1 (max 1 (int (js/Math.ceil (/ n 25)))))
                            (:validator-page-count vm))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- class-set
  [node]
  (set (get-in node [1 :class])))

(defn- height-capping-class?
  [class-name]
  (boolean (re-find #"^max-h-" class-name)))

(deftest validator-table-scrolls-visibly-inside-a-height-bounded-panel-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [n validator-count-gen
                               show-all? gen/boolean
                               page page-request-gen]
                  (let [view (rendered-staking-view n show-all? page)
                        panel (hiccup/find-by-data-role view "staking-validator-panel")
                        region (hiccup/find-by-data-role panel "staking-validator-table-scroll-region")
                        region-classes (class-set region)
                        panel-classes (class-set panel)]
                    (and (some? region)
                         (contains? region-classes "overflow-y-auto")
                         (contains? region-classes "overflow-x-auto")
                         (contains? region-classes "min-h-0")
                         (contains? region-classes "flex-1")
                         (not (contains? region-classes "scrollbar-hide"))
                         (not-any? height-capping-class? region-classes)
                         (contains? panel-classes "flex")
                         (contains? panel-classes "flex-col")
                         (string? (get-in panel [1 :style :max-height]))
                         (= (pos? n)
                            (some? (hiccup/find-by-data-role panel "staking-validator-pagination")))
                         (nil? (hiccup/find-by-data-role region "staking-validator-pagination"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
