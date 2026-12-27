(ns hyperopen.views.asset-selector.list-window-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.views.asset-selector.list-window :as list-window]
            [hyperopen.views.asset-selector.rows :as rows]
            [hyperopen.views.asset-selector.runtime :as runtime]
            [hyperopen.views.asset-selector.test-support :as support]
            [replicant.dom :as r]))

(defn- markets
  [n]
  (mapv (fn [i]
          {:key (str "perp:T" i)
           :symbol (str "T" i "-USDC")
           :coin (str "T" i)
           :base (str "T" i)
           :market-type :perp
           :mark (inc i)
           :markRaw (str (inc i))
           :volume24h 10
           :change24h 1
           :change24hPct 1})
        (range n)))

(defn- row-nodes
  [hiccup]
  (filterv #(= "asset-selector-row" (:data-role (second %)))
           (support/node-children hiccup)))

(defn- mounted-list
  "Mounts a list on a fake node, with `assets` and hand-driven fill steps."
  [assets scroll-top f]
  (let [rendered* (atom [])
        steps* (atom [])
        memory* (atom nil)
        {:keys [node listeners*]} (support/fake-scroll-node)
        on-render (fn [life-cycle assets*]
                    ((get-in (runtime/asset-list assets* nil nil #{} #{} #{} 120 scroll-top false)
                             [1 :replicant/on-render])
                     {:replicant/life-cycle life-cycle
                      :replicant/node node
                      :replicant/memory @memory*
                      :replicant/remember #(reset! memory* %)}))]
    (with-redefs [r/render (fn [_host hiccup] (swap! rendered* conj hiccup))
                  r/unmount (fn [_host] nil)
                  runtime/schedule-asset-list-render-limit-sync! (fn [& _] nil)
                  runtime/asset-list-set-timeout! (fn [& _] :timeout)
                  runtime/asset-list-clear-timeout! (fn [_] nil)
                  runtime/asset-list-schedule-fill-step! (fn [step] (swap! steps* conj step))]
      (on-render :replicant.life-cycle/mount assets)
      (f {:node node
          :rendered* rendered*
          :steps* steps*
          :rows #(row-nodes (peek @rendered*))
          :run-step! (fn []
                       (let [step (first @steps*)]
                         (swap! steps* #(vec (rest %)))
                         (step)))
          :update! #(on-render :replicant.life-cycle/update %)
          :unmount! #(on-render :replicant.life-cycle/unmount assets)
          :send! (fn [event-type event] ((get @listeners* event-type) event))})
      (runtime/set-asset-list-scroll-active! false)
      (runtime/set-asset-list-freeze-active! false))))

(deftest only-lists-that-end-up-fully-mounted-start-with-the-visible-rows-test
  (doseq [[total starts-small?] [[0 false] [150 false] [151 true] [1000 true] [1001 false]]]
    (is (= starts-small? (some? (list-window/first-overscan-rows (markets total) 0)))
        (str total " rows"))))

(deftest a-list-that-does-not-open-at-its-top-is-mounted-at-once-test
  (is (nil? (list-window/first-overscan-rows (markets 400) 2400)))
  (mounted-list (markets 400) 2400
    (fn [{:keys [rows steps*]}]
      (is (= 400 (count (rows))))
      (is (empty? @steps*)))))

(deftest fill-steps-only-add-rows-and-end-with-the-whole-list-test
  (doseq [total [151 320 951 1000]
          scroll-top [0 2400 (* 24 total)]]
    (let [assets (markets total)
          steps (take-while some? (iterate #(list-window/next-overscan-rows assets %)
                                           (list-window/first-overscan-rows assets 0)))
          windows (map #(:window (list-window/asset-list-window-state {:assets assets} scroll-top %))
                       (concat steps [nil]))]
      (is (< (count steps) 12))
      (doseq [[previous next-window] (partition 2 1 windows)]
        (is (<= (:start-index next-window) (:start-index previous)))
        (is (>= (:end-index next-window) (:end-index previous))))
      (is (= [0 total] ((juxt :start-index :end-index) (last windows)))))))

(deftest a-list-that-grows-a-lot-keeps-its-rows-and-gains-the-rest-in-steps-test
  (let [startup-list (markets 235)
        full-list (markets 950)
        overscan-rows (list-window/overscan-rows-after-update nil startup-list full-list)
        window (:window (list-window/asset-list-window-state {:assets full-list} 0 overscan-rows))]
    (is (some? overscan-rows))
    (is (<= 235 (:end-index window)) "rows already on screen stay mounted"))
  (testing "a small change stays fully mounted"
    (is (nil? (list-window/overscan-rows-after-update nil (markets 948) (markets 950)))))
  (testing "a list still being filled goes on from where it is"
    (is (= 72 (list-window/overscan-rows-after-update 72 (markets 235) (markets 950)))))
  (testing "a list that outgrows full mounting, or fits at once, needs no more steps"
    (is (nil? (list-window/overscan-rows-after-update 72 (markets 950) (markets 1001))))
    (is (nil? (list-window/overscan-rows-after-update 72 (markets 950) (markets 150))))))

(deftest opening-draws-the-visible-rows-first-and-the-rest-in-idle-steps-test
  (mounted-list (markets 400) 0
    (fn [{:keys [rows run-step! steps* rendered*]}]
      (is (<= 27 (count (rows)) 60) "enough rows for the viewport, not the whole list")
      (loop [previous (count (rows))]
        (when (seq @steps*)
          (is (= 1 (count @steps*)) "one step waits at a time")
          (run-step!)
          (is (< previous (count (rows))))
          (recur (count (rows)))))
      (is (= 400 (count (rows))))
      (is (< (count @rendered*) 8)))))

(deftest scrolling-mounts-every-remaining-row-before-the-list-moves-test
  (doseq [[event-type event] [["wheel" #js {:deltaY 640}]
                              ["touchstart" #js {}]
                              ["scroll" #js {}]]]
    (mounted-list (markets 400) 0
      (fn [{:keys [node rows send! run-step! steps* rendered*]}]
        (when (= "scroll" event-type)
          (set! (.-scrollTop node) 4800))
        (send! event-type event)
        (is (= 400 (count (rows))) event-type)
        (let [drawn (count @rendered*)]
          (run-step!)
          (is (= drawn (count @rendered*)) "the waiting step has nothing left to do")
          (is (empty? @steps*)))))))

(deftest closing-the-selector-stops-the-fill-test
  (mounted-list (markets 400) 0
    (fn [{:keys [unmount! run-step! steps* rendered*]}]
      (unmount!)
      (let [drawn (count @rendered*)]
        (run-step!)
        (is (= drawn (count @rendered*)))
        (is (empty? @steps*))))))

(deftest a-price-update-rebuilds-only-the-rows-it-changes-test
  (let [assets (markets 120)
        copied (mapv #(into {} %) assets)
        moved (assoc-in copied [3 :mark] 999)]
    (mounted-list assets 0
      (fn [{:keys [rows update! rendered*]}]
        (let [before (rows)]
          (update! moved)
          (is (= 2 (count @rendered*)))
          (is (= [3] (keep-indexed (fn [idx [old-row new-row]]
                                     (when-not (identical? old-row new-row) idx))
                                   (map vector before (rows))))))))))

(deftest a-reused-row-always-shows-its-current-state-test
  (let [asset (first (markets 1))
        store (rows/row-store)
        draw (fn [asset selected? highlighted? favorites]
               (rows/reusable-asset-list-item store asset selected? highlighted? favorites #{} #{}))
        state #(get-in % [1 :data-row-state])
        favorite? #(-> % (support/find-node-by-role "asset-selector-favorite-button") second :aria-pressed)
        idle (draw asset false false #{})]
    (is (identical? idle (draw asset false false #{"perp:OTHER"})))
    (is (= "selected" (state (draw asset true false #{}))))
    (is (= "highlighted" (state (draw asset false true #{}))))
    (is (= "true" (favorite? (draw asset false false #{"perp:T0"}))))
    (is (= "false" (favorite? (draw asset false false #{}))))
    (is (contains? (set (support/collect-strings (draw (assoc asset :symbol "NEW-USDC") false false #{})))
                   "NEW-USDC"))))

(deftest the-mobile-list-reuses-unchanged-rows-test
  (let [assets (markets 30)
        list-rows (fn [assets*]
                    (vec (first (support/node-children
                                 (rows/mobile-asset-list assets* nil nil #{} false)))))
        before (list-rows assets)
        after (list-rows (assoc-in assets [5 :mark] 999))]
    (is (= 30 (count before)))
    (is (= [5] (keep-indexed (fn [idx [old-row new-row]]
                               (when-not (identical? old-row new-row) idx))
                             (map vector before after))))))
