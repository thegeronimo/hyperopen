(ns hyperopen.vaults.application.user-equity-surfaces-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.surface-service :as surface-service]
            [hyperopen.funding.test-support.hyperevm-transfer :as fixture]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.vaults.infrastructure.user-equity-poller :as poller]
            [hyperopen.views.account-info.derived-cache :as derived-cache]
            [hyperopen.views.account-info.projections.hyperevm-funds :as hyperevm-funds]
            [hyperopen.views.portfolio.format :as portfolio-format]
            [hyperopen.views.portfolio.funds-locations :as funds-locations]
            [hyperopen.views.portfolio.summary-cards :as summary-cards]
            [hyperopen.views.portfolio.test-support :as portfolio-support]
            [hyperopen.views.portfolio.vm :as portfolio-vm]))

(def ^:private other-account
  "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

(defn- reset-caches!
  []
  (hyperevm-funds/reset-hyperevm-funds-cache!)
  (derived-cache/reset-derived-cache!)
  (portfolio-vm/reset-portfolio-vm-cache!)
  (reset! portfolio-vm/last-metrics-request nil))

(defn- page-state
  [mode]
  (let [funded (assoc-in (fixture/state) [:router :path] "/portfolio")]
    (-> (merge portfolio-support/sample-state
               (select-keys funded [:wallet :spot :webdata2 :asset-selector :hyperevm :router :borrow-lend]))
        (assoc :account {:mode mode
                         :abstraction-raw (get {:classic "default" :unified "unifiedAccount"} mode)}))))

(defn- with-vaults
  [state vaults decoy]
  (-> state
      (assoc :vaults vaults)
      (assoc-in [:webdata2 :totalVaultEquity] decoy)))

(def ^:private cents-gen
  (gen/choose -100000000 100000000))

(def ^:private raw-amount-gen
  (gen/one-of [(gen/fmap #(/ % 100) cents-gen)
               (gen/fmap #(str (/ % 100)) cents-gen)]))

(defn- parsed
  [raw]
  (if (string? raw) (js/Number raw) raw))

(def ^:private vault-scenario-gen
  (gen/let [amounts (gen/vector raw-amount-gen 0 5)
            decoy (gen/one-of [(gen/return nil) raw-amount-gen])
            scenario (gen/elements [:ready :ready :first-load :other-address :error :bad-row])
            mode (gen/elements [:classic :unified])]
    (let [rows (mapv (fn [raw] {:equity-raw raw}) amounts)
          owner fixture/owner]
      {:scenario scenario
       :mode mode
       :decoy decoy
       :sum (reduce + 0 (map parsed amounts))
       :vaults (case scenario
                 :ready {:user-equities rows :user-equities-for-address owner}
                 :first-load {:user-equities [] :user-equities-for-address nil}
                 :other-address {:user-equities rows :user-equities-for-address other-account}
                 :error {:user-equities rows
                         :user-equities-for-address owner
                         :user-equities-error-for-address owner}
                 :bad-row {:user-equities (conj rows {:equity-raw "abc"})
                           :user-equities-for-address owner})})))

(defn- summary-rows
  [card]
  (into {}
        (map (fn [row]
               (let [[label value] (hiccup/node-children row)]
                 [(str/join "" (hiccup/collect-strings label))
                  (str/join "" (hiccup/collect-strings value))])))
        (hiccup/find-all-nodes card #(contains? (hiccup/node-class-set %) "summary-kv-row"))))

(defn- portfolio-surfaces
  [state]
  (reset-caches!)
  (let [view-model (portfolio-vm/portfolio-vm state)
        summary (:summary view-model)]
    {:summary summary
     :card-rows (summary-rows (summary-cards/summary-card view-model))
     :funds-total (:total (funds-locations/funds-locations-model state summary))}))

(defn- close?
  [a b]
  (and (number? a) (number? b) (< (Math/abs (- a b)) 1e-6)))

(deftest portfolio-summary-and-funds-strip-count-vault-rows-and-never-read-unknown-as-zero-property-test
  (let [baseline-total (into {}
                             (map (fn [mode]
                                    [mode (get-in (portfolio-surfaces
                                                   (with-vaults (page-state mode)
                                                                {:user-equities []
                                                                 :user-equities-for-address fixture/owner}
                                                                nil))
                                                  [:summary :total-equity])]))
                             [:classic :unified])
        result (tc/quick-check
                100
                (prop/for-all [{:keys [scenario mode decoy sum vaults]} vault-scenario-gen]
                  (let [{:keys [summary card-rows funds-total]}
                        (portfolio-surfaces (with-vaults (page-state mode) vaults decoy))
                        ready? (= :ready scenario)
                        unavailable? (contains? #{:error :bad-row} scenario)]
                    (if ready?
                      (and (close? sum (:vault-equity summary))
                           (close? (+ (get baseline-total mode) sum) (:total-equity summary))
                           (= (portfolio-format/format-currency (:vault-equity summary))
                              (get card-rows "Vault Equity"))
                           (= (portfolio-format/format-currency (:total-equity summary))
                              (get card-rows "Total Equity"))
                           (true? (:known? funds-total)))
                      (and (nil? (:vault-equity summary))
                           (nil? (:total-equity summary))
                           (= "--" (get card-rows "Vault Equity"))
                           (= "--" (get card-rows "Total Equity"))
                           (false? (:known? funds-total))
                           (= (if unavailable?
                                "Vault balances unavailable"
                                "Vault balances loading")
                              (:status-text funds-total)))))))]
    (reset-caches!)
    (is (number? (:classic baseline-total)))
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private route-gen
  (gen/elements ["/trade" "/trade/BTC" "/portfolio" "/portfolio/optimize" "" "/vaults" "/leaderboard" "/staking"]))

(defn- equity-route?
  [route]
  (or (str/blank? route)
      (str/starts-with? route "/trade")
      (str/starts-with? route "/portfolio")))

(deftest vault-equity-poller-refreshes-on-trade-and-portfolio-for-any-account-mode-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [mode (gen/elements [:classic :unified :portfolio-margin nil])
                               route route-gen]
                  (let [address fixture/owner
                        store (atom {:wallet {:address address}
                                     :account {:mode mode}
                                     :router {:path route}})
                        ticks (atom [])
                        fetches (atom [])]
                    (poller/install-user-equity-poller!
                     {:store store
                      :address address
                      :fetch-user-vault-equities! (fn [_ requested _]
                                                    (swap! fetches conj requested)
                                                    (js/Promise.resolve nil))
                      :visible?-fn (constantly true)
                      :set-interval-fn (fn [tick _] (swap! ticks conj tick) :timer)
                      :clear-interval-fn (fn [_] nil)
                      :interval-ms 1000})
                    (doseq [tick @ticks] (tick))
                    (poller/stop-user-equity-poller!)
                    (and (= 1 (count @ticks))
                         (= (if (equity-route? route) [address] []) @fetches)))))]
    (poller/stop-user-equity-poller!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-bootstrap-and-fill-refresh-fetch-vault-equities-for-any-account-mode-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [mode (gen/elements [:classic :unified :portfolio-margin nil])
                               defer? gen/boolean]
                  (let [address fixture/owner
                        store (atom {:wallet {:address address}
                                     :account {:mode mode}})
                        fetches (atom [])
                        pollers (atom [])
                        deps {:store store
                              :address address
                              :defer-non-visible-account-surfaces? defer?
                              :set-timeout-fn (fn [_ _] nil)
                              :fetch-user-vault-equities! (fn [_ requested _]
                                                            (swap! fetches conj requested)
                                                            (js/Promise.resolve nil))
                              :start-user-vault-equity-poller! (fn [_ requested]
                                                                 (swap! pollers conj requested))}]
                    (surface-service/bootstrap-account-surfaces! deps)
                    (let [bootstrap-fetches @fetches
                          bootstrap-pollers @pollers]
                      (reset! fetches [])
                      (surface-service/refresh-after-user-fill! deps)
                      (and (= [address] bootstrap-fetches)
                           (= [address] bootstrap-pollers)
                           (= [address] @fetches))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
