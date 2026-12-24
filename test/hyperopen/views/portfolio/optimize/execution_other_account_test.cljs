(ns hyperopen.views.portfolio.optimize.execution-other-account-test
  "The Execution tab with a plan that was staged while another account was shown.
  Nothing of it can be sent, and the tab says why in every phase that offers to."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.portfolio.optimizer.application.execution-account :as execution-account]
            [hyperopen.portfolio.optimizer.application.view-model.execution :as view-model]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.test-support.hiccup :as h]
            [hyperopen.views.portfolio.optimize.execution-tab :as execution-tab]))

(def ^:private account "0x1111111111111111111111111111111111111111")
(def ^:private other-account "0x2222222222222222222222222222222222222222")

(def ^:private rows
  [{:row-id "perp:BTC" :instrument-id "perp:BTC" :instrument-type :perp
    :status :ready :side :buy :quantity 0.25 :order-type :market
    :delta-notional-usd 1000}])

(defn- showing
  "The tab in `phase` with a plan staged for `account`, while `address` is shown."
  [phase address]
  {:wallet {:address address}
   :portfolio {:optimizer
               {:execution-modal {:open? true
                                  :phase phase
                                  :plan {:status :ready
                                         :execution-disabled? false
                                         :account-address account
                                         :summary {:ready-count 1}
                                         :rows rows}}
                :execution {:status :idle :history []}}}})

(defn- watching
  "`state` in Spectate Mode for `address`."
  [state address]
  (assoc-in state [:account-context :spectate-mode] {:active? true :address address}))

(defn- judged
  [state]
  (select-keys (view-model/execution-tab-model state)
               [:stale? :stale-message :arm-disabled? :arm-disabled-message :confirm-disabled?]))

(def ^:private free
  {:stale? false
   :stale-message nil
   :arm-disabled? false
   :arm-disabled-message nil
   :confirm-disabled? false})

(defn- held-up
  [message]
  {:stale? true
   :stale-message message
   :arm-disabled? true
   :arm-disabled-message message
   :confirm-disabled? true})

(deftest a-plan-of-another-account-is-held-up-with-its-reason-test
  (is (= free (judged (showing :staged account))))
  (is (= free (judged (showing :staged (str/upper-case account))))
      "the same account in other letters")
  (is (= free (judged (showing :staged nil))) "nothing is known without an account")
  (is (= free (judged (update-in (showing :staged other-account)
                                 (conj contracts/execution-modal-path :plan)
                                 dissoc :account-address)))
      "a plan that notes no account")
  (is (= (held-up execution-account/other-accounts-plan-message)
         (judged (showing :staged other-account))))
  (doseq [address [account other-account]]
    (is (= (held-up account-context/spectate-mode-read-only-message)
           (judged (watching (showing :staged account) address)))
        "staged before the wallet began to watch"))
  (let [spectating (update-in (showing :staged other-account)
                              (conj contracts/execution-modal-path :plan)
                              assoc
                              :execution-disabled? true
                              :disabled-reason :read-only
                              :disabled-message account-context/spectate-mode-read-only-message)]
    (is (= {:stale? false
            :stale-message nil
            :arm-disabled? true
            :arm-disabled-message account-context/spectate-mode-read-only-message
            :confirm-disabled? true}
           (judged (watching spectating other-account)))
        "a plan that can't be sent anyway keeps its own reason")
    (is (= (held-up execution-account/other-accounts-plan-message)
           (judged spectating))
        "until Spectate Mode ends")))

(defn- button
  [node role]
  (when-let [found (h/find-by-data-role node (str "portfolio-optimizer-execution-" role))]
    (select-keys (second found) [:disabled :title :on])))

(defn- notice
  [node]
  (some-> (h/find-by-data-role node "portfolio-optimizer-execution-stale") h/node-text))

(deftest the-tab-says-why-a-plan-of-another-account-is-not-sent-test
  (let [message execution-account/other-accounts-plan-message]
    (testing "staged"
      (let [own (execution-tab/execution-tab (showing :staged account))
            others (execution-tab/execution-tab (showing :staged other-account))]
        (is (= {:disabled false
                :title nil
                :on {:click [[:actions/set-portfolio-optimizer-execution-phase :armed]]}}
               (button own "arm")))
        (is (nil? (notice own)))
        (is (= {:disabled true :title message :on nil} (button others "arm")))
        (is (= message (notice others)))))
    (testing "armed before the account changed"
      (let [own (execution-tab/execution-tab (showing :armed account))
            others (execution-tab/execution-tab (showing :armed other-account))]
        (is (= {:disabled false
                :title nil
                :on {:click [[:actions/confirm-portfolio-optimizer-execution]]}}
               (button own "confirm")))
        (is (nil? (notice own)))
        (is (= {:disabled true :title nil :on nil} (button others "confirm")))
        (is (= message (notice others)))))))

(defn- held-out
  [coin]
  (let [id (str "perp:" coin)]
    {:row-id id :instrument-id id :instrument-type :perp :side :none
     :status :skipped :reason :excluded-from-optimization :delta-notional-usd 0}))

(defn- with-closes
  "`state` with ENS marked to be closed, its row open, and two holdings that can be."
  [state]
  (update-in state contracts/execution-modal-path merge
             {:exit-instrument-ids #{"perp:ENS"}
              :open-row "perp:ENS"
              :plan (assoc (get-in state (conj contracts/execution-modal-path :plan))
                           :rows (into rows
                                       [{:row-id "perp:ENS" :instrument-id "perp:ENS"
                                         :instrument-type :perp :status :ready :side :sell
                                         :quantity 10 :order-type :market
                                         :delta-notional-usd -200}
                                        (held-out "WLD")
                                        (held-out "OP")]))}))

(defn- closing-box
  "The box that closes all that the allocation leaves out."
  [node]
  (let [label (h/find-by-data-role node "portfolio-optimizer-execution-auto-exit")
        box (h/find-first-node label #(= "checkbox" (get-in % [1 :type])))]
    {:disabled (get-in box [1 :disabled])
     :title (get-in label [1 :title])}))

(deftest holdings-can-only-be-closed-in-a-plan-of-the-account-shown-test
  (let [exit-buttons ["exit-perp-WLD" "exit-perp-OP" "exit-all" "exit-revert"]
        tab #(execution-tab/execution-tab (with-closes %))
        clickable (fn [node] (filterv #(some? (:on (button node %))) exit-buttons))
        text #(h/node-text (h/find-by-data-role
                            %1 (str "portfolio-optimizer-execution-" %2)))]
    (doseq [phase [:staged :armed]]
      (testing (name phase)
        (let [own (tab (showing phase account))
              others (tab (showing phase other-account))]
          (is (= exit-buttons (clickable own)))
          (is (str/includes? (text own "skipped") "2 can be closed instead"))
          (is (= [] (clickable others)) "a button there would do nothing")
          (is (not (str/includes? (text others "skipped") "can be closed instead")))
          (is (false? (:disabled (closing-box own))))
          (is (str/starts-with? (:title (closing-box own)) "When on, opening this tab"))
          (is (= {:disabled true :title execution-account/other-accounts-plan-message}
                 (closing-box others)))
          (doseq [node [own others]]
            (is (str/includes? (text node "order-row-perp-ENS") "exit"))
            (is (str/includes? (text node "skipped") "Skipped — 2 assets"))))
        (let [watched (tab (watching (showing phase other-account) account))]
          (is (= exit-buttons (clickable watched)) "a plan for the account that is watched")
          (is (false? (:disabled (closing-box watched)))))
        (is (= {:disabled true :title account-context/spectate-mode-read-only-message}
               (closing-box (tab (watching (showing phase account) other-account)))))))))

(def ^:private row-by-outcome
  {:filled (assoc (first rows)
                  :status :submitted
                  :response {:status "ok"
                             :response {:data {:statuses [{:filled {:avgPx "100" :totalSz "0.25"}}]}}})
   :resting {:row-id "perp:SOL" :instrument-id "perp:SOL" :instrument-type :perp :coin "SOL"
             :status :resting :side :buy :quantity 5 :price 20 :order-type :limit
             :delta-notional-usd 100
             :request {:action {:type "order" :orders [{:a 5 :b true :s "5"}]}}
             :response {:status "ok" :response {:data {:statuses [{:resting {:oid 7}}]}}}}
   :failed {:row-id "perp:ETH" :instrument-id "perp:ETH" :instrument-type :perp :coin "ETH"
            :status :failed :side :buy :quantity 1 :order-type :market
            :delta-notional-usd 100}})

(defn- after-a-run
  "The tab after the orders of `account` ended as `outcomes`, while `address` is shown.
  `plan-for` is the account of the plan on screen."
  [status outcomes address plan-for]
  (-> (showing :armed address)
      (assoc-in (conj contracts/execution-modal-path :plan :account-address) plan-for)
      (assoc-in contracts/execution-path
                {:status status
                 :history [{:attempt-id "exec_1"
                            :account-address account
                            :status status
                            :rows (mapv row-by-outcome outcomes)}]})
      (assoc-in [:asset-selector :market-by-key "perp:SOL"]
                {:coin "SOL" :szDecimals 1 :markRaw "20" :asset-id 5})
      (assoc :orders {:open-orders-hydrated? true
                      :open-orders [{:oid 7 :coin "SOL" :sz "5" :limitPx "20"}]})))

(defn- offered
  "What the tab lets the user do with the orders of a run, why it holds up the rest,
  and what it says."
  [state]
  (let [node (execution-tab/execution-tab state)
        buttons (keep #(some-> (button node %) (assoc :role %)) ["resume" "revert" "restage"])
        {usable true held-back false} (group-by (comp some? :on) buttons)]
    (is (= (map :role held-back) (map :role (filter :disabled buttons))))
    {:clickable (into #{} (map :role) usable)
     :reasons (into #{} (map :title) held-back)
     :updatable? (boolean (some :amend (:rows (view-model/execution-tab-model state))))
     :note (some-> (h/find-by-data-role node "portfolio-optimizer-execution-follow-up-note")
                   h/node-text)}))

(deftest the-tab-offers-nothing-for-orders-of-another-account-test
  (doseq [[phase status outcomes clickable updatable?]
          [["halted" :failed [:filled :failed] #{"resume" "revert" "restage"} false]
           ["partial" :partially-executed [:filled :resting :failed]
            #{"resume" "revert" "restage"} true]
           ["resting" :resting [:resting] #{} true]
           ["done" :executed [:filled] #{} false]]
          :let [tab #(after-a-run status outcomes %1 %2)
                nothing (fn [message]
                          {:clickable #{}
                           :reasons (if (seq clickable) #{message} #{})
                           :updatable? false
                           :note message})]]
    (testing phase
      (is (= {:clickable clickable :reasons #{} :updatable? updatable? :note nil}
             (offered (tab account account))))
      (is (= (nothing execution-account/other-accounts-orders-message)
             (offered (tab other-account account)))
          "the account was changed after the run")
      (is (= (nothing execution-account/other-accounts-orders-message)
             (offered (tab other-account other-account)))
          "the tab was opened for another account while the orders went out")
      (is (= (nothing execution-account/other-accounts-plan-message)
             (offered (tab account other-account)))
          "back on the account of the orders")
      (is (= (nothing account-context/spectate-mode-read-only-message)
             (offered (watching (tab account account) account)))))))
