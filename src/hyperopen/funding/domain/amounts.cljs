(ns hyperopen.funding.domain.amounts
  (:require [clojure.string :as str]
            [hyperopen.domain.trading :as trading-domain]
            [hyperopen.i18n.locale :as i18n-locale]
            [hyperopen.utils.parse :as parse-utils]))

(defn non-blank-text
  [value]
  (let [text (some-> value str str/trim)]
    (when (seq text)
      text)))

(defn parse-num
  [value]
  (trading-domain/parse-num value))

(defn finite-number?
  [value]
  (and (number? value)
       (js/isFinite value)
       (not (js/isNaN value))))

(defn amount->text
  [value]
  (if (finite-number? value)
    (trading-domain/number->clean-string (max 0 value) 6)
    "0"))

(def ^:private canonical-amount-pattern
  #"^\d*(?:\.\d*)?$")

(defn- strip-whitespace
  [value]
  (str/replace (str (or value "")) #"\s+" ""))

(defn normalize-amount-input
  "Amount text as stored in the funding modal: canonical dot-decimal text.
   With a `locale`, text typed under that locale is converted to canonical
   text; text that is not a decimal in that locale is kept, without
   whitespace, so `parse-input-amount` rejects it. Without a locale the text
   is taken as already stored."
  ([value]
   (if (number? value)
     (normalize-amount-input value nil)
     (strip-whitespace value)))
  ([value locale]
   (if (number? value)
     (if (finite-number? value)
       (trading-domain/number->clean-string value 8)
       "")
     (let [text (strip-whitespace value)]
       (or (parse-utils/normalize-localized-decimal-input text locale)
           text)))))

(defn parse-input-amount
  "The amount in stored canonical amount text, or nil when the text is not a
   complete dot-decimal number."
  [value]
  (let [text (normalize-amount-input value)]
    (when (and (re-matches canonical-amount-pattern text)
               (re-find #"\d" text))
      (let [parsed (js/parseFloat text)]
        (when (finite-number? parsed)
          parsed)))))

(def ^:private locale-decimal-symbol
  (memoize
   (fn [locale]
     (let [formatter (js/Intl.NumberFormat. (i18n-locale/coalesce-locale locale))
           parts (js->clj (.formatToParts formatter 1.5) :keywordize-keys true)]
       (or (some (fn [{:keys [type value]}]
                   (when (= type "decimal")
                     value))
                 parts)
           ".")))))

(defn amount-input-display-text
  "Show stored canonical amount text with the decimal symbol of `locale`, so
   the next keystroke normalizes back to the same amount. Text that is not
   canonical is shown as typed."
  [value locale]
  (let [raw (str/replace (str (or value "")) #"\s+" "")]
    (if-not (re-matches canonical-amount-pattern raw)
      raw
      (let [[whole fraction] (str/split raw #"\." 2)
            whole* (if (and (empty? whole) (str/includes? raw ".")) "0" whole)]
        (if (str/includes? raw ".")
          (str whole* (locale-decimal-symbol locale) (or fraction ""))
          whole*)))))

(defn normalize-evm-address
  [value]
  (let [text (some-> value str str/trim str/lower-case)]
    (when (and (string? text)
               (re-matches #"^0x[0-9a-f]{40}$" text))
      text)))

(defn normalize-withdraw-destination
  [value]
  (non-blank-text value))

(defn format-usdc-display
  [value]
  (.toLocaleString (js/Number. (max 0 (or (parse-num value) 0)))
                   "en-US"
                   #js {:minimumFractionDigits 2
                        :maximumFractionDigits 2}))

(defn format-usdc-input
  [value]
  (amount->text (max 0 (or (parse-num value) 0))))

(defn max-amount-input-text
  [input max-amount]
  (or (when (parse-input-amount input)
        (normalize-amount-input input))
      (when (number? max-amount)
        (normalize-amount-input max-amount))))
