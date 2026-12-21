(ns hyperopen.asset-selector.query
  (:require [clojure.string :as str]
            [hyperopen.asset-selector.list-metrics :as list-metrics]
            [hyperopen.asset-selector.markets :as markets]
            [hyperopen.asset-selector.outcome-listing :as outcome-listing]
            [hyperopen.asset-selector.outcome-subscriptions :as outcome-subscriptions]
            [hyperopen.asset-selector.settings :as settings]
            [hyperopen.platform :as platform]
            [hyperopen.utils.formatting :as fmt]))

(def ^:private asset-list-default-render-limit
  list-metrics/default-render-limit)

(def ^:private asset-list-row-height-px
  list-metrics/row-height-px)

(def ^:private asset-list-viewport-height-px
  list-metrics/viewport-height-px)

(def default-overscan-rows
  12)

(defn- parse-cache-order [value]
  (let [parsed (cond
                 (number? value) value
                 (string? value) (js/parseInt value 10)
                 :else js/NaN)]
    (when (and (number? parsed)
               (not (js/isNaN parsed)))
      (js/Math.floor parsed))))

(defn- safe-sort-number [value]
  (let [n (fmt/safe-number value)]
    (if (js/isNaN n) 0 n)))

(defn- sort-token [value]
  (str/lower-case (or (some-> value str str/trim) "")))

(defn- market-title-token
  [asset]
  (sort-token (or (:title asset)
                  (:display-symbol asset)
                  (:symbol asset))))

(defn- market-primary-sort-rank [sort-key asset]
  (case sort-key
    :name (market-title-token asset)
    :price (max (safe-sort-number (:mark asset))
                (safe-sort-number (:highest-option-mark asset)))
    :volume (safe-sort-number (:volume24h asset))
    :change (safe-sort-number (:change24hPct asset))
    :openInterest (safe-sort-number (:openInterest asset))
    :funding (safe-sort-number (:fundingRate asset))
    (safe-sort-number (:volume24h asset))))

(defn- market-fallback-sort-rank [asset]
  [(or (parse-cache-order (:cache-order asset))
       js/Number.MAX_SAFE_INTEGER)
   (market-title-token asset)
   (sort-token (:coin asset))
   (sort-token (:key asset))])

(defn- compare-markets [sort-key sort-direction a b]
  (let [primary-cmp (compare (market-primary-sort-rank sort-key a)
                             (market-primary-sort-rank sort-key b))
        directional-primary (if (= :desc sort-direction)
                              (- primary-cmp)
                              primary-cmp)]
    (if (zero? directional-primary)
      (compare (market-fallback-sort-rank a)
               (market-fallback-sort-rank b))
      directional-primary)))

(def company-search-aliases
  "Company names people type, by the ticker the feed carries. \"nvidia\" finds
   NVDA perps and the outcome markets priced against them."
  {"NVDA" "nvidia" "TSLA" "tesla" "AAPL" "apple" "MSFT" "microsoft"
   "GOOGL" "google alphabet" "GOOG" "google alphabet" "AMZN" "amazon"
   "META" "meta facebook" "NFLX" "netflix" "AMD" "advanced micro devices"
   "INTC" "intel" "COIN" "coinbase" "MSTR" "microstrategy strategy"
   "HOOD" "robinhood" "PLTR" "palantir" "ORCL" "oracle" "CRCL" "circle"
   "SPCX" "spacex space exploration" "OPENAI" "openai" "ANTHROPIC" "anthropic"
   "GOLD" "gold" "SILVER" "silver" "CL" "crude oil" "SP500" "s&p 500 sp500"})

(defn- ticker-token
  [value]
  (some-> value str (str/split #":") last str/upper-case not-empty))

(defn- company-names
  "Company names for every ticker the asset is priced against."
  [asset]
  (->> [(:outcome-subject asset) (:underlying asset) (:base asset) (:symbol asset)]
       (keep ticker-token)
       (keep company-search-aliases)
       (str/join " ")
       str/lower-case))

(defn matches-search?
  [asset search-term strict?]
  (let [query (str/lower-case (or search-term ""))
        symbol (str/lower-case (or (:symbol asset) ""))
        title (str/lower-case (or (:title asset) ""))
        display-symbol (str/lower-case (or (:display-symbol asset) ""))
        keywords (map str/lower-case (:search-keywords asset))
        coin (str/lower-case (or (:coin asset) ""))
        base (str/lower-case (or (:base asset) ""))
        underlying (str/lower-case (or (:underlying asset) ""))
        outcome-summary (str/lower-case (or (:outcome-summary asset) ""))
        option-labels (->> (:question-options asset)
                           (keep :label)
                           (str/join " ")
                           str/lower-case)
        descriptor (str/lower-case (or (:descriptor asset) ""))
        company (company-names asset)]
    (if strict?
      (or (str/starts-with? symbol query)
          (str/starts-with? title query)
          (str/starts-with? display-symbol query)
          (some #(str/starts-with? % query) keywords)
          (str/starts-with? coin query)
          (str/starts-with? base query)
          (str/starts-with? underlying query)
          (str/starts-with? outcome-summary query)
          (str/starts-with? option-labels query)
          (str/starts-with? descriptor query)
          (str/starts-with? company query))
      (or (str/includes? symbol query)
          (str/includes? title query)
          (str/includes? display-symbol query)
          (some #(str/includes? % query) keywords)
          (str/includes? coin query)
          (str/includes? base query)
          (str/includes? underlying query)
          (str/includes? outcome-summary query)
          (str/includes? option-labels query)
          (str/includes? descriptor query)
          (str/includes? company query)))))

(defn- hip3-tab-eligible?
  [asset strict?]
  (if strict?
    (if (contains? asset :hip3-eligible?)
      (true? (:hip3-eligible? asset))
      true)
    true))

(defn- perps-tab-eligible?
  [asset strict?]
  (if strict?
    (or (not (:hip3? asset))
        (hip3-tab-eligible? asset strict?))
    true))

(defn tab-match? [asset active-tab strict?]
  (case active-tab
    :all true
    :perps (and (= :perp (:market-type asset))
                (perps-tab-eligible? asset strict?))
    :spot (= :spot (:market-type asset))
    :outcome (= :outcome (:market-type asset))
    (:outcome-crypto :outcome-15m :outcome-1d)
    (and (= :outcome (:market-type asset))
         (= :crypto (:outcome-category asset)))
    :outcome-sports (and (= :outcome (:market-type asset))
                         (= :sports (:outcome-category asset)))
    :outcome-stocks (and (= :outcome (:market-type asset))
                         (= :stocks (:outcome-category asset)))
    :outcome-economics (and (= :outcome (:market-type asset))
                            (= :economics (:outcome-category asset)))
    :outcome-companies (and (= :outcome (:market-type asset))
                            (= :companies (:outcome-category asset)))
    :crypto (and (= :perp (:market-type asset)) (= :crypto (:category asset)))
    :tradfi (and (= :perp (:market-type asset)) (= :tradfi (:category asset)))
    (:tradfi-stocks :tradfi-indices :tradfi-commodities :tradfi-preipo :tradfi-fx :tradfi-rates)
    (and (= :perp (:market-type asset))
         (= :tradfi (:category asset))
         (= (get settings/tradfi-tab->asset-class active-tab)
            (:asset-class asset)))
    :hip3 (and (= :perp (:market-type asset))
               (:hip3? asset)
               (hip3-tab-eligible? asset strict?))
    true))

(defn filter-and-sort-assets
  [assets search-term sort-key sort-direction favorites favorites-only? strict? active-tab]
  (let [filtered-assets (->> assets
                             (filter #(tab-match? % active-tab strict?))
                             (filter (fn [asset]
                                       (if favorites-only?
                                         (contains? favorites (:key asset))
                                         true)))
                             (filter (fn [asset]
                                       (if (and search-term (not (str/blank? search-term)))
                                         (matches-search? asset search-term strict?)
                                         true))))
        comparator (fn [a b]
                     (neg? (compare-markets sort-key sort-direction a b)))]
    (vec (sort comparator filtered-assets))))

(defn normalize-render-limit
  [render-limit total]
  (let [candidate (parse-cache-order render-limit)
        default-limit (min total asset-list-default-render-limit)]
    (if (and (number? candidate)
             (not (js/isNaN candidate)))
      (-> candidate
          (max 1)
          (min total))
      default-limit)))

(defn normalize-scroll-top [scroll-top]
  (max 0 (or (parse-cache-order scroll-top) 0)))

(defn virtual-window
  ([limit scroll-top]
   (virtual-window limit scroll-top default-overscan-rows))
  ([limit scroll-top overscan-rows]
   (let [overscan-rows* (let [candidate (parse-cache-order overscan-rows)]
                          (if (number? candidate)
                            (max 0 candidate)
                            default-overscan-rows))
         rows-in-view (-> (/ asset-list-viewport-height-px asset-list-row-height-px)
                          js/Math.ceil
                          int)
         window-size (+ rows-in-view (* 2 overscan-rows*))
         first-visible-row (-> (/ scroll-top asset-list-row-height-px)
                               js/Math.floor
                               int)
         start-index (-> first-visible-row
                         (- overscan-rows*)
                         (max 0)
                         (min limit))
         end-index (-> (+ start-index window-size)
                       (min limit)
                       (max start-index))
         top-spacer-px (* start-index asset-list-row-height-px)
         bottom-spacer-px (* (- limit end-index) asset-list-row-height-px)]
     {:start-index start-index
      :end-index end-index
      :top-spacer-px top-spacer-px
      :bottom-spacer-px bottom-spacer-px})))

(defn selector-visible-market-coins
  [state]
  (let [selector-state (:asset-selector state)
        now-ms (platform/now-ms)
        eligible? (fn [coin]
                    (or (not (and (string? coin) (.startsWith coin "#")))
                        (outcome-subscriptions/outcome-coin-subscription-eligible?
                         (markets/resolve-or-infer-market-by-coin
                          (get selector-state :market-by-key {})
                          coin)
                         coin
                         now-ms)))]
    (if-not (= :asset-selector (:visible-dropdown selector-state))
      #{}
      (let [markets (get selector-state :markets [])
            processed-assets (filter-and-sort-assets
                              markets
                              (:search-term selector-state "")
                              (:sort-by selector-state :volume)
                              (:sort-direction selector-state :desc)
                              (:favorites selector-state #{})
                              (:favorites-only? selector-state false)
                              (:strict? selector-state false)
                              (:active-tab selector-state :all))
            total (count processed-assets)]
        (cond
          (zero? total)
          #{}

          (contains? settings/outcome-tab-set (:active-tab selector-state))
          (let [opts (outcome-listing/listing-opts state)]
            (->> (outcome-listing/visible-coins
                  (outcome-listing/sections processed-assets (.now js/Date) opts)
                  (:visible-keys opts))
                 (filter eligible?)
                 (into #{})))

          :else
          (let [limit (normalize-render-limit (:render-limit selector-state) total)
                scroll-top (normalize-scroll-top (:scroll-top selector-state))
                {:keys [start-index end-index]} (virtual-window limit scroll-top)]
            (->> (subvec processed-assets start-index end-index)
                 (keep (fn [market]
                         (let [coin (:coin market)]
                           (when (and coin
                                      (outcome-subscriptions/outcome-coin-subscription-eligible? market coin now-ms))
                             coin))))
                 set)))))))

(def outcome-top-of-book-limit
  "Most `bbo` subscriptions held at once: the open event's answers first,
   then the list rows on screen."
  60)

(defn- side-zero-coin
  [sides]
  (:coin (or (some #(when (= 0 (:side-index %)) %) sides)
             (first sides))))

(defn- outcome-catalog-side-coins
  "Every side coin of the loaded catalog's outcome markets. The venue closes
   the socket on a subscription to a coin it does not list, so only these
   (and only once the full catalog has loaded) are ever subscribed."
  [state]
  (if-not (= :full (get-in state [:asset-selector :phase]))
    #{}
    (into #{}
          (comp (filter #(= :outcome (:market-type %)))
                (mapcat (fn [market]
                          (concat (:outcome-sides market)
                                  (mapcat :sides (:question-options market)))))
                (keep :coin))
          (vals (get-in state [:asset-selector :market-by-key])))))

(defn- active-event-side-coins
  "Side-0 coin of every answer of the event open in the ticket (one book
   serves both sides of a contract)."
  [state now-ms]
  (let [market (:active-market state)]
    (when (= :outcome (:market-type market))
      (if (seq (:question-options market))
        (keep (fn [option]
                (let [coin (side-zero-coin (:sides option))]
                  (when (and coin
                             (outcome-subscriptions/outcome-coin-subscription-eligible? market coin now-ms))
                    coin)))
              (:question-options market))
        (let [coin (side-zero-coin (:outcome-sides market))]
          (when (and coin
                     (outcome-subscriptions/outcome-coin-subscription-eligible? market coin now-ms))
            [coin]))))))

(defn outcome-top-of-book-coins
  "Outcome side coins whose best bid/ask should stream (`bbo`): every answer
   of the event open in the ticket, then the selector's visible outcome rows
   (side 0 only), restricted to the loaded catalog and capped at
   `outcome-top-of-book-limit`. Pure; ordered, distinct."
  [state]
  (let [now-ms (platform/now-ms)
        catalog (outcome-catalog-side-coins state)
        listed (->> (selector-visible-market-coins state)
                    (filter catalog)
                    sort)]
    (->> (concat (active-event-side-coins state now-ms) listed)
         (filter catalog)
         distinct
         (take outcome-top-of-book-limit)
         vec)))

(defn expired-outcome-subscription-markets
  [state now-ms]
  (->> (get-in state [:asset-selector :markets])
       (filter (fn [market]
                 (and (= :outcome (:market-type market))
                      (or (not (outcome-subscriptions/outcome-subscription-eligible? market now-ms))
                          (some (fn [option]
                                  (let [coin (side-zero-coin (:sides option))]
                                    (not (outcome-subscriptions/outcome-coin-subscription-eligible?
                                          market coin now-ms))))
                                (:question-options market))))))
       vec))

(defn next-outcome-subscription-deadline-ms
  [state now-ms]
  (let [deadline-for (fn [market]
                       (concat [(outcome-subscriptions/outcome-subscription-deadline-ms market now-ms)]
                               (map #(outcome-subscriptions/outcome-option-subscription-deadline-ms market % now-ms)
                                    (:question-options market))))
        deadlines (->> (get-in state [:asset-selector :markets])
                       (filter #(= :outcome (:market-type %)))
                       (mapcat deadline-for)
                       (keep identity)
                       seq)]
    (when deadlines
      (apply min deadlines))))
