(ns hyperopen.asset-selector.outcome-subscriptions
  (:require [clojure.string :as str]))

(def ^:private price-outcome-templates
  #{"binaryprice" "binarypriceexternal" "pricetouch" "recurringpricebinary"
    "recurringpricebucket" "scalarprice"})

(defn- parse-int-value
  [value]
  (let [num (cond
              (number? value) value
              (string? value) (js/parseInt value 10)
              :else js/NaN)]
    (when (and (number? num) (not (js/isNaN num)))
      (js/Math.floor num))))

(defn- price-outcome-template?
  [template]
  (let [token (cond
                (keyword? template) (name template)
                (string? template) template)
        normalized (some-> token
                            (str/replace #"^:" "")
                            str/lower-case
                            (str/replace #"[_-]" ""))]
    (contains? price-outcome-templates normalized)))

(defn- price-outcome-deadline-ms
  [market]
  (let [{:keys [kind at-ms]} (or (:outcome-clock market) (:clock market))
        at-ms* (parse-int-value at-ms)
        expiry-ms (parse-int-value (:expiry-ms market))
        price-template? (price-outcome-template?
                         (or (:outcome-template market) (:template market)))]
    (cond
      (and (contains? #{:settles "settles"} kind) (number? at-ms*)) at-ms*
      (and (contains? #{:ends "ends"} kind) price-template? (number? at-ms*)) at-ms*
      (and price-template? (number? expiry-ms)) expiry-ms)))

(defn- elapsed-price-outcome?
  [market now-ms]
  (let [deadline-ms (price-outcome-deadline-ms market)
        now-ms* (parse-int-value now-ms)]
    (and (number? deadline-ms)
         (number? now-ms*)
         (<= deadline-ms now-ms*))))

(defn outcome-subscription-eligible?
  [market now-ms]
  (or (not= :outcome (:market-type market))
      (not (elapsed-price-outcome? market now-ms))))

(defn- option-for-coin
  [market coin]
  (some (fn [option]
          (when (some #(= coin (:coin %)) (:sides option))
            option))
        (:question-options market)))

(defn- option-with-market-clock
  [market option]
  (assoc option
         :market-type :outcome
         :outcome-template (or (:outcome-template option)
                               (:template option)
                               (:outcome-template market))
         :outcome-clock (or (:outcome-clock option)
                            (:clock option)
                            (:outcome-clock market))))

(defn outcome-coin-subscription-eligible?
  [market coin now-ms]
  (if-let [option (option-for-coin market coin)]
    (outcome-subscription-eligible? (option-with-market-clock market option) now-ms)
    (outcome-subscription-eligible? market now-ms)))

(defn outcome-subscription-deadline-ms
  [market now-ms]
  (let [deadline-ms (price-outcome-deadline-ms market)
        now-ms* (parse-int-value now-ms)]
    (when (and (number? deadline-ms)
               (number? now-ms*)
               (> deadline-ms now-ms*))
      deadline-ms)))

(defn outcome-option-subscription-deadline-ms
  [market option now-ms]
  (outcome-subscription-deadline-ms (option-with-market-clock market option) now-ms))

(defn outcome-coin-subscription-deadline-ms
  [market coin now-ms]
  (if-let [option (option-for-coin market coin)]
    (outcome-option-subscription-deadline-ms market option now-ms)
    (outcome-subscription-deadline-ms market now-ms)))
