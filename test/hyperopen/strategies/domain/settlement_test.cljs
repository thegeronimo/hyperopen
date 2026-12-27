(ns hyperopen.strategies.domain.settlement-test
  "Orders a run has no answer for: how long they are waited for, and what the
  fills of the account say about them."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.domain.attempts :as attempts]
            [hyperopen.strategies.domain.holdings :as holdings]
            [hyperopen.strategies.domain.settlement :as settlement]))

(def sent-at-ms 1000000)
(def expires-after-ms (+ sent-at-ms settlement/order-lifetime-ms))

(defn- order [cloid coin side size & {:as more}]
  (merge {:cloid cloid :coin coin :side side :size size} more))

(def bought (order "0xb" "xyz:B" :buy 5 :kind :entry))
(def sold (order "0xs" "xyz:S" :sell 4 :kind :entry))
(def trimmed (order "0xt" "xyz:B" :sell 1 :kind :trim :reduce-only? true))

(def run
  {:id "r" :provenance :live :state :exit-submitted
   :intents {:entry [bought sold] :trim [trimmed]}
   :orders {"0xb" (assoc bought :status :filled :filled-size 5 :avg-px 10)
            "0xs" (assoc sold :status :unknown :filled-size 0 :mid-at-send 20)}})

(defn- attempt [kind nonce cloids & {:as more}]
  (merge {:run-id "r" :kind kind :nonce nonce :cloids cloids :at-ms sent-at-ms :expires-after-ms expires-after-ms} more))

(def tried
  [(attempt :entry 1 ["0xb" "0xs"])
   (attempt :trim 2 ["0xt"])
   (attempt :exit 3 ["0xe"] :orders [(order "0xe" "xyz:B" :sell 4 :reduce-only? true)])
   (attempt :cancel 4 nil)])

(def open-questions (attempts/unsettled run tried))

(defn- fill [cloid coin side size px]
  {:cloid cloid :coin coin :side side :size size :px px :usd (* size px) :oid (str cloid "-oid")})

(deftest orders-without-an-answer-test
  (is (= {"0xs" [:entry "xyz:S" :sell 4 1]
          "0xt" [:trim "xyz:B" :sell 1 2]
          "0xe" [:exit "xyz:B" :sell 4 3]}
         (into {} (map (juxt :cloid (juxt :kind :coin :side :size :nonce))) open-questions))
      "entries, trims and closes, but nothing that has its answer")
  (is (every? #(= [sent-at-ms expires-after-ms] ((juxt :sent-at-ms :expires-after-ms) %)) open-questions))
  (testing "an attempt of an older version names only the ids"
    (is (= [{:cloid "0xe" :kind :exit :nonce 3 :sent-at-ms sent-at-ms :expires-after-ms expires-after-ms}]
           (attempts/unsettled (dissoc run :orders :intents) [(attempt :exit 3 ["0xe"])]))))
  (testing "a record counts also when its attempt cannot be read"
    (is (= ["0xs"] (mapv :cloid (attempts/unsettled run [])))))
  (testing "nothing is asked about a run that has ended or sends nothing"
    (is (= [] (attempts/unsettled (assoc run :state :reconciled) tried)))
    (is (= [] (attempts/unsettled (assoc run :provenance :paper) tried)))))

(deftest an-order-is-waited-for-while-it-can-be-carried-out-test
  (is (true? (settlement/under-way? open-questions sent-at-ms)))
  (is (true? (settlement/under-way? open-questions (+ expires-after-ms 5000))) "its fill may not be readable yet")
  (is (false? (settlement/under-way? open-questions (+ expires-after-ms 5001))))
  (is (false? (settlement/under-way? [] 0)))
  (testing "the last one decides"
    (is (true? (settlement/under-way? (conj open-questions {:expires-after-ms (+ expires-after-ms 60000)}) (+ expires-after-ms 5001)))))
  (testing "a record that does not say how long takes the usual time"
    (is (true? (settlement/under-way? [{:sent-at-ms sent-at-ms}] (+ expires-after-ms 5000))))
    (is (false? (settlement/under-way? [{:sent-at-ms sent-at-ms}] (+ expires-after-ms 5001)))))
  (testing "only an entry opens a position"
    (is (true? (settlement/entry-under-way? open-questions sent-at-ms)))
    (is (false? (settlement/entry-under-way? (remove #(= :entry (:kind %)) open-questions) sent-at-ms)))))

(deftest each-order-is-looked-for-in-its-own-time-test
  (let [hour 3600000
        later (assoc trimmed :sent-at-ms (+ sent-at-ms hour) :expires-after-ms (+ expires-after-ms hour))
        windows (settlement/by-window [(first open-questions) (last open-questions) later])]
    (is (= [2 1] (mapv count (vals windows))) "orders of the same moment are asked for together")
    (doseq [[{:keys [start-ms end-ms]} orders] windows
            {:keys [sent-at-ms expires-after-ms]} orders]
      (is (<= start-ms (- sent-at-ms (* 10 60000))) "also when the clock of this device is minutes ahead")
      (is (<= expires-after-ms end-ms (+ expires-after-ms 60000))))))

(deftest the-fills-say-what-became-of-an-order-test
  (let [fills [(fill "0xs" "xyz:S" :sell 1 20) (fill "0xs" "xyz:S" :sell 2 23)
               (fill "0xe" "xyz:B" :sell 4 11)
               (fill nil "xyz:B" :sell 9 11) (fill "0xother" "xyz:B" :buy 9 11)]
        records (settlement/records open-questions fills)
        by-cloid (into {} (map (juxt :cloid identity)) records)
        settled (settlement/with-answers run records)]
    (testing "several fills are one order"
      (is (= {:status :filled :filled-size 3 :avg-px 22 :oid "0xs-oid" :size 4 :mid-at-send 20 :sent-at-ms sent-at-ms :nonce 1}
             (select-keys (get by-cloid "0xs") [:status :filled-size :avg-px :oid :size :mid-at-send :sent-at-ms :nonce]))))
    (testing "without a fill it did nothing"
      (is (= [:rejected 0 "The exchange shows no fill for this order."]
             ((juxt :status :filled-size :error) (get by-cloid "0xt")))))
    (testing "the run holds what is left"
      (is (= {"xyz:S" -4 "xyz:B" 5} (holdings/remaining run)) "before that the most it can be")
      (is (= {"xyz:S" -3 "xyz:B" 1} (holdings/remaining settled)))
      (is (= {"xyz:S" -3 "xyz:B" -4} (:positions settled)))
      (is (= {:entry ["0xs"] :exit ["0xe"]} (update-vals (:fills settled) #(mapv :cloid %))))
      (is (= [] (attempts/unsettled settled tried)) "nothing is open any more"))
    (testing "an answer the run has stays, and nothing counts twice"
      (is (= settled (settlement/with-answers settled records)))
      (is (= run (settlement/with-answers run [(assoc sold :status :unknown) (assoc bought :status :rejected)]))))
    (testing "an order known only by its id"
      (let [unnamed [{:cloid "0xe" :kind :exit :sent-at-ms sent-at-ms}]]
        (is (= [["xyz:B" :sell :filled 4]] (mapv (juxt :coin :side :status :filled-size) (settlement/records unnamed fills))))
        (is (= [] (settlement/records unnamed [])))))))
