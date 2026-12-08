(ns hyperopen.funding.application.modal-actions-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.funding.actions :as funding-actions]
            [hyperopen.views.ui.funding-modal-positioning :as positioning]))

(def ^:private modal-path
  [:funding-ui :modal])

(def ^:private anchor-keys
  [:left :right :top :bottom :width :height :viewport-width :viewport-height])

(defn- base-state
  []
  {:wallet {:address "0x1234567890abcdef1234567890abcdef12345678"}
   :funding-ui {:modal (funding-actions/default-funding-modal-state)}})

(defn- saved-modal
  [effects]
  (some (fn [[effect-id path value]]
          (when (and (= :effects/save effect-id) (= modal-path path))
            value))
        effects))

(def ^:private anchor-entry-gen
  (gen/one-of
   [(gen/fmap (fn [[cents style]]
                (let [amount (/ cents 100)]
                  {:expected amount
                   :raw (case style
                          :number amount
                          :string (str amount)
                          :padded-string (str " " amount "  "))}))
              (gen/tuple (gen/choose -200000 400000)
                         (gen/elements [:number :string :padded-string])))
    (gen/fmap (fn [junk] {:expected nil :raw junk})
              (gen/elements [nil "" "  " "abc" "px" :left]))]))

(def ^:private anchor-spec-gen
  (gen/bind (gen/vector-distinct (gen/elements anchor-keys) {:max-elements (count anchor-keys)})
            (fn [ks]
              (gen/fmap (fn [entries] (zipmap ks entries))
                        (gen/vector anchor-entry-gen (count ks))))))

(defn- anchor-spec->clj
  [spec extra?]
  (cond-> (into {} (map (fn [[k {:keys [raw]}]] [k raw])) spec)
    extra? (assoc :scroll-y 12 :label "ignored")))

(defn- anchor-spec->expected
  [spec]
  (not-empty (into {}
                   (keep (fn [[k {:keys [expected]}]]
                           (when (some? expected) [k expected])))
                   spec)))

(defn- opener-anchor
  [mode state anchor]
  (saved-modal
   (case mode
     :send (funding-actions/open-funding-send-modal state nil anchor)
     :deposit (funding-actions/open-funding-deposit-modal state anchor)
     :withdraw (funding-actions/open-funding-withdraw-modal state anchor)
     :transfer (funding-actions/open-funding-transfer-modal state anchor))))

(deftest opened-modal-anchor-is-the-same-for-js-objects-and-maps-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [spec anchor-spec-gen
                               extra? gen/boolean
                               mode (gen/elements [:send :deposit :withdraw :transfer])]
                  (let [state (base-state)
                        clj-anchor (anchor-spec->clj spec extra?)
                        expected (anchor-spec->expected spec)
                        from-map (:anchor (opener-anchor mode state clj-anchor))
                        from-js (:anchor (opener-anchor mode state (clj->js clj-anchor)))]
                    (and (= expected from-map)
                         (= expected from-js)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest opened-modal-anchor-is-nil-when-no-bound-is-given-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [mode (gen/elements [:send :deposit :withdraw :transfer])
                               anchor (gen/elements [nil js/undefined {} #js {} "anchor" 42])]
                  (nil? (:anchor (opener-anchor mode (base-state) anchor)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private sheet-modes
  #{:send :deposit :transfer :withdraw})

(def ^:private width-gen
  (gen/one-of [(gen/choose 280 700)
               (gen/choose 280 1920)
               (gen/elements [320 639 640 641 1280])]))

(def ^:private height-gen
  (gen/one-of [(gen/choose 200 1200)
               (gen/elements [320 340 800 932])]))

(def ^:private layout-case-gen
  (gen/hash-map :mode (gen/elements [:send :deposit :transfer :withdraw :legacy nil])
                :inner-width (gen/one-of [(gen/return :undefined) width-gen])
                :anchor-viewport-width (gen/one-of [(gen/return nil) width-gen])
                :anchor-right (gen/one-of [(gen/return nil) (gen/choose 200 1900)])
                :inner-height (gen/one-of [(gen/return :undefined) height-gen])
                :anchor-viewport-height (gen/one-of [(gen/return nil) height-gen])))

(defn- expected-mobile-sheet?
  [{:keys [mode inner-width anchor-viewport-width anchor-right]}]
  (let [viewport-width (cond
                         (some? anchor-viewport-width) anchor-viewport-width
                         (not= :undefined inner-width) inner-width
                         (some? anchor-right) (+ anchor-right 16)
                         :else nil)]
    (boolean (and (contains? sheet-modes mode)
                  (some? viewport-width)
                  (<= viewport-width 640)))))

(defn- expected-sheet-max-height
  [{:keys [inner-height anchor-viewport-height]}]
  (let [viewport-height (cond
                          (some? anchor-viewport-height) anchor-viewport-height
                          (not= :undefined inner-height) inner-height
                          :else 800)]
    (str (max 320 (- viewport-height 20)) "px")))

(defn- set-global-dimension!
  [property value]
  (if (= :undefined value)
    (js-delete js/globalThis property)
    (aset js/globalThis property value)))

(defn- resolve-layout
  [{:keys [mode inner-width inner-height anchor-viewport-width anchor-viewport-height anchor-right]}]
  (set-global-dimension! "innerWidth" inner-width)
  (set-global-dimension! "innerHeight" inner-height)
  (let [anchor (cond-> nil
                 (some? anchor-viewport-width) (assoc :viewport-width anchor-viewport-width)
                 (some? anchor-viewport-height) (assoc :viewport-height anchor-viewport-height)
                 (some? anchor-right) (assoc :right anchor-right))]
    (positioning/resolve-modal-layout {:open? true :mode mode :anchor anchor})))

(defn- restore-global-dimension!
  [property present? value]
  (if present?
    (aset js/globalThis property value)
    (js-delete js/globalThis property)))

(deftest mobile-sheet-follows-the-actual-viewport-not-a-desktop-fallback-property-test
  (let [had-inner-width? (js-in "innerWidth" js/globalThis)
        original-inner-width (.-innerWidth js/globalThis)
        had-inner-height? (js-in "innerHeight" js/globalThis)
        original-inner-height (.-innerHeight js/globalThis)]
    (try
      (let [result (tc/quick-check
                    200
                    (prop/for-all [layout-case layout-case-gen]
                      (let [layout (resolve-layout layout-case)
                            mobile? (expected-mobile-sheet? layout-case)]
                        (and (= mobile? (boolean (:mobile-sheet? layout)))
                             (or (not mobile?)
                                 (= (expected-sheet-max-height layout-case)
                                    (get-in layout [:sheet-style :max-height])))))))]
        (is (true? (:pass? result)) (pr-str (:shrunk result))))
      (finally
        (restore-global-dimension! "innerWidth" had-inner-width? original-inner-width)
        (restore-global-dimension! "innerHeight" had-inner-height? original-inner-height)))))
