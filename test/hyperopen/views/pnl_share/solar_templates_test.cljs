(ns hyperopen.views.pnl-share.solar-templates-test
  (:require [clojure.string :as str]
            [cljs.test :refer [deftest is testing]]
            [hyperopen.views.account-info.positions-vm :as positions-vm]
            [hyperopen.views.pnl-share.card-data :as card-data]
            [hyperopen.views.pnl-share.card-view :as card-view]
            [hyperopen.views.pnl-share.templates.solar-stage :as stage]
            [hyperopen.views.pnl-share.type :as type]))

(def ^:private solar-templates
  [:solar-courier :solar-eclipse])

(defn- position-row
  [overrides]
  {:type "oneWay"
   :dex (:dex overrides)
   :position (merge {:coin "NVDA"
                     :szi "5"
                     :entryPx "143.036"
                     :markPx "147.38"
                     :positionValue "736.9"
                     :unrealizedPnl "21.73"
                     :returnOnEquity "0.304"
                     :liquidationPx "120.4"
                     :marginUsed "71.5"
                     :leverage {:type "cross" :value 10}
                     :cumFunding {:allTime "0.82" :sinceOpen "0.82"}}
                    (dissoc overrides :dex))})

(defn- card
  ([overrides] (card overrides {}))
  ([overrides ctx]
   (card-data/position-card-data
    (positions-vm/position-row-vm (position-row overrides))
    (merge {:owner-address "0x1234567890abcdef1234567890abcdef12345678"
            :referral-code "sleepy"
            :site-origin "https://hyperopen.xyz"
            :now-ms 1787356320000
            :fills []}
           ctx))))

(defn- render
  ([template] (render template {} {}))
  ([template overrides] (render template overrides {}))
  ([template overrides ctx]
   (card-view/card-svg (card overrides (assoc ctx :template template)))))

(defn- nodes
  [tree]
  (filter vector? (tree-seq (some-fn vector? seq?) seq tree)))

(defn- strings
  [tree]
  (->> (tree-seq (some-fn vector? seq?) seq tree)
       (filter string?)
       vec))

(defn- by-role
  [tree role]
  (filter (fn [node]
            (and (map? (second node))
                 (= role (:data-role (second node)))))
          (nodes tree)))

(defn- text-node
  [tree content]
  (first (filter (fn [node]
                   (and (= :text (first node))
                        (= content (last node))))
                 (nodes tree))))

(defn- image-hrefs
  [tree]
  (->> (nodes tree)
       (filter #(= :image (first %)))
       (map (comp :href second))
       vec))

(deftest solar-cards-are-standalone-1080-svgs-in-the-design-grid
  (doseq [template solar-templates]
    (let [tree (render template)
          attrs (second tree)]
      (is (= :svg (first tree)))
      (is (= 1080 (:width attrs)))
      (is (= 608 (:height attrs)))
      (is (= (name template) (:data-template attrs))
          "the exporter picks the card's fonts from this attribute")
      (is (= "pnl-share-card-svg" (:data-role attrs))))))

(deftest a-profit-reads-as-a-profit-on-both-cards
  (doseq [template solar-templates]
    (let [texts (strings (render template))]
      (is (some #{"NVDA"} texts))
      (is (some #{"LONG 10×"} texts) "leverage uses a true multiplication sign")
      (is (some #{"+30.4%"} texts))
      (is (some #{"UNREALIZED PROFIT"} texts))
      (is (some #{"$143.036"} texts))
      (is (some #{"$147.38"} texts))
      (is (some #{"hyperopen.xyz"} texts)))))

(deftest a-loss-swaps-the-plate-the-wording-and-the-sign
  (doseq [template solar-templates]
    (let [tree (render template {:unrealizedPnl "-21.73" :returnOnEquity "-0.304"})
          texts (strings tree)]
      (is (some #{"−30.4%"} texts) "a loss is set with a true minus sign")
      (is (some #{"UNREALIZED LOSS"} texts))
      (is (= [(str "/share-cards/" (name template) "-loss.webp")] (image-hrefs tree))))))

(deftest a-profitable-short-keeps-the-profit-plate
  (doseq [template solar-templates]
    (let [tree (render template {:szi "-5"})
          texts (strings tree)]
      (is (some #{"SHORT 10×"} texts))
      (is (some #{"UNREALIZED PROFIT"} texts))
      (is (= [(str "/share-cards/" (name template) "-profit.webp")] (image-hrefs tree))))))

(deftest the-courier-patch-names-the-outcome
  (is (some #{"PRINTED"} (strings (render :solar-courier))))
  (let [loss (render :solar-courier {:unrealizedPnl "-21.73" :returnOnEquity "-0.304"})]
    (is (some #{"CERTIFIED L"} (strings loss)))
    (is (not (some #{"PRINTED"} (strings loss)))))
  (is (empty? (by-role (render :solar-eclipse) "pnl-share-patch"))
      "the eclipse card has no jacket to patch"))

(deftest a-return-that-rounds-to-zero-is-neither-a-win-nor-a-loss
  (doseq [template solar-templates
          roe ["0.0004" "-0.0004" "0"]]
    (let [tree (render template {:unrealizedPnl "0.01" :returnOnEquity roe})
          texts (strings tree)
          art (first (by-role tree "pnl-share-art"))]
      (is (some #{"0.0%"} texts) "no sign on a return that prints as zero")
      (is (some #{"UNREALIZED P&L"} texts))
      (is (not (some #{"UNREALIZED PROFIT" "UNREALIZED LOSS" "PRINTED" "CERTIFIED L"} texts)))
      (is (= stage/neutral-filter (:filter (second art)))
          "the plate and logo are desaturated")
      (is (some #(= :feColorMatrix (first %)) (nodes tree))))))

(deftest the-venue-chip-appears-only-for-a-named-dex
  (doseq [template solar-templates]
    (is (empty? (by-role (render template) "pnl-share-venue")))
    (let [tree (render template {:coin "xyz:NVDA" :dex "xyz"})]
      (is (seq (by-role tree "pnl-share-venue")))
      (is (some #{"xyz"} (strings tree)))
      (is (some #{"NVDA"} (strings tree)) "the ticker drops the venue prefix"))))

(deftest an-untouched-solar-card-is-the-full-size-illustration
  (doseq [template solar-templates]
    (let [tree (render template)
          base (first (by-role tree "pnl-share-solar-base"))
          texts (strings tree)]
      (is (empty? (by-role tree "pnl-share-detail-strip")))
      (is (= "scale(1)" (:transform (second base))))
      (is (not (some #{"FUNDING" "AS OF" "REFERRAL"} texts))
          "funding is off by default here, and the timestamp never summons the strip"))))

(deftest ticking-a-field-shrinks-the-card-and-opens-the-detail-strip
  (doseq [template solar-templates]
    (let [tree (render template {} {:options {:show-pnl? true}})
          base (first (by-role tree "pnl-share-solar-base"))
          texts (strings tree)]
      (is (= 1 (count (by-role tree "pnl-share-detail-strip"))))
      (is (= "translate(144 0) scale(0.82)" (:transform (second base))))
      (is (some #{"DOLLAR P&L"} texts))
      (is (some #{"+$21.73"} texts))
      (is (some #{"AS OF"} texts) "the timestamp rides along once the strip exists")
      (is (some #{"hyperopen.xyz/join/sleepy"} texts))
      (is (not (some #{"FUNDING" "POSITION SIZE" "WALLET"} texts))))))

(deftest the-detail-strip-fills-in-the-designers-order
  (let [data (card {} {:template :solar-courier
                       :options {:show-funding? true :show-size? true
                                 :show-handle? true :show-pnl? true}})]
    (is (= ["FUNDING" "POSITION SIZE" "WALLET" "DOLLAR P&L" "AS OF" "REFERRAL"]
           (mapv first (stage/detail-entries data)))))
  (testing "a wallet with no referral code gets no referral cell"
    (let [data (card {} {:template :solar-eclipse :referral-code nil
                         :options {:show-size? true}})]
      (is (= ["POSITION SIZE" "AS OF"] (mapv first (stage/detail-entries data)))))))

(deftest hiding-prices-removes-the-price-row
  (doseq [template solar-templates]
    (let [tree (render template {} {:options {:show-prices? false}})]
      (is (empty? (by-role tree "pnl-share-prices")))
      (is (not (some #{"ENTRY" "MARK"} (strings tree)))))))

(deftest held-is-absent-rather-than-invented
  (doseq [template solar-templates]
    (is (not (some #(str/starts-with? % "HELD") (strings (render template))))
        "no opening fill is loaded, so the card has no honest held time"))
  (let [opened (- 1787356320000 (* 30 3600000))
        fills [{:coin "NVDA" :time opened :startPosition "0" :dir "Open Long"}]]
    (doseq [template solar-templates]
      (is (some #{"HELD 1d 06h"} (strings (render template {} {:fills fills})))))))

(defn- within-two-percent?
  [expected actual]
  (<= (js/Math.abs (- actual expected)) (* 0.02 expected)))

(deftest a-long-ticker-shrinks-to-its-box-and-is-never-cut
  (doseq [[template proof-size] [[:solar-courier 179.98]
                                 [:solar-eclipse 71.74]]]
    (let [tree (render template {:coin "FARTCOIN"})
          attrs (second (text-node tree "FARTCOIN"))]
      (is (some? attrs) "the whole ticker is still on the card")
      (is (within-two-percent? proof-size (:font-size attrs))
          "matches the size the designer's browser proof measured")
      (is (<= (:font-size attrs) proof-size) "and never errs on the large side")
      (is (nil? (:textLength attrs))))))

(deftest fitted-sizes-reproduce-the-designers-browser-proof
  (doseq [[font text spec proof-size]
          [[:barlow-black "1000PEPE-PERP" {:base 248 :min 72 :max-width 655 :tracking -3} 112.99]
           [:barlow-black "+1,234.5%" {:base 235 :min 88 :max-width 666 :tracking -4.2} 172.26]
           [:barlow-black "kPEPE" {:base 248 :min 72 :max-width 655 :tracking -3} 248]
           [:grotesk-bold "1000PEPE-PERP" {:base 127 :min 36 :max-width 328 :tracking -2.4} 43.73]
           [:grotesk-bold "+1,234.5%" {:base 251 :min 106 :max-width 821 :tracking -8} 169.61]]]
    (let [{:keys [size compress?]} (type/fit font text spec)]
      (is (false? compress?) text)
      (is (within-two-percent? proof-size size) (str text " fitted at " size)))))

(deftest the-printed-sign-and-the-artwork-never-disagree
  (doseq [template solar-templates]
    (let [tree (render template {:unrealizedPnl "0.00" :returnOnEquity "-0.003"})
          texts (strings tree)]
      (is (some #{"−0.3%"} texts))
      (is (some #{"UNREALIZED LOSS"} texts))
      (is (= [(str "/share-cards/" (name template) "-loss.webp")] (image-hrefs tree))))))

(deftest a-run-that-overflows-at-its-floor-is-squeezed-not-truncated
  (let [ticker "1000PEPE-PERPETUAL-LONGNAME"
        attrs (second (text-node (render :solar-eclipse {:coin ticker}) ticker))]
    (is (= 36 (:font-size attrs)))
    (is (= 328 (:textLength attrs)))
    (is (= "spacingAndGlyphs" (:lengthAdjust attrs)))))

(deftest fitting-is-pure-arithmetic-over-the-shipped-advances
  (is (= 0 (type/text-width :barlow-black "" 100)))
  (is (= {:size 248 :compress? false}
         (type/fit :barlow-black "NVDA" {:base 248 :min 72 :max-width 655 :tracking -3})))
  (testing "tracking counts once per gap"
    (is (= (+ (type/text-width :grotesk-bold "AB" 50) 10)
           (type/text-width :grotesk-bold "AB" 50 10)))))
