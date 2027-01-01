(ns hyperopen.trade.pane-layout
  "Sizes of the trade page's movable panes: what the trader asked for, what
  fits this window, and what the lines, menus and labels say about it.

  `panes` is what gets saved: any of `:book-width` (px), `:account-share` (of
  the grid's height), `:account-hidden?` and `:volume-share` (of the chart's
  price and volume areas). A missing key means the default.

  `geometry` is the window: `:width` and `:height` of the grid's box plus
  `:viewport-width` and `:viewport-height`. `:text-scale` is how much larger
  than usual the browser's text is; heights that hold text grow with it.
  `:account-detail?` says that the account panel shows a risk detail, which
  has a taller default. `:market-bar-height` is the height of the market bar
  over the chart and the order book, and `:market-bar-bottom` its lower edge,
  which is further down once a short window is scrolled.

  `sizes` is what is on screen: `:book-width` and `:account-height` in px, and
  `:account-hidden?`."
  (:require [hyperopen.position-risk.controls :as risk]
            [hyperopen.ui.pane-line-steps :as steps]))

(def storage-key
  "hyperopen:trade-panes:v1")

(def default-volume-share
  (/ 1 3))

(def ^:private wide-viewport-px 1280)
(def ^:private ticket-px 320)
(def ^:private chart-min-width-px 500)
(def ^:private book-min-px 260)
(def ^:private book-default-px 280)
(def ^:private book-wide-px 400)
(def ^:private trades-beside-book-px 520)

(def ^:private text-heights-px
  "Heights that hold text, at the usual text size."
  {:chart-row-least 325
   :market-bar 53
   :account-least-wide 160
   :account-least-narrow 192
   :account-default-least 192
   :account-default-most 368
   :account-detail-least 320
   :account-detail-most 576
   :above-account-detail 464
   :tabs-only 50
   :tabs-only-below 96
   :table-head 32
   :table-row 24})

(defn- text-height
  [{:keys [text-scale]} height-id]
  (steps/round (* (get text-heights-px height-id) (or text-scale 1))))

(defn- share-between
  [value least most]
  (when (and (steps/usable-number? value) (pos? value) (< value 1))
    (steps/clamp least (/ (steps/round (* value 10000)) 10000) most)))

(defn normalize
  "Only the keys that hold a usable, non-default size."
  [panes]
  (let [{:keys [book-width account-share account-hidden? volume-share]} (when (map? panes) panes)
        account-share* (share-between account-share 0.02 0.98)
        volume-share* (share-between volume-share 0.05 0.95)]
    (cond-> {}
      (and (steps/usable-number? book-width) (pos? book-width))
      (assoc :book-width (max book-min-px (steps/round book-width)))
      account-share* (assoc :account-share account-share*)
      (true? account-hidden?) (assoc :account-hidden? true)
      volume-share* (assoc :volume-share volume-share*))))

(defn restore
  "Saved panes from the stored JSON text; anything unreadable is the default."
  [raw]
  (steps/restore normalize raw))

(defn wide?
  "Whether the order book has its own column, so its width can change."
  [{:keys [viewport-width]}]
  (>= (or viewport-width 0) wide-viewport-px))

(defn measured?
  [geometry]
  (steps/measured? geometry [:width :height :viewport-width :viewport-height]))

(defn on-page
  "`geometry` for the page as `state` has it."
  [geometry state]
  (cond-> geometry
    (risk/detail-open? state) (assoc :account-detail? true)))

(defn window-geometry
  "The measured geometry, or the window's width alone when that has changed
  since, or nothing is measured yet."
  [state viewport-width]
  (let [measured (get-in state [:trade-ui :pane-geometry])]
    (on-page (if (and (measured? measured) (= viewport-width (:viewport-width measured)))
               measured
               {:width viewport-width :viewport-width viewport-width})
             state)))

(defn- book-limits
  [{:keys [width]}]
  {:least book-min-px
   :most (max book-min-px (- (or width 0) ticket-px chart-min-width-px))})

(defn- account-default
  [{:keys [viewport-height account-detail?] :as geometry}]
  (if account-detail?
    (steps/clamp (text-height geometry :account-detail-least)
                 (- viewport-height (text-height geometry :above-account-detail))
                 (text-height geometry :account-detail-most))
    (steps/clamp (text-height geometry :account-default-least)
                 (steps/round (* 0.3 viewport-height))
                 (text-height geometry :account-default-most))))

(defn- account-limits
  [{:keys [height] :as geometry}]
  (let [least (text-height geometry (if (wide? geometry) :account-least-wide :account-least-narrow))]
    {:least least
     :most (max least
                (- height (text-height geometry :chart-row-least))
                (account-default geometry))}))

(defn- account-in-view
  "How much of an account panel `account-height` tall the window has room for.
  In a window that has to scroll, its line picks up from here on the way
  down, so that it stays under the pointer."
  [{:keys [height] :as geometry} account-height]
  (min account-height
       (max (:least (account-limits geometry))
            (- height (text-height geometry :chart-row-least)))))

(defn- fit-book
  [geometry width]
  (let [{:keys [least most]} (book-limits geometry)]
    (steps/clamp least (steps/round width) most)))

(defn- fit-account
  [geometry height]
  (let [{:keys [least most]} (account-limits geometry)]
    (steps/clamp least (steps/round height) most)))

(defn- shown-account
  [geometry height]
  {:account-height (fit-account geometry height)
   :account-hidden? false})

(defn- hidden-account
  [geometry]
  {:account-height (text-height geometry :tabs-only)
   :account-hidden? true})

(defn account-hidden?
  [geometry panes]
  (and (wide? geometry) (true? (:account-hidden? panes))))

(defn sizes
  "What `panes` come to in a measured window."
  [geometry {:keys [book-width account-share] :as panes}]
  (merge {:book-width (fit-book geometry (or book-width book-default-px))}
         (if (account-hidden? geometry panes)
           (hidden-account geometry)
           (shown-account geometry (if account-share
                                     (* account-share (:height geometry))
                                     (account-default geometry))))))

(defn- trades-fit?
  [geometry book-width]
  (and (wide? geometry)
       (<= trades-beside-book-px book-width)))

(defn modes
  "The forms the panes take at the saved sizes. Needs only the window's width."
  [geometry panes]
  {:trades-beside-book? (trades-fit? geometry (fit-book geometry (or (:book-width panes) book-default-px)))
   :account-hidden? (account-hidden? geometry panes)})

(defn modes-on-screen
  "The forms the panes take at the sizes a line is being dragged through."
  [geometry {:keys [book-width account-hidden?]}]
  {:trades-beside-book? (trades-fit? geometry book-width)
   :account-hidden? account-hidden?})

(defn- moves-book?
  [geometry line]
  (and (wide? geometry) (not= :account line)))

(defn- moves-account?
  [line]
  (not= :book line))

(defn drag
  "Sizes once the pointer is `dx`/`dy` px from where it picked up `line`, with
  `from` on screen at the time."
  [geometry from line dx dy]
  (cond-> from
    (moves-book? geometry line)
    (assoc :book-width (fit-book geometry (steps/snap (- (:book-width from) dx)
                                                      [book-default-px trades-beside-book-px])))

    (moves-account? line)
    (merge (let [picked-up (cond->> (:account-height from)
                             (pos? dy) (account-in-view geometry))
                 height (- picked-up dy)]
             (if (and (wide? geometry) (< height (text-height geometry :tabs-only-below)))
               (hidden-account geometry)
               (shown-account geometry (steps/snap height [(account-default geometry)])))))))

(defn- press-book
  [geometry width key-name step]
  (let [{:keys [least most]} (book-limits geometry)]
    (case key-name
      "ArrowLeft" (fit-book geometry (+ width step))
      "ArrowRight" (fit-book geometry (- width step))
      "Home" least
      "End" most
      nil)))

(defn- press-account
  [geometry {:keys [account-height account-hidden?]} key-name step]
  (let [{:keys [least most]} (account-limits geometry)
        smallest (if (wide? geometry) (hidden-account geometry) (shown-account geometry least))]
    (case key-name
      "ArrowUp" (shown-account geometry (if account-hidden? least (+ account-height step)))
      "ArrowDown" (if (or account-hidden? (<= account-height least))
                    smallest
                    (shown-account geometry (- (account-in-view geometry account-height) step)))
      "Home" smallest
      "End" (shown-account geometry most)
      nil)))

(defn press
  "Sizes after `key-name` on `line`, or nil when that key does not move it."
  [geometry from line key-name shift?]
  (let [step (steps/key-step shift?)
        book (when (moves-book? geometry line)
               (press-book geometry (:book-width from) key-name step))
        account (when (moves-account? line)
                  (press-account geometry from key-name step))]
    (when (or book account)
      (cond-> (merge from account)
        book (assoc :book-width book)))))

(defn- book-patch
  [width]
  {:book-width (when-not (= book-default-px width) width)})

(defn- account-patch
  [geometry height]
  {:account-hidden? false
   :account-share (when-not (= height (account-default geometry))
                    (/ height (:height geometry)))})

(defn patch
  "What to save when the sizes on screen went `from` one `to` another. Only the
  size that changed is saved, one left at its default saves as nil, and hiding
  the panel keeps the height it had."
  [geometry from to]
  (merge {}
         (when-not (= (:book-width from) (:book-width to))
           (book-patch (:book-width to)))
         (when-not (= (dissoc from :book-width) (dissoc to :book-width))
           (if (:account-hidden? to)
             {:account-hidden? true}
             (account-patch geometry (:account-height to))))))

(defn default-patch
  "What to save to put `line` back at its default."
  [line]
  (merge (when-not (= :account line) {:book-width nil})
         (when-not (= :book line) {:account-hidden? false :account-share nil})))

(defn top-row-height
  "The chart's row over an account panel `account-height` tall."
  [{:keys [height] :as geometry} account-height]
  (max (text-height geometry :chart-row-least) (- height account-height)))

(defn- market-bar-height
  [{:keys [market-bar-height] :as geometry}]
  (or market-bar-height (text-height geometry :market-bar)))

(defn frame
  "Where the panes' edges are, in px: the top row's height, the market bar's
  height and lower edge in it, the width left of the ticket (or the whole width where the line above the
  account panel runs under it), and the middle of the chart."
  [{:keys [width] :as geometry} {:keys [book-width account-height]}]
  (let [left-of-ticket (- width ticket-px)]
    {:ticket-width ticket-px
     :top-row-height (top-row-height geometry account-height)
     :market-bar-height (market-bar-height geometry)
     :market-bar-bottom (or (:market-bar-bottom geometry) (market-bar-height geometry))
     :panes-width (if (wide? geometry) left-of-ticket width)
     :grip-x (/ (if (wide? geometry) (- left-of-ticket book-width) left-of-ticket) 2)}))

(defn- table-rows
  [geometry height]
  (max 0 (quot (- height (text-height geometry :tabs-only) (text-height geometry :table-head))
               (text-height geometry :table-row))))

(defn- book-height
  [geometry {:keys [account-height] :as on-screen}]
  (if (wide? geometry)
    (let [{:keys [top-row-height market-bar-height]} (frame geometry on-screen)]
      (- top-row-height market-bar-height))
    account-height))

(defn- book-levels
  [geometry on-screen]
  (max 0 (quot (- (book-height geometry on-screen) 140) 50)))

(defn- account-text
  [geometry {:keys [account-height account-hidden?]}]
  (if account-hidden?
    "Tabs only"
    (str (table-rows geometry account-height) " rows")))

(defn- book-note
  [geometry width]
  (let [{:keys [most]} (book-limits geometry)]
    (cond
      (= book-default-px width) "Default"
      (= most width) "Chart is at its narrowest"
      (= book-min-px width) "Narrowest"
      (<= trades-beside-book-px width) "Book and trades together"
      (<= trades-beside-book-px most) (str "Trades joins at " trades-beside-book-px " px")
      :else "Order book width")))

(defn- account-note
  [geometry {:keys [account-height account-hidden?] :as on-screen}]
  (if (and (not account-hidden?)
           (= account-height (:most (account-limits geometry))))
    "Chart is at its shortest"
    (str (book-levels geometry on-screen) " book levels a side")))

(defn label
  "The two lines of text beside `line` while it moves."
  [geometry line {:keys [book-width] :as on-screen}]
  (let [book-text (str "Order book " book-width " px")]
    (case line
      :book {:title book-text :detail (book-note geometry book-width)}
      :account {:title (account-text geometry on-screen) :detail (account-note geometry on-screen)}
      {:title (str book-text " · " (account-text geometry on-screen))
       :detail (account-note geometry on-screen)})))

(defn guides
  "The sizes `line` catches on while it moves: `:book` ones `:size` px from the
  ticket, `:account` ones for a panel `:size` px tall."
  [geometry line {:keys [book-width account-height]}]
  (into []
        cat
        [(when (moves-book? geometry line)
           (for [[text size] [["Default" book-default-px]
                              ["Book + trades" trades-beside-book-px]]
                 :when (<= size (:most (book-limits geometry)))]
             {:line :book :text text :size size
              :active? (= size book-width)
              :over-chart? (< book-width size)}))
         (when (moves-account? line)
           (for [[text size] (cond-> [["Default" (account-default geometry)]]
                               (wide? geometry) (conj ["Tabs only" (text-height geometry :tabs-only)]))]
             {:line :account :text text :size size
              :active? (= size account-height)}))]))

(defn separator-values
  "The aria values of `line`."
  [geometry line on-screen]
  (if (= :book line)
    (let [{:keys [least most]} (book-limits geometry)]
      {:least least
       :most most
       :now (:book-width on-screen)
       :text (str (:book-width on-screen) " pixels")})
    (let [{:keys [least most]} (account-limits geometry)]
      {:least (if (wide? geometry) (text-height geometry :tabs-only) least)
       :most most
       :now (:account-height on-screen)
       :text (account-text geometry on-screen)})))

(defn- book-menu
  [geometry {:keys [book-width]}]
  (for [[id text width] [[:narrow "Narrow" book-min-px]
                         [:default "Default" book-default-px]
                         [:wide "Wide" book-wide-px]
                         [:book-and-trades "Book + trades" trades-beside-book-px]]
        :when (<= width (:most (book-limits geometry)))]
    {:id id
     :text text
     :detail (str width " px")
     :selected? (= width book-width)
     :patch (book-patch width)}))

(defn- account-menu
  [{:keys [height] :as geometry} {:keys [account-height account-hidden?]}]
  (let [most (:most (account-limits geometry))
        shown-items (->> [[:default "Default" (account-default geometry)]
                          [:half "Half" (fit-account geometry (/ height 2))]
                          [:tallest "Tallest" most]]
                         (map (fn [[id text size]]
                                {:id id
                                 :text text
                                 :detail (str (table-rows geometry size) " rows")
                                 :size size
                                 :patch (account-patch geometry size)})))
        selected-id (when-not account-hidden?
                      (:id (some #(when (= account-height (:size %)) %) shown-items)))]
    (cond->> (map #(-> %
                       (assoc :selected? (= selected-id (:id %)))
                       (dissoc :size))
                  shown-items)
      (wide? geometry)
      (cons {:id :tabs
             :text "Tabs only"
             :detail ""
             :selected? (true? account-hidden?)
             :patch {:account-hidden? true}}))))

(defn menu
  "The set sizes offered for `line`; each item's `:patch` is what it saves."
  [geometry line on-screen]
  (if (= :book line)
    {:title "Order book width"
     :items (vec (book-menu geometry on-screen))}
    {:title "Account panel height"
     :items (vec (account-menu geometry on-screen))}))

(defn summary
  "One line on the current sizes, for Trading Settings."
  [geometry panes]
  (if (and (measured? geometry) (wide? geometry))
    (let [{:keys [book-width] :as on-screen} (sizes geometry panes)]
      (str "Order book " book-width " px, account "
           (if (:account-hidden? on-screen) "tabs only" (account-text geometry on-screen))))
    (if (seq (normalize panes))
      "Changed on this device"
      "At their defaults")))

(defn grid-style
  "CSS variables that carry the saved sizes to the grid. Empty at the
  defaults."
  [{:keys [height] :as geometry} {:keys [book-width account-share]}]
  (cond-> {}
    book-width
    (assoc :--trade-book-width (str book-width "px"))

    account-share
    (assoc :--trade-account-want
           (if (and (measured? geometry)
                    (< height (+ (text-height geometry :chart-row-least) (account-default geometry))))
             (str (steps/round (* account-share height)) "px")
             (str (/ (steps/round (* account-share 10000)) 100) "%"))
           :--trade-account-panel-height "var(--trade-account-saved-height)")))
