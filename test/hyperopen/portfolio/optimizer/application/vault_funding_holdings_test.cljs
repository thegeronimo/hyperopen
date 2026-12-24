(ns hyperopen.portfolio.optimizer.application.vault-funding-holdings-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.portfolio.optimizer.application.vault-funding.holdings :as holdings]))

(defn- holding
  ([equity] (holding equity 0))
  ([equity locked-until-ms] {:vault-address "0xb" :equity equity :locked-until-ms locked-until-ms}))

(defn- row
  [kind usd status]
  {:row-id (str (name kind) ":0xb") :kind kind :address "0xb" :label "Beta" :usd usd :status status})

(deftest holdings-are-listed-by-address-test
  (is (= {"0xab" {:vault-address "0xAB" :equity 5}} (holdings/by-address [{:vault-address "0xAB" :equity 5}])))
  (is (= {} (holdings/by-address [])))
  (is (nil? (holdings/by-address nil)) "no list is not the same as no holdings")
  (is (= {"0xb" {:equity 5 :locked-until-ms 7}}
         (holdings/of-rows {"0xb" (holding 5 7) "0xz" (holding 1)} [(row :deposit 1 :queued) {:address "0xc"}])))
  (let [rows [(row :deposit 1 :queued) {:address "0xc"}]]
    (is (true? (holdings/readable? {"0xb" (holding 5)} rows)))
    (is (true? (holdings/readable? {"0xb" (holding 5) "0xz" (holding nil)} rows)) "a vault that the run leaves alone")
    (is (false? (holdings/readable? {"0xb" (holding nil)} rows)))))

(deftest a-transfer-made-elsewhere-shows-in-the-holdings-test
  (let [moved? (fn [kind usd before now]
                 (holdings/moved-elsewhere? {:held-before (if before {"0xb" before} {}) :rows [(row kind usd :queued)]}
                                            (if now {"0xb" now} {})))]
    (doseq [[label expected args]
            [["nothing changed" false [:withdraw 3000 (holding 6000) (holding 6000)]]
             ["the market moved a little" false [:withdraw 3000 (holding 6000) (holding 5950)]]
             ["withdrawn" true [:withdraw 3000 (holding 6000) (holding 3000)]]
             ["all of it withdrawn" true [:withdraw 6000 (holding 6000) nil]]
             ["half of it withdrawn" true [:withdraw 3000 (holding 6000) (holding 4500)]]
             ["money put in where some was to come out" true [:withdraw 3000 (holding 6000) (holding 9000)]]
             ["deposited" true [:deposit 5000 (holding 8000 1) (holding 13000 1)]]
             ["newly held" true [:deposit 5000 nil (holding 10)]]
             ["a small deposit that only the lock-up shows" true [:deposit 10 (holding 8000 1) (holding 8010 2)]]
             ["a small amount next to a large position" false [:deposit 10 (holding 8000 1) (holding 8020 1)]]
             ["the market moved by more than a hundredth" true [:deposit 10 (holding 8000 1) (holding 8080 1)]]
             ["still not held" false [:deposit 5000 nil nil]]]]
      (is (= expected (apply moved? args)) label))
    (testing "only what is still to be sent counts"
      (is (false? (holdings/moved-elsewhere? {:held-before {"0xb" (holding 6000)} :rows [(row :withdraw 3000 :done)]}
                                             {"0xb" (holding 3000)}))))))

(defn- left
  [run held]
  (let [{:keys [usd complete? untouched? unclear]} (holdings/cash-left run held)]
    (cond-> [usd]
      complete? (conj :complete)
      untouched? (conj :untouched)
      (seq unclear) (into (map :row-id) unclear))))

(deftest what-is-left-of-the-cash-test
  (let [take-out (fn [status] (assoc (row :withdraw 3000 status) :commission 300))
        put-in (fn [usd status] {:row-id "deposit:0xa" :kind :deposit :address "0xa" :usd usd :status status})
        before {"0xb" (holding 6000 1)}
        taken-out {"0xb" (holding 3010 1)}
        run (fn [& rows] {:cash 4000 :held-before before :rows (vec rows)})]
    (testing "transfers with an answer"
      (is (= [6700] (left (run (take-out :done) (put-in 6700 :skipped)) taken-out)) "less what the leader keeps")
      (is (= [700] (left (run (take-out :done) (put-in 6000 :done) (assoc (put-in 700 :failed) :address "0xc")) taken-out)))
      (is (= [4000 :untouched] (left (run (take-out :failed) (put-in 6000 :skipped)) before)))
      (is (= [0 :complete] (left (run (take-out :done) (put-in 6000 :done)) nil)) "nothing is left of a finished plan")
      (is (= [nil] (left (run (take-out :done) (put-in 6700 :skipped)) nil))
          "nobody can tell before the holdings are read")
      (is (= [nil :untouched] (left (run (take-out :failed) (put-in 6000 :skipped)) nil))))
    (testing "a withdrawal without an answer"
      (is (= [6700] (left (run (take-out :unknown) (put-in 6700 :skipped)) taken-out)))
      (is (= [4000 :untouched] (left (run (take-out :unknown) (put-in 6700 :skipped)) {"0xb" (holding 5990 1)})))
      (is (= [nil "withdraw:0xb"] (left (run (take-out :unknown) (put-in 6700 :skipped)) nil))))
    (testing "a deposit without an answer"
      (is (= [0 :complete] (left (run (take-out :done) (put-in 6700 :unknown)) (assoc taken-out "0xa" (holding 6700 2)))))
      (is (= [700] (left (run (take-out :done) (put-in 6000 :unknown) (assoc (put-in 700 :failed) :address "0xc"))
                         (assoc taken-out "0xa" (holding 6000 2)))))
      (is (= [6700] (left (run (take-out :done) (put-in 6700 :unknown)) taken-out))))
    (testing "what the run did not send may have been sent from another tab"
      (is (= [0 :complete] (left (run (take-out :queued) (put-in 6700 :queued)) (assoc taken-out "0xa" (holding 6700 2)))))
      (is (= [0] (left (run (take-out :queued) (put-in 6700 :queued)) (assoc before "0xa" (holding 6700 2)))))
      (is (= [0 :complete] (left (run (take-out :done) (put-in 6700 :failed)) (assoc taken-out "0xa" (holding 6700 2)))))
      (is (= [4000] (left (run (take-out :failed) (put-in 6700 :skipped)) taken-out))
          "cash that somebody else took out is not counted"))
    (testing "somebody put another amount where a deposit was to go"
      (let [stopped (fn [status] {:cash 5000 :held-before {} :rows [(put-in 5000 status)]})
            into-held (fn [status] (assoc (stopped status) :held-before {"0xa" (holding 10000 1)}))]
        (doseq [status [:failed :queued :skipped :unknown]]
          (is (= [4000] (left (stopped status) {"0xa" (holding 1000 2)})) "only that much is in the vault")
          (is (= [3500] (left (into-held status) {"0xa" (holding 11000 2)}))
              "the market may have hidden a part of it")
          (is (= [0 "deposit:0xa"] (left (stopped status) {"0xa" (holding 3000 2)}))
              "it may be the deposit after a loss")
          (is (= [0 :complete] (left (stopped status) {"0xa" (holding 4960 2)})) "less than a hundredth missing")
          (is (= [0 :complete] (left (stopped status) {"0xa" (holding 9000 2)})) "more than planned"))))
    (testing "too small a part of the position to tell: rather too little is left than too much"
      (let [large {"0xa" (holding 100000 nil) "0xb" (holding 100000 nil)}
            small (fn [row] {:cash 1500 :held-before large :rows [row]})]
        (is (= [0 "deposit:0xa"] (left (small (put-in 1500 :unknown)) {"0xa" (holding 101400 nil)})))
        (is (= [1500 "withdraw:0xb"] (left (small (assoc (row :withdraw 1500 :unknown) :commission 0)) {"0xb" (holding 98500 nil)})))
        (is (= [1500 :untouched] (left (small (put-in 1500 :failed)) {"0xa" (holding 101400 nil)}))
            "unless the run certainly did not send it")
        (testing "but the lock-up of a deposit tells"
          (is (= [1500 :untouched] (left {:cash 1500 :held-before {"0xa" (holding 100000 5)} :rows [(put-in 1500 :unknown)]}
                                         {"0xa" (holding 101400 5)})))
          (is (= [0 :complete] (left {:cash 1500 :held-before {"0xa" (holding 100000 5)} :rows [(put-in 1500 :unknown)]}
                                     {"0xa" (holding 100200 9)}))))))
    (testing "a run that does not know what it was planned from"
      (is (= [4000 "withdraw:0xb"] (left (dissoc (run (take-out :unknown)) :held-before) taken-out))))))

(deftest a-withdrawal-brought-no-more-than-the-vault-has-lost-test
  (let [run (fn [status] {:cash 1000
                          :held-before {"0xb" (holding 6000 1)}
                          :rows [(assoc (row :withdraw 3000 status) :commission 300)
                                 {:row-id "deposit:0xa" :kind :deposit :address "0xa" :usd 3700 :status :queued}]})
        left-with (fn [status equity] (first (left (run status) {"0xb" (holding equity 1)})))]
    (is (= 3700 (left-with :unknown 3000)))
    (is (= 3500 (left-with :unknown 3500)) "2,500 gone, by whichever hand")
    (is (= 2600 (left-with :unknown 4400)) "somebody took out a little more than half of it")
    (is (= 1000 (left-with :unknown 4600)) "that is not this withdrawal")
    (is (= 3700 (left-with :done 3500)) "one that was confirmed counts in full")))
