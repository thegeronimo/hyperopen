(ns hyperopen.views.earn.vm-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.borrow-lend.account :as bl-account]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-info.tabs.earn :as account-earn-tab]
            [hyperopen.views.earn-view :as earn-view]
            [hyperopen.views.earn.vm :as vm]))

(def ^:private owner "0x1111111111111111111111111111111111111111")

(def ^:private minus-sign "−")

(def ^:private expected-over-max-messages
  {:borrow "That is more than you can borrow against your collateral."
   :repay "That is more than you owe."
   :withdraw "That is more than you have supplied."
   :supply "That is more than your available balance."})

(defn- base-state
  [positions]
  {:wallet {:address owner :connected? true}
   :account {:mode :unified :abstraction-raw "unifiedAccount"}
   :spot {:meta {:tokens [{:index 0 :name "USDC" :weiDecimals 8}
                          {:index 150 :name "HYPE" :weiDecimals 8}]}
          :clearinghouse-state {:balances [{:token 0 :total "700" :hold "0"}]}}
   :borrow-lend {:reserves [{:token 0 :oracle-px 1 :ltv 0 :utilization 0.5 :borrow-apy 0.1
                             :supply-apy 0.05 :total-supplied 100000 :total-borrowed 50000
                             :available 50000}
                            {:token 150 :oracle-px 40 :ltv 0.65 :utilization 0 :borrow-apy 0.05
                             :supply-apy 0 :total-supplied 1000 :total-borrowed 0 :available 1000}]
                 :user-address owner
                 :interest-address owner
                 :interest []
                 :user-state {:positions positions}}
   :borrow-lend-ui {:active-tab :positions :modal {:open? false}}})

(def ^:private position-gen
  (gen/let [token (gen/elements [0 150])
            supplied (gen/elements [0 1 25 400])
            borrowed (gen/elements [0 1 25 400])]
    {:token token :supplied supplied :borrowed borrowed}))

(def ^:private positions-gen
  (gen/let [raw (gen/vector position-gen 1 6)]
    (vec (vals (into {} (map (juxt :token identity)) raw)))))

(def ^:private kind-gen
  (gen/elements [:supply :withdraw :borrow :repay]))

(def ^:private overshoot-gen
  (gen/double* {:min 1.01 :max 100 :NaN? false :infinite? false}))

(def ^:private dust-gen
  (gen/double* {:min 0 :max 0.00499 :NaN? false :infinite? false}))

(def ^:private finite-interest-gen
  (gen/double* {:min -1000 :max 1000 :NaN? false :infinite? false}))

(def ^:private rank-of-kind {:supplied 0 :collateral 1 :borrowed 2})

(defn- modal-open-state
  [kind supplied borrowed]
  (-> (base-state [{:token 0 :supplied supplied :borrowed borrowed}
                   {:token 150 :supplied 100 :borrowed 0}])
      (assoc-in [:borrow-lend-ui :modal]
                {:open? true :kind kind :token 0 :amount "0" :max? false})))

(deftest over-max-modal-error-is-specific-to-the-operation-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [kind kind-gen
                               supplied (gen/choose 1 5000)
                               borrowed (gen/choose 1 1000)
                               factor overshoot-gen]
                  (let [state (modal-open-state kind supplied borrowed)
                        max-amount (bl-account/modal-max-amount state kind 0)
                        amount (.toFixed (* factor max-amount) 6)
                        modal (:modal (vm/earn-vm (assoc-in state [:borrow-lend-ui :modal :amount] amount)))]
                    (and (pos? max-amount)
                         (= (get expected-over-max-messages kind) (:error modal))
                         (true? (:submit-disabled? modal))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest over-max-messages-differ-across-borrow-repay-and-withdraw-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [supplied (gen/choose 1 5000)
                               borrowed (gen/choose 1 1000)
                               factor overshoot-gen]
                  (let [errors (map (fn [kind]
                                      (let [state (modal-open-state kind supplied borrowed)
                                            max-amount (bl-account/modal-max-amount state kind 0)
                                            amount (.toFixed (* factor max-amount) 6)]
                                        (:error (:modal (vm/earn-vm (assoc-in state [:borrow-lend-ui :modal :amount] amount))))))
                                    [:borrow :repay :withdraw])]
                    (and (every? string? errors)
                         (= 3 (count (set errors)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest within-max-modal-amount-shows-no-over-max-error-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [kind kind-gen
                               supplied (gen/choose 1 5000)
                               borrowed (gen/choose 1 1000)
                               fraction (gen/double* {:min 0.01 :max 1 :NaN? false :infinite? false})]
                  (let [state (modal-open-state kind supplied borrowed)
                        max-amount (bl-account/modal-max-amount state kind 0)
                        amount (.toFixed (* fraction max-amount) 6)
                        modal (:modal (vm/earn-vm (assoc-in state [:borrow-lend-ui :modal :amount] amount)))]
                    (nil? (:error modal)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest format-interest-collapses-dust-and-keeps-two-decimals-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [sign (gen/elements ["+" minus-sign])
                               dust dust-gen
                               negative? gen/boolean
                               x finite-interest-gen]
                  (let [dust* (if negative? (- dust) dust)
                        dust-text (vm/format-interest sign dust*)
                        text (vm/format-interest sign x)
                        body (subs text (count sign))
                        parsed (js/parseFloat (str/replace body "," ""))]
                    (and (= (str sign "<0.01") dust-text)
                         (str/starts-with? text sign)
                         (or (< (js/Math.abs x) 0.005)
                             (and (re-matches #"-?[\d,]+\.\d\d" body)
                                  (<= (js/Math.abs (- parsed x)) 0.0050001)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest format-interest-non-finite-is-the-placeholder-property-test
  (let [result (tc/quick-check
                50
                (prop/for-all [sign (gen/elements ["+" minus-sign])
                               x (gen/elements [js/NaN js/Infinity (- js/Infinity) nil])]
                  (= "--" (vm/format-interest sign x))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest dust-interest-renders-as-a-signed-less-than-cent-in-positions-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [supply-dust dust-gen
                               borrow-dust dust-gen]
                  (let [state (-> (base-state [{:token 0 :supplied 10 :borrowed 5}])
                                  (assoc-in [:borrow-lend :interest]
                                            [{:time-ms 1 :token "USDC" :supply supply-dust :borrow borrow-dust}]))
                        rows (:positions (vm/earn-vm state))
                        interest-of (fn [kind] (:interest (first (filter #(= kind (:kind %)) rows))))]
                    (and (= "+<0.01 USDC" (interest-of :supplied))
                         (= (str minus-sign "<0.01 USDC") (interest-of :borrowed))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest position-rows-are-ordered-earning-then-collateral-then-debt-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [positions positions-gen]
                  (let [rows (:positions (vm/earn-vm (base-state positions)))
                        ranks (mapv (comp rank-of-kind :kind) rows)
                        expected-count (reduce + (map (fn [{:keys [supplied borrowed]}]
                                                        (+ (if (pos? supplied) 1 0)
                                                           (if (pos? borrowed) 1 0)))
                                                      positions))]
                    (and (= expected-count (count rows))
                         (every? some? ranks)
                         (= ranks (vec (sort ranks)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private tone-of-kind
  {:supplied "text-ho-buy"
   :collateral "text-ho-text-dim"
   :borrowed "text-ho-sell"})

(def ^:private all-tones (set (vals tone-of-kind)))

(defn- row-cells
  [row-node]
  (vec (filter #(and (vector? %) (= :td (first %))) (hiccup/node-children row-node))))

(defn- carries-only-tone?
  [cell tone]
  (let [classes (hiccup/node-class-set cell)]
    (and (contains? classes tone)
         (contains? classes "num")
         (= #{tone} (into #{} (filter all-tones) classes)))))

(deftest positions-table-renders-every-kind-with-its-tone-on-apy-and-interest-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [positions positions-gen]
                  (let [state (base-state positions)
                        earn-vm (vm/earn-vm state)
                        rows (:positions earn-vm)
                        view (earn-view/earn-view state earn-vm)
                        section (hiccup/find-by-data-role view "earn-positions")]
                    (and (= :positions (:tab earn-vm))
                         (if (empty? rows)
                           (some? (hiccup/find-by-data-role view "earn-positions-empty"))
                           (some? section))
                         (every? (fn [{:keys [key kind apy interest]}]
                                   (let [row-node (hiccup/find-by-data-role section (str "earn-position-" key))
                                         cells (row-cells row-node)
                                         apy-cell (nth cells 3 nil)
                                         interest-cell (nth cells 4 nil)
                                         tone (tone-of-kind kind)]
                                     (and (some? row-node)
                                          (some? tone)
                                          (= 6 (count cells))
                                          (carries-only-tone? apy-cell tone)
                                          (carries-only-tone? interest-cell tone)
                                          (= [apy] (vec (hiccup/node-children apy-cell)))
                                          (= [interest] (vec (hiccup/node-children interest-cell))))))
                                 rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private scrolling-classes #{"overflow-x-auto" "overflow-auto"})

(def ^:private clipping-classes (conj scrolling-classes "overflow-hidden"))

(defn- scroll-container-anchoring
  ([node] (scroll-container-anchoring node false))
  ([node anchored-by-ancestor?]
   (cond
     (vector? node)
     (let [classes (hiccup/node-class-set node)
           anchored? (or anchored-by-ancestor?
                         (and (contains? classes "relative")
                              (boolean (some clipping-classes classes))))
           below (mapcat #(scroll-container-anchoring % anchored?) (hiccup/node-children node))]
       (if (some scrolling-classes classes)
         (cons anchored? below)
         below))

     (sequential? node)
     (mapcat #(scroll-container-anchoring % anchored-by-ancestor?) node)

     :else nil)))

(defn- every-scroll-container-anchored?
  [node minimum-count]
  (let [anchoring (scroll-container-anchoring node)]
    (and (>= (count anchoring) minimum-count)
         (every? true? anchoring))))

(def ^:private interest-rows-gen
  (gen/vector (gen/let [time-ms (gen/choose 1 1000)
                        token (gen/elements ["USDC" "HYPE"])
                        supply (gen/elements [0 0.5 3])
                        borrow (gen/elements [0 0.25 2])]
                {:time-ms time-ms :token token :supply supply :borrow borrow})
              0 4))

(deftest earn-page-scroll-containers-anchor-their-absolutely-positioned-content-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [tab (gen/elements [:markets :positions :history])
                               positions positions-gen
                               interest interest-rows-gen]
                  (let [state (-> (base-state positions)
                                  (assoc-in [:borrow-lend-ui :active-tab] tab)
                                  (assoc-in [:borrow-lend :interest] interest))
                        earn-vm (vm/earn-vm state)
                        view (earn-view/earn-view state earn-vm)
                        section (fn [role] (hiccup/find-by-data-role view role))]
                    (and (= tab (:tab earn-vm))
                         (every-scroll-container-anchored? view 0)
                         (case tab
                           :markets (and (every-scroll-container-anchored? (section "earn-pools") 1)
                                         (every-scroll-container-anchored? (section "earn-collateral") 1))
                           :positions (or (empty? (:positions earn-vm))
                                          (every-scroll-container-anchored? (section "earn-positions") 1))
                           :history (or (empty? (:history earn-vm))
                                        (every-scroll-container-anchored? (section "earn-history") 1)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-earn-tab-positions-scroll-container-is-anchored-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [positions positions-gen]
                  (let [model (account-earn-tab/earn-tab-model (base-state positions))
                        content (account-earn-tab/earn-tab-content {:earn model})]
                    (if (seq (:positions model))
                      (every-scroll-container-anchored? content 1)
                      (some? (hiccup/find-by-data-role content "account-earn-empty"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
