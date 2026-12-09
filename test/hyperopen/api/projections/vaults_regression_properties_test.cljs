(ns hyperopen.api.projections.vaults-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.projections.vaults :as vaults]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.vaults.application.route-loading :as route-loading]
            [hyperopen.vaults.detail.performance :as performance]
            [hyperopen.vaults.effects :as vault-effects]
            [hyperopen.views.vaults.detail-vm :as detail-vm]
            [hyperopen.views.vaults.detail.hero :as hero]))

(def ^:private user-scoped-keys
  [:follower-state :max-distributable :max-withdrawable])

(def ^:private hex-char-gen
  (gen/elements (vec "0123456789abcdefABCDEF")))

(def ^:private address-gen
  (gen/fmap #(str "0x" (apply str %))
            (gen/vector hex-char-gen 40)))

(defn- canonical
  [address]
  (some-> address str/lower-case))

(def ^:private public-detail-value-gen
  (gen/one-of [gen/small-integer
               gen/string-alphanumeric
               gen/boolean
               (gen/vector gen/small-integer 0 3)]))

(def ^:private public-detail-fields-gen
  (gen/map (gen/elements [:name :leader :description :tvl :apr :allow-deposits?
                          :leader-commission :leader-fraction :relationship])
           public-detail-value-gen
           {:max-elements 6}))

(defn- user-scoped-fields-gen
  [viewer]
  (gen/fmap (fn [[present equity pnl distributable withdrawable]]
              (cond-> {}
                (contains? present :follower-state)
                (assoc :follower-state {:user viewer
                                        :vault-equity equity
                                        :all-time-pnl pnl})
                (contains? present :max-distributable)
                (assoc :max-distributable distributable)
                (contains? present :max-withdrawable)
                (assoc :max-withdrawable withdrawable)))
            (gen/tuple (gen/fmap set (gen/vector (gen/elements user-scoped-keys) 0 3))
                       (gen/choose 1 1000000)
                       (gen/choose -50000 50000)
                       (gen/choose 0 1000000)
                       (gen/choose 0 1000000))))

(def ^:private details-case-gen
  (gen/bind (gen/tuple address-gen
                       (gen/one-of [(gen/return nil) address-gen])
                       address-gen)
            (fn [[vault viewer follower]]
              (gen/fmap (fn [[public user-scoped]]
                          {:vault vault
                           :viewer viewer
                           :payload (merge public user-scoped)})
                        (gen/tuple public-detail-fields-gen
                                   (user-scoped-fields-gen follower))))))

(deftest vault-details-success-keeps-viewer-scoped-fields-out-of-public-details-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [vault viewer payload]} details-case-gen]
                  (let [state (vaults/apply-vault-details-success {} vault viewer payload)
                        vault* (canonical vault)
                        viewer* (canonical viewer)
                        public (get-in state [:vaults :details-by-address vault*])
                        viewer-entry (get-in state [:vaults :viewer-details-by-address vault* viewer*])]
                    (if viewer*
                      (and (= (apply dissoc payload user-scoped-keys) public)
                           (= payload viewer-entry)
                           (= #{viewer*} (set (keys (get-in state [:vaults :viewer-details-by-address vault*])))))
                      (and (= payload public)
                           (nil? (get-in state [:vaults :viewer-details-by-address])))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- sync-thenable
  [value]
  (js-obj "then" (fn [f]
                   (let [next-value (try
                                      (f value)
                                      (catch :default _ nil))]
                     (if (and (some? next-value)
                              (fn? (.-then next-value)))
                       next-value
                       (sync-thenable next-value))))
          "catch" (fn [_] (sync-thenable value))))

(deftest vault-details-effect-stores-payload-under-requesting-viewer-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [vault viewer payload]} details-case-gen]
                  (let [store (atom {:router {:path (str "/vaults/" vault)}})
                        vault* (canonical vault)
                        viewer* (canonical viewer)]
                    (vault-effects/api-fetch-vault-details!
                     {:store store
                      :vault-address vault*
                      :user-address viewer*
                      :request-vault-details! (fn [_ _] (sync-thenable payload))
                      :begin-vault-details-load vaults/begin-vault-details-load
                      :apply-vault-details-success vaults/apply-vault-details-success
                      :apply-vault-details-error vaults/apply-vault-details-error
                      :opts {:skip-route-gate? true}})
                    (if viewer*
                      (and (= payload (get-in @store [:vaults :viewer-details-by-address vault* viewer*]))
                           (= (apply dissoc payload user-scoped-keys)
                              (get-in @store [:vaults :details-by-address vault*])))
                      (= payload (get-in @store [:vaults :details-by-address vault*]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- spectating-state
  [wallet spectated]
  (cond-> {:wallet {:address wallet}}
    spectated (assoc :account-context {:spectate-mode {:active? true
                                                       :address spectated}})))

(def ^:private viewer-identity-gen
  (gen/tuple address-gen
             address-gen
             (gen/one-of [(gen/return nil) address-gen])))

(defn- effective-viewer
  [wallet spectated]
  (canonical (or spectated wallet)))

(deftest vault-route-loads-details-and-equities-for-the-effective-viewer-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[vault wallet spectated] viewer-identity-gen]
                  (let [state (assoc (spectating-state wallet spectated)
                                     :router {:path (str "/vaults/" vault)})
                        expected-viewer (effective-viewer wallet spectated)
                        detail-effects (route-loading/load-vault-detail state vault)
                        list-effects (route-loading/load-vaults state)]
                    (and (some #{[:effects/api-fetch-vault-details (canonical vault) expected-viewer]}
                               detail-effects)
                         (some #{[:effects/api-fetch-user-vault-equities expected-viewer]}
                               list-effects)
                         (not-any? #(and (= :effects/api-fetch-vault-details (first %))
                                         (not= expected-viewer (nth % 2)))
                                   detail-effects)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private viewer-follower-case-gen
  (gen/hash-map :vault address-gen
                :fetcher address-gen
                :wallet address-gen
                :spectated (gen/one-of [(gen/return nil) address-gen])
                :viewer-is-fetcher? gen/boolean
                :follower-source (gen/elements [:follower-state :followers-list])
                :other-follower address-gen
                :equity (gen/choose 1 1000000)
                :pnl (gen/choose 1 50000)))

(defn- viewer-follower-case->state
  [{:keys [vault fetcher wallet spectated viewer-is-fetcher? follower-source
           other-follower equity pnl]}]
  (let [[wallet* spectated*] (cond
                               (not viewer-is-fetcher?) [wallet spectated]
                               spectated [wallet (str/upper-case fetcher)]
                               :else [fetcher nil])
        viewer-row {:user fetcher
                    :vault-equity equity
                    :all-time-pnl pnl}
        other-row {:user other-follower
                   :vault-equity (+ equity 7)
                   :all-time-pnl (+ pnl 3)}
        payload (cond-> {:name "Vault"
                         :tvl 1000}
                  (= :follower-state follower-source)
                  (assoc :follower-state viewer-row
                         :followers [other-row])
                  (= :followers-list follower-source)
                  (assoc :followers [other-row viewer-row]))]
    {:state (-> (spectating-state wallet* spectated*)
                (assoc :router {:path (str "/vaults/" (canonical vault))})
                (vaults/apply-vault-details-success vault fetcher payload))
     :viewer (effective-viewer wallet* spectated*)
     :other-follower (canonical other-follower)}))

(deftest vault-detail-vm-shows-follower-metrics-only-to-the-viewer-they-belong-to-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [fetcher equity pnl] :as case} viewer-follower-case-gen]
                  (let [{:keys [state viewer other-follower]} (viewer-follower-case->state case)
                        metrics (:metrics (detail-vm/vault-detail-vm state {:now-ms 1700000000000}))]
                    (cond
                      (= viewer (canonical fetcher))
                      (and (= equity (:your-deposit metrics))
                           (= pnl (:all-time-earned metrics)))

                      (= viewer other-follower)
                      (= (+ equity 7) (:your-deposit metrics))

                      :else
                      (and (nil? (:your-deposit metrics))
                           (nil? (:all-time-earned metrics)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private range-summary-case-gen
  (gen/hash-map :vault address-gen
                :snapshot-range (gen/elements [:day :week :month :all-time])
                :start-value (gen/choose 1000 1000000)
                :pnl-permille (gen/choose -500 500)
                :decoy-offset (gen/choose 5 90)))

(deftest vault-detail-vm-range-returns-come-from-the-vault-portfolio-summary-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [vault snapshot-range start-value pnl-permille decoy-offset]} range-summary-case-gen]
                  (let [vault* (canonical vault)
                        pnl (/ (* start-value pnl-permille) 1000)
                        expected (/ (* 100 pnl-permille) 1000)
                        t0 1690000000000
                        t1 (+ t0 (* 60 60 1000))
                        summary {:accountValueHistory [[t0 start-value] [t1 (+ start-value pnl)]]
                                 :pnlHistory [[t0 0] [t1 pnl]]}
                        state (-> {:router {:path (str "/vaults/" vault*)}
                                   :vaults {:merged-index-rows [{:vault-address vault*
                                                                 :snapshot-by-key {snapshot-range [(+ 1 expected decoy-offset)]}}]}}
                                  (vaults/apply-vault-details-success vault* nil {:name "Vault"
                                                                                  :portfolio {snapshot-range summary}}))
                        vm (detail-vm/vault-detail-vm state {:now-ms t1})
                        range-return (get-in vm [:snapshot snapshot-range])
                        close? (fn [value]
                                 (and (number? value)
                                      (< (js/Math.abs (- expected value)) 1e-6)))]
                    (and (close? range-return)
                         (or (not= :month snapshot-range)
                             (close? (get-in vm [:metrics :past-month-return])))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private day-ms
  86400000)

(def ^:private long-history-ranges
  [:three-month :six-month :one-year :two-year])

(def ^:private all-time-history-case-gen
  (gen/hash-map :end-ms (gen/choose 1700000000 1800000000)
                :recent-offsets (gen/fmap #(conj (set %) 0) (gen/vector (gen/choose 1 79) 0 5))
                :old-offsets (gen/fmap set (gen/vector (gen/choose 800 1500) 0 5))
                :account-seed (gen/choose 1000 100000)
                :pnl-seed (gen/choose -5000 5000)
                :snapshot-range (gen/elements long-history-ranges)
                :direct? gen/boolean))

(defn- history-rows
  [end-ms offsets seed]
  (->> offsets
       (map (fn [offset]
              [(- end-ms (* offset day-ms)) (+ seed (* 3 offset))]))
       (sort-by first)
       vec))

(deftest vault-range-summary-derives-long-ranges-from-all-time-history-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [end-ms recent-offsets old-offsets account-seed pnl-seed
                                       snapshot-range direct?]} all-time-history-case-gen]
                  (let [end-ms* (* 1000 end-ms)
                        offsets (into recent-offsets old-offsets)
                        all-time {:accountValueHistory (history-rows end-ms* offsets account-seed)
                                  :pnlHistory (history-rows end-ms* offsets pnl-seed)}
                        direct-summary {:accountValueHistory [[end-ms* 1]]
                                        :pnlHistory [[end-ms* 0]]}
                        details {:portfolio (cond-> {:all-time all-time}
                                              direct? (assoc snapshot-range direct-summary))}
                        summary (performance/portfolio-summary-by-range details snapshot-range)
                        recent-pnl (history-rows end-ms* recent-offsets pnl-seed)
                        pnl-baseline (second (first recent-pnl))]
                    (if direct?
                      (= direct-summary summary)
                      (and (= (history-rows end-ms* recent-offsets account-seed)
                              (:accountValueHistory summary))
                           (= (mapv (fn [[t v]] [t (- v pnl-baseline)]) recent-pnl)
                              (:pnlHistory summary)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- metric-card-value
  [section label]
  (let [card (hiccup/find-first-node section
                                     (fn [node]
                                       (and (vector? node)
                                            (some #{label} (hiccup/direct-texts
                                                            (first (filter vector? (hiccup/node-children node))))))))]
    (last (hiccup/collect-strings card))))

(deftest vault-hero-month-return-keeps-two-decimal-places-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [hundredths (gen/choose -99999 99999)]
                  (let [month-return (/ hundredths 100)
                        section (hero/hero-section {:vault-address "0x1234567890abcdef1234567890abcdef12345678"
                                                    :name "Vault"
                                                    :metrics {:past-month-return month-return}}
                                                   {})
                        text (metric-card-value section "Past Month Return")
                        [_ digits] (re-find #"([0-9.,]+)%" (or text ""))
                        parsed (some-> digits (str/replace "," "") js/parseFloat)]
                    (and (some? (re-find #"\.\d{2}%" (or text "")))
                         (< (js/Math.abs (- (js/Math.abs month-return) parsed)) 1e-9)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
