(ns hyperopen.strategies.infrastructure.journal-test
  (:require [cljs.reader :as reader]
            [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.infrastructure.journal :as journal]))

(def run
  {:id "r-1"
   :sleeve-id "s-1"
   :strategy-id :relative-reversal
   :strategy-version 1
   :provenance :paper
   :state :signal-taken
   :cycle-start-ms 1000
   :step-log [{:step :a} {:step :b}]})

(defn- stored [[_ row]]
  (js->clj (clj->js row) :keywordize-keys true))

(deftest run-row-test
  (let [[record-id row] (journal/run-row run 5)]
    (is (= "r-1" record-id))
    (is (= {:record-id "r-1" :saved-at-ms 5 :kind :run :run-id "r-1"}
           (select-keys row [:record-id :saved-at-ms :kind :run-id])))
    (is (= run (reader/read-string (:edn row))))))

(deftest step-row-test
  (let [[record-id row] (journal/step-row run :signal 7)
        step (reader/read-string (:edn row))]
    (is (= "r-1/signal/7" record-id))
    (is (= :step (:kind row)))
    (is (= {:run-id "r-1" :step-id :signal :state :signal-taken :at-ms 7 :log {:step :b}}
           step))))

(deftest decode-run-rows-test
  (testing "round trip through the stored JSON shape"
    (let [rows [(stored (journal/run-row run 5))
                (stored (journal/step-row run :signal 5))]]
      (is (= {:runs {"r-1" run} :unreadable []}
             (journal/decode-run-rows rows)))))
  (testing "unreadable and invalid run rows are reported"
    (let [good (stored (journal/run-row run 5))
          bad-edn (assoc good :record-id "bad" :edn "{:id")
          invalid (assoc good :record-id "invalid" :edn (pr-str (dissoc run :state)))
          result (journal/decode-run-rows [good bad-edn invalid])]
      (is (= {"r-1" run} (:runs result)))
      (is (= ["bad" "invalid"] (:unreadable result))))))

(deftest attempted-cloids-test
  (let [[_ attempt] (journal/attempt-row {:run-id "r" :kind :entry :nonce 7 :cloids ["0xa" "0xb"] :at-ms 1})
        [_ cancel] (journal/attempt-row {:run-id "r" :kind :cancel :nonce 8 :oids [1] :at-ms 2})
        [_ other] (journal/attempt-row {:run-id "s" :kind :entry :nonce 9 :cloids ["0xz"] :at-ms 3})
        broken (assoc other :run-id "r" :edn "{")]
    (is (= #{"0xa" "0xb"} (journal/attempted-cloids [attempt cancel other broken] "r")))
    (is (= #{} (journal/attempted-cloids [] "r")))))

(deftest journaled-run-carries-the-flatten-request-test
  (let [run {:id "r" :sleeve-id "s" :strategy-id :x :strategy-version 1 :provenance :live :state :entering :cycle-start-ms 0}
        [_ run-row] (journal/run-row run 1)
        [_ request] (journal/flatten-request-row "r" 42)
        [_ a1] (journal/attempt-row {:run-id "r" :kind :exit :nonce 1 :cloids ["0xa"] :at-ms 1})
        [_ a2] (journal/attempt-row {:run-id "r" :kind :exit :nonce 2 :cloids ["0xb"] :at-ms 2})
        [_ a3] (journal/attempt-row {:run-id "r" :kind :flatten :nonce 3 :cloids ["0xc"] :at-ms 3})]
    (is (= 42 (:flatten-requested-at-ms (journal/journaled-run [run-row request] "r"))))
    (is (true? (:flatten-requested? (journal/journaled-run [run-row request] "r"))) "a request the run row lacks is pending")
    (is (= 0 (:flatten-passes (journal/journaled-run [run-row request] "r"))))
    (is (false? (:flatten-requested? (journal/journaled-run [(second (journal/run-row (assoc run :state :flat) 1)) request] "r"))))
    (is (nil? (:flatten-requested-at-ms (journal/journaled-run [run-row] "r"))))
    (is (nil? (journal/journaled-run [request] "r")) "a request without a run is not a run")
    (is (= {:exit 2 :flatten 1} (journal/attempt-counts [run-row request a1 a2 a3] "r")))
    (is (true? (get-in (journal/decode-run-rows-with-requests [run-row request a1]) [:runs "r" :flatten-requested?]))
        "a reload carries the pending request")
    (is (nil? (get-in (journal/decode-run-rows-with-requests [run-row]) [:runs "r" :flatten-requested?])))
    (is (= {} (journal/attempt-counts [run-row] "r")))))

(def entering
  {:id "r" :sleeve-id "s" :strategy-id :x :strategy-version 1 :provenance :live :state :entering :cycle-start-ms 0
   :intents {:entry [{:cloid "0xa" :coin "xyz:A" :side :buy :size 1 :kind :entry}
                     {:cloid "0xb" :coin "xyz:B" :side :sell :size 2 :kind :entry}]
             :trim [{:cloid "0xc" :coin "xyz:A" :side :sell :size 0.5 :kind :trim :reduce-only? true}]}
   :orders {"0xa" {:cloid "0xa" :coin "xyz:A" :side :buy :size 1 :kind :entry :status :filled :filled-size 1}}})

(deftest attempts-without-an-answer-test
  (let [row-of (fn [run] (second (journal/run-row run 1)))
        attempt (fn [kind nonce cloids] (second (journal/attempt-row {:run-id "r" :kind kind :nonce nonce :cloids cloids :at-ms nonce})))
        rows [(row-of entering) (attempt :entry 5 ["0xa" "0xb"]) (attempt :trim 7 ["0xc"]) (attempt :exit 9 ["0xz"])]
        unanswered (:unanswered (journal/read-journal rows "r"))]
    (is (= {"0xb" [:entry :unknown "xyz:B" :sell 2 0 5]
            "0xc" [:trim :unknown "xyz:A" :sell 0.5 0 7]}
           (into {} (map (fn [[cloid o]] [cloid ((juxt :kind :status :coin :side :size :filled-size :sent-at-ms) o)])) unanswered)))
    (testing "a reload shows them, and keeps the answers the run already has"
      (let [orders (get-in (journal/decode-run-rows-with-requests rows) [:runs "r" :orders])]
        (is (= {"0xa" :filled "0xb" :unknown "0xc" :unknown}
               (into {} (map (fn [[cloid o]] [cloid (:status o)])) orders)))))
    (testing "the run the guards see is the stored one"
      (is (= #{"0xa"} (set (keys (get-in (journal/read-journal rows "r") [:run :orders]))))))
    (testing "an ended run and a paper run stay as they are"
      (doseq [run [(assoc entering :state :reconciled) (assoc entering :provenance :paper)]]
        (is (= #{"0xa"} (set (keys (get-in (journal/decode-run-rows-with-requests (assoc rows 0 (row-of run))) [:runs "r" :orders])))))))))

(deftest attempts-that-cannot-be-read-are-counted-test
  (let [row-of (fn [run] (second (journal/run-row run 1)))
        attempt (fn [value] (second (journal/attempt-row (merge {:run-id "r" :nonce 5 :at-ms 5} value))))
        unreadable (fn ([rows] (:unreadable-attempts (journal/read-journal (into [(row-of entering)] rows) "r"))))
        entry (attempt {:kind :entry :cloids ["0xa" "0xb"]})]
    (is (= 0 (unreadable [])))
    (is (= 0 (unreadable [entry (attempt {:kind :trim :cloids ["0xc"]}) (attempt {:kind :exit :cloids ["0xz"]})
                          (attempt {:kind :flatten :cloids ["0xy"]}) (attempt {:kind :cancel :oids [1]})])))
    (testing "a damaged row, or one that does not say what it sent"
      (doseq [row [(assoc entry :edn "{") (assoc entry :edn "7") (dissoc entry :edn)
                   (attempt {:kind :entry :cloids []}) (attempt {:kind :entry :cloids ["0xb" "0xunknown"]})
                   (attempt {:kind :other :cloids ["0xb"]}) (attempt {:cloids ["0xb"]})]]
        (is (= 1 (unreadable [row])) (pr-str (:edn row)))))
    (testing "a row that lost its kind is recognised by its name"
      (is (= 1 (unreadable [{:record-id "r/attempt/9"}])))
      (is (= 0 (unreadable [{:record-id "r2/attempt/9"} {:record-id "r/exit/9" :kind :step :run-id "r"}]))))
    (testing "attempts without a readable run"
      (is (= 1 (:unreadable-attempts (journal/read-journal [entry] "r")))))
    (testing "a reload marks the run"
      (is (= 1 (get-in (journal/decode-run-rows-with-requests [(row-of entering) (assoc entry :edn "{")]) [:runs "r" :unreadable-attempts])))
      (is (nil? (get-in (journal/decode-run-rows-with-requests [(row-of entering) entry]) [:runs "r" :unreadable-attempts]))))))
