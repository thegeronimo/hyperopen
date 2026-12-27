(ns hyperopen.strategies.domain.holdings-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.strategies.domain.holdings :as holdings]))

(def coin "xyz:A")

(defn- record [cloid kind side size status filled]
  {:cloid cloid :coin coin :kind kind :side side :size size :status status :filled-size filled})

(defn- run-with [& records]
  {:provenance :live :state :exit-submitted :markets {coin {:sz-decimals 3}}
   :orders (into {} (map (juxt :cloid identity)) records)})

(defn- size-to-close
  ([run position] (size-to-close run position nil))
  ([run position mid]
   (:size (first (holdings/to-close run {coin position} (when mid {coin {:mid mid}}))))))

(deftest what-the-run-may-still-hold-test
  (let [remaining (fn [& records] (get (holdings/remaining (apply run-with records)) coin))
        entry (record "e" :entry :buy 5 :filled 5)]
    (is (= 5 (remaining entry)))
    (is (= -5 (remaining (assoc entry :side :sell))) "a short is negative")
    (is (= 3 (remaining (assoc entry :filled-size 3))) "a part that filled counts as that part")
    (is (= 5 (remaining (assoc entry :status :unknown :filled-size 0))) "without an answer all of it may have filled")
    (is (nil? (remaining (assoc entry :status :rejected :filled-size 0))))
    (is (nil? (remaining (assoc entry :status :not-sent :filled-size 0))))
    (is (= 0.3 (remaining (assoc entry :filled-size 0.1) (assoc entry :cloid "f" :filled-size 0.2))) "sizes are exact lots")
    (is (= 2 (remaining entry (record "t" :trim :sell 1 :filled 1) (record "x" :exit :sell 4 :filled 2)))
        "trims and closes count with what they filled")
    (is (= 5 (remaining entry (record "x" :exit :sell 5 :unknown 0))) "a close without an answer may have done nothing")
    (is (nil? (remaining entry (record "x" :flatten :sell 9 :filled 9))) "closing more than that leaves nothing")))

(deftest the-exit-takes-the-part-of-the-run-test
  (let [run (run-with (record "e" :entry :buy 5 :filled 5))]
    (is (= [{:coin coin :size 5 :market {:sz-decimals 3}}] (holdings/to-close run {coin 8 "xyz:B" 4} nil)))
    (is (= 3 (size-to-close run 3)) "never more than the account has")
    (is (nil? (size-to-close run -3)) "nothing where the position runs the other way")
    (is (nil? (size-to-close run 0)))
    (is (nil? (size-to-close run nil)))
    (is (= [] (holdings/to-close (run-with) {coin 8} nil)))
    (testing "a part too small for an order of its own is left, a whole position never is"
      (is (nil? (size-to-close run 8 1.99)))
      (is (= 5 (size-to-close run 8 2)))
      (is (= 5 (size-to-close run 5 0.01)))
      (is (= 5 (size-to-close run 8 js/NaN)) "without a price it still counts as open"))))

(deftest a-run-that-sent-nothing-holds-nothing-test
  (is (false? (holdings/entry-sent? (run-with))))
  (is (false? (holdings/may-hold? (run-with))))
  (is (false? (holdings/entry-sent? (run-with (record "x" :exit :sell 5 :filled 5)))) "a close is no entry")
  (is (true? (holdings/entry-sent? (run-with (record "e" :entry :buy 5 :rejected 0)))))
  (is (false? (holdings/may-hold? (run-with (record "e" :entry :buy 5 :rejected 0)))))
  (is (true? (holdings/may-hold? (run-with (record "e" :entry :buy 5 :unknown 0)))))
  (testing "an order that certainly never left was not sent"
    (is (false? (holdings/entry-sent? (run-with (record "e" :entry :buy 5 :not-sent 0)))))
    (is (true? (holdings/entry-sent? (run-with (record "e" :entry :buy 5 :not-sent 0)
                                               (record "f" :entry :buy 5 :unknown 0))))))
  (testing "attempts that cannot be read are no proof that nothing was sent"
    (let [run (assoc (run-with) :unreadable-attempts 1)]
      (is (true? (holdings/entry-sent? run)))
      (is (true? (holdings/may-hold? run)))
      (is (= [] (holdings/to-close run {coin 8} nil)) "but nothing is closed on a guess"))))

(deftest orders-of-the-run-are-told-apart-test
  (let [run (run-with (assoc (record "0xe" :entry :buy 5 :resting 0) :oid 7))]
    (is (= ["0xe" nil] (mapv :cloid (holdings/own-orders run [{:cloid "0xe" :oid 1} {:cloid nil :oid "7"} {:cloid nil :oid 8} {:cloid "0xz" :oid nil}]))))
    (is (= [] (holdings/own-orders (run-with (record "0xe" :entry :buy 5 :filled 5)) [{:cloid nil :oid nil}])))))

(deftest positions-without-a-record-are-named-test
  (let [intents [{:cloid "a" :coin "xyz:A" :side :buy} {:cloid "b" :coin "xyz:B" :side :sell}
                 {:cloid "c" :coin "xyz:C" :side :buy} {:cloid "c2" :coin "xyz:C" :side :buy}
                 {:cloid "d" :coin "xyz:D" :side :buy}]
        run (assoc (run-with (record "a" :entry :buy 5 :filled 5)) :intents {:entry intents} :unreadable-attempts 1)
        positions {"xyz:A" 5 "xyz:B" -2 "xyz:C" 3 "xyz:D" -1 "xyz:E" 4}]
    (is (= ["B" "C"] (holdings/unrecorded run positions)))
    (is (= [] (holdings/unrecorded (dissoc run :unreadable-attempts) positions)))))

(def ^:private lots-gen (gen/choose 1 40))
(def ^:private answer-gen (gen/elements [:answered :answered :lost]))

(def ^:private weekend-gen
  (gen/hash-map :side (gen/elements [:buy :sell])
                :own (gen/one-of [(gen/return 0) lots-gen])
                :entries (gen/vector (gen/hash-map :lots lots-gen :filled (gen/choose 0 40) :answer answer-gen) 1 4)
                :closes (gen/vector (gen/hash-map :share (gen/elements [0 0.3 0.5 1 1]) :answer answer-gen) 0 5)))

(defn- answered [record filled answer]
  (cond (= :lost answer) (assoc record :status :unknown :filled-size 0)
        (pos? filled) (assoc record :status :filled :filled-size (/ filled 1000))
        :else (assoc record :status :rejected :filled-size 0)))

(defn- play
  "Carry out the entries and closes of a weekend at a venue that counts in
  lots: `{:run :position :held}`, `:held` being what the run really holds."
  [{:keys [side own entries closes]}]
  (let [sign (if (= :buy side) 1 -1)
        entered (reduce (fn [state [i {:keys [lots filled answer]}]]
                          (let [filled (min lots filled)]
                            (-> state
                                (update :held + filled)
                                (update-in [:run :orders] assoc (str "e" i)
                                           (answered (record (str "e" i) :entry side (/ lots 1000) nil 0) filled answer)))))
                        {:run (run-with) :held 0}
                        (map-indexed vector entries))
        close (fn [{:keys [run held own] :as state} [i {:keys [share answer]}]]
                (if-let [size (size-to-close run (* sign (/ (+ held own) 1000)))]
                  (let [lots (js/Math.round (* 1000 (js/Math.abs size)))
                        filled (js/Math.round (* share lots))
                        from-run (min held filled)]
                    (-> state
                        (assoc :held (- held from-run) :own (- own (- filled from-run)))
                        (update-in [:run :orders] assoc (str "x" i)
                                   (answered (record (str "x" i) :exit (if (= :buy side) :sell :buy) (/ lots 1000) nil 0) filled answer))))
                  state))
        {:keys [run held own]} (reduce close (assoc entered :own own) (map-indexed vector closes))]
    {:run run :held held :own own
     :to-close (js/Math.round (* 1000 sign (or (size-to-close run (* sign (/ (+ held own) 1000))) 0)))}))

(defn- holds? [property]
  (let [result (tc/quick-check 500 (prop/for-all [weekend weekend-gen] (property weekend (play weekend))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest nothing-the-run-opened-is-forgotten-property-test
  (holds? (fn [_ {:keys [held own to-close]}]
            (<= held to-close (+ held own)))))

(deftest an-account-of-its-own-is-closed-completely-property-test
  (holds? (fn [weekend _]
            (let [{:keys [held to-close]} (play (assoc weekend :own 0))]
              (= held to-close)))))

(deftest with-every-answer-only-the-run-is-closed-property-test
  (holds? (fn [weekend _]
            (let [answer-all (fn [orders] (mapv #(assoc % :answer :answered) orders))
                  {:keys [held own to-close]} (play (-> weekend (update :entries answer-all) (update :closes answer-all)))]
              (and (= held to-close) (= (:own weekend) own))))))
