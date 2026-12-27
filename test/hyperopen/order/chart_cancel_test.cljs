(ns hyperopen.order.chart-cancel-test
  "The x of an order on the chart, from the press to the exchange."
  (:require [clojure.string :as str]
            [cljs.test :refer-macros [async deftest is]]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.trader :as trader]
            [hyperopen.views.account-info.projections :as projections]
            [hyperopen.views.trading-chart.test-support.fake-dom :as fake-dom]
            [hyperopen.views.trading-chart.utils.chart-interop :as chart-interop]))

(defn- order-row
  [oid px]
  {:coin "BTC" :oid oid :side "B" :sz "1" :origSz "1" :limitPx px :timestamp (- 1700000000000 oid)})

(defn- buttons
  [^js node]
  (when node
    (concat (when (= "button" (some-> (.-tagName node) str/lower-case)) [node])
            (mapcat buttons (array-seq (or (.-children node) #js []))))))

(defn- chart
  "The chart of the trader `t`. `:press-first!` presses the first x that it shows and resolves
  when everything that was sent is answered."
  [{:keys [store] :as t}]
  (let [document (fake-dom/make-fake-document)
        ^js container (fake-dom/make-fake-element "div")
        nothing (fn [_] nil)
        time-scale #js {:subscribeVisibleTimeRangeChange nothing
                        :subscribeVisibleLogicalRangeChange nothing
                        :subscribeSizeChange nothing}
        chart-obj #js {:chart #js {:timeScale (fn [] time-scale)
                                   :subscribeCrosshairMove nothing
                                   :subscribeClick nothing}
                       :mainSeries #js {:priceToCoordinate (fn [price] (* 2 price))
                                        :subscribeDataChanged nothing}}
        sent (atom [])
        draw! (fn []
                (let [{:keys [open-orders pending-cancel-oids]} (:orders @store)]
                  (chart-interop/sync-open-order-overlays!
                   chart-obj container
                   (vec (projections/normalized-open-orders-for-active-asset open-orders nil nil "BTC" pending-cancel-oids))
                   {:document document
                    :on-cancel-order #(swap! sent conj (trader/press! t :actions/cancel-order %))})))]
    {:press-first! (fn []
                     (draw!)
                     (doto (first (buttons (aget (.-children container) 0)))
                       (fake-dom/pointer-down-dom-node!)
                       (fake-dom/click-dom-node!))
                     (js/Promise.all (into-array @sent)))}))

(defn- story
  "`f` gets the trader with `:press-first!`, resting orders `orders` and an exchange that
  cancels whatever it is asked to."
  [done orders f]
  (-> (exchange/with-exchange
       {:script [:ok]
        :answer (fn [{:keys [cancels]}]
                  {:status "ok" :response {:type "cancel" :data {:statuses (mapv (constantly "success") cancels)}}})
        :state (assoc trader/ready-to-trade :orders {:open-orders orders})}
       (fn [exchange*]
         (let [t (trader/trader exchange*)]
           (f (merge t (chart t))))))
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(defn- cancelled
  [{:keys [carried-out]}]
  (mapcat (comp #(map :o %) :cancels :action) @carried-out))

(deftest an-order-can-be-cancelled-after-trading-was-enabled-test
  (async done
    (story
     done
     [(order-row 1 "100")]
     (fn [{:keys [store now press-first!] :as t}]
       (let [ready (get-in @store [:wallet :agent])]
         (swap! store assoc-in [:wallet :agent :status] :not-ready)
         (-> (press-first!)
             (.then (fn [_]
                      (is (= [] (cancelled t)))
                      (is (some? (get-in @store [:orders :cancel-error])))
                      (swap! store assoc-in [:wallet :agent] ready)
                      (swap! now + 5000)
                      (press-first!)))
             (.then (fn [_]
                      (is (= [1] (cancelled t)))))))))))

(deftest the-neighbour-can-be-cancelled-after-a-double-click-test
  (async done
    (story
     done
     [(order-row 1 "100") (order-row 2 "99")]
     (fn [{:keys [now press-first!] :as t}]
       (-> (js/Promise.all #js [(press-first!)
                                (do (swap! now + 150)
                                    (press-first!))])
           (.then (fn [_]
                    (is (= 1 (count (cancelled t))) "the second click lands on the other order and does nothing")
                    (swap! now + 5000)
                    (press-first!)))
           (.then (fn [_]
                    (is (= #{1 2} (set (cancelled t))))
                    (is (= 2 (count (cancelled t)))))))))))

(deftest the-passkey-is-asked-for-again-after-it-was-dismissed-test
  (async done
    (story
     done
     [(order-row 1 "100")]
     (fn [{:keys [store now] :as t}]
       (let [asked (atom 0)
             {:keys [press-first!]} (chart (assoc-in t [:handlers :effects/unlock-agent-trading]
                                                     (fn [_ store* & _]
                                                       (swap! asked inc)
                                                       (swap! store* assoc-in [:wallet :agent :status] :locked)
                                                       (js/Promise.resolve nil))))]
         (swap! store assoc-in [:wallet :agent :status] :locked)
         (-> (press-first!)
             (.then (fn [_]
                      (is (= 1 @asked))
                      (swap! now + 5000)
                      (press-first!)))
             (.then (fn [_]
                      (is (= 2 @asked))))))))))
