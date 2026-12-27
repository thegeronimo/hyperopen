(ns hyperopen.portfolio.optimizer.pane-layout-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.portfolio.optimizer.actions.results-panes :as actions]
            [hyperopen.portfolio.optimizer.contracts :as optimizer-contracts]
            [hyperopen.portfolio.optimizer.pane-layout :as panes]
            [hyperopen.schema.contracts :as contracts]))

(def ^:private laptop {:width 1280 :viewport-width 1280})
(def ^:private desktop {:width 1440 :viewport-width 1440})
(def ^:private with-rail {:width 1536 :viewport-width 1536})
(def ^:private defaults {:table-width 500})

(defn- dragged
  [geometry from dx]
  (:table-width (panes/drag geometry {:table-width from} :table dx 0)))

(deftest the-table-starts-at-500-px-in-every-window-test
  (doseq [geometry [laptop desktop with-rail {:width 1920 :viewport-width 1920}]]
    (is (= defaults (panes/sizes geometry nil)))
    (is (= defaults (panes/sizes geometry {}))))
  (is (= {} (panes/grid-style nil)))
  (is (= {:--optimizer-table-width "620px"} (panes/grid-style {:table-width 620}))))

(deftest the-line-follows-the-pointer-between-its-limits-test
  (is (= 560 (dragged desktop 500 60)))
  (is (= 450 (dragged desktop 500 -50)))
  (is (= 420 (dragged desktop 500 -900)))
  (testing "the charts keep 560 px, and from 1536 px the rail its 320 px"
    (is (= 720 (dragged laptop 500 900)))
    (is (= 880 (dragged desktop 500 900)))
    (is (= 656 (dragged with-rail 500 900)))))

(deftest the-line-catches-on-set-widths-test
  (is (= 500 (dragged desktop 620 -112)))
  (is (= 509 (dragged desktop 620 -111)))
  (is (= 640 (dragged desktop 500 147)))
  (is (= 649 (dragged desktop 500 149))))

(deftest arrow-keys-move-the-line-their-way-test
  (let [press (fn [key-name shift?]
                (:table-width (panes/press desktop defaults :table key-name shift?)))]
    (is (= 510 (press "ArrowRight" false)))
    (is (= 490 (press "ArrowLeft" false)))
    (is (= 550 (press "ArrowRight" true)))
    (is (= 420 (press "Home" false)))
    (is (= 880 (press "End" false)))
    (is (nil? (panes/press desktop defaults :table "ArrowUp" false)))
    (is (nil? (panes/press desktop defaults :table "Enter" false)))))

(deftest only-a-width-that-is-not-the-default-is-saved-test
  (is (= {} (panes/patch defaults defaults)))
  (is (= {:table-width 620} (panes/patch defaults {:table-width 620})))
  (is (= {:table-width nil} (panes/patch {:table-width 620} defaults)))
  (is (= {} (panes/normalize panes/default-patch)))
  (testing "a smaller window fits the width without overwriting it"
    (let [saved {:table-width 820}
          shown (panes/sizes with-rail saved)]
      (is (= {:table-width 656} shown))
      (is (= {} (panes/patch shown (panes/drag with-rail shown :table 0 0))))
      (is (= saved (panes/sizes desktop saved))))))

(deftest unreadable-storage-is-the-default-test
  (doseq [raw [nil "" "not json" "[1,2]" "7" "{\"table-width\":\"wide\"}" "{\"table-width\":-5}" "{\"table-width\":null}"]]
    (is (= {} (panes/restore raw)) (pr-str raw)))
  (is (= {:table-width 420} (panes/restore "{\"table-width\":12}")))
  (is (= {:table-width 620} (panes/restore "{\"table-width\":620,\"extra\":1}"))))

(deftest label-text-test
  (let [detail (fn [geometry width] (:detail (panes/label geometry {:table-width width})))]
    (is (= {:title "Table 500 px" :detail "Default"} (panes/label desktop defaults)))
    (is (= "Narrowest" (detail desktop 420)))
    (is (= "Too narrow for the change bars" (detail desktop 492)))
    (is (= "Allocation table width" (detail desktop 493)))
    (is (= "Charts are at their narrowest" (detail with-rail 656)))))

(deftest guides-mark-the-widths-the-line-catches-on-test
  (is (= [["Default" 500 true] ["Wide" 640 false]]
         (map (juxt :text :size :active?) (panes/guides desktop defaults)))))

(deftest the-menu-offers-set-widths-test
  (let [{:keys [title items]} (panes/menu desktop defaults)]
    (is (= "Allocation table width" title))
    (is (= [["Narrow" "420 px" false] ["Default" "500 px" true] ["Wide" "640 px" false]]
           (map (juxt :text :detail :selected?) items)))
    (doseq [{:keys [id text patch]} items]
      (is (= id
             (:id (first (filter :selected?
                                 (:items (panes/menu desktop (panes/sizes desktop (panes/normalize patch))))))))
          (str text " is selected once it is saved")))))

(deftest the-charts-are-beside-the-table-from-1280-px-test
  (is (false? (panes/charts-beside? {:viewport-width 1279})))
  (is (true? (panes/charts-beside? laptop)))
  (is (false? (panes/charts-beside? nil)))
  (is (false? (panes/measured? nil)))
  (is (false? (panes/measured? {:width 0 :viewport-width 1280})))
  (is (true? (panes/measured? laptop))))

(def ^:private saved
  (assoc-in {} optimizer-contracts/ui-results-panes-path {:table-width 620}))

(deftest actions-save-to-state-and-this-device-test
  (is (= [[:effects/save-many [[[:portfolio-ui :optimizer :results-panes] {:table-width 560}]
                               [[:portfolio-ui :optimizer :results-pane-menu] nil]]]
          [:effects/local-storage-set-json "hyperopen:optimizer-panes:v1" {:table-width 560}]]
         (actions/set-portfolio-optimizer-results-panes {} {:table-width 560})))
  (is (= {:table-width 620}
         (get-in (actions/set-portfolio-optimizer-results-panes saved {}) [1 2]))
      "a drag back to where it began keeps what was saved")
  (is (= {}
         (get-in (actions/set-portfolio-optimizer-results-panes saved panes/default-patch) [1 2]))))

(deftest a-menu-saves-nothing-on-the-device-test
  (is (= [[:effects/save [:portfolio-ui :optimizer :results-pane-menu] :table]]
         (actions/set-portfolio-optimizer-results-pane-menu {} :table)))
  (is (= [[:effects/save [:portfolio-ui :optimizer :results-pane-menu] nil]]
         (actions/set-portfolio-optimizer-results-pane-menu {} nil))))

(deftest measuring-only-saves-a-real-change-test
  (let [state (assoc-in {} optimizer-contracts/ui-results-pane-geometry-path desktop)
        save-geometry (fn [geometry]
                        [:effects/save [:portfolio-ui :optimizer :results-pane-geometry] geometry])]
    (is (= [(save-geometry desktop)] (actions/measure-portfolio-optimizer-results-panes {} desktop)))
    (is (= [] (actions/measure-portfolio-optimizer-results-panes state desktop)))
    (is (= [] (actions/measure-portfolio-optimizer-results-panes {} (assoc desktop :width 0)))
        "results that are not laid out yet have no size")
    (is (= [(save-geometry laptop)
            [:effects/save [:portfolio-ui :optimizer :results-pane-menu] nil]]
           (actions/measure-portfolio-optimizer-results-panes
            (assoc-in state optimizer-contracts/ui-results-pane-menu-path :table)
            laptop))
        "a menu open while the window changes closes")))

(deftest the-actions-accept-what-the-line-sends-test
  (let [accepts? (fn [action-id & args]
                   (= (vec args) (contracts/assert-action-args! action-id (vec args) {:phase :test})))
        refuses? (fn [action-id & args]
                   (try (contracts/assert-action-args! action-id (vec args) {:phase :test})
                        false
                        (catch :default _ true)))]
    (is (accepts? :actions/set-portfolio-optimizer-results-panes {}))
    (is (accepts? :actions/set-portfolio-optimizer-results-panes panes/default-patch))
    (is (accepts? :actions/set-portfolio-optimizer-results-panes {:table-width 620}))
    (is (accepts? :actions/set-portfolio-optimizer-results-pane-menu :table))
    (is (accepts? :actions/set-portfolio-optimizer-results-pane-menu nil))
    (is (accepts? :actions/measure-portfolio-optimizer-results-panes laptop))
    (is (refuses? :actions/set-portfolio-optimizer-results-panes {:book-width 300}))
    (is (refuses? :actions/set-portfolio-optimizer-results-panes {:table-width 0}))
    (is (refuses? :actions/set-portfolio-optimizer-results-pane-menu :book))
    (is (refuses? :actions/measure-portfolio-optimizer-results-panes {:height 900}))))

(def ^:private geometry-gen
  (gen/let [viewport-width (gen/choose 1280 3840)
            scrollbar (gen/elements [0 15])]
    {:width (- viewport-width scrollbar)
     :viewport-width viewport-width}))

(defn- fits?
  [{:keys [width viewport-width]} {:keys [table-width]}]
  (<= 420 table-width (- width 560 (if (>= viewport-width 1536) 320 0))))

(deftest every-width-on-screen-leaves-room-for-the-charts-test
  (let [property (prop/for-all [geometry geometry-gen
                                saved-width (gen/one-of [(gen/return nil) (gen/choose 1 5000)])
                                dx (gen/choose -4000 4000)
                                key-name (gen/elements ["ArrowLeft" "ArrowRight" "Home" "End"])
                                shift? gen/boolean]
                   (let [shown (panes/sizes geometry (panes/normalize {:table-width saved-width}))
                         on-screen [shown
                                    (panes/drag geometry shown :table dx 0)
                                    (panes/press geometry shown :table key-name shift?)]]
                     (and (every? #(fits? geometry %) on-screen)
                          (every? #(= % (panes/sizes geometry
                                                     (panes/normalize (merge shown (panes/patch shown %)))))
                                  on-screen))))
        result (tc/quick-check 300 property)]
    (is (:pass? result) (pr-str (:shrunk result)))))

(deftest the-stylesheet-has-the-same-limits-as-the-rules-test
  (let [css (.readFileSync (js/require "fs") "src/styles/surfaces/optimizer/results-panes.css" "utf8")
        columns (map (fn [[_ least default beside]] (map js/Number [least default beside]))
                     (re-seq #"(?s)clamp\(\s*(\d+)px,\s*var\(--optimizer-live-table, var\(--optimizer-table-width, (\d+)px\)\),\s*100% - (\d+)px"
                             css))
        limits (fn [{:keys [width] :as geometry}]
                 (let [{:keys [least most now]} (panes/separator-values geometry (panes/sizes geometry {}))]
                   [least now (- width most)]))]
    (is (= [(limits desktop) (limits with-rail)] columns))
    (testing "the change bars leave where the label says so"
      (let [hidden-to (js/Number (second (re-find #"optimizer-allocation \(max-width: (\d+)px\)" css)))
            too-narrow? #(= "Too narrow for the change bars" (:detail (panes/label desktop {:table-width %})))
            border 1]
        (is (true? (too-narrow? (+ hidden-to border))))
        (is (false? (too-narrow? (+ hidden-to border 1))))))))
