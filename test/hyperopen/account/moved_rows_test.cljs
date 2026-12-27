(ns hyperopen.account.moved-rows-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.account.moved-rows :as moved-rows]
            [hyperopen.account.requests :as requests]))

(def ^:private moved-at 10000)

(defn- strays
  "Plays clicks, each a pair of row and moment, on a list whose rows moved at `moved-at`,
  and returns the rows whose click did not count."
  [note clicks]
  (second
   (reduce (fn [[note strays] [row at-ms]]
             (if-let [after (moved-rows/stray-click note row at-ms)]
               [after (conj strays row)]
               [note strays]))
           [note []]
           clicks)))

(deftest a-list-that-was-empty-has-not-moved-test
  (doseq [[before after moved?] [[nil [:a] false]
                                 [[] [:a :b] false]
                                 [#{} #{:a} false]
                                 [[:a :b] [:a :b] false]
                                 [[:a :b] [:b] true]
                                 [[:a] [:b :a] true]
                                 [[:a :b] [:b :a] true]
                                 [[:a] [] true]]]
    (is (= moved? (moved-rows/moved? before after)) (str before " to " after))))

(deftest a-click-counts-unless-the-rows-have-just-moved-test
  (let [note (moved-rows/moved nil moved-at)]
    (is (= [] (strays nil [[:b moved-at]])) "Nothing has moved.")
    (is (= [:b] (strays note [[:b moved-at]])))
    (is (= [:b] (strays note [[:b (+ moved-at requests/double-press-ms -1)]])))
    (is (= [] (strays note [[:b (+ moved-at requests/double-press-ms)]])))))

(deftest clicking-on-in-the-same-place-never-counts-test
  (let [note (moved-rows/moved nil moved-at)
        click-every (fn [gap-ms] (for [n (range 1 21)] [:b (+ moved-at (* n gap-ms))]))]
    (doseq [gap-ms [33 300 (dec requests/double-press-ms)]]
      (testing (str "a click every " gap-ms " ms")
        (is (= 20 (count (strays note (click-every gap-ms)))))))))

(deftest a-click-on-yet-another-row-is-meant-for-it-test
  (let [note (moved-rows/moved nil moved-at)]
    (is (= [:b] (strays note [[:b (+ moved-at 100)] [:c (+ moved-at 200)]])))
    (testing "until the rows move once more"
      (let [after-b (moved-rows/stray-click note :b (+ moved-at 100))]
        (is (= [:d] (strays (moved-rows/moved after-b (+ moved-at 200))
                            [[:d (+ moved-at 300)]])))))))
