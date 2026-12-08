(ns hyperopen.vol-range.application.monitoring-copy-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.context :as account-context]
            [hyperopen.vol-range.application.dock-model :as dock-model]
            [hyperopen.vol-range.application.draft-scope :as draft-scope]
            [hyperopen.vol-range.application.monitoring-copy :as monitoring-copy]
            [hyperopen.vol-range.application.repair-model :as repair-model]
            [hyperopen.vol-range.application.review-model :as review-model]
            [hyperopen.vol-range.live-fixtures :as fx]))

(def ^:private account "0xabc")

(defn- state-for [monitoring-map]
  {:vol-range {:execution {:enabled? true :monitoring monitoring-map}}})

(defn- waiting-note [state]
  (with-redefs [account-context/active-trading-account-address (constantly account)]
    (monitoring-copy/waiting-note state)))

(defn- line [state]
  (with-redefs [account-context/active-trading-account-address (constantly account)]
    (monitoring-copy/line state)))

(def ^:private reason-gen (gen/elements [:transport-down :streams-elsewhere :awaiting-streams :catching-up]))

(def ^:private error-gen
  (gen/one-of [(gen/return nil)
               (gen/return "")
               (gen/return "   ")
               (gen/fmap #(str "HTTP " %) (gen/choose 400 599))
               (gen/let [text (gen/not-empty gen/string-alphanumeric)
                         pad-left (gen/elements ["" " " "  "])
                         pad-right (gen/elements ["" " " "  "])]
                 (str pad-left text pad-right))]))

(def ^:private monitoring-gen
  (gen/let [status (gen/elements [:live :resyncing :stale])
            reasons (gen/vector reason-gen 0 2)
            attempt (gen/choose 0 5)
            error error-gen
            own? (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]])]
    {:account-address (if own? account "0xdef")
     :status status
     :reasons reasons
     :resync {:attempt attempt :error error}}))

(defn- effective-status [m]
  (if (= account (:account-address m)) (:status m) :stale))

(defn- trimmed-error [m]
  (some-> (get-in m [:resync :error]) str/trim not-empty))

(deftest waiting-note-always-leads-with-the-review-note-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [m monitoring-gen]
                  (str/starts-with? (waiting-note (state-for m)) monitoring-copy/review-note)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest waiting-note-repeats-the-monitoring-line-unless-live-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [m monitoring-gen]
                  (let [state (state-for m)
                        note (waiting-note state)
                        text (:text (line state))]
                    (if (= :live (effective-status m))
                      (= monitoring-copy/review-note note)
                      (and (seq text) (str/includes? note text))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest waiting-note-quotes-the-last-catch-up-error-only-while-resyncing-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [m monitoring-gen]
                  (let [note (waiting-note (state-for m))
                        error (trimmed-error m)]
                    (if (and error (= :resyncing (effective-status m)))
                      (str/ends-with? note (str " Last attempt: " error))
                      (not (str/includes? note "Last attempt"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest waiting-note-for-a-resyncing-account-with-an-error-names-it-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [attempt (gen/choose 0 5)
                               error (gen/not-empty gen/string-alphanumeric)]
                  (let [note (waiting-note (state-for {:account-address account :status :resyncing
                                                       :resync {:attempt attempt :error error}}))]
                    (and (not= monitoring-copy/review-note note)
                         (str/includes? note error)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- submit-state [m]
  (let [grid (fx/grid)]
    (-> (state-for m)
        (assoc-in [:vol-range :execution :grids (:grid-id grid)] grid)
        (assoc-in [:vol-range :repair] {:grid-id (:grid-id grid) :status :loading})
        (assoc-in [:vol-range :frozen-review] {:status :ready :legs [{:price "76" :size "1"}]}))))

(defn- says-why-placement-waits? [m note]
  (let [status (effective-status m)
        text (:text (line (state-for m)))
        error (trimmed-error m)]
    (if (= :live status)
      (not (str/includes? (str note) monitoring-copy/review-note))
      (and (string? note)
           (str/starts-with? note monitoring-copy/review-note)
           (str/includes? note text)
           (or (not (and error (= :resyncing status)))
               (str/includes? note (str "Last attempt: " error)))))))

(deftest disabled-place-button-note-says-why-placement-waits-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [m monitoring-gen]
                  (says-why-placement-waits?
                   m
                   (with-redefs [account-context/active-trading-account-address (constantly account)]
                     (:note (dock-model/review-commit (submit-state m)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest disabled-repair-submit-note-says-why-placement-waits-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [m monitoring-gen]
                  (says-why-placement-waits?
                   m
                   (with-redefs [account-context/active-trading-account-address (constantly account)]
                     (get-in (repair-model/repair-model (submit-state m)) [:submit :note])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private dex-gen
  (gen/one-of [(gen/return nil)
               (gen/return "")
               (gen/return "   ")
               (gen/not-empty (gen/fmap str/join (gen/vector (gen/elements (seq "abcdefghijklmnopqrstuvwxyz")) 1 6)))]))

(defn- identity-line [scope]
  (with-redefs [draft-scope/frozen-review-current? (constantly true)]
    (:identity-line
     (review-model/review-model
      {:vol-range {:frozen-review {:scope (merge {:symbol "NVDA" :quote-symbol "USDC"
                                                  :account-address "0x1234567890abcdef1234567890abcdef12345678"
                                                  :sz-decimals 3}
                                                 scope)
                                   :legs []}
                   :frozen-context {}}}
      0))))

(deftest review-identity-line-says-spot-exactly-for-spot-markets-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [market-type (gen/elements [:spot :perp])
                               dex dex-gen]
                  (let [text (identity-line {:market-type market-type :dex dex})
                        dex* (some-> dex str/trim not-empty)]
                    (case market-type
                      :spot (str/starts-with? text "NVDA/USDC · Spot · ")
                      :perp (and (not (str/includes? text "Spot"))
                                 (str/starts-with? text (if dex*
                                                          (str "NVDA/USDC · " dex* " perp · ")
                                                          "NVDA/USDC · Perp · ")))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
