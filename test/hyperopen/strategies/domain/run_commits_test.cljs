(ns hyperopen.strategies.domain.run-commits-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.domain.live-cycle :as live-cycle]
            [hyperopen.strategies.domain.run-commits :as run-commits]))

(defn- order [cloid status filled]
  {:cloid cloid :coin (str "xyz:" cloid) :side :buy :size 2 :kind :entry :status status :filled-size filled})

(def entering
  {:id "r" :sleeve-id "s" :provenance :live :state :entering :revision 4
   :orders {"a" (order "a" :filled 2)}})

(def journaled {:run entering :unanswered {"b" (order "b" :unknown 0)}})

(defn- known [run] (into {} (map (fn [[cloid o]] [cloid (:status o)])) (:orders run)))

(deftest a-decision-about-the-entry-needs-every-attempt-test
  (let [held (assoc entering :state :holding :intents {:trim []})
        {:keys [refused run]} (run-commits/settle journaled held 9 {:step-id :entry})]
    (is (= :run/stale refused))
    (is (= :entering (:state run)))
    (is (= {"a" :filled "b" :unknown} (known run)) "the tab learns about the order"))
  (testing "a tab that knows about it decides"
    (let [held (-> entering (assoc :state :holding) (assoc-in [:orders "b"] (order "b" :unknown 0)))
          {:keys [refused run]} (run-commits/settle journaled held 9 {:step-id :entry})]
      (is (nil? refused))
      (is (= [:holding 5] ((juxt :state :revision) run)))))
  (testing "an answer is stored although another order is not known to the tab"
    (let [answered (assoc-in entering [:orders "c"] (order "c" :filled 2))
          {:keys [refused run]} (run-commits/settle journaled answered 9 {:step-id :entry})]
      (is (nil? refused))
      (is (= {"a" :filled "b" :unknown "c" :filled} (known run))))))

(deftest later-steps-and-a-press-carry-the-unknown-orders-along-test
  (let [exiting (assoc entering :state :exit-submitted)
        {:keys [refused run]} (run-commits/settle journaled exiting 9 {:step-id :exit})]
    (is (nil? refused))
    (is (= {"a" :filled "b" :unknown} (known run))))
  (let [pressed (live-cycle/request-flatten (assoc entering :revision 1 :orders {}) 9)
        {:keys [refused run]} (run-commits/settle journaled pressed 9 {:step-id :flatten :press? true})]
    (is (nil? refused) "a press is never refused for what the tab does not know")
    (is (true? (:flatten-requested? run)))
    (is (= {"a" :filled "b" :unknown} (known run)))))

(deftest an-answer-that-comes-late-replaces-unknown-test
  (let [stored (-> entering (assoc :state :holding :revision 5) (assoc-in [:orders "b"] (order "b" :unknown 0)))
        late (assoc-in entering [:orders "b"] (order "b" :filled 2))
        {:keys [refused run]} (run-commits/settle {:run stored :unanswered {}} late 9 {:step-id :entry})]
    (is (nil? refused))
    (is (= {"a" :filled "b" :filled} (known run)))
    (is (= :holding (:state run)) "the run itself does not move back"))
  (testing "a tab without an answer never takes one away"
    (let [stored (assoc-in entering [:orders "b"] (order "b" :filled 2))
          behind (assoc-in entering [:orders "b"] (order "b" :unknown 0))
          {:keys [run]} (run-commits/settle {:run stored :unanswered {}} behind 9 {:step-id :entry})]
      (is (= {"a" :filled "b" :filled} (known run))))))

(deftest a-run-that-may-have-entered-is-not-skipped-test
  (let [skip (fn [journaled] (run-commits/settle journaled (assoc entering :state :skipped :orders {}) 9 {:step-id :exit}))
        kinds (fn [{:keys [run]}] (mapv :kind (:attention run)))]
    (testing "the journal shows an entry order, with or without an answer"
      (doseq [state [:entry-approved :entering :holding :exit-submitted]
              journaled [{:run (assoc entering :state state)}
                         {:run (assoc entering :state state :orders {}) :unanswered (:unanswered journaled)}
                         {:run (assoc entering :state state :orders {}) :unreadable-attempts 1}]]
        (let [{:keys [refused run] :as settled} (skip journaled)]
          (is (= [:run/entered state] [refused (:state run)]))
          (is (= [] (kinds settled))))))
    (testing "without one it ends"
      (let [{:keys [refused run] :as settled} (skip {:run (assoc entering :state :holding :orders {})})]
        (is (nil? refused))
        (is (= :skipped (:state run)))
        (is (= [] (kinds settled)))))
    (testing "a run the journal has no approval for ends too, and the mailbox names the doubt"
      (doseq [journaled [{:run (assoc entering :state :entry-pending :orders {}) :unreadable-attempts 1}
                         {:run nil :unreadable-attempts 1}]]
        (let [{:keys [refused run] :as settled} (skip journaled)]
          (is (nil? refused))
          (is (= [:skipped 1] ((juxt :state :unreadable-attempts) run)))
          (is (= [:unreadable-records] (kinds settled))))))
    (testing "a paper run is not looked at"
      (is (nil? (:refused (run-commits/settle {:run (assoc entering :provenance :paper :state :holding)}
                                              (assoc entering :provenance :paper :state :skipped) 9 {:step-id :exit})))))))
