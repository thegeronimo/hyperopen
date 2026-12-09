(ns hyperopen.account.history.position-reduce-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.account.history.actions :as history-actions]
            [hyperopen.account.history.position-reduce :as position-reduce]))

(deftest position-reduce-opens-and-submits-outcome-side-sell-order-test
  (let [row {:key "outcome-#10"
             :title "BTC above 78213 on May 4 at 2:00 AM?"
             :market-key "outcome:1"
             :raw-coin "+10"
             :side-coin "#10"
             :side-name "Yes"
             :side-index 0
             :type-label "Outcome"
             :size 17
             :mark-price 0.58793
             :entry-price 0.604
             :quote "USDH"}
        market {:key "outcome:1"
                :coin "#10"
                :market-type :outcome
                :asset-id 100000010
                :mark 0.58793
                :outcome-sides [{:side-index 0
                                 :side-name "Yes"
                                 :coin "#10"
                                 :asset-id 100000010
                                 :mark 0.58793}
                                {:side-index 1
                                 :side-name "No"
                                 :coin "#11"
                                 :asset-id 100000011
                                 :mark 0.41207}]}
        open-effects (history-actions/open-position-reduce-popover {:ui {:locale "en-US"}} row)
        opened-popover (get-in (first open-effects) [1 0 1])
        submit-popover (assoc opened-popover
                              :close-type :limit
                              :limit-price "0.59"
                              :size-percent-input "50")
        submit-effects (history-actions/submit-position-reduce-close
                        {:trading-settings {:confirm-close-position? false}
                         :positions-ui {:reduce-popover submit-popover}
                         :asset-selector {:market-by-key {"outcome:1" market}}})
        submitted-order (get-in submit-effects [1 1 :action :orders 0])]
    (is (= :effects/save-many
           (ffirst open-effects)))
    (is (true? (:open? opened-popover)))
    (is (= "outcome-#10" (:position-key opened-popover)))
    (is (= "#10" (:coin opened-popover)))
    (is (= :outcome (:market-type opened-popover)))
    (is (= "Yes" (:position-side-label opened-popover)))
    (is (= 17 (:position-size opened-popover)))
    (is (= "0.58793" (:mid-price opened-popover)))
    (is (= :effects/api-submit-order
           (first (second submit-effects))))
    (is (= 100000010 (:a submitted-order)))
    (is (= false (:b submitted-order)))
    (is (= false (:r submitted-order)))
    (is (= "8.5" (:s submitted-order)))
    (is (= "0.59" (:p submitted-order)))))

(deftest position-reduce-market-close-uses-orderbook-protection-price-for-short-test
  (let [row {:key "CFX"
             :position {:coin "CFX"
                        :szi "-526.0"
                        :entryPx "0.053943"
                        :positionValue "24.588396"
                        :unrealizedPnl "3.785622"
                        :returnOnEquity "0.6670930427"
                        :liquidationPx "0.5810973954"
                        :markPx 0.046731}
             :mark-price "0.046676"}
        popover (position-reduce/from-position-row row)
        result (position-reduce/prepare-submit
                {:asset-selector {:market-by-key {"perp:CFX"
                                                  {:coin "CFX"
                                                   :market-type :perp
                                                   :asset-id 21
                                                   :mark 0.046677
                                                   :szDecimals 0}}}
                 :orderbooks {"CFX" {:bids [{:px "0.046744" :sz "1500.0"}]
                                      :asks [{:px "0.046819" :sz "8078.0"}]}}}
                popover)
        submitted-order (get-in result [:request :action :orders 0])]
    (is (true? (:ok? result)))
    (is (= 21 (:a submitted-order)))
    (is (= true (:b submitted-order)))
    (is (= true (:r submitted-order)))
    (is (= "526" (:s submitted-order)))
    (is (= "Ioc" (get-in submitted-order [:t :limit :tif])))
    (is (= "0.049159" (:p submitted-order)))))

(deftest position-reduce-market-close-uses-mark-protection-price-without-target-orderbook-test
  (let [row {:key "CFX"
             :position {:coin "CFX"
                        :szi "-526.0"
                        :markPx 0.046731}
             :mark-price "0.046676"}
        popover (position-reduce/from-position-row row)
        result (position-reduce/prepare-submit
                {:asset-selector {:market-by-key {"perp:CFX"
                                                  {:coin "CFX"
                                                   :market-type :perp
                                                   :asset-id 21
                                                   :mark 0.046677
                                                   :szDecimals 0}}}
                 :orderbooks {"KAITO" {:bids [{:px "1.23" :sz "1"}]
                                        :asks [{:px "1.24" :sz "1"}]}}}
                popover)
        submitted-order (get-in result [:request :action :orders 0])]
    (is (true? (:ok? result)))
    (is (= 21 (:a submitted-order)))
    (is (= true (:b submitted-order)))
    (is (= true (:r submitted-order)))
    (is (= "526" (:s submitted-order)))
    (is (= "Ioc" (get-in submitted-order [:t :limit :tif])))
    (is (= "0.049067" (:p submitted-order)))))

(defn- btc-reduce-popover
  [locale]
  (assoc (position-reduce/from-position-row
          {:coin "BTC"
           :position {:coin "BTC" :szi "5" :entryPx "100" :markPx "100"}})
         :locale locale))

(def ^:private btc-reduce-state
  {:trading-settings {:confirm-close-position? false}
   :asset-selector {:market-by-key {"perp:BTC" {:coin "BTC"
                                                :market-type :perp
                                                :asset-id 0
                                                :szDecimals 3
                                                :mark "100"
                                                :markRaw "100"}}}})

(defn- submitted-size
  [popover]
  (get-in (position-reduce/prepare-submit btc-reduce-state popover)
          [:request :action :orders 0 :s]))

(deftest position-reduce-blank-or-unparseable-percent-refuses-to-submit-test
  (doseq [text ["" " " "\t" "abc" "50abc" "1.2.3"]]
    (let [popover (position-reduce/set-popover-field (btc-reduce-popover "en-US")
                                                     [:size-percent-input]
                                                     text)
          submit (position-reduce/prepare-submit btc-reduce-state popover)]
      (is (= 0 (position-reduce/configured-size-percent popover)) (pr-str text))
      (is (= {:is-ok false :display-message "Size must be greater than 0."}
             (position-reduce/validate-popover popover))
          (pr-str text))
      (is (false? (:ok? submit)) (pr-str text))
      (is (nil? (:request submit)) (pr-str text)))))

(deftest position-reduce-submit-action-shows-error-for-blank-percent-test
  (let [popover (position-reduce/set-popover-field (btc-reduce-popover "en-US")
                                                   [:size-percent-input]
                                                   "")
        effects (history-actions/submit-position-reduce-close
                 (-> btc-reduce-state
                     (assoc-in [:ui :locale] "en-US")
                     (assoc-in [:positions-ui :reduce-popover] popover)))]
    (is (= [[:effects/save [:positions-ui :reduce-popover]
             (assoc popover :error "Size must be greater than 0.")]]
           effects))))

(deftest position-reduce-full-close-needs-an-explicit-100-percent-test
  (let [popover (btc-reduce-popover "en-US")]
    (is (= "5" (submitted-size popover)))
    (is (= "5" (submitted-size (position-reduce/set-size-percent popover 100))))
    (is (= "5" (submitted-size (position-reduce/set-popover-field popover [:size-percent-input] "100"))))
    (is (= "2" (submitted-size (position-reduce/set-popover-field popover [:size-percent-input] "40"))))))

(deftest position-reduce-percent-reads-the-popover-locale-test
  (let [popover (position-reduce/set-popover-field (btc-reduce-popover "de-DE")
                                                   [:size-percent-input]
                                                   "50,5")]
    (is (= "50.5" (:size-percent-input popover)))
    (is (= 50.5 (position-reduce/configured-size-percent popover)))
    (is (= "2.525" (submitted-size popover)))))

(def ^:private spot-pair-sharing-the-perp-base
  {"spot:HYPE/USDC" {:key "spot:HYPE/USDC"
                     :coin "HYPE/USDC"
                     :base "HYPE"
                     :quote "USDC"
                     :market-type :spot
                     :asset-id 10107
                     :szDecimals 2
                     :mark 25}})

(deftest position-reduce-never-closes-a-perp-against-a-same-base-spot-pair-test
  (let [row {:key "HYPE"
             :position {:coin "HYPE"
                        :szi "10"
                        :entryPx "25"
                        :markPx 25}
             :mark-price "25"}
        popover (position-reduce/from-position-row row)
        missing-perp (position-reduce/prepare-submit
                      {:asset-selector {:market-by-key spot-pair-sharing-the-perp-base}}
                      popover)
        with-perp (position-reduce/prepare-submit
                   {:asset-selector {:market-by-key (assoc spot-pair-sharing-the-perp-base
                                                           "perp:HYPE" {:key "perp:HYPE"
                                                                        :coin "HYPE"
                                                                        :market-type :perp
                                                                        :asset-id 159
                                                                        :szDecimals 2
                                                                        :mark 25})}}
                   popover)]
    (is (false? (:ok? missing-perp)))
    (is (nil? (:request missing-perp)))
    (is (= {:a 159 :b false :r true}
           (select-keys (get-in with-perp [:request :action :orders 0]) [:a :b :r])))))

(deftest position-reduce-partial-close-sends-a-lot-truncated-size-test
  (let [submit (fn [szi percent sz-decimals mark]
                 (let [popover (assoc (position-reduce/from-position-row
                                       {:key "CFX"
                                        :position {:coin "CFX" :szi szi :markPx mark}
                                        :mark-price (str mark)})
                                      :size-percent-input percent)]
                   (position-reduce/prepare-submit
                    {:asset-selector {:market-by-key {"perp:CFX" {:coin "CFX"
                                                                  :market-type :perp
                                                                  :asset-id 21
                                                                  :mark mark
                                                                  :szDecimals sz-decimals}}}}
                    popover)))
        wire-size #(get-in % [:request :action :orders 0 :s])]
    (is (= "173" (wire-size (submit "-526.0" "33" 0 0.046677))))
    (is (= "0.23" (wire-size (submit "2.3" "10" 2 4.2))))
    (is (= "0.06172" (wire-size (submit "0.12345" "50" 5 90000))))
    (is (false? (:ok? (submit "0.00001" "1" 5 90000))))))
