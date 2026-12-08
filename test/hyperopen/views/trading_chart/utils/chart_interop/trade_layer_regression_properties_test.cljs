(ns hyperopen.views.trading-chart.utils.chart-interop.trade-layer-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.views.trading-chart.test-support.fake-dom :as fake-dom]
            [hyperopen.views.trading-chart.utils.chart-interop.trade-layer :as trade-layer]
            [hyperopen.views.trading-chart.utils.chart-interop.trade-markers-primitive :as primitive]))

(def ^:private buy-group
  {:id "1700006400-buy" :time 1700006400 :side-kind :buy :sign 1 :count 2 :size 3
   :avg-price 11.5 :notional 34.5 :fees 0.01 :fee-token "USDC" :closed-pnl 0 :position-after 3
   :candle-high 12 :candle-low 10 :size-step :typical
   :fills [{:time-ms 1700010000000 :size 1 :price 11 :maker? true}
           {:time-ms 1700013600000 :size 2 :price 11.75 :maker? false}]})

(def ^:private sell-group
  (assoc buy-group :id "1700092800-sell" :time 1700092800 :side-kind :sell :sign -1 :count 1
         :closed-pnl 4.2 :position-after 0))

(def ^:private chart-trades
  {:groups [buy-group sell-group]
   :groups-by-id {(:id buy-group) buy-group (:id sell-group) sell-group}
   :ribbon []})

(def ^:private format-price #(.toFixed % 2))

(defn- fake-series
  [chart]
  #js {:attachPrimitive (fn [p]
                          ((unchecked-get p "attached")
                           #js {:chart chart
                                :series #js {:priceToCoordinate (fn [price] (- 500 (* 10 price)))}
                                :requestUpdate (fn [] nil)}))
       :detachPrimitive (fn [_] nil)
       :priceToCoordinate (fn [p] (- 500 (* 10 p)))})

(defn- fake-chart
  [subs*]
  (let [time-scale #js {:timeToCoordinate (fn [t] (/ (- t 1700000000) 100))
                        :options (fn [] #js {:barSpacing 14})
                        :subscribeVisibleLogicalRangeChange (fn [f] (swap! subs* assoc :range f))
                        :unsubscribeVisibleLogicalRangeChange (fn [_] (swap! subs* dissoc :range))}]
    #js {:timeScale (fn [] time-scale)
         :priceScale (fn [_] #js {:width (fn [] 60)})
         :subscribeCrosshairMove (fn [f] (swap! subs* assoc :crosshair f))
         :unsubscribeCrosshairMove (fn [_] (swap! subs* dissoc :crosshair))
         :subscribeClick (fn [f] (swap! subs* assoc :click f))
         :unsubscribeClick (fn [_] (swap! subs* dissoc :click))}))

(defn- setup
  []
  (let [subs* (atom {})
        doc (fake-dom/make-fake-document)
        container (fake-dom/make-fake-element "div")
        chart (fake-chart subs*)
        series (fake-series chart)
        prim (primitive/create-trade-markers-primitive {:font-family "sans-serif" :touch? false})]
    {:subs* subs*
     :container container
     :chart-obj #js {:chart chart :mainSeries series}
     :base-opts {:document doc
                 :perp? true
                 :format-price format-price
                 :create-primitive (constantly prim)}}))

(defn- card
  [container]
  (fake-dom/find-dom-node container #(= "chart-trade-card" (aget % "data-role"))))

(defn- card-texts
  [container]
  (fake-dom/collect-text-content (card container)))

(defn- click!
  [{:keys [subs*]} id]
  ((:click @subs*) #js {:hoveredObjectId id}))

(defn- hover!
  [{:keys [subs*]} id]
  ((:crosshair @subs*) #js {:hoveredObjectId id}))

(defn- sync!
  [{:keys [chart-obj container base-opts]} label]
  (trade-layer/sync-chart-trades! chart-obj container chart-trades (assoc base-opts :coin-label label)))

(def ^:private label-gen
  (gen/one-of
   [(gen/not-empty gen/string-alphanumeric)
    (gen/fmap #(str "@" %) (gen/choose 0 400))
    (gen/elements ["@107" "HYPE" "BTC" "kPEPE"])]))

(def ^:private group-gen
  (gen/elements [buy-group sell-group]))

(defn- title-for
  [group label]
  (str (if (= :buy (:side-kind group)) "Bought " "Sold ") (:size group) " " label))

(deftest open-card-always-shows-the-latest-coin-label-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [group group-gen
                               labels (gen/vector label-gen 1 6)
                               pin? gen/boolean]
                  (let [env (setup)
                        container (:container env)]
                    (sync! env (first labels))
                    (if pin?
                      (click! env (:id group))
                      (hover! env (:id group)))
                    (every? true?
                            (for [label labels]
                              (do (sync! env label)
                                  (let [texts (card-texts container)]
                                    (and (some #{(title-for group label)} texts)
                                         (= "flex" (.. (card container) -style -display))))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest open-card-label-refresh-keeps-group-and-pin-state-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [group group-gen
                               labels (gen/vector label-gen 2 6)]
                  (let [env (setup)
                        container (:container env)]
                    (sync! env (first labels))
                    (click! env (:id group))
                    (doseq [label (rest labels)]
                      (sync! env label))
                    (hover! env js/undefined)
                    (let [texts (card-texts container)]
                      (and (= "flex" (.. (card container) -style -display))
                           (some #{(title-for group (last labels))} texts)
                           (not-any? #{"Click the marker to pin"} texts))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- close-button
  [container]
  (let [root (card container)]
    (when (and root (= "flex" (.. root -style -display)))
      (fake-dom/find-dom-node root #(= "chart-trade-card-close" (aget % "data-role"))))))

(def ^:private card-action-gen
  (let [id-gen (gen/elements [(:id buy-group) (:id sell-group) nil])]
    (gen/one-of
     [(gen/fmap (fn [id] [:hover id]) id-gen)
      (gen/fmap (fn [id] [:click id]) id-gen)
      (gen/return [:close])
      (gen/fmap (fn [label] [:resync label]) label-gen)])))

(defn- step-model
  [{:keys [pinned] :as model} [kind arg] close-available?]
  (case kind
    :hover (assoc model :hover arg)
    :click (assoc model :pinned (when (and arg (not= arg pinned)) arg) :hover arg)
    :close (if close-available? {:pinned nil :hover nil} model)
    :resync model))

(defn- perform!
  [env [kind arg] label*]
  (case kind
    :hover (hover! env (or arg js/undefined))
    :click (click! env (or arg js/undefined))
    :close (some-> (close-button (:container env)) fake-dom/click-dom-node!)
    :resync (do (reset! label* arg) (sync! env arg))))

(defn- card-matches-model?
  [{:keys [container]} {:keys [pinned hover]} label]
  (let [shown (or pinned hover)
        root (card container)
        snapshot (trade-layer/debug-snapshot)
        group (when shown (get-in chart-trades [:groups-by-id shown]))]
    (and (some? root)
         (= "117" (.. root -style -zIndex))
         (= (if shown "flex" "none") (.. root -style -display))
         (= (boolean (and shown (= shown pinned))) (some? (close-button container)))
         (or (nil? group) (boolean (some #{(title-for group label)} (card-texts container))))
         (true? (:present snapshot))
         (= 2 (:groupCount snapshot))
         (= shown (:shownId snapshot))
         (= pinned (:pinnedId snapshot)))))

(deftest card-follows-hover-pin-and-close-above-chart-controls-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [first-label label-gen
                               actions (gen/vector card-action-gen 1 12)]
                  (let [env (setup)
                        label* (atom first-label)]
                    (sync! env first-label)
                    (loop [model {:pinned nil :hover nil}
                           [action & more] actions]
                      (if-not action
                        true
                        (let [close-available? (some? (close-button (:container env)))
                              model* (step-model model action close-available?)]
                          (perform! env action label*)
                          (if (card-matches-model? env model* @label*)
                            (recur model* more)
                            false)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- paint!
  [prim]
  (let [noop (fn [& _] nil)
        ctx #js {:beginPath noop :closePath noop :arc noop :moveTo noop :lineTo noop :fill noop
                 :stroke noop :save noop :restore noop :setLineDash noop :fillRect noop :fillText noop}
        scope #js {:context ctx :horizontalPixelRatio 1 :verticalPixelRatio 1
                   :mediaSize #js {:width 260 :height 200}}
        target #js {:useBitmapCoordinateSpace (fn [f] (f scope))}]
    (doseq [view (array-seq ((unchecked-get prim "paneViews")))]
      ((unchecked-get ((unchecked-get view "renderer")) "draw") target))))

(defn- rect
  [left top bottom]
  #js {:left left :top top :bottom bottom :right (+ left 320) :width 320 :height (- bottom top)})

(defn- fake-ancestor
  [overflow-y left top bottom]
  #js {:__overflowY overflow-y
       :getBoundingClientRect (fn [] (rect left top bottom))})

(defn- link-ancestors!
  [container ancestors]
  (reduce (fn [child ancestor]
            (aset child "parentElement" ancestor)
            ancestor)
          container
          ancestors))

(defn- with-computed-style
  [f]
  (let [had? (.call (.-hasOwnProperty (.-prototype js/Object)) js/globalThis "getComputedStyle")
        previous (unchecked-get js/globalThis "getComputedStyle")]
    (unchecked-set js/globalThis "getComputedStyle"
                   (fn [node] #js {:overflowY (or (unchecked-get node "__overflowY") "visible")}))
    (try
      (f)
      (finally
        (if had?
          (unchecked-set js/globalThis "getComputedStyle" previous)
          (js-delete js/globalThis "getComputedStyle"))))))

(def ^:private clip-scenario-gen
  (gen/bind (gen/tuple (gen/choose 300 1200) (gen/choose 0 400) (gen/choose 0 200) (gen/choose 0 400))
            (fn [[height top left card-height]]
              (gen/fmap (fn [ancestors]
                          {:height height :top top :left left :card-height card-height
                           :ancestors ancestors})
                        (gen/vector (gen/tuple (gen/elements ["visible" "visible" "hidden" "auto" "scroll" "clip"])
                                               (gen/choose (- top 50) (+ top height 300)))
                                    0 4)))))

(defn- expected-visible-height
  [{:keys [height top ancestors]}]
  (let [clip-bottoms (keep (fn [[overflow bottom]] (when (not= "visible" overflow) bottom)) ancestors)
        bottom (apply min (+ top height) clip-bottoms)]
    (-> (- bottom top) (max 0) (min height))))

(defn- px
  [n]
  (str n "px"))

(defn- badges-offset-by
  [layout left top]
  (mapv (fn [{:keys [id x cy r dense?]}]
          {:id id :x (+ x left) :y (+ cy top) :r r :dense (boolean dense?)})
        layout))

(deftest pinned-card-fits-the-visible-part-of-a-clipped-chart-property-test
  (with-computed-style
    (fn []
      (let [result (tc/quick-check
                    150
                    (prop/for-all [{:keys [height top left card-height ancestors] :as scenario} clip-scenario-gen]
                      (let [env (setup)
                            container (:container env)
                            prim ((get-in env [:base-opts :create-primitive]))]
                        (aset container "clientHeight" height)
                        (aset container "getBoundingClientRect" (fn [] (rect left top (+ top height))))
                        (link-ancestors! container (mapv (fn [[overflow bottom]]
                                                           (fake-ancestor overflow left (- top 100) bottom))
                                                         ancestors))
                        (sync! env "HYPE")
                        (paint! prim)
                        (aset (card container) "offsetHeight" card-height)
                        (click! env (:id buy-group))
                        (let [visible (expected-visible-height scenario)
                              layout (primitive/layout-of prim)
                              item (some #(when (= (:id buy-group) (:id %)) %) layout)
                              style (.-style (card container))
                              expected-top (-> (- (:cy item) 40)
                                               (min (- visible card-height 8))
                                               (max 8))]
                          (and (some? item)
                               (= "visible" (.-visibility style))
                               (= (px (max 120 (- visible 16))) (.-maxHeight style))
                               (= (px expected-top) (.-top style))
                               (= (badges-offset-by layout left top)
                                  (:badges (trade-layer/debug-snapshot))))))))]
        (is (true? (:pass? result)) (pr-str (:shrunk result)))))))

