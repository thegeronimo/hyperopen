(ns hyperopen.views.trading-chart.utils.chart-interop.trade-markers-primitive-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.views.trading-chart.utils.chart-interop.trade-markers-primitive :as primitive]))

(def ^:private env
  {:time->x (fn [t] (when (some? t) (/ t 10)))
   :price->y (fn [p] (when (number? p) (- 1000 (* 10 p))))
   :bar-spacing 14
   :pane-width 2000})

(defn- group
  [overrides]
  (merge {:id "100-buy" :time 1000 :side-kind :buy :sign 1 :count 1 :size 1
          :avg-price 50 :candle-high 60 :candle-low 40 :size-step :typical}
         overrides))

(deftest layout-places-buys-below-the-low-and-sells-above-the-high-test
  (let [[buy sell] (primitive/layout-groups
                    [(group {})
                     (group {:id "200-sell" :time 2000 :side-kind :sell :sign -1 :size-step :large})]
                    env)]
    (testing "tick sits at the average fill price"
      (is (= 500 (:tick-y buy))))
    (testing "buy badge: low y (600) + 8 gap + radius 10"
      (is (= 618 (:cy buy)))
      (is (true? (:below? buy))))
    (testing "large sell badge: high y (400) - 8 gap - radius 12"
      (is (= 380 (:cy sell)))
      (is (= 12 (:r sell))))
    (is (= [100 200] (mapv :x [buy sell])))
    (is (every? false? (map :dense? [buy sell])))))

(deftest layout-skips-groups-the-chart-cannot-map-test
  (is (= [] (primitive/layout-groups [(group {:time nil})] env))))

(deftest layout-collapses-to-dots-when-bars-are-thin-or-crowded-test
  (testing "bar spacing under 12 px"
    (let [[item] (primitive/layout-groups [(group {})] (assoc env :bar-spacing 4))]
      (is (true? (:dense? item)))
      (is (= (:tick-y item) (:cy item)) "dot sits on the execution tick")
      (is (= 3.5 (:r item)))))
  (testing "more than 60 groups in view"
    (let [many (mapv #(group {:id (str % "-buy") :time (* 100 %)}) (range 61))]
      (is (every? :dense? (primitive/layout-groups many env))))))

(deftest hit-test-returns-the-nearest-badge-within-the-minimum-radius-test
  (let [layout (primitive/layout-groups
                [(group {})
                 (group {:id "120-sell" :time 1200 :side-kind :sell :sign -1})]
                env)]
    (is (= "100-buy" (primitive/hit-test-layout layout 100 618 false)))
    (is (= "100-buy" (primitive/hit-test-layout layout 112 618 false)) "16 px minimum hit radius")
    (is (nil? (primitive/hit-test-layout layout 100 700 false)))
    (is (= "100-buy" (primitive/hit-test-layout layout 100 638 true)) "22 px on touch")))

(defn- fake-ctx
  [calls]
  (let [record (fn [op] (fn [& args] (swap! calls conj (into [op] args))))]
    #js {:beginPath (fn [] nil)
         :closePath (fn [] nil)
         :arc (fn [& args]
                (this-as ctx
                  (swap! calls conj (conj (into [:arc] args) (.-fillStyle ctx)))))
         :moveTo (fn [& _] nil)
         :lineTo (fn [& _] nil)
         :fill (fn [] nil)
         :stroke (record :stroke)
         :save (fn [] nil)
         :restore (fn [] nil)
         :setLineDash (fn [_] nil)
         :fillRect (record :fillRect)
         :fillText (record :fillText)}))

(defn- paint!
  "Attach the primitive to fake chart/series objects and run every pane view's
  renderer against a recording 2D context."
  [prim calls {:keys [width height] :or {width 2000 height 1000}}]
  (let [time-scale #js {:timeToCoordinate (fn [t] (/ t 10))
                        :options (fn [] #js {:barSpacing 14})}
        chart #js {:timeScale (fn [] time-scale)}
        series #js {:priceToCoordinate (fn [p] (- 1000 (* 10 p)))}
        update-count (atom 0)]
    ((unchecked-get prim "attached") #js {:chart chart :series series
                                          :requestUpdate #(swap! update-count inc)})
    (let [ctx (fake-ctx calls)
          scope #js {:context ctx
                     :horizontalPixelRatio 1
                     :verticalPixelRatio 1
                     :mediaSize #js {:width width :height height}}
          target #js {:useBitmapCoordinateSpace (fn [f] (f scope))}]
      (doseq [view (array-seq ((unchecked-get prim "paneViews")))]
        ((unchecked-get ((unchecked-get view "renderer")) "draw") target)))
    update-count))

(defn- texts [calls]
  (->> @calls (filter #(= :fillText (first %))) (mapv second)))

(deftest draws-badge-letters-and-count-bubbles-test
  (let [prim (primitive/create-trade-markers-primitive {:font-family "sans-serif" :touch? false})
        calls (atom [])]
    (primitive/set-trade-data! prim {:groups [(group {:count 3})
                                              (group {:id "200-sell" :time 2000 :side-kind :sell :sign -1})
                                              (group {:id "300-liquidation" :time 3000 :side-kind :liquidation
                                                      :sign -1})]
                                     :ribbon []})
    (paint! prim calls {})
    (is (= ["B" "3" "S" "L"] (texts calls)))
    (testing "hitTest answers from the painted layout"
      (let [hit ((unchecked-get prim "hitTest") 100 618)]
        (is (= "100-buy" (unchecked-get hit "externalId")))
        (is (= "pointer" (unchecked-get hit "cursorStyle")))
        (is (nil? ((unchecked-get prim "hitTest") 5 5)))))))

(defn- arcs [calls]
  (filter #(= :arc (first %)) @calls))

(deftest a-fill-against-another-accounts-liquidation-gets-an-amber-pip-test
  (let [plain-calls (atom [])
        pip-calls (atom [])
        plain (primitive/create-trade-markers-primitive {:font-family "sans-serif" :touch? false})
        piped (primitive/create-trade-markers-primitive {:font-family "sans-serif" :touch? false})]
    (primitive/set-trade-data! plain {:groups [(group {})] :ribbon []})
    (primitive/set-trade-data! piped {:groups [(group {:counterparty-liquidation {:count 1}})] :ribbon []})
    (paint! plain plain-calls {})
    (paint! piped pip-calls {})
    (is (= ["B"] (texts pip-calls)) "the badge still reads B")
    (is (= (+ 2 (count (arcs plain-calls))) (count (arcs pip-calls))) "gap ring and amber dot")
    (let [[_ badge-x badge-y] (first (arcs pip-calls))
          [_ pip-x pip-y] (last (arcs pip-calls))]
      (is (< pip-x badge-x) "left of the badge, away from the count bubble")
      (is (> pip-y badge-y) "below the badge centre"))))

(deftest a-dense-dot-against-another-accounts-liquidation-gets-an-amber-ring-test
  (let [calls (atom [])
        prim (primitive/create-trade-markers-primitive {:font-family "sans-serif" :touch? false})
        groups (mapv #(group {:id (str % "-buy") :time (* 100 %)
                              :counterparty-liquidation (when (zero? %) {:count 1})})
                     (range 61))]
    (primitive/set-trade-data! prim {:groups groups :ribbon []})
    (paint! prim calls {})
    (let [ring-styles (mapv last (take-nth 3 (rest (arcs calls))))
          piped-ring (first ring-styles)
          plain-rings (set (rest ring-styles))]
      (is (= (* 3 61) (count (arcs calls))) "dense dots never gain extra shapes")
      (is (= 1 (count plain-rings)))
      (is (not (contains? plain-rings piped-ring)) "only the counterparty dot's ring changes colour"))))

(deftest own-liquidation-diamond-never-gets-the-pip-test
  (let [calls (atom [])
        prim (primitive/create-trade-markers-primitive {:font-family "sans-serif" :touch? false})]
    (primitive/set-trade-data! prim {:groups [(group {:id "1-liquidation" :side-kind :liquidation :sign -1
                                                       :counterparty-liquidation {:count 1}})]
                                     :ribbon []})
    (paint! prim calls {})
    (is (= [] (arcs calls)))))

(deftest dense-mode-draws-dots-without-letters-test
  (let [prim (primitive/create-trade-markers-primitive {:font-family "sans-serif" :touch? false})
        calls (atom [])]
    (primitive/set-trade-data! prim {:groups (mapv #(group {:id (str % "-buy") :time (* 100 %)}) (range 61))})
    (paint! prim calls {})
    (is (= [] (texts calls)))
    (is (= (* 3 61) (count (filter #(= :arc (first %)) @calls))) "gap, ring and dot per group")))

(deftest ribbon-paints-long-and-open-ended-segments-along-the-pane-bottom-test
  (let [prim (primitive/create-trade-markers-primitive {:font-family "sans-serif" :touch? false})
        calls (atom [])]
    (primitive/set-trade-data! prim {:groups []
                                     :ribbon [{:from-time 1000 :to-time 2000 :direction :long :size 2
                                               :open-ended? false}
                                              {:from-time 3000 :to-time 4000 :direction :short :size 1
                                               :open-ended? true}]})
    (paint! prim calls {:height 500})
    (let [rects (filter #(= :fillRect (first %)) @calls)]
      (is (= [[:fillRect 100 494 100 6] [:fillRect 100 494 100 2]
              [:fillRect 300 494 107 6] [:fillRect 300 494 107 2]]
             (vec rects))))))

(deftest set-trade-data-and-selection-request-repaints-only-on-change-test
  (let [prim (primitive/create-trade-markers-primitive {:font-family "sans-serif" :touch? false})
        calls (atom [])
        groups [(group {})]
        updates (paint! prim calls {})]
    (primitive/set-trade-data! prim {:groups groups :ribbon []})
    (primitive/set-trade-data! prim {:groups groups :ribbon []})
    (is (= 1 @updates) "identical data does not repaint again")
    (primitive/set-selected-id! prim "100-buy")
    (primitive/set-selected-id! prim "100-buy")
    (is (= 2 @updates))
    ((unchecked-get prim "detached"))
    (primitive/set-selected-id! prim nil)
    (is (= 2 @updates) "no repaint requests after detach")))
