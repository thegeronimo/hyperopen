(ns hyperopen.trading-settings-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.header.actions :as header-actions]
            [hyperopen.platform :as platform]
            [hyperopen.trading-settings :as trading-settings]))

(def ^:private known-mode-names
  ["strict" "extended" "off"])

(def ^:private known-mode-gen
  (gen/elements [:strict :extended :off]))

(def ^:private known-mode-value-gen
  (gen/elements [:strict :extended :off "strict" "extended" "off"]))

(def ^:private unknown-mode-gen
  (gen/such-that
   (fn [value]
     (not (contains? #{"strict" "extended" "off"}
                     (cond
                       (keyword? value) (name value)
                       (string? value) value
                       :else nil))))
   (gen/one-of [gen/keyword
                gen/string-alphanumeric
                gen/small-integer
                gen/boolean
                (gen/return nil)
                (gen/return "")
                (gen/return :unknown)
                (gen/return "bogus")])))

(def ^:private chosen-flag-gen
  (gen/elements [:absent true false nil "true" 1]))

(def ^:private other-settings-gen
  (gen/fmap (fn [entries] (into {} entries))
            (gen/vector
             (gen/tuple (gen/elements [:fill-alerts-enabled?
                                       :sound-on-fill?
                                       :confirm-open-orders?
                                       :margin-rec-auto-topup?])
                        gen/boolean)
             0 4)))

(defn- stored-map
  [mode chosen other]
  (cond-> (assoc other :open-order-safety-mode mode)
    (not= :absent chosen) (assoc :open-order-safety-chosen? chosen)))

(defn- restore-from
  [stored]
  (with-redefs [platform/local-storage-get
                (fn [_] (js/JSON.stringify (clj->js stored)))]
    (trading-settings/restore-state)))

(deftest unrecognised-open-order-safety-modes-normalize-to-off-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [mode unknown-mode-gen]
                  (and (= :off (trading-settings/normalize-open-order-safety-mode mode))
                       (= :off (:open-order-safety-mode
                                (trading-settings/normalize-state
                                 {:open-order-safety-mode mode}))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest known-open-order-safety-modes-are-fixed-points-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [mode known-mode-value-gen]
                  (let [normalized (trading-settings/normalize-open-order-safety-mode mode)]
                    (and (contains? trading-settings/open-order-safety-modes normalized)
                         (= (keyword (name mode)) normalized)
                         (= normalized
                            (trading-settings/normalize-open-order-safety-mode normalized))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))
    (is (= (set known-mode-names)
           (set (map name trading-settings/open-order-safety-modes))))))

(deftest open-order-safety-is-off-and-unchosen-without-a-stored-choice-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [other other-settings-gen
                               raw (gen/elements [nil "" "not json" "[]" "null"])]
                  (and (= :off (:open-order-safety-mode
                                (trading-settings/normalize-state other)))
                       (false? (:open-order-safety-chosen?
                                (trading-settings/normalize-state other)))
                       (= :off (:open-order-safety-mode
                                (with-redefs [platform/local-storage-get (fn [_] raw)]
                                  (trading-settings/restore-state)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))
    (is (= :off (:open-order-safety-mode trading-settings/default-state)))
    (is (false? (:open-order-safety-chosen? trading-settings/default-state)))))

(deftest restore-keeps-only-chosen-strict-and-keeps-other-modes-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [mode (gen/one-of [known-mode-value-gen unknown-mode-gen])
                               chosen chosen-flag-gen
                               other other-settings-gen]
                  (let [restored (restore-from (stored-map mode chosen other))
                        normalized (trading-settings/normalize-open-order-safety-mode mode)
                        expected (if (and (= :strict normalized) (not (true? chosen)))
                                   :off
                                   normalized)]
                    (and (= expected (:open-order-safety-mode restored))
                         (= (true? chosen) (:open-order-safety-chosen? restored))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest unchosen-stored-strict-always-restores-off-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [strict-form (gen/elements [:strict "strict"])
                               chosen (gen/elements [:absent false nil])
                               other other-settings-gen]
                  (let [restored (restore-from (stored-map strict-form chosen other))]
                    (and (= :off (:open-order-safety-mode restored))
                         (= (merge (select-keys trading-settings/default-state (keys other))
                                   other)
                            (select-keys restored (keys other)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- persisted-state
  [effects]
  (let [[[_ save-path saved] [_ storage-key stored]] effects]
    (when (and (= [:trading-settings] save-path)
               (= trading-settings/storage-key storage-key)
               (= saved stored))
      saved)))

(deftest choosing-an-open-order-safety-mode-persists-chosen-and-survives-restore-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [mode (gen/one-of [known-mode-value-gen unknown-mode-gen])
                               prior (gen/elements [nil trading-settings/default-state])]
                  (let [state (when prior {:trading-settings prior})
                        saved (persisted-state
                               (header-actions/set-open-order-safety-mode state mode))
                        expected (trading-settings/normalize-open-order-safety-mode mode)]
                    (and (some? saved)
                         (true? (:open-order-safety-chosen? saved))
                         (= expected (:open-order-safety-mode saved))
                         (= expected (:open-order-safety-mode (restore-from saved)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
