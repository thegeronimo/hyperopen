(ns hyperopen.views.portfolio.optimize.vault-funding-sheet-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.portfolio.optimizer.actions.vault-funding :as actions]
            [hyperopen.portfolio.optimizer.application.vault-funding.run :as run]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.vault-funding-actions-test :as fixture]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.vault-funding-sheet :as sheet]))

(defn- opened
  [amount]
  (let [state (fixture/base-state)
        state (fixture/apply-saves state (actions/portfolio-optimizer-vault-funding-command state :open fixture/now))]
    (fixture/apply-saves state (actions/set-portfolio-optimizer-vault-funding-field state :amount-input amount))))

(deftest closed-sheet-renders-nothing-test
  (is (nil? (sheet/vault-funding-sheet (fixture/base-state)))))

(deftest what-may-have-gone-through-is-not-called-unsent-test
  (let [ready (opened "4000")
        running (fixture/apply-saves ready (actions/portfolio-optimizer-vault-funding-command ready :confirm fixture/now))
        lost (update-in running contracts/ui-vault-funding-run-path
                        (fn [{[take-out & deposits] :rows :as r}]
                          (run/finish (reduce #(run/mark-skipped %1 (:row-id %2) :unconfirmed)
                                              (run/mark-unknown r (:row-id take-out) "No clear answer.")
                                              deposits)
                                      2)))
        text-of (fn [state data-role] (some-> (sheet/vault-funding-sheet state) (hiccup/find-by-data-role data-role) hiccup/node-text))
        progress (text-of lost "portfolio-optimizer-vault-funding-progress")]
    (is (re-find #"Not confirmed" progress))
    (is (not (re-find #"Not sent[^:]" progress)))
    (is (re-find #"Not sent: a withdrawal before it is not confirmed" progress))
    (is (nil? (text-of lost "portfolio-optimizer-vault-funding-retry")) "nothing here can be sent again")
    (testing "a second try that is stopped before it sends"
      (let [title (fn [mark n]
                    (let [stopped (update-in running contracts/ui-vault-funding-run-path
                                             #(run/fail-run (reduce mark % (take n (map :row-id (:rows %)))) "No answer." 2))]
                      [(run/sent-before? (get-in stopped contracts/ui-vault-funding-run-path))
                       (text-of stopped "portfolio-optimizer-vault-funding-progress")]))
            says? (fn [sent? pattern [sent-before? text]]
                    (and (= sent? sent-before?) (some? (re-find pattern text))))]
        (is (says? false #"^\s*Not sent — No answer[.]" (title run/mark-done 0)))
        (is (says? true #"^\s*2 of 3 transfers done — No answer[.]" (title run/mark-done 2)))
        (is (says? true #"^\s*Not confirmed — No answer[.]" (title #(run/mark-unknown %1 %2 "Lost.") 1)))))))

(deftest a-new-plan-says-what-the-last-one-has-left-test
  (let [ready (opened "4000")
        running (fixture/apply-saves ready (actions/portfolio-optimizer-vault-funding-command ready :confirm fixture/now))
        [take-out into-a into-c] (map :row-id (get-in running (conj contracts/ui-vault-funding-run-path :rows)))
        again (fn [f]
                (let [ended (update-in running contracts/ui-vault-funding-run-path #(run/finish (f %) 2))]
                  (fixture/apply-saves ended (actions/portfolio-optimizer-vault-funding-command ended :replan fixture/now))))
        holding (fn [state address usd] (assoc-in state [:vaults :user-equity-by-address address] {:vault-address address :equity usd}))
        typed (fn [state amount] (fixture/apply-saves state (actions/set-portfolio-optimizer-vault-funding-field state :amount-input amount)))
        said (fn [state]
               (some-> (sheet/vault-funding-sheet state)
                       (hiccup/find-by-data-role "portfolio-optimizer-vault-funding-last-plan")
                       hiccup/node-text))
        lost (again #(-> % (run/mark-unknown take-out "No answer.") (run/mark-skipped into-a :unconfirmed) (run/mark-skipped into-c :unconfirmed)))
        carried-out (holding lost fixture/vb 3000)
        finished (again (fn [r] (reduce run/mark-done r [take-out into-a into-c])))]
    (is (nil? (said ready)))
    (is (= "Your last plan is not finished. $7,000.00 of its cash is not in a vault yet." (said carried-out)))
    (is (= (said carried-out) (said (typed carried-out "4000"))) "it stays when something else is typed")
    (is (= "Your last plan has gone through. Enter only the new cash you still want to add." (said finished)))
    (is (nil? (said (typed finished "2000"))))
    (is (nil? (said lost)) "the withdrawal did not go through, so nothing of it did")
    (is (nil? (said (again (fn [r] (reduce #(run/mark-failed %1 %2 "Refused.") r [take-out into-a into-c]))))))
    (testing "a part that was done elsewhere"
      (is (= "Part of your last plan has gone through, or may have. Enter only the new cash you still want to add."
             (said (holding lost fixture/va 5000)))))
    (testing "while the holdings are read again"
      (let [loading (assoc-in carried-out [:vaults :loading :user-equities?] true)
            read-since (assoc-in loading [:vaults :loaded-at-ms :user-equities] 3)
            amount-in (fn [state]
                        (get-in (hiccup/find-by-data-role (sheet/vault-funding-sheet state) "portfolio-optimizer-vault-funding-amount")
                                [1 :value]))]
        (is (nil? (said loading)) "the ones on hand are older than the end of the last plan")
        (is (= "" (amount-in loading)))
        (is (= (said carried-out) (said read-since)) "the ones on hand are newer")
        (is (= "7,000.00" (amount-in read-since)))))
    (testing "when the holdings do not tell"
      (is (= "Your last plan is not finished. $4,000.00 of its cash is not in a vault yet. It is not clear whether the withdrawal from Beta went through. Check your vaults before you send."
             (said (assoc-in lost (conj contracts/ui-vault-funding-path :ended-run :held-before) nil)))))))

(deftest every-screen-renders-test
  (let [state (opened "4000")]
    (testing "plan: split cards, target beside after, lock-ups, and a send button that names the amounts"
      (let [view (sheet/vault-funding-sheet state)
            header (hiccup/node-text (hiccup/find-first-node view #(= "portfolio-optimizer-vault-funding-rows" (get-in % [1 :data-role]))))]
        (is (= "$3,000.00" (hiccup/node-text (hiccup/find-by-data-role view "portfolio-optimizer-vault-funding-total-withdraw"))))
        (is (= "$7,000.00" (hiccup/node-text (hiccup/find-by-data-role view "portfolio-optimizer-vault-funding-total-deposit"))))
        (is (re-find #"Include\s+Vault\s+You hold\s+Current\s+After\s+Action\s+Locked until" header))
        (let [rows-node (hiccup/find-by-data-role view "portfolio-optimizer-vault-funding-rows")
              header-row (first (hiccup/node-children rows-node))
              first-row (hiccup/find-by-data-role view "portfolio-optimizer-vault-funding-row")
              sr-only? #(some #{"sr-only"} (get-in % [1 :class]))]
          (is (= (count (hiccup/node-children first-row)) (count (hiccup/node-children header-row)))
              "one header cell per row cell")
          (is (not-any? sr-only? (hiccup/node-children header-row))
              "no header cell drops out of the grid"))
        (is (= ["—" "100.0%" "—"] (mapv hiccup/node-text (hiccup/find-all-nodes view #(= "portfolio-optimizer-vault-funding-current" (get-in % [1 :data-role])))))
            "only Beta is held today")
        (is (= ["50.0%" "30.0%" "20.0%"] (mapv hiccup/node-text (hiccup/find-all-nodes view #(= "portfolio-optimizer-vault-funding-after" (get-in % [1 :data-role]))))))
        (is (= "true" (str (get-in (hiccup/find-by-data-role view "portfolio-optimizer-vault-funding-split-target") [1 :aria-checked]))))
        (is (some? (hiccup/find-by-data-role view "portfolio-optimizer-vault-funding-split-equal")))
        (is (re-find #"1 day lock-up" (hiccup/node-text view)))
        (is (re-find #"Hyperliquid locks each deposit" (hiccup/node-text (hiccup/find-by-data-role view "portfolio-optimizer-vault-funding-lockup"))))
        (is (re-find #"\w{3} \d+" (hiccup/node-text (hiccup/find-by-data-role view "portfolio-optimizer-vault-funding-free-by"))))
        (is (= "Withdraw $3,000.00 and deposit $7,000.00"
               (hiccup/node-text (hiccup/find-by-data-role view "portfolio-optimizer-vault-funding-confirm"))))
        (is (re-find #"no further confirmation" (hiccup/node-text (hiccup/find-by-data-role view "portfolio-optimizer-vault-funding-block"))))
        (is (nil? (hiccup/find-by-data-role view "portfolio-optimizer-vault-funding-review")) "no review step")
        (is (= 3 (count (hiccup/find-all-nodes view #(= "portfolio-optimizer-vault-funding-include" (get-in % [1 :data-role]))))))
        (is (some? (hiccup/find-by-data-role view "portfolio-optimizer-vault-funding-fill-gaps")))))
    (testing "progress, running then partly failed"
      (let [ready (fixture/reviewed state)
            running (fixture/apply-saves ready (actions/portfolio-optimizer-vault-funding-command ready :confirm fixture/now))
            view (sheet/vault-funding-sheet running)]
        (is (some? (hiccup/find-by-data-role view "portfolio-optimizer-vault-funding-stop")))
        (let [done (update-in running contracts/ui-vault-funding-run-path
                              (fn [r] (-> r
                                          (run/mark-done (get-in r [:rows 0 :row-id]))
                                          (run/mark-failed (get-in r [:rows 1 :row-id]) "Vault is not accepting deposits")
                                          (run/mark-done (get-in r [:rows 2 :row-id]))
                                          (run/finish 2))))
              view* (sheet/vault-funding-sheet done)]
          (is (= "Retry 1 transfer" (hiccup/node-text (hiccup/find-by-data-role view* "portfolio-optimizer-vault-funding-retry"))))
          (is (re-find #"not accepting deposits" (hiccup/node-text view*))))))))
