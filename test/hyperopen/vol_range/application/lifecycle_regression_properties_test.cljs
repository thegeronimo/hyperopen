(ns hyperopen.vol-range.application.lifecycle-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.runtime.effect-adapters.vol-range-repair-replace :as repair-replace]
            [hyperopen.vol-range.application.journal-records :as jr]
            [hyperopen.vol-range.application.ladder-settings :as ladder-settings]
            [hyperopen.vol-range.application.lifecycle :as lifecycle]
            [hyperopen.vol-range.application.lifecycle-evidence :as evidence]
            [hyperopen.vol-range.application.planner :as planner]
            [hyperopen.vol-range.application.repair-model :as repair-model]
            [hyperopen.vol-range.application.repair-plan :as repair-plan]
            [hyperopen.vol-range.application.revalidation :as revalidation]
            [hyperopen.vol-range.application.snapshots :as snapshots]
            [hyperopen.vol-range.contracts :as contracts]
            [hyperopen.vol-range.fixtures :as fixtures]
            [hyperopen.vol-range.infrastructure.executor :as ex]
            [hyperopen.vol-range.infrastructure.reads :as reads]
            [hyperopen.vol-range.live-fixtures :as fx]
            [hyperopen.vol-range.repair-actions :as repair-actions]))

(def ^:private cloids [fx/cloid-buy-0 fx/cloid-buy-1 fx/cloid-sell-0])
(def ^:private logical-ids ["buy-0" "buy-1" "sell-0"])

(def ^:private leg-patches
  {:resting {:placement-state :accepted :order-state :resting}
   :filled {:placement-state :accepted :order-state :terminal :terminal-reason :filled}
   :rejected-terminal {:placement-state :rejected :order-state :terminal :terminal-reason :rejected}
   :not-sent-terminal {:placement-state :not-sent :order-state :terminal :terminal-reason :not-sent}
   :rejected-open {:placement-state :rejected :order-state nil}
   :unknown {:placement-state :unknown :order-state nil}
   :pending {:placement-state :pending :order-state nil}})

(def ^:private terminal-kinds [:filled :rejected-terminal :not-sent-terminal])

(defn- grid-from-kinds [kinds]
  (reduce (fn [g [cloid kind]] (update-in g [:legs cloid] merge (leg-patches kind)))
          (fx/grid)
          (map vector cloids kinds)))

(def ^:private any-kinds-gen (gen/vector (gen/elements (keys leg-patches)) 3))

(def ^:private terminal-kinds-gen (gen/vector (gen/elements terminal-kinds) 3))

(defn- not-placed-ids [grid]
  (set (keep (fn [m]
               (let [leg (get-in grid [:legs (lifecycle/current-cloid m)])]
                 (when (contains? #{:rejected :not-sent} (:placement-state leg)) (:logical-id m))))
             (vals (:members grid)))))

(deftest repair-candidates-are-empty-for-closed-or-never-placed-ladders-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [kinds (gen/frequency [[3 terminal-kinds-gen] [2 any-kinds-gen]])]
                  (let [g (grid-from-kinds kinds)
                        ids (set (map :logical-id (lifecycle/repair-candidates g)))]
                    (and (if (contains? #{:closed :not-placed} (lifecycle/status g))
                           (empty? ids)
                           true)
                         (if (lifecycle/unresolved? g) (empty? ids) true)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest repair-candidates-of-an-all-terminal-ladder-with-a-rejected-leg-are-empty-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [kinds (gen/such-that #(some #{:rejected-terminal :not-sent-terminal} %)
                                                    terminal-kinds-gen 100)]
                  (empty? (lifecycle/repair-candidates (grid-from-kinds kinds)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest repair-candidates-of-an-open-ladder-are-exactly-its-not-placed-members-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [kinds any-kinds-gen]
                  (let [g (grid-from-kinds kinds)
                        ids (set (map :logical-id (lifecycle/repair-candidates g)))]
                    (if (or (lifecycle/unresolved? g) (lifecycle/closed? g))
                      (empty? ids)
                      (= ids (not-placed-ids g))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private id-pool ["buy-0" "buy-1" "sell-0" "buy-2" "sell-1" "sell-2"])

(def ^:private proposal-gen
  (gen/let [leg-ids (gen/set (gen/elements id-pool))
            selected-pick (gen/vector gen/boolean 6)
            carried (gen/set (gen/elements id-pool))
            excluded (gen/set (gen/elements id-pool))]
    {:proposal {:legs (mapv (fn [i] {:logical-id i :price "1" :size "1"}) (sort leg-ids))
                :selected (set (filter some? (map (fn [i p] (when (and p (contains? leg-ids i)) i))
                                                  id-pool selected-pick)))
                :excluded carried}
     :excluded excluded}))

(deftest keep-exclusions-never-reselects-an-excluded-order-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [proposal excluded]} proposal-gen]
                  (let [fresh (repair-plan/keep-exclusions proposal excluded)]
                    (and (empty? (set/intersection (set (:selected fresh)) excluded))
                         (set/subset? (set (:selected fresh)) (set (:selected proposal)))
                         (set/subset? excluded (repair-plan/excluded-ids fresh))
                         (= (set/difference (set (:selected proposal)) excluded) (set (:selected fresh)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest keep-exclusions-with-nothing-excluded-is-identity-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [proposal]} proposal-gen
                               empty-exclusions (gen/elements [nil #{} []])]
                  (= proposal (repair-plan/keep-exclusions proposal empty-exclusions))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest excluded-ids-survive-a-refresh-that-drops-the-leg-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [proposal excluded]} proposal-gen]
                  (let [fresh (repair-plan/keep-exclusions proposal excluded)
                        refreshed (assoc fresh :legs [])]
                    (set/subset? excluded (repair-plan/excluded-ids refreshed)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest refresh-prices-carries-every-left-out-order-into-the-next-review-property-test
  (let [gid "grid-live"
        grid (assoc (grid-from-kinds [:resting :rejected-terminal :resting]) :scope-key (contracts/scope-key fx/scope))
        result (tc/quick-check
                150
                (prop/for-all [{:keys [proposal]} proposal-gen]
                  (let [state {:vol-range {:execution {:enabled? true :grids {gid grid}}
                                           :repair (assoc proposal :grid-id gid :status :ready)}}
                        effects (with-redefs [snapshots/current-scope (constantly fx/scope)]
                                  (repair-actions/refresh-vol-ladder-repair state))
                        selected (set (:selected proposal))
                        left-out (set/difference (into (set (map :logical-id (:legs proposal))) (:excluded proposal))
                                                 selected)]
                    (and (= [:effects/vol-range-execute :repair-preview {:grid-id gid}] (second effects))
                         (= (cond-> {:grid-id gid :status :loading} (seq left-out) (assoc :excluded left-out))
                            (get-in effects [0 1 0 1]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- num [x] (js/parseFloat (str x)))

(deftest review-summary-nets-pending-reservations-and-keeps-venue-figures-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [q (gen/choose 0 5000)
                               b (gen/choose 0 300)
                               pending-usdc (gen/choose 0 6000)
                               pending-base (gen/choose 0 400)
                               pending? gen/boolean]
                  (let [acct (fixtures/account-snapshot {:quote {:total (str q) :hold "0" :available (str q)}
                                                         :base {:total (str b) :hold "0" :available (str b)}})
                        s (repair-plan/account-summary acct (when pending? {:usdc (str pending-usdc)
                                                                            :base (str pending-base)}))]
                    (if pending?
                      (and (= (max 0 (- q pending-usdc)) (num (:available-usdc s)))
                           (= (max 0 (- b pending-base)) (num (:available-base s)))
                           (= q (num (:venue-available-usdc s)))
                           (= b (num (:venue-available-base s))))
                      (and (= q (num (:available-usdc s)))
                           (= b (num (:available-base s)))
                           (not-any? #(contains? s %) [:venue-available-usdc :venue-available-base]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private repair-scope
  {:network :hyperliquid-mainnet :account-address "0xabc" :coin "SYN/USDC" :asset-id 10001 :spot-pair-index 1})

(def ^:private plan-13-2 (planner/prepare-plan (fixtures/plan-input)))

(def ^:private funds-grid
  (let [legs (vec (map-indexed (fn [i l] (assoc l :cloid (str "0x" (.padStart (str (inc i)) 32 "0"))))
                               (:legs plan-13-2)))
        g (-> (lifecycle/new-grid {:grid-id "g" :scope repair-scope :scope-key "k" :operation-id "op"
                                   :plan-id "plan-1" :legs legs
                                   :model (select-keys (:model plan-13-2) [:anchor :volatility :tilt :shifted-anchor])
                                   :settings (ladder-settings/settings-from-plan plan-13-2 fixtures/draft-13-2)
                                   :expires-after-ms 31000 :now-ms 1000})
              (lifecycle/mark-sending "op" "a1" 1500))]
    (evidence/apply-placement-delivery
     g "op"
     {:delivery :response
      :leg-results (map-indexed (fn [i {:keys [leg-id cloid]}]
                                  (if (contains? #{"buy-0" "sell-2"} leg-id)
                                    {:cloid cloid :placement-state :rejected :reason "Post only order would have matched"}
                                    {:cloid cloid :oid (str (+ 100 i)) :placement-state :accepted :order-state :resting}))
                                legs)}
     2000)))

(def ^:private funds-market (fixtures/market-snapshot {:bbo {:bid "76.00" :ask "76.35" :observed-at-ms 1000}}))

(defn- propose-for [account pending]
  (repair-plan/propose {:grid funds-grid :market funds-market :account account :pending pending
                        :fees fixtures/synthetic-fees :now-ms 5000}))

(def ^:private proposed-legs (:legs (propose-for (fixtures/account-snapshot) nil)))

(defn- side-legs [side]
  (mapv #(select-keys % [:logical-id :side :price :size]) (filter #(= side (:side %)) proposed-legs)))

(defn- funds-case [{:keys [side venue-pct pending-pct]}]
  (let [legs (side-legs side)
        k (if (= :buy side) :usdc :base)
        need (num (k (repair-plan/repair-reservations legs fixtures/synthetic-fees)))
        amount (fn [pct] (.toFixed (* need pct 0.01) 8))
        venue (amount venue-pct)
        balance {:total venue :hold "0" :available venue}]
    {:legs legs
     :code (if (= :buy side) :repair/insufficient-usdc :repair/insufficient-base)
     :account (fixtures/account-snapshot (assoc {} (if (= :buy side) :quote :base) balance))
     :pending (assoc {:usdc "0" :base "0"} k (amount pending-pct))}))

(def ^:private funds-case-gen
  (gen/let [side (gen/elements [:buy :sell])
            venue-step (gen/choose 0 200)
            pending-step (gen/choose 0 150)]
    {:side side :venue-pct (+ venue-step 0.3) :pending-pct (+ pending-step 0.6)}))

(deftest a-shortfall-only-pending-reservations-cause-is-funds-pending-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [venue-pct pending-pct] :as c} funds-case-gen]
                  (let [{:keys [legs code account pending]} (funds-case c)
                        expected (cond (> (- venue-pct pending-pct) 100) #{}
                                       (> venue-pct 100) #{:repair/funds-pending}
                                       :else #{code})
                        funds-codes (fn [errors] (set (filter #{code :repair/funds-pending} errors)))
                        review (repair-plan/bound-errors {:account (repair-plan/account-summary account pending)
                                                          :limits nil :legs legs :fees fixtures/synthetic-fees})
                        proposal (repair-plan/proposal-status (assoc (propose-for account pending) :status :ready))
                        guard (revalidation/revalidate-repair
                               (merge (repair-plan/repair-context funds-grid)
                                      {:grid-scope repair-scope :account account :pending pending :legs legs
                                       :input {:scope repair-scope
                                               :market funds-market
                                               :fees (assoc fixtures/synthetic-fees :loaded-at-ms 1000)}
                                       :now-ms 1500}))]
                    (and (seq legs)
                         (= expected (funds-codes review))
                         (= expected (funds-codes (:errors proposal)))
                         (= expected (funds-codes (:errors guard)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest closed-storage-and-pending-refusals-each-have-their-own-text-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [codes (gen/not-empty (gen/vector (gen/elements [:grid/closed :journal/unavailable
                                                                               :repair/funds-pending])
                                                                1 4))]
                  (let [texts (repair-model/error-texts codes {:market "SYN/USDC" :base "SYN"})]
                    (and (= (count (distinct codes)) (count texts))
                         (not-any? #(str/starts-with? % "Something went wrong") texts)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private preview-case-gen
  (gen/let [{:keys [proposal excluded]} proposal-gen
            journal-ok? (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]])
            record-count (gen/choose 0 3)]
    {:legs (:legs proposal) :excluded excluded :journal-ok? journal-ok? :record-count record-count}))

(defn- stub-preview-reads! [{:keys [journal-ok? record-count legs]} proposed]
  (let [orig [reads/read-account-snapshot! reads/read-book! reads/with-book-mid ex/load!
              snapshots/account-snapshot-from-read jr/competing-reservations repair-plan/propose]]
    (set! reads/read-account-snapshot! (fn [_ _] (js/Promise.resolve {:complete? true})))
    (set! reads/read-book! (fn [_ _] (js/Promise.resolve {:complete? true :bid "1" :ask "2" :observed-at-ms 1})))
    (set! reads/with-book-mid (fn [r _] r))
    (set! ex/load! (fn [_] (js/Promise.resolve {:ok? journal-ok? :records (vec (repeat record-count {}))
                                                :error (when-not journal-ok? "storage broke")})))
    (set! snapshots/account-snapshot-from-read (fn [& _] {:status :ready}))
    (set! jr/competing-reservations (fn
                                      ([records scope] {:usdc (str (count records)) :base (:account-address scope)})
                                      ([records scope _] {:usdc (str (count records)) :base (:account-address scope)})))
    (set! repair-plan/propose (fn [args]
                                (reset! proposed args)
                                {:legs legs :unrepairable [] :selected (set (map :logical-id legs))}))
    (fn []
      (let [[account book mid load snapshot pending propose] orig]
        (set! reads/read-account-snapshot! account)
        (set! reads/read-book! book)
        (set! reads/with-book-mid mid)
        (set! ex/load! load)
        (set! snapshots/account-snapshot-from-read snapshot)
        (set! jr/competing-reservations pending)
        (set! repair-plan/propose propose)))))

(defn- preview-keeps-exclusions? [{:keys [legs excluded journal-ok? record-count] :as c}]
  (let [grid (fx/grid)
        gid (:grid-id grid)
        before (cond-> {:grid-id gid :status :loading} (seq excluded) (assoc :excluded excluded))
        store (atom {:vol-range {:execution {:grids {gid grid}} :repair before}})
        proposed (atom nil)
        restore! (stub-preview-reads! c proposed)
        deps {:live! (constantly {:input {:scope (:scope grid) :market {} :fees {:status :ok}}})
              :random-id! (fn [p] (str p "-1"))
              :now-ms! (constantly 5000)
              :post-info! (fn [& _] (js/Promise.resolve nil))}]
    (-> (repair-replace/repair-preview! store deps {:grid-id gid})
        (.then (fn [result]
                 (let [repair (get-in @store [:vol-range :repair])]
                   (if journal-ok?
                     (and (= :ok (:status result))
                          (= {:usdc (str record-count) :base fx/account} (:pending @proposed))
                          (= (set/difference (set (map :logical-id legs)) excluded) (set (:selected repair)))
                          (= (when (seq excluded) excluded) (:excluded repair)))
                     (and (= {:status :error :errors [:journal/unavailable] :error "storage broke"} result)
                          (nil? @proposed)
                          (= before repair))))))
        (.finally restore!))))

(deftest repair-preview-keeps-exclusions-and-judges-pending-reservations-property-test
  (async done
    (-> (reduce (fn [p c]
                  (.then p (fn [bad]
                             (or bad (.then (preview-keeps-exclusions? c) (fn [ok?] (when-not ok? c)))))))
                (js/Promise.resolve nil)
                (gen/sample preview-case-gen 50))
        (.then (fn [bad] (is (nil? (some-> bad (select-keys [:excluded :journal-ok? :record-count]))))))
        (.catch (fn [e] (is false (str e))))
        (.finally done))))
