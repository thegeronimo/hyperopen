(ns hyperopen.vaults.screener.saved-views-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.vaults.screener.model :as model]
            [hyperopen.vaults.screener.saved-views :as saved-views]))

(def address-pool
  ["0xa" "0xb" "0xc" "0xd" "0xe" "0xf"])

(def view-config
  (model/normalize-config {:criteria [{:metric :sharpe :value "1.0"}]}))

(def gen-result
  (gen/one-of
   [(gen/return {:error "boom"})
    (gen/fmap (fn [n] {:point-count 40 :values {:sharpe (double n)}}) (gen/choose 2 5))
    (gen/fmap (fn [n] {:point-count 40 :values {:sharpe (double n)}}) (gen/choose -3 0))]))

(def gen-refresh-case
  (let [n (count address-pool)]
    (gen/fmap
     (fn [[addresses run-count member-flags old-sharpes result-list membership]]
       (let [run-addresses (vec (take run-count addresses))
             members (vec (keep identity (map (fn [a flag] (when flag a)) address-pool member-flags)))
             old-metrics (into {} (map (fn [a x] [a {:sharpe (double x)}]) address-pool old-sharpes))]
         {:run-addresses run-addresses
          :members members
          :old-metrics (select-keys old-metrics members)
          :results (select-keys (zipmap address-pool result-list) run-addresses)
          :membership membership}))
     (gen/tuple (gen/shuffle address-pool)
                (gen/choose 0 n)
                (gen/vector gen/boolean n)
                (gen/vector (gen/choose 2 5) n)
                (gen/vector gen-result n)
                (gen/elements [:update :fixed])))))

(defn- refresh
  [{:keys [run-addresses results members old-metrics membership]}]
  (saved-views/refresh-view {:id "v"
                             :scope :pass
                             :membership membership
                             :config view-config
                             :members members
                             :metrics-by-address old-metrics
                             :unfetched []}
                            {:addresses run-addresses}
                            results
                            2000))

(defn- errored?
  [results address]
  (some? (get-in results [address :error])))

(defn- passes?
  [results address]
  (let [result (get results address)]
    (and (nil? (:error result))
         (>= (get-in result [:values :sharpe]) 1.0))))

(deftest refresh-keeps-failed-fetch-members-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [run-addresses members results] :as refresh-case} gen-refresh-case]
                  (let [refreshed (refresh refresh-case)
                        member-set (set members)
                        failed-members (filter #(and (errored? results %) (member-set %)) run-addresses)
                        refreshed-members (set (:members refreshed))
                        left (set (get-in refreshed [:last-diff :left]))]
                    (and (every? refreshed-members failed-members)
                         (not-any? left failed-members)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest refresh-members-match-reference-model-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [run-addresses members results membership] :as refresh-case} gen-refresh-case]
                  (let [refreshed (refresh refresh-case)
                        member-set (set members)
                        expected (if (= :fixed membership)
                                   members
                                   (filterv #(or (passes? results %)
                                                 (and (errored? results %) (member-set %)))
                                            run-addresses))
                        left (vec (remove (set expected) members))
                        joined (vec (remove member-set expected))]
                    (and (= expected (:members refreshed))
                         (= {:joined joined :left left} (:last-diff refreshed))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest refresh-metrics-keep-last-numbers-for-failed-members-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [run-addresses old-metrics results] :as refresh-case} gen-refresh-case]
                  (let [refreshed (refresh refresh-case)
                        member-set (set (:members refreshed))]
                    (every? (fn [address]
                              (let [actual (get-in refreshed [:metrics-by-address address])]
                                (if (errored? results address)
                                  (= (get old-metrics address) actual)
                                  (= {:sharpe (get-in results [address :values :sharpe])} actual))))
                            (filter member-set run-addresses)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest unfetched-addresses-are-exactly-the-errored-run-addresses-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [run-addresses results] :as refresh-case} gen-refresh-case]
                  (let [refreshed (refresh refresh-case)
                        expected (filterv #(errored? results %) run-addresses)
                        summary (saved-views/diff-summary (:last-diff refreshed) (:unfetched refreshed))]
                    (and (= expected (saved-views/unfetched-addresses run-addresses results))
                         (= expected (:unfetched refreshed))
                         (= (boolean (seq expected)) (str/includes? summary "members kept"))
                         (= (boolean (seq expected))
                            (some? (saved-views/unfetched-summary (:unfetched refreshed))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest build-view-unfetched-is-exactly-the-errored-run-addresses-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [run-addresses results]} gen-refresh-case
                               scope (gen/elements [:pass :pass-and-near])]
                  (let [view (saved-views/build-view {:id "v"
                                                      :name "View"
                                                      :scope scope
                                                      :membership :update
                                                      :run {:config (model/normalize-config {})
                                                            :addresses run-addresses}
                                                      :results results
                                                      :ui-config view-config
                                                      :now-ms 1000})]
                    (= (filterv #(errored? results %) run-addresses)
                       (:unfetched view)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def stored-address->normalized
  {"0xa" "0xa"
   "0XB" "0xb"
   "  0xC " "0xc"
   :0xD "0xd"
   "0xe\t" "0xe"
   "" nil
   "   " nil
   nil nil})

(deftest normalize-view-keeps-unfetched-addresses-normalized-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [stored (gen/vector (gen/elements (keys stored-address->normalized)) 0 8)
                               members (gen/vector (gen/elements address-pool) 0 4)
                               as-list? gen/boolean]
                  (let [raw {:id "v"
                             :name "View"
                             :membership "update"
                             :members members
                             :unfetched (if as-list? (apply list stored) stored)}
                        expected (vec (keep stored-address->normalized stored))
                        normalized (saved-views/normalize-view raw)
                        via-views (first (saved-views/normalize-views [raw]))]
                    (and (= expected (:unfetched normalized))
                         (= expected (:unfetched via-views))
                         (= (boolean (seq expected))
                            (some? (saved-views/unfetched-summary (:unfetched normalized))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
