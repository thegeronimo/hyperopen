(ns hyperopen.account.history.position-tpsl-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.account.history.position-tpsl :as position-tpsl]
            [hyperopen.account.history.position-tpsl-policy :as position-tpsl-policy]
            [hyperopen.account.history.position-tpsl-state :as position-tpsl-state]
            [hyperopen.views.account-info.test-support.fixtures :as fixtures]))

(deftest from-position-row-derives-modal-context-test
  (let [long-modal (position-tpsl/from-position-row
                    (fixtures/sample-position-row "xyz:NVDA" 10 "0.500"))
        short-modal (position-tpsl/from-position-row
                     (fixtures/sample-position-row "xyz:NVDA" 10 "-0.750"))]
    (is (true? (:open? long-modal)))
    (is (= :long (:position-side long-modal)))
    (is (= 0.5 (:position-size long-modal)))
    (is (= "0.5" (:size-input long-modal)))
    (is (= "100" (:size-percent-input long-modal)))
    (is (= 10 (:entry-price long-modal)))
    (is (= 10 (:mark-price long-modal)))
    (is (= 12 (:margin-used long-modal)))
    (is (= 10 (:leverage long-modal)))
    (is (= :usd (position-tpsl/tp-gain-mode long-modal)))
    (is (= :usd (position-tpsl/sl-loss-mode long-modal)))
    (is (= :short (:position-side short-modal)))
    (is (= 0.75 (:position-size short-modal)))
    (is (= "0.75" (:size-input short-modal)))
    (is (= "100" (:size-percent-input short-modal)))))

(deftest validate-modal-covers-core-position-constraints-test
  (let [modal (position-tpsl/from-position-row
               (fixtures/sample-position-row "xyz:NVDA" 10 "0.500"))]
    (is (= {:is-ok false :display-message "Place Order"}
           (position-tpsl/validate-modal modal)))
    (is (= {:is-ok false :display-message "Take Profit Price Too Low"}
           (position-tpsl/validate-modal (assoc modal :tp-price "9"))))
    (is (= {:is-ok true :display-message "Place TP Order"}
           (position-tpsl/validate-modal (assoc modal :tp-price "11"))))
    (is (= {:is-ok false :display-message "Stop Loss Price Too High"}
           (position-tpsl/validate-modal (assoc modal :sl-price "12"))))
    (is (= {:is-ok false :display-message "Reduce Too Large"}
           (position-tpsl/validate-modal (-> modal
                                             (assoc :tp-price "11"
                                                    :configure-amount? true
                                                    :size-input "0.6")))))))

(deftest validate-modal-limit-price-branches-test
  (let [modal (-> (position-tpsl/from-position-row
                   (fixtures/sample-position-row "xyz:NVDA" 10 "0.500"))
                  (assoc :tp-price "11"
                         :sl-price "9"
                         :limit-price? true))]
    (testing "limit prices are required when limit mode is on"
      (is (= {:is-ok false :display-message "Limit Price Must Be Set"}
             (position-tpsl/validate-modal modal))))
    (testing "long-side TP/SL limit constraints"
      (is (= {:is-ok false :display-message "Take Profit Limit Price Too High"}
             (position-tpsl/validate-modal (assoc modal :tp-limit "11.1" :sl-limit "9.1"))))
      (is (= {:is-ok false :display-message "Stop Loss Limit Price Too Low"}
             (position-tpsl/validate-modal (assoc modal :tp-limit "10.9" :sl-limit "8.9"))))
      (is (= {:is-ok true :display-message "Place TP/SL Orders"}
             (position-tpsl/validate-modal (assoc modal :tp-limit "10.9" :sl-limit "9.1")))))))

(deftest prepare-submit-builds-request-and-fails-closed-for-missing-market-test
  (let [modal (-> (position-tpsl/from-position-row
                   (fixtures/sample-position-row "xyz:NVDA" 10 "0.500"))
                  (assoc :tp-price "11"))
        state {:asset-selector {:market-by-key {"perp:xyz:NVDA"
                                                {:coin "xyz:NVDA"
                                                 :market-type :perp
                                                 :asset-id 123}}}}
        success (position-tpsl/prepare-submit state modal)
        missing-market (position-tpsl/prepare-submit {:asset-selector {:market-by-key {}}} modal)]
    (is (true? (:ok? success)))
    (is (= "order"
           (get-in success [:request :action :type])))
    (is (= "positionTpsl"
           (get-in success [:request :action :grouping])))
    (is (= "tp"
           (get-in success [:request :action :orders 0 :t :trigger :tpsl])))
    (is (= {:ok? false
            :display-message "Select an asset and ensure market data is loaded."}
           missing-market))))

(deftest prepare-submit-canonicalizes-trigger-prices-to-exchange-precision-test
  (let [modal (-> (position-tpsl/from-position-row
                   (fixtures/sample-position-row "MON" 10 "-965"))
                  (assoc :tp-price "0.01969873"))
        state {:asset-selector {:market-by-key {"perp:MON"
                                                {:coin "MON"
                                                 :market-type :perp
                                                 :szDecimals 0
                                                 :asset-id 215}}}}
        success (position-tpsl/prepare-submit state modal)]
    (is (true? (:ok? success)))
    (is (= "0.019698"
           (get-in success [:request :action :orders 0 :p])))
    (is (= "0.019698"
           (get-in success [:request :action :orders 0 :t :trigger :triggerPx])))))

(deftest gain-and-loss-estimates-use-active-size-test
  (let [modal (-> (position-tpsl/from-position-row
                   (fixtures/sample-position-row "xyz:NVDA" 10 "0.500"))
                  (assoc :configure-amount? true
                         :size-input "0.25"
                         :tp-price "12"
                         :sl-price "9"))]
    (is (= 0.5 (position-tpsl/estimated-gain-usd modal)))
    (is (= 0.25 (position-tpsl/estimated-loss-usd modal)))))

(deftest gain-and-loss-percent-estimates-use-margin-basis-test
  (let [base-modal (-> (position-tpsl/from-position-row
                        (fixtures/sample-position-row "xyz:NVDA" 10 "0.500"))
                       (assoc :tp-price "12"
                              :sl-price "9"))
        configured-size-modal (assoc base-modal :configure-amount? true :size-input "0.25")
        gain-pct (position-tpsl/estimated-gain-percent base-modal)
        configured-gain-pct (position-tpsl/estimated-gain-percent configured-size-modal)
        loss-pct (position-tpsl/estimated-loss-percent base-modal)]
    (is (< (js/Math.abs (- gain-pct 8.333333333333334)) 0.000001))
    (is (< (js/Math.abs (- configured-gain-pct gain-pct)) 0.000001))
    (is (< (js/Math.abs (- loss-pct 4.166666666666667)) 0.000001))))

(deftest set-modal-field-accepts-gain-and-loss-inputs-test
  (let [long-modal (position-tpsl/from-position-row
                    (fixtures/sample-position-row "xyz:NVDA" 10 "0.500"))
        short-modal (position-tpsl/from-position-row
                     (fixtures/sample-position-row "xyz:NVDA" 10 "-0.500"))
        tp-from-gain (position-tpsl/set-modal-field long-modal [:tp-gain] "1")
        sl-from-loss (position-tpsl/set-modal-field long-modal [:sl-loss] "1")
        short-tp-from-gain (position-tpsl/set-modal-field short-modal [:tp-gain] "1")
        short-sl-from-loss (position-tpsl/set-modal-field short-modal [:sl-loss] "1")
        configured-size-modal (assoc long-modal :configure-amount? true :size-input "0.25")
        configured-tp-from-gain (position-tpsl/set-modal-field configured-size-modal [:tp-gain] "1")
        cleared-tp (position-tpsl/set-modal-field (assoc long-modal :tp-price "12") [:tp-gain] "")
        invalid-sl (position-tpsl/set-modal-field (assoc long-modal :sl-price "8") [:sl-loss] "invalid")
        cleared-error (position-tpsl/set-modal-field (assoc long-modal :error "old") [:tp-gain] "1")]
    (is (= "12" (:tp-price tp-from-gain)))
    (is (= "8" (:sl-price sl-from-loss)))
    (is (= "8" (:tp-price short-tp-from-gain)))
    (is (= "12" (:sl-price short-sl-from-loss)))
    (is (= "14" (:tp-price configured-tp-from-gain)))
    (is (= "" (:tp-price cleared-tp)))
    (is (= "" (:sl-price invalid-sl)))
    (is (nil? (:error cleared-error)))))

(deftest set-modal-field-syncs-configure-size-amount-and-percent-test
  (let [base-modal (-> (position-tpsl/from-position-row
                        (fixtures/sample-position-row "xyz:NVDA" 10 "0.500"))
                       (assoc :configure-amount? true))
        from-size (position-tpsl/set-modal-field base-modal [:size-input] "0.25")
        from-percent (position-tpsl/set-modal-field base-modal [:size-percent-input] "40")
        over-max-percent (position-tpsl/set-modal-field base-modal [:size-percent-input] "140")
        blank-percent (position-tpsl/set-modal-field base-modal [:size-percent-input] "")
        reset-unconfigured (position-tpsl/set-configure-amount
                            (assoc from-percent :configure-amount? true)
                            false)]
    (is (= "50" (:size-percent-input from-size)))
    (is (= 50 (position-tpsl/configured-size-percent from-size)))
    (is (= "0.2" (:size-input from-percent)))
    (is (= "40" (:size-percent-input from-percent)))
    (is (= 40 (position-tpsl/configured-size-percent from-percent)))
    (is (= "100" (:size-percent-input over-max-percent)))
    (is (= "0.5" (:size-input over-max-percent)))
    (is (= "" (:size-percent-input blank-percent)))
    (is (= "" (:size-input blank-percent)))
    (is (= "0.5" (:size-input reset-unconfigured)))
    (is (= "100" (:size-percent-input reset-unconfigured)))))

(deftest set-modal-field-size-changes-preserve-usd-pnl-targets-test
  (let [base-modal (-> (position-tpsl/from-position-row
                        (fixtures/sample-position-row "xyz:NVDA" 10 "0.500"))
                       (assoc :configure-amount? true)
                       (position-tpsl/set-modal-field [:tp-gain] "1")
                       (position-tpsl/set-modal-field [:sl-loss] "0.5"))
        resized-modal (position-tpsl/set-modal-field base-modal [:size-percent-input] "50")
        base-gain-percent (position-tpsl/estimated-gain-percent base-modal)
        resized-gain-percent (position-tpsl/estimated-gain-percent resized-modal)]
    (is (= "0.25" (:size-input resized-modal)))
    (is (= "50" (:size-percent-input resized-modal)))
    (is (= "14" (:tp-price resized-modal)))
    (is (= "8" (:sl-price resized-modal)))
    (is (< (js/Math.abs (- (position-tpsl/estimated-gain-usd resized-modal) 1)) 0.000001))
    (is (< (js/Math.abs (- (position-tpsl/estimated-loss-usd resized-modal) 0.5)) 0.000001))
    (is (> resized-gain-percent base-gain-percent))))

(deftest set-modal-field-size-changes-preserve-percent-pnl-targets-test
  (let [base-modal (-> (position-tpsl/from-position-row
                        (fixtures/sample-position-row "xyz:NVDA" 10 "0.500"))
                       (assoc :configure-amount? true)
                       (position-tpsl/set-modal-field [:tp-gain-mode] :roe-percent)
                       (position-tpsl/set-modal-field [:sl-loss-mode] :roe-percent)
                       (position-tpsl/set-modal-field [:tp-gain] "10")
                       (position-tpsl/set-modal-field [:sl-loss] "5"))
        resized-modal (position-tpsl/set-modal-field base-modal [:size-input] "0.25")
        base-gain-usd (position-tpsl/estimated-gain-usd base-modal)
        resized-gain-usd (position-tpsl/estimated-gain-usd resized-modal)]
    (is (= "50" (:size-percent-input resized-modal)))
    (is (= "12.4" (:tp-price resized-modal)))
    (is (= "8.8" (:sl-price resized-modal)))
    (is (< (js/Math.abs (- (position-tpsl/estimated-gain-percent resized-modal) 10)) 0.000001))
    (is (< (js/Math.abs (- (position-tpsl/estimated-loss-percent resized-modal) 5)) 0.000001))
    (is (< resized-gain-usd base-gain-usd))))

(deftest set-configure-amount-reset-preserves-usd-pnl-targets-test
  (let [base-modal (-> (position-tpsl/from-position-row
                        (fixtures/sample-position-row "xyz:NVDA" 10 "0.500"))
                       (assoc :configure-amount? true)
                       (position-tpsl/set-modal-field [:tp-gain] "1"))
        resized-modal (position-tpsl/set-modal-field base-modal [:size-input] "0.25")
        reset-modal (position-tpsl/set-configure-amount resized-modal false)]
    (is (= "14" (:tp-price resized-modal)))
    (is (= "0.5" (:size-input reset-modal)))
    (is (= "100" (:size-percent-input reset-modal)))
    (is (= "12" (:tp-price reset-modal)))
    (is (< (js/Math.abs (- (position-tpsl/estimated-gain-usd reset-modal) 1)) 0.000001))))

(deftest set-modal-field-supports-percent-gain-and-loss-modes-test
  (let [long-modal (position-tpsl/from-position-row
                    (fixtures/sample-position-row "xyz:NVDA" 10 "0.500"))
        short-modal (position-tpsl/from-position-row
                     (fixtures/sample-position-row "xyz:NVDA" 10 "-0.500"))
        long-gain-roe-mode (position-tpsl/set-modal-field long-modal [:tp-gain-mode] :toggle)
        long-gain-roe->tp (position-tpsl/set-modal-field long-gain-roe-mode [:tp-gain] "10")
        short-gain-roe-mode (position-tpsl/set-modal-field short-modal [:tp-gain-mode] :toggle)
        short-gain-roe->tp (position-tpsl/set-modal-field short-gain-roe-mode [:tp-gain] "10")
        long-loss-roe-mode (position-tpsl/set-modal-field long-modal [:sl-loss-mode] :toggle)
        long-loss-roe->sl (position-tpsl/set-modal-field long-loss-roe-mode [:sl-loss] "10")
        long-gain-position-mode (position-tpsl/set-modal-field long-gain-roe-mode [:tp-gain-mode] :toggle)
        long-gain-position->tp (position-tpsl/set-modal-field long-gain-position-mode [:tp-gain] "2")
        short-gain-position-mode (position-tpsl/set-modal-field short-gain-roe-mode [:tp-gain-mode] :toggle)
        short-gain-position->tp (position-tpsl/set-modal-field short-gain-position-mode [:tp-gain] "2")
        long-loss-position-mode (position-tpsl/set-modal-field long-loss-roe-mode [:sl-loss-mode] :toggle)
        long-loss-position->sl (position-tpsl/set-modal-field long-loss-position-mode [:sl-loss] "2")
        gain-mode-reset (position-tpsl/set-modal-field long-gain-position-mode [:tp-gain-mode] :toggle)]
    (is (= :roe-percent (position-tpsl/tp-gain-mode long-gain-roe-mode)))
    (is (= :roe-percent (position-tpsl/sl-loss-mode long-loss-roe-mode)))
    (is (= :position-percent (position-tpsl/tp-gain-mode long-gain-position-mode)))
    (is (= :position-percent (position-tpsl/sl-loss-mode long-loss-position-mode)))
    (is (= "12.4" (:tp-price long-gain-roe->tp)))
    (is (= "7.6" (:tp-price short-gain-roe->tp)))
    (is (= "7.6" (:sl-price long-loss-roe->sl)))
    (is (= "14" (:tp-price long-gain-position->tp)))
    (is (= "6" (:tp-price short-gain-position->tp)))
    (is (= "6" (:sl-price long-loss-position->sl)))
    (is (= :usd (position-tpsl/tp-gain-mode gain-mode-reset)))))

(deftest from-position-row-normalizes-anchor-values-test
  (let [modal (position-tpsl/from-position-row
               (fixtures/sample-position-row "xyz:NVDA" 10 "0.500")
               {:left "12.5"
                :top 24
                :height "bad"
                :extra "ignored"})]
    (is (= {:left 12.5
            :top 24}
           (:anchor modal)))))

(deftest normalize-pnl-input-mode-supports-canonical-legacy-and-default-values-test
  (testing "canonical values round-trip"
    (is (= :usd (position-tpsl-state/normalize-pnl-input-mode :usd)))
    (is (= :roe-percent (position-tpsl-state/normalize-pnl-input-mode :roe-percent)))
    (is (= :position-percent (position-tpsl-state/normalize-pnl-input-mode :position-percent))))
  (testing "string and legacy aliases normalize to current modes"
    (is (= :usd (position-tpsl-state/normalize-pnl-input-mode " USD ")))
    (is (= :roe-percent (position-tpsl-state/normalize-pnl-input-mode :percent)))
    (is (= :roe-percent (position-tpsl-state/normalize-pnl-input-mode "roe")))
    (is (= :position-percent (position-tpsl-state/normalize-pnl-input-mode " position "))))
  (testing "unsupported inputs fall back to usd"
    (is (= :usd (position-tpsl-state/normalize-pnl-input-mode nil)))
    (is (= :usd (position-tpsl-state/normalize-pnl-input-mode "")))
    (is (= :usd (position-tpsl-state/normalize-pnl-input-mode :unknown)))))

(deftest position-tpsl-facade-behavior-is-deterministic-for-identical-inputs-test
  (let [base-modal (-> (position-tpsl/from-position-row
                        (fixtures/sample-position-row "xyz:NVDA" 10 "0.500"))
                       (assoc :configure-amount? true
                              :size-input "0.25"
                              :tp-price "12"
                              :sl-price "9"))
        market-state {:asset-selector {:market-by-key {"perp:xyz:NVDA"
                                                       {:coin "xyz:NVDA"
                                                        :market-type :perp
                                                        :asset-id 123}}}}
        first-validation (position-tpsl/validate-modal base-modal)
        second-validation (position-tpsl/validate-modal base-modal)
        first-submit (position-tpsl/prepare-submit market-state base-modal)
        second-submit (position-tpsl/prepare-submit market-state base-modal)
        first-size-update (position-tpsl/set-modal-field base-modal [:size-percent-input] "40")
        second-size-update (position-tpsl/set-modal-field base-modal [:size-percent-input] "40")
        first-limit-toggle (position-tpsl/set-limit-price base-modal true)
        second-limit-toggle (position-tpsl/set-limit-price base-modal true)]
    (is (= first-validation second-validation))
    (is (= first-submit second-submit))
    (is (= first-size-update second-size-update))
    (is (= first-limit-toggle second-limit-toggle))))

(deftest position-tpsl-parses-localized-input-values-test
  (let [modal (-> (position-tpsl/from-position-row
                   (fixtures/sample-position-row "xyz:NVDA" 10 "0.500"))
                  (assoc :locale "fr-FR"
                         :configure-amount? true))
        tp-from-gain (position-tpsl/set-modal-field modal [:tp-gain] "1,5")
        sized (position-tpsl/set-modal-field modal [:size-percent-input] "40,5")
        validated (position-tpsl/validate-modal (assoc modal :tp-price "11,5"))]
    (is (= "13" (:tp-price tp-from-gain)))
    (is (= "0.2025" (:size-input sized)))
    (is (= "40.5" (:size-percent-input sized)))
    (is (< (js/Math.abs (- 40.5 (position-tpsl/configured-size-percent sized))) 0.000001))
    (is (= {:is-ok true :display-message "Place TP Order"}
           validated))))

(defn- btc-modal
  [{:keys [szi entry mark locale]}]
  (assoc (position-tpsl/from-position-row {:position {:coin "BTC"
                                                      :szi szi
                                                      :entryPx entry
                                                      :markPx mark
                                                      :leverage {:type "isolated" :value 10}}})
         :locale locale))

(defn- trigger-prices
  [modal]
  (select-keys (position-tpsl-policy/parsed-inputs modal) [:tp-trigger :sl-trigger]))

(deftest estimates-and-size-changes-read-prices-with-the-modal-locale-test
  (let [modal (-> (btc-modal {:szi "1" :entry "100" :mark "100" :locale "de-DE"})
                  (assoc :configure-amount? true :size-input "1" :tp-price "105,5"))
        resized (position-tpsl/set-modal-field modal [:size-input] "1")]
    (is (= 105.5 (:tp-trigger (trigger-prices modal))))
    (is (< (js/Math.abs (- 5.5 (position-tpsl/estimated-gain-usd modal))) 0.000001))
    (is (= 105.5 (:tp-trigger (trigger-prices resized)))))
  (let [modal (assoc (btc-modal {:szi "1" :entry "1000" :mark "1000" :locale "en-US"})
                     :tp-price "1,234.5")
        resized (position-tpsl/set-modal-field modal [:size-input] (:size-input modal))]
    (is (< (js/Math.abs (- 234.5 (position-tpsl/estimated-gain-usd modal))) 0.000001))
    (is (= 1234.5 (:tp-trigger (trigger-prices resized))))))

(deftest size-changes-keep-typed-trigger-prices-on-either-side-of-entry-test
  (let [modal (assoc (btc-modal {:szi "1" :entry "100" :mark "120" :locale "en-US"})
                     :sl-price "110")
        same-size (position-tpsl/set-modal-field modal [:size-input] (:size-input modal))
        configured (position-tpsl/set-configure-amount modal true)
        halved (position-tpsl/set-modal-field configured [:size-percent-input] "50")]
    (is (:is-ok (position-tpsl/validate-modal modal)))
    (is (= "110" (:sl-price same-size)))
    (is (= "110" (:sl-price configured)))
    (is (= "110" (:sl-price halved))))
  (let [modal (assoc (btc-modal {:szi "1" :entry "100" :mark "90" :locale "en-US"})
                     :tp-price "95")
        same-size (position-tpsl/set-modal-field modal [:size-input] (:size-input modal))]
    (is (= "95" (:tp-price same-size))))
  (let [modal (assoc (btc-modal {:szi "-1" :entry "100" :mark "80" :locale "en-US"})
                     :sl-price "90")
        configured (position-tpsl/set-configure-amount modal true)]
    (is (= "90" (:sl-price configured)))))

(deftest typing-a-price-after-a-pnl-target-stops-repricing-that-leg-test
  (let [modal (-> (btc-modal {:szi "1" :entry "100" :mark "100" :locale "en-US"})
                  (assoc :configure-amount? true)
                  (position-tpsl/set-modal-field [:tp-gain] "1")
                  (position-tpsl/set-modal-field [:tp-price] "103"))
        resized (position-tpsl/set-modal-field modal [:size-percent-input] "50")]
    (is (= "103" (:tp-price resized)))))

(deftest pnl-derived-prices-use-the-modal-decimal-symbol-test
  (let [modal (-> (btc-modal {:szi "1" :entry "100" :mark "100" :locale "de-DE"})
                  (assoc :configure-amount? true)
                  (position-tpsl/set-modal-field [:tp-gain] "0,125")
                  (position-tpsl/set-modal-field [:sl-loss] "1,5"))
        resized (position-tpsl/set-modal-field modal [:size-input] "0,5")]
    (is (= "100,125" (:tp-price modal)))
    (is (= "98,5" (:sl-price modal)))
    (is (= {:tp-trigger 100.125 :sl-trigger 98.5} (trigger-prices modal)))
    (is (= "100,25" (:tp-price resized)))
    (is (= "97" (:sl-price resized)))
    (is (= {:tp-trigger 100.25 :sl-trigger 97} (trigger-prices resized)))))

(deftest prepare-submit-never-targets-a-same-base-spot-pair-when-the-perp-is-missing-test
  (let [modal (-> (position-tpsl/from-position-row
                   (fixtures/sample-position-row "HYPE" 10 "0.500"))
                  (assoc :tp-price "11"))
        state {:asset-selector {:market-by-key {"spot:HYPE/USDC" {:key "spot:HYPE/USDC"
                                                                  :coin "HYPE/USDC"
                                                                  :base "HYPE"
                                                                  :quote "USDC"
                                                                  :market-type :spot
                                                                  :asset-id 10107}}}}
        result (position-tpsl/prepare-submit state modal)]
    (is (false? (:ok? result)))
    (is (nil? (:request result)))))

(deftest prepare-submit-sends-a-lot-truncated-partial-size-test
  (let [modal (-> (position-tpsl/from-position-row
                   (fixtures/sample-position-row "MON" 10 "0.3"))
                  (assoc :configure-amount? true
                         :size-input "0.15"
                         :tp-price "11"))
        state {:asset-selector {:market-by-key {"perp:MON" {:coin "MON"
                                                            :market-type :perp
                                                            :szDecimals 1
                                                            :asset-id 215}}}}]
    (is (= "0.1" (get-in (position-tpsl/prepare-submit state modal)
                         [:request :action :orders 0 :s])))))

(defn- btc-position-modal
  [szi]
  (position-tpsl/from-position-row
   {:coin "BTC"
    :position {:coin "BTC" :szi szi :entryPx "100" :markPx "100"
               :leverage {:type "cross" :value 10}}}))

(deftest loss-beyond-position-value-refuses-submit-instead-of-dropping-the-leg-test
  (let [long-modal (assoc (btc-position-modal "1") :tp-price "110")
        short-modal (assoc (btc-position-modal "-1") :sl-price "110")
        state {:asset-selector {:market-by-key {"perp:BTC" {:coin "BTC" :market-type :perp
                                                            :asset-id 0 :szDecimals 3}}}}]
    (testing "a long SL loss above entry x size keeps the SL and refuses to place the TP alone"
      (let [after (position-tpsl/set-modal-field long-modal [:sl-loss] "150")
            result (position-tpsl/prepare-submit state after)]
        (is (= "-50" (:sl-price after)))
        (is (= {:is-ok false :display-message "Stop Loss Price Too Low"}
               (position-tpsl/validate-modal after)))
        (is (false? (:ok? result)))
        (is (nil? (:request result)))))
    (testing "a loss equal to entry x size prices the stop at zero and is refused"
      (is (= {:is-ok false :display-message "Stop Loss Price Too Low"}
             (position-tpsl/validate-modal
              (position-tpsl/set-modal-field long-modal [:sl-loss] "100")))))
    (testing "a short TP gain above entry x size is refused the same way"
      (is (= {:is-ok false :display-message "Take Profit Price Too Low"}
             (position-tpsl/validate-modal
              (position-tpsl/set-modal-field short-modal [:tp-gain] "150")))))
    (testing "a 1000% ROE loss at 10x prices the stop at zero and is refused"
      (is (false? (:is-ok (position-tpsl/validate-modal
                           (position-tpsl/set-modal-field
                            (assoc long-modal :sl-loss-mode :roe-percent)
                            [:sl-loss] "1000"))))))
    (testing "a loss below entry x size still places both legs"
      (is (= {:is-ok true :display-message "Place TP/SL Orders"}
             (position-tpsl/validate-modal
              (position-tpsl/set-modal-field long-modal [:sl-loss] "5")))))))
