(ns hyperopen.vaults.screener.saved-views-runner-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.vaults.screener.model :as model]
            [hyperopen.vaults.screener.runner :as runner]))

(def attempts-per-vault 3)

(def retry-delay-unit-ms 5000)

(def portfolio
  {:all-time {:accountValueHistory [[1 "1"]] :pnlHistory [[1 "0"]]}})

(def gen-run-case
  (gen/let [addresses (gen/fmap (comp vec distinct)
                                (gen/vector (gen/elements ["0xa" "0xb" "0xc" "0xd"]) 1 3))
            budgets (gen/vector (gen/choose 0 5) (count addresses))
            view-refresh? gen/boolean
            members (gen/vector (gen/elements ["0xa" "0xb" "0xc" "0xd"]) 0 3)]
    {:addresses addresses
     :failures-before-success (zipmap addresses budgets)
     :view-refresh? view-refresh?
     :members (vec (distinct members))}))

(defn- initial-store
  [{:keys [addresses view-refresh? members]}]
  (atom (cond-> {:vaults-ui {:screener (model/normalize-config {:criteria [{:metric :sharpe :value "1"}]
                                                                 :min-history-points 0})}
                 :vaults {:screener {:run {:id 1
                                           :status :running
                                           :config (model/normalize-config {:min-history-points 0})
                                           :addresses addresses
                                           :total (count addresses)
                                           :done 0 :cached 0 :fetched 0 :failed 0
                                           :interval-ms model/request-interval-ms}
                                     :results {}}
                          :saved-views []}}
          view-refresh?
          (-> (assoc-in [:vaults :screener :run :saved-view-id] "v")
              (assoc-in [:vaults :saved-views]
                        [{:id "v"
                          :name "Kept"
                          :scope :pass
                          :membership :update
                          :config (model/normalize-config {:criteria [{:metric :sharpe :value "1"}]
                                                           :min-history-points 0})
                          :members members
                          :metrics-by-address {}
                          :unfetched []}])))))

(defn- run-deps
  [store {:keys [failures-before-success]} events toasts]
  (let [clock (atom 1000000)
        requests (atom {})]
    {:store store
     :now-ms (fn [] @clock)
     :sleep-ms! (fn [ms]
                  (swap! events conj [:sleep ms])
                  (swap! clock + ms)
                  (js/Promise.resolve nil))
     :request-vault-details! (fn [address _opts]
                               (swap! events conj [:request address])
                               (let [n (get (swap! requests update address (fnil inc 0)) address)]
                                 (if (<= n (get failures-before-success address 0))
                                   (js/Promise.reject (js/Error. "boom"))
                                   (js/Promise.resolve {:portfolio portfolio :allow-deposits? true}))))
     :load-record! (fn [_] (js/Promise.resolve nil))
     :persist-record! (fn [_ _] nil)
     :persist-index! (fn [_ _] nil)
     :compute-metrics (fn [_ window] {:point-count 30 :values {:sharpe 2} :window window})
     :show-toast! (fn [_ kind message] (swap! toasts conj [kind message]))}))

(defn- observe-run!
  [run-case]
  (runner/reset-runner-state!)
  (let [store (initial-store run-case)
        events (atom [])
        toasts (atom [])]
    (-> (runner/start-run! (run-deps store run-case events toasts) 1)
        (.then (fn [_]
                 {:case run-case
                  :events @events
                  :toasts @toasts
                  :run (get-in @store [:vaults :screener :run])
                  :results (get-in @store [:vaults :screener :results])})))))

(defn- observe-all!
  [cases]
  (reduce (fn [acc run-case]
            (.then acc (fn [observed]
                         (.then (observe-run! run-case) #(conj observed %)))))
          (js/Promise.resolve [])
          cases))

(defn- sleeps-between-attempts
  [events address]
  (loop [[event & more] events seen 0 sleeps [] acc []]
    (cond
      (nil? event) acc
      (= [:request address] event) (recur more (inc seen) [] (if (pos? seen) (conj acc sleeps) acc))
      (= :sleep (first event)) (recur more seen (conj sleeps (second event)) acc)
      :else (recur more seen sleeps acc))))

(defn- retries-follow-the-failure-budget?
  [{:keys [case events run results]}]
  (let [budgets (:failures-before-success case)]
    (and (every? (fn [[address budget]]
                   (let [tries (min (inc budget) attempts-per-vault)
                         gaps (sleeps-between-attempts events address)]
                     (and (= tries (count (filter #{[:request address]} events)))
                          (= (>= budget attempts-per-vault) (some? (get-in results [address :error])))
                          (every? true? (map-indexed (fn [i sleeps]
                                                       (boolean (some #{(* (inc i) retry-delay-unit-ms)} sleeps)))
                                                     gaps)))))
                 budgets)
         (= (reduce + (map #(min % (dec attempts-per-vault)) (vals budgets)))
            (or (:retries run) 0))
         (= (count (filter #(>= % attempts-per-vault) (vals budgets)))
            (:failed run)))))

(defn- toast-reports-unloaded-vaults?
  [{:keys [case toasts]}]
  (let [failed (count (filter #(>= % attempts-per-vault) (vals (:failures-before-success case))))
        phrase (str failed (if (= 1 failed) " vault" " vaults") " couldn't be loaded")
        [[kind message]] toasts]
    (and (= 1 (count toasts))
         (= :success kind)
         (if (:view-refresh? case)
           (and (str/starts-with? message "Refreshed “Kept”: ")
                (= (pos? failed) (str/includes? message (str phrase " (members kept)"))))
           (and (str/starts-with? message "Vault screen ready: ")
                (= (pos? failed) (str/includes? message (str phrase " — Run again to retry them."))))))))

(defn- check-observed
  [observed check]
  (tc/quick-check (count observed)
                  (prop/for-all [outcome (gen/elements observed)]
                    (check outcome))))

(deftest failed-requests-are-retried-with-growing-waits-and-reported-property-test
  (async done
    (-> (observe-all! (gen/sample gen-run-case 120))
        (.then (fn [observed]
                 (runner/reset-runner-state!)
                 (let [retry-result (check-observed observed retries-follow-the-failure-budget?)
                       toast-result (check-observed observed toast-reports-unloaded-vaults?)]
                   (is (true? (:pass? retry-result)) (pr-str (:shrunk retry-result)))
                   (is (true? (:pass? toast-result)) (pr-str (:shrunk toast-result))))
                 (done)))
        (.catch (async-support/unexpected-error done)))))
