(ns hyperopen.portfolio.optimizer.infrastructure.holdings-preseed-watcher-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.holdings-readiness :as readiness]
            [hyperopen.portfolio.optimizer.arrived-holdings :as arrived-holdings]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.defaults :as optimizer-defaults]
            [hyperopen.portfolio.optimizer.infrastructure.draft-autosave :as draft-autosave]
            [hyperopen.startup.runtime.account-state :as account-state]))

(def ^:private address-a
  "0x1111111111111111111111111111111111111111")

(def ^:private address-b
  "0x2222222222222222222222222222222222222222")

(def ^:private new-page
  {:router {:path "/portfolio/optimize/new"}
   :wallet {:address address-a}
   :portfolio {:optimizer {:draft nil}}})

(def ^:private arrived
  (arrived-holdings/with-arrived-holdings
   (merge new-page arrived-holdings/with-spot-tokens)))

(def ^:private all-parts
  arrived-holdings/awaited-parts-with-spot-tokens)

(def ^:private nothing-arrived
  (reduce arrived-holdings/without-part arrived all-parts))

(def ^:private touched-draft
  (assoc (optimizer-defaults/default-draft)
         :universe [{:instrument-id "perp:BTC" :market-type :perp :coin "BTC"}]))

(def ^:private fill-in
  [[:actions/restore-or-preseed-portfolio-optimizer-draft "/portfolio/optimize/new"]])

(defn- watch!
  "Installs the watcher on a page in `state`. Notes the fills asked for and the
   timers it starts."
  ([state] (watch! state nil))
  ([state route-baseline-state]
   (let [page {:store (atom state)
               :fills (atom [])
               :timers (atom [])}]
     (draft-autosave/install-holdings-preseed-watcher!
      {:store (:store page)
       :route-baseline-state route-baseline-state
       :dispatch! (fn [_store _event actions] (swap! (:fills page) conj actions))
       :set-timeout-fn (fn [f delay-ms] (swap! (:timers page) conj {:run f :delay-ms delay-ms}))})
     page)))

(defn- arrives!
  [{:keys [store]} part]
  (arrived-holdings/arrives! store arrived part))

(deftest the-holdings-are-filled-in-once-when-the-last-part-arrives-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [parts (gen/shuffle all-parts)]
                  (let [{:keys [store fills] :as page} (watch! nothing-arrived)]
                    (run! #(arrives! page %) (butlast parts))
                    (and (= [] @fills)
                         (do
                           (arrives! page (last parts))
                           (= [fill-in] @fills))
                         (do
                           (swap! store assoc-in [:webdata2 :clearinghouseState :time] 1)
                           (swap! store assoc :unrelated 1)
                           (= [fill-in] @fills))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest a-token-that-shares-its-name-with-a-perp-waits-for-its-own-price-test
  (let [account (assoc-in arrived [:spot :clearinghouse-state :balances]
                          [{:coin "PURR" :token 1 :total "10" :hold "0"}])
        {:keys [store fills timers] :as page}
        (watch! (arrived-holdings/without-part account :market-list))]
    (swap! store assoc-in [:spot :meta] (get-in arrived [:spot :meta]))
    (run! #((:run %)) @timers)
    (is (= [] @fills))
    (is (readiness/waiting? @store))
    (arrives! page :market-list)
    (is (= [fill-in] @fills))))

(deftest what-arrived-before-the-watcher-is-filled-in-as-well-test
  (is (= [fill-in] @(:fills (watch! arrived nothing-arrived))))
  (is (= [] @(:fills (watch! arrived arrived)))
      "the page was entered with the holdings there, and asked for them itself")
  (is (= [fill-in] @(:fills (watch! arrived (dissoc arrived :wallet)))))
  (is (= [fill-in] @(:fills (watch! arrived (assoc-in arrived [:wallet :address] address-b))))))

(deftest only-an-untouched-new-draft-is-filled-in-test
  (doseq [[label state] {"another page" (assoc-in nothing-arrived [:router :path] "/trade")
                         "another optimizer page" (assoc-in nothing-arrived [:router :path]
                                                            "/portfolio/optimize/scn_1")
                         "an edited draft" (assoc-in nothing-arrived contracts/draft-path touched-draft)
                         "no account" (dissoc nothing-arrived :wallet)}]
    (testing label
      (let [{:keys [fills timers] :as page} (watch! state)]
        (run! #(arrives! page %) all-parts)
        (is (= [] @fills))
        (is (= [] @timers))))))

(def ^:private venue-missing
  (arrived-holdings/without-part arrived :venue))

(defn- run-timer!
  [{:keys [timers]} n]
  ((:run (nth @timers n))))

(deftest a-venue-that-does-not-answer-holds-up-the-holdings-for-a-limited-time-test
  (let [{:keys [store fills timers] :as page} (watch! venue-missing nothing-arrived)]
    (is (= [20000] (mapv :delay-ms @timers)))
    (swap! store assoc-in [:webdata2 :clearinghouseState :time] 1)
    (is (= 1 (count @timers)) "one limit for one stay on the account")
    (is (= [] @fills))
    (run-timer! page 0)
    (is (= [fill-in] @fills))
    (arrives! page :venue)
    (is (= [fill-in] @fills) "what comes later does not fill in again")))

(deftest a-wait-from-before-the-page-was-entered-is-limited-as-well-test
  (let [{:keys [fills timers] :as page} (watch! venue-missing venue-missing)]
    (is (= [20000] (mapv :delay-ms @timers)))
    (run-timer! page 0)
    (is (= [fill-in] @fills)))
  (is (= [] @(:timers (watch! arrived arrived))))
  (is (= [] @(:timers (watch! nothing-arrived nothing-arrived)))
      "the account itself is waited for without a limit"))

(deftest the-limit-starts-once-the-account-is-known-test
  (let [{:keys [timers] :as page} (watch! nothing-arrived)]
    (run! #(arrives! page %) [:venue-list :spot-balances :base-perps :market-list])
    (is (= [] @timers))
    (arrives! page :account-type)
    (is (= 1 (count @timers)))))

(defn- show-account!
  [{:keys [store]} address]
  (swap! store #(-> %
                    (assoc-in [:wallet :address] address)
                    account-state/reset-account-surface-state)))

(deftest the-next-account-does-not-inherit-the-limit-test
  (let [{:keys [store] :as page} (watch! venue-missing nothing-arrived)]
    (show-account! page address-b)
    (let [state @store]
      (run-timer! page 0)
      (is (identical? state @store)))))

(deftest the-limit-of-an-account-ends-with-the-stay-on-it-test
  (let [{:keys [store fills timers] :as page} (watch! venue-missing nothing-arrived)]
    (show-account! page address-b)
    (show-account! page address-a)
    (run! #(arrives! page %) [:spot-balances :base-perps :account-type])
    (is (= 2 (count @timers)))
    (run-timer! page 0)
    (is (= [] @fills))
    (is (readiness/waiting? @store))
    (run-timer! page 1)
    (is (= [fill-in] @fills))))

(deftest a-limit-that-is-no-longer-needed-changes-nothing-test
  (let [{:keys [store timers] :as page} (watch! venue-missing nothing-arrived)]
    (arrives! page :venue)
    (let [state @store]
      (run-timer! page 0)
      (is (identical? state @store)))
    (swap! store update :perp-dexs conj "flx")
    (is (= 2 (count @timers)) "a later wait has a limit of its own")
    (run-timer! page 1)
    (is (readiness/arrived? @store))))

(deftest an-account-of-unknown-value-is-not-filled-in-at-the-limit-test
  (let [{:keys [store fills timers] :as page}
        (watch! (reduce arrived-holdings/without-part arrived [:market-list :venue])
                nothing-arrived)]
    (run-timer! page 0)
    (is (= [] @fills))
    (is (readiness/waiting? @store))
    (arrives! page :market-list)
    (is (= [fill-in] @fills) "the venue is no longer waited for")
    (run! #(run-timer! page %) (range 1 (count @timers)))
    (is (= [fill-in] @fills))))
