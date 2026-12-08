(ns hyperopen.websocket.market-projection-runtime-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.websocket.market-projection-runtime :as market-runtime]))

(def ^:private legacy-object-prefix "#object[")

(def ^:private non-blank-text-gen
  (gen/fmap (fn [suffix] (str "id-" suffix)) gen/string-alphanumeric))

(def ^:private store-gen
  (gen/one-of
   [(gen/fmap (fn [contents] [:atom (atom contents)])
              (gen/map gen/keyword gen/small-integer {:max-elements 3}))
    (gen/fmap (fn [text] [:string text]) non-blank-text-gen)
    (gen/fmap (fn [k] [:keyword k]) gen/keyword)
    (gen/fmap (fn [s] [:symbol s]) gen/symbol)]))

(def ^:private legacy-store-id-gen
  (gen/fmap (fn [body] (str legacy-object-prefix "cljs.core.Atom {:val " body "}]"))
            gen/string-alphanumeric))

(defn- queue!
  ([store]
   (queue! store nil))
  ([store explicit-store-id]
   (market-runtime/queue-market-projection!
    (cond-> {:store store
             :coalesce-key [:orderbook "BTC"]
             :apply-update-fn identity
             :schedule-animation-frame! (fn [_] :frame)
             :now-ms-fn (constantly 0)
             :emit-fn (fn [_ _] nil)}
      (some? explicit-store-id) (assoc :store-id explicit-store-id)))))

(defn- snapshot-store-ids []
  (mapv :store-id (:stores (market-runtime/market-projection-telemetry-snapshot))))

(defn- with-clean-runtime [f]
  (market-runtime/reset-market-projection-runtime!)
  (try
    (f)
    (finally
      (market-runtime/reset-market-projection-runtime!))))

(defn- readable-store-id? [store-id]
  (and (string? store-id)
       (not (str/blank? store-id))
       (not (str/starts-with? store-id legacy-object-prefix))))

(defn- expected-literal-store-id [kind store]
  (case kind
    :string store
    :keyword (name store)
    :symbol (str store)
    nil))

(deftest inferred-store-id-is-readable-and-stable-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [[kind store] store-gen]
                  (with-clean-runtime
                    (fn []
                      (queue! store)
                      (let [first-ids (snapshot-store-ids)]
                        (queue! store)
                        (let [second-ids (snapshot-store-ids)
                              store-id (first first-ids)
                              literal (expected-literal-store-id kind store)]
                          (and (= 1 (count first-ids))
                               (readable-store-id? store-id)
                               (= first-ids second-ids)
                               (or (nil? literal) (= literal store-id)))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest legacy-object-store-ids-are-never-reported-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [[_ store] store-gen
                               legacy-id legacy-store-id-gen
                               explicit-store-id (gen/one-of [(gen/return nil) non-blank-text-gen])]
                  (with-clean-runtime
                    (fn []
                      (reset! market-runtime/market-projection-runtime
                              {:stores {store {:pending {}
                                               :frame-handle nil
                                               :telemetry {:store-id legacy-id}}}})
                      (let [seeded-id (first (snapshot-store-ids))]
                        (queue! store explicit-store-id)
                        (let [queued-id (first (snapshot-store-ids))]
                          (and (readable-store-id? seeded-id)
                               (readable-store-id? queued-id)
                               (or (nil? explicit-store-id)
                                   (= explicit-store-id queued-id)))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest latest-explicit-store-id-wins-over-earlier-telemetry-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [[_ store] store-gen
                               explicit-ids (gen/vector non-blank-text-gen 1 4)]
                  (with-clean-runtime
                    (fn []
                      (every? (fn [explicit-store-id]
                                (queue! store explicit-store-id)
                                (= [explicit-store-id] (snapshot-store-ids)))
                              explicit-ids)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
