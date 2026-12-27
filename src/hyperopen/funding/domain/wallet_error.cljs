(ns hyperopen.funding.domain.wallet-error
  "What a wallet's error says. A wallet may reject with an Error, a plain object or an
  instance of a class of its own."
  (:require [clojure.string :as str]))

(defn field
  [err field-name]
  (when (some? err)
    (or (get (ex-data err) (keyword field-name))
        (when (= "object" (goog/typeOf err))
          (aget err field-name)))))

(defn message
  [err]
  (str/trim (str (or (field err "message") (when (string? err) err) ""))))

(defn kind
  "The kind of an error that was raised here, not by the wallet."
  [err]
  (:kind (ex-data err)))

(defn tx-hash
  "The hash of the transaction that an error raised here is about."
  [err]
  (:tx-hash (ex-data err)))

(defn rejected-by-user?
  [err]
  (or (= 4001 (field err "code"))
      (let [text (str/lower-case (message err))]
        (or (str/includes? text "user rejected")
            (str/includes? text "user denied")))))

(def ^:private refusal-codes
  "The codes with which a wallet turns a request down before it does anything: the user
  said no, the account is not connected to this page, the method is not supported or not
  known, the parameters are not valid."
  #{4001 4100 4200 -32601 -32602})

(defn turned-down?
  "True when the error says that nothing was signed or sent. Any other one can also come
  after the transaction went out."
  [err]
  (or (contains? refusal-codes (field err "code"))
      (rejected-by-user? err)))

(defn problem-sentence
  "The wallet's own words as a sentence. They say nothing about whether a transaction was
  sent."
  [err]
  (let [reason (str/replace (message err) #"\.+$" "")]
    (str "Your wallet reported a problem" (when (seq reason) (str ": " reason)) ".")))
