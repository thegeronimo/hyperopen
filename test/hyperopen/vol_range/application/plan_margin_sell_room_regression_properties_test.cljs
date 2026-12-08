(ns hyperopen.vol-range.application.plan-margin-sell-room-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.domain.trading.precision :as precision]
            [hyperopen.vol-range.application.plan-margin :as plan-margin]
            [hyperopen.vol-range.application.planner :as planner]
            [hyperopen.vol-range.application.snapshots :as snapshots]
            [hyperopen.vol-range.domain.fees :as vr-fees]
            [hyperopen.vol-range.fixtures :as fixtures]))

(defn- dec-of [s] (precision/parse-decimal s))

(defn- num-of [x] (if x (js/parseFloat (precision/decimal->string x)) 0))

(def ^:private tenths-gen
  (gen/fmap #(.toFixed (/ % 10) 1) (gen/choose -500 500)))

(def ^:private price-gen
  (gen/fmap #(.toFixed (/ % 100) 2) (gen/choose 1 100000)))

(def ^:private fee-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap #(.toFixed (/ % 1000000) 6) (gen/choose 0 1000))
               (gen/fmap #(.toFixed (/ % 1000000) 6) (gen/choose -300 -1))]))

(def ^:private capacity-gen (gen/fmap str (gen/choose 0 1000000)))

(defn- room-of [q capacity prices fee]
  (plan-margin/sell-room {:q (some-> q dec-of)
                          :margin (when capacity {:notional-capacity capacity})
                          :sell-prices (some->> prices (mapv dec-of))
                          :fee-f (some-> fee dec-of)}))

(defn- close? [a b]
  (<= (js/Math.abs (- a b)) (* 1e-9 (max 1 (js/Math.abs a) (js/Math.abs b)))))

(deftest perp-sell-room-is-the-long-plus-a-short-priced-at-the-highest-rung-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [q tenths-gen
                               capacity capacity-gen
                               prices (gen/not-empty (gen/vector price-gen 1 5))
                               fee fee-gen]
                  (let [room (num-of (room-of q capacity prices fee))
                        long-q (max 0 (js/parseFloat q))
                        top (apply max (map js/parseFloat prices))
                        fee-rate (max 0 (if fee (js/parseFloat fee) 0))
                        per-unit (* top (+ 1 fee-rate))
                        short-capacity (max 0 (- (js/parseFloat capacity) (* long-q top fee-rate)))
                        expected (+ long-q (/ short-capacity per-unit))]
                    (and (close? room expected)
                         (>= room long-q)
                         (or (= room long-q)
                             (<= (+ (* (- room long-q) top) (* room top fee-rate))
                                 (* (js/parseFloat capacity) (+ 1 1e-9))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest perp-sell-room-without-margin-or-rung-prices-is-the-long-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [q tenths-gen
                               capacity capacity-gen
                               prices (gen/not-empty (gen/vector price-gen 1 5))
                               fee fee-gen
                               missing (gen/elements [:margin :prices :both])]
                  (let [room (room-of q
                                      (when (= :prices missing) capacity)
                                      (when (= :margin missing) prices)
                                      fee)
                        long-q (max 0 (js/parseFloat q))]
                    (if (pos? long-q)
                      (close? (num-of room) long-q)
                      (nil? room)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest perp-sell-room-is-nil-without-a-position-property-test
  (let [result (tc/quick-check
                50
                (prop/for-all [capacity capacity-gen
                               prices (gen/not-empty (gen/vector price-gen 1 5))
                               fee fee-gen]
                  (nil? (room-of nil capacity prices fee))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest perp-sell-room-never-shrinks-as-margin-capacity-grows-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [q tenths-gen
                               c1 (gen/choose 0 1000000)
                               c2 (gen/choose 0 1000000)
                               prices (gen/not-empty (gen/vector price-gen 1 5))
                               fee fee-gen]
                  (let [lo (min c1 c2)
                        hi (max c1 c2)]
                    (<= (num-of (room-of q (str lo) prices fee))
                        (+ (num-of (room-of q (str hi) prices fee)) 1e-9)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest perp-sell-room-ignores-the-order-of-rung-prices-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [q tenths-gen
                               capacity capacity-gen
                               prices (gen/not-empty (gen/vector price-gen 1 5))
                               fee fee-gen]
                  (= (some-> (room-of q capacity prices fee) precision/decimal->string)
                     (some-> (room-of q capacity (vec (reverse prices)) fee) precision/decimal->string))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private sell-case-gen
  (gen/let [q (gen/choose -20 20)
            sizes (gen/vector (gen/choose 1 15) 1 4)
            prices (gen/vector (gen/choose 81 120) 4)
            capacity (gen/choose 0 3000)
            available (gen/choose 1 600)]
    {:q q :capacity capacity :available available
     :legs (mapv (fn [s p] {:size s :notional (str (* s p))}) sizes prices)}))

(deftest a-sell-refusal-past-the-long-says-it-closes-the-long-and-opens-a-short-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [q capacity available legs]} sell-case-gen]
                  (let [total (reduce + (map :size legs))
                        errors (plan-margin/sell-margin-errors
                                {:q (dec-of (str q)) :sell-legs legs :sell-total (dec-of (str total))
                                 :reserve nil :margin {:notional-capacity (str capacity)}})
                        [e] (plan-margin/margin-errors {:leverage "5" :available (str available)}
                                                       {:dex "xyz" :quote-symbol "USDC" :base-symbol "NVDA"} errors)
                        flip (get-in errors [0 :data :flip])]
                    (or (empty? errors)
                        (if (pos? q)
                          (and (= {:closing (str q) :opening (str (- total q))} flip)
                               (str/starts-with? (:message e)
                                                 (str "These sells are larger than your " q " NVDA long: "
                                                      "they would close it and open a " (- total q) " NVDA short. "
                                                      "Not enough margin for the short: ")))
                          (and (nil? flip)
                               (str/starts-with? (:message e) "Not enough margin for the sells: ")))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private perp-fees
  (vr-fees/fee-capability {:quote {:effective {:maker 0.04}} :loaded-at-ms 1000
                           :settlement (vr-fees/perp-settlement) :settlement-verified? true
                           :source :user-fees}))

(defn- sell-plan [{:keys [position withdrawable core resting quantity]}]
  (planner/prepare-plan
   (fixtures/plan-input
    {:market (fixtures/market-snapshot {:market-type :perp :coin "xyz:NVDA"})
     :account (cond-> (fixtures/account-snapshot
                       (snapshots/perp-balances {:position (str position) :withdrawable (str withdrawable)
                                                 :leverage 5 :mid "80" :sz-decimals 2}))
                (pos? resting) (assoc :open-orders [{:oid "1" :side :sell :price "90" :remaining (str resting)}]))
     :fees perp-fees
     :draft (-> fixtures/draft-13-2
                (assoc :inventory (cond-> {:tilt-enabled? false}
                                    core (assoc :protected-core (str core) :target (str (max core position)))))
                (assoc-in [:buy :enabled?] false)
                (assoc-in [:sell :quantity] quantity))})))

(defn- excess-of [c] (get-in (sell-plan (assoc c :quantity "1")) [:totals :sellable-excess]))

(defn- sell-margin-errors [plan]
  (filter #(and (= :plan/insufficient-margin (:code %)) (= :sell (get-in % [:data :side]))) (:errors plan)))

(def ^:private flat-short-or-uncored-long-gen
  (gen/one-of [(gen/let [position (gen/choose -10 0)
                         withdrawable (gen/choose 0 20000)
                         core (gen/elements [nil -10 -30])]
                 {:position position :withdrawable withdrawable :core core :resting 0})
               (gen/let [position (gen/choose 1 30)
                         withdrawable (gen/choose 0 1500)
                         resting (gen/choose 0 12)]
                 {:position position :withdrawable withdrawable :core nil :resting resting})]))

(deftest a-sell-shortcut-on-a-flat-short-or-uncored-long-account-is-never-refused-for-margin-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [position withdrawable core] :as c} flat-short-or-uncored-long-gen]
                  (let [excess (excess-of c)
                        sellable? (pos? (js/parseFloat excess))]
                    (and (or sellable? (pos? position) (some? core) (< withdrawable 100))
                         (or (not sellable?)
                             (empty? (sell-margin-errors (sell-plan (assoc c :quantity excess)))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private cored-long-gen
  (gen/let [position (gen/choose 1 30)
            withdrawable (gen/choose 0 40)
            core (gen/elements [-10 -30])]
    {:position position :withdrawable withdrawable :core core :resting 0}))

(deftest a-sell-shortcut-through-a-long-into-a-protected-short-is-never-refused-for-margin-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [c cored-long-gen]
                  (let [excess (excess-of c)]
                    (or (not (pos? (js/parseFloat excess)))
                        (empty? (sell-margin-errors (sell-plan (assoc c :quantity excess))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest a-long-without-a-protected-core-never-shortcuts-past-the-long-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [position (gen/choose 1 30)
                               withdrawable (gen/choose 0 1500)
                               resting (gen/choose 0 35)]
                  (let [c {:position position :withdrawable withdrawable :core nil :resting resting}
                        excess (js/parseFloat (excess-of c))
                        plan (sell-plan (assoc c :quantity "1"))
                        hint (some #(when (= :hint/nothing-to-sell (:code %)) (get-in % [:data :message]))
                                   (:warnings plan))]
                    (and (<= excess (max 0 (- position resting)))
                         (if (>= resting position)
                           (= "Resting sells already cover your long position." hint)
                           (nil? hint))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest a-flat-or-short-account-shortcut-is-its-margin-at-the-highest-rung-plus-the-maker-fee-property-test
  (let [fee (js/parseFloat (:maker-fraction perp-fees))
        result (tc/quick-check
                100
                (prop/for-all [withdrawable (gen/choose 100 20000)
                               position (gen/choose -10 0)]
                  (let [plan (sell-plan {:position position :withdrawable withdrawable :core nil :resting 0
                                         :quantity "1"})
                        top (apply max (map (comp js/parseFloat :price) (filter #(= :sell (:side %)) (:legs plan))))
                        expected (/ (* 5 withdrawable) (* top (+ 1 fee)))
                        excess (js/parseFloat (get-in plan [:totals :sellable-excess]))]
                    (and (<= excess expected) (< (- expected excess) 0.0101)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest a-typed-sell-past-the-long-is-refused-as-a-flip-of-the-position-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [position (gen/choose 1 20)
                               extra (gen/choose 5 30)
                               withdrawable (gen/choose 0 50)]
                  (let [plan (sell-plan {:position position :withdrawable withdrawable :core nil :resting 0
                                         :quantity (str (+ position extra))})
                        [e] (sell-margin-errors plan)]
                    (and (= {:closing (str position) :opening (str extra)} (get-in e [:data :flip]))
                         (str/starts-with? (str (:message e))
                                           (str "These sells are larger than your " position " SYN long: "
                                                "they would close it and open a " extra " SYN short. "))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
