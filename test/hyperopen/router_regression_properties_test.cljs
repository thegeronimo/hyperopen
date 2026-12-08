(ns hyperopen.router-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.router :as router]
            [hyperopen.runtime.action-adapters.navigation :as navigation]
            [hyperopen.surface-modules :as surface-modules]
            [hyperopen.system :as system]))

(def ^:private segment-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (seq "abcdefghijklmnopqrstuvwxyz0123456789x"))
                        1 8)))

(def ^:private segments-gen
  (gen/vector segment-gen 0 3))

(def ^:private non-empty-segments-gen
  (gen/vector segment-gen 1 3))

(def ^:private alnum-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (seq "abcXYZ0123456789=&"))
                        0 8)))

(def ^:private suffix-gen
  (gen/one-of [(gen/return "")
               (gen/fmap #(str "?" %) alnum-gen)
               (gen/fmap #(str "#" %) alnum-gen)
               (gen/fmap (fn [[q f]] (str "?" q "#" f))
                         (gen/tuple alnum-gen alnum-gen))]))

(def ^:private slashes-gen
  (gen/fmap #(apply str (repeat % "/")) (gen/choose 0 3)))

(def ^:private padding-gen
  (gen/elements ["" " " "  " "\t"]))

(def ^:private host-prefix-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap #(str "https://" % ".example") segment-gen)
               (gen/fmap #(str "http://" % ".example:8080") segment-gen)]))

(defn- canonical
  [segments]
  (if (seq segments)
    (str "/" (str/join "/" segments))
    "/trade"))

(def ^:private decorated-gen
  (gen/fmap
   (fn [[segments suffix slashes pad-l pad-r host leading?]]
     {:segments segments
      :input (str pad-l
                  host
                  (when (or host leading? (empty? segments)) "/")
                  (str/join "/" segments)
                  slashes
                  suffix
                  pad-r)})
   (gen/tuple segments-gen suffix-gen slashes-gen padding-gen padding-gen
              host-prefix-gen gen/boolean)))

(def ^:private root-pathname-gen
  (gen/elements [nil "" "/" "/index.html" "/index.html/" "//"]))

(def ^:private root-path-input-gen
  (gen/fmap (fn [[root suffix pad]] (str pad root suffix pad))
            (gen/tuple (gen/elements ["" "/" "/index.html" "/index.html/" "index.html" "//"])
                       suffix-gen
                       padding-gen)))

(deftest normalize-path-strips-decoration-to-canonical-route-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [segments input]} decorated-gen]
                  (= (canonical segments) (router/normalize-path input))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest normalize-path-output-is-canonical-and-idempotent-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [input]} decorated-gen
                               junk (gen/one-of [gen/string-alphanumeric
                                                 (gen/return nil)])]
                  (every? (fn [raw]
                            (let [path (router/normalize-path raw)]
                              (and (str/starts-with? path "/")
                                   (not (re-find #"[?#]" path))
                                   (or (= "/" path) (not (str/ends-with? path "/")))
                                   (= path (router/normalize-path path)))))
                          [input junk])))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest normalize-path-maps-root-and-index-document-inputs-to-trade-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [raw root-path-input-gen]
                  (= "/trade" (router/normalize-path raw))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))
    (is (= "/trade" (router/normalize-path nil)))))

(deftest normalize-path-never-rewrites-non-default-segments-to-trade-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [segments non-empty-segments-gen
                               suffix suffix-gen]
                  (let [path (str "/" (str/join "/" segments) suffix)]
                    (= (= ["trade"] segments)
                       (= "/trade" (router/normalize-path path))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest normalize-location-path-uses-hash-route-when-pathname-is-root-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [pathname root-pathname-gen
                               segments non-empty-segments-gen
                               suffix suffix-gen
                               slashes slashes-gen
                               pad padding-gen]
                  (let [hash (str pad "#/" (str/join "/" segments) slashes suffix pad)]
                    (= (canonical segments)
                       (router/normalize-location-path pathname hash)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest normalize-location-path-index-document-matches-bare-root-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [segments segments-gen
                               suffix suffix-gen
                               hash-prefix (gen/elements ["#/" "#" "" "#!"])]
                  (let [hash (str hash-prefix (str/join "/" segments) suffix)]
                    (= (router/normalize-location-path "/" hash)
                       (router/normalize-location-path "/index.html" hash)
                       (router/normalize-location-path "" hash)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest normalize-location-path-non-root-pathname-wins-over-hash-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [path-segments non-empty-segments-gen
                               hash-segments segments-gen
                               suffix suffix-gen
                               slashes slashes-gen]
                  (= (canonical path-segments)
                     (router/normalize-location-path
                      (str "/" (str/join "/" path-segments) slashes)
                      (str "#/" (str/join "/" hash-segments) suffix)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- with-browser-location
  [pathname hash f]
  (let [original-descriptor (js/Object.getOwnPropertyDescriptor js/globalThis "location")]
    (js/Object.defineProperty js/globalThis "location"
                              #js {:value #js {:pathname pathname :hash hash}
                                   :configurable true
                                   :writable true})
    (try
      (f)
      (finally
        (if original-descriptor
          (js/Object.defineProperty js/globalThis "location" original-descriptor)
          (js/Reflect.deleteProperty js/globalThis "location"))))))

(def ^:private browser-location-gen
  (gen/one-of
   [(gen/fmap (fn [[pathname segments slashes suffix]]
                {:pathname pathname
                 :hash (str "#/" (str/join "/" segments) slashes suffix)
                 :expected (canonical segments)})
              (gen/tuple root-pathname-gen non-empty-segments-gen slashes-gen suffix-gen))
    (gen/fmap (fn [[path-segments hash-segments slashes suffix]]
                {:pathname (str "/" (str/join "/" path-segments) slashes)
                 :hash (str "#/" (str/join "/" hash-segments) suffix)
                 :expected (canonical path-segments)})
              (gen/tuple non-empty-segments-gen segments-gen slashes-gen suffix-gen))]))

(deftest current-path-resolves-hash-deep-links-from-browser-location-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [pathname hash expected]} browser-location-gen]
                  (= expected
                     (with-browser-location pathname hash router/current-path))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest default-store-state-seeds-router-path-from-browser-location-property-test
  (let [result (tc/quick-check
                60
                (prop/for-all [{:keys [pathname hash expected]} browser-location-gen]
                  (= expected
                     (with-browser-location
                       pathname hash
                       #(get-in (system/default-store-state) [:router :path])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private account-surfaces-effect
  [:effects/load-surface-module :account-surfaces])

(def ^:private trade-path-gen
  (gen/fmap (fn [[base seg suffix]]
              (case base
                :empty ""
                :root (str "/" suffix)
                :index (str "/index.html" suffix)
                :trade (str "/trade" suffix)
                :asset (str "/trade/" seg suffix)))
            (gen/tuple (gen/elements [:empty :root :index :trade :asset])
                       segment-gen
                       suffix-gen)))

(def ^:private non-trade-path-gen
  (gen/fmap (fn [[segments suffix]]
              (str "/" (str/join "/" segments) suffix))
            (gen/tuple (gen/such-that
                        (fn [segments] (not (str/starts-with? (first segments) "trade")))
                        non-empty-segments-gen)
                       suffix-gen)))

(defn- navigate-effects
  [path surface-ready? surface-loading?]
  (with-redefs [surface-modules/surface-ready? (fn [_ _] surface-ready?)
                surface-modules/surface-loading? (fn [_ _] surface-loading?)]
    (navigation/navigate {} path)))

(deftest navigating-to-any-trade-route-spelling-loads-account-surfaces-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [path trade-path-gen]
                  (= 1 (count (filter #(= account-surfaces-effect %)
                                      (navigate-effects path false false))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-surfaces-load-only-when-on-trade-route-and-not-ready-or-loading-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [trade-path trade-path-gen
                               other-path non-trade-path-gen
                               ready? gen/boolean
                               loading? gen/boolean]
                  (and (= (not (or ready? loading?))
                          (boolean (some #{account-surfaces-effect}
                                         (navigate-effects trade-path ready? loading?))))
                       (not-any? #{account-surfaces-effect}
                                 (navigate-effects other-path false false)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
