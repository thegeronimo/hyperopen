(ns hyperopen.strategies.actions-test
  (:require [cljs.spec.alpha :as s]
            [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.schema.contracts.assertions :as assertions]
            [hyperopen.strategies.actions :as actions]
            [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.catalog.weekend-reversal :as weekend]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.fixtures :as fx]
            [hyperopen.strategies.registry :as registry]))

(def owner "0x1111111111111111111111111111111111111111")
(def sub-address "0x2222222222222222222222222222222222222222")
(def now 1800115200000)

(defn base-state
  ([] (base-state {}))
  ([{:keys [persisted?] :or {persisted? true}}]
   {:wallet {:address owner}
    :account-context {:subaccounts {:rows [{:sub-account-user sub-address :name "Weekend"}]}}
    :strategies {:registry {:documents (registry/registry-index (registry/shipped-documents))}
                 :sleeves {}
                 :runs {}
                 :ui {:selected-strategy-id nil :selected-sleeve-id nil :settings-open? false
                      :parameter-drafts {} :parameter-errors {} :persisted? persisted? :load-error nil}
                 :dev {:clock-ms nil}}}))

(defn apply-effects
  [state effects]
  (reduce (fn [acc [effect-id & args]]
            (case effect-id
              :effects/save (assoc-in acc (first args) (second args))
              :effects/save-many (reduce (fn [a [path value]] (assoc-in a path value)) acc (first args))
              acc))
          state
          effects))

(defn- run-action
  "Run the action and assert its effects against the runtime effect contracts,
  so a path holding a sleeve id (state paths are keywords only) fails here
  rather than in the browser."
  [state f & args]
  (let [effects (apply f state args)]
    (assertions/assert-emitted-effects! effects {:phase :test :action f})
    {:effects effects :state (apply-effects state effects)}))

(defn- io-effects [effects]
  (filterv #(= :effects/strategies-io (first %)) effects))

(defn- with-sleeve []
  (let [{:keys [state]} (run-action (base-state) actions/add-sleeve :weekend-reversal now)]
    {:state state :sleeve-id (str "sleeve-weekend-reversal-" now)}))

(deftest parse-strategies-route-test
  (is (= {:kind :home} (actions/parse-strategies-route "/strategies")))
  (is (= {:kind :home} (actions/parse-strategies-route "/strategies/")))
  (is (= {:kind :home} (actions/parse-strategies-route "/Strategies?tab=1")))
  (is (= {:kind :strategy :strategy-id :weekend-reversal}
         (actions/parse-strategies-route "/strategies/Weekend-Reversal/?x=1#top")))
  (is (= {:kind :run :strategy-id :weekend-reversal :run-id "Run-2027-W02"}
         (actions/parse-strategies-route "/strategies/weekend-reversal/runs/Run-2027-W02/")))
  (is (= {:kind :other} (actions/parse-strategies-route "/strategies/a/runs")))
  (is (= {:kind :other} (actions/parse-strategies-route "/strategiesx")))
  (is (= {:kind :other} (actions/parse-strategies-route "/trade/BTC")))
  (is (actions/strategies-route? "/strategies/weekend-reversal"))
  (is (not (actions/strategies-route? "/staking")))
  (testing "paths round-trip through the parser"
    (is (= "/strategies/weekend-reversal" (actions/strategy-path :weekend-reversal)))
    (is (= {:kind :run :strategy-id :weekend-reversal :run-id "r 1"}
           (actions/parse-strategies-route (actions/run-path :weekend-reversal "r 1"))))))

(deftest load-strategies-route-test
  (testing "home with one strategy selects it and loads storage once"
    (is (= [[:effects/save-many [[[:strategies :ui :selected-strategy-id] :weekend-reversal]]]
            [:effects/strategies-io :load-persisted {}]]
           (actions/load-strategies-route (base-state {:persisted? false}) "/strategies"))))
  (testing "already loaded: no io"
    (is (empty? (io-effects (actions/load-strategies-route (base-state) "/strategies/weekend-reversal")))))
  (testing "other routes do nothing"
    (is (= [] (actions/load-strategies-route (base-state {:persisted? false}) "/trade")))))

(deftest add-sleeve-test
  (let [{:keys [effects state]} (run-action (base-state) actions/add-sleeve :weekend-reversal now)
        sleeve-id (str "sleeve-weekend-reversal-" now)
        sleeve (get-in state [:strategies :sleeves sleeve-id])]
    (is (s/valid? ::contracts/sleeve sleeve))
    (is (= (sleeves/default-parameters weekend/document) (:parameters sleeve)) "a new sleeve runs the latest shipped version")
    (is (= {:address owner :kind :main :vault-address nil} (:account sleeve)))
    (is (= [:paper false 0 2] ((juxt :mode :armed? :allocated-usd :strategy-version) sleeve)))
    (is (= sleeve-id (get-in state [:strategies :ui :selected-sleeve-id])))
    (is (true? (get-in state [:strategies :ui :settings-open?])))
    (is (= 1 (count (io-effects effects))))
    (is (= [:effects/strategies-io :persist-sleeves {:sleeves {sleeve-id sleeve}}] (last effects)))
    (is (every? #(not= :effects/strategies-io (first %)) (butlast effects))))
  (testing "no wallet still creates a sleeve with an empty address"
    (let [{:keys [state]} (run-action (assoc (base-state) :wallet nil) actions/add-sleeve :weekend-reversal now)]
      (is (= "" (get-in state [:strategies :sleeves (str "sleeve-weekend-reversal-" now) :account :address])))))
  (testing "unknown strategy does nothing"
    (is (= [] (actions/add-sleeve (base-state) :missing now))))
  (testing "before storage loads, the sleeve is kept in memory without a write"
    (is (empty? (io-effects (actions/add-sleeve (base-state {:persisted? false}) :weekend-reversal now))))))

(deftest apply-persisted-test
  (let [stored {:id "s-old" :strategy-id :weekend-reversal :strategy-version 1
                :account {:address owner :kind :main :vault-address nil} :mode :paper :armed? false
                :allocated-usd 5 :parameters fx/default-parameters :created-at-ms 1}
        {:keys [state]} (run-action (base-state {:persisted? false}) actions/add-sleeve :weekend-reversal now)
        {:keys [effects state]} (run-action state actions/apply-persisted {:sleeves {"s-old" stored} :documents {}})]
    (is (= #{"s-old" (str "sleeve-weekend-reversal-" now)} (set (keys (get-in state [:strategies :sleeves])))))
    (is (true? (get-in state [:strategies :ui :persisted?])))
    (is (= :persist-sleeves (second (last effects)))))
  (is (= "boom" (get-in (apply-effects (base-state) (actions/apply-persisted-error (base-state) "boom"))
                        [:strategies :ui :load-error]))))

(deftest commit-sleeve-parameter-test
  (let [{:keys [state sleeve-id]} (with-sleeve)]
    (testing "out-of-range leverage is rejected with a message and keeps the draft"
      (let [state (:state (run-action state actions/set-sleeve-parameter-draft sleeve-id :leverage "9"))
            {:keys [effects state]} (run-action state actions/commit-sleeve-parameter sleeve-id :leverage)]
        (is (empty? (io-effects effects)))
        (is (re-find #"above its maximum 8" (get-in state [:strategies :ui :parameter-errors sleeve-id :leverage])))
        (is (= "9" (get-in state [:strategies :ui :parameter-drafts sleeve-id :leverage])))
        (is (= 1 (get-in state [:strategies :sleeves sleeve-id :parameters :leverage])))))
    (testing "non-numeric text is rejected"
      (let [state (:state (run-action state actions/set-sleeve-parameter-draft sleeve-id :leverage "abc"))
            {:keys [state]} (run-action state actions/commit-sleeve-parameter sleeve-id :leverage)]
        (is (string? (get-in state [:strategies :ui :parameter-errors sleeve-id :leverage])))))
    (testing "a valid leverage is stored, draft cleared and persisted"
      (let [state (:state (run-action state actions/set-sleeve-parameter-draft sleeve-id :leverage "2.5"))
            {:keys [effects state]} (run-action state actions/commit-sleeve-parameter sleeve-id :leverage)]
        (is (= 2.5 (get-in state [:strategies :sleeves sleeve-id :parameters :leverage])))
        (is (nil? (get-in state [:strategies :ui :parameter-drafts sleeve-id :leverage])))
        (is (nil? (get-in state [:strategies :ui :parameter-errors sleeve-id :leverage])))
        (is (= 1 (count (io-effects effects))))))
    (testing "coin list keeps the dex prefix and upper-cases the ticker"
      (let [state (:state (run-action state actions/set-sleeve-parameter-draft sleeve-id :excluded-coins "xyz:nvda, xyz:tsla\nxyz:amd"))
            {:keys [state]} (run-action state actions/commit-sleeve-parameter sleeve-id :excluded-coins)]
        (is (= ["xyz:NVDA" "xyz:TSLA" "xyz:AMD"] (get-in state [:strategies :sleeves sleeve-id :parameters :excluded-coins])))
        (testing "and a list of markets to leave out may be emptied"
          (let [state (:state (run-action state actions/set-sleeve-parameter-draft sleeve-id :excluded-coins " "))
                {:keys [state]} (run-action state actions/commit-sleeve-parameter sleeve-id :excluded-coins)]
            (is (= [] (get-in state [:strategies :sleeves sleeve-id :parameters :excluded-coins])))))))
    (testing "toggle flips a boolean parameter"
      (let [{:keys [state]} (run-action state actions/toggle-sleeve-parameter sleeve-id :include-isolated?)]
        (is (false? (get-in state [:strategies :sleeves sleeve-id :parameters :include-isolated?])))))))

(deftest set-sleeve-account-test
  (let [{:keys [state sleeve-id]} (with-sleeve)
        to-sub (run-action state actions/set-sleeve-account sleeve-id (str "  " (.toUpperCase sub-address) " "))
        back (run-action (:state to-sub) actions/set-sleeve-account sleeve-id owner)]
    (is (= {:address sub-address :kind :subaccount :vault-address sub-address}
           (get-in (:state to-sub) [:strategies :sleeves sleeve-id :account])))
    (is (= {:address owner :kind :main :vault-address nil}
           (get-in (:state back) [:strategies :sleeves sleeve-id :account])))
    (is (= 1 (count (io-effects (:effects to-sub)))))
    (is (= [] (actions/set-sleeve-account state sleeve-id "0x3333333333333333333333333333333333333333")))))

(deftest allocation-mode-arming-test
  (let [{:keys [state sleeve-id]} (with-sleeve)]
    (is (= [] (actions/set-sleeve-armed state sleeve-id true)) "cannot arm without capital")
    (let [{:keys [effects state]} (run-action state actions/set-sleeve-allocated sleeve-id "-5")]
      (is (empty? (io-effects effects)))
      (is (string? (get-in state [:strategies :ui :parameter-errors sleeve-id :allocated-usd]))))
    (let [{:keys [state]} (run-action state actions/set-sleeve-allocated sleeve-id "10000")
          {:keys [state]} (run-action state actions/set-sleeve-armed sleeve-id true)
          {:keys [state]} (run-action state actions/set-sleeve-mode sleeve-id :live)]
      (is (= 10000 (get-in state [:strategies :sleeves sleeve-id :allocated-usd])))
      (is (true? (get-in state [:strategies :sleeves sleeve-id :armed?])))
      (is (= :live (get-in state [:strategies :sleeves sleeve-id :mode])))
      (is (= [] (actions/set-sleeve-mode state sleeve-id :bogus))))))

(deftest dismiss-attention-test
  (let [{:keys [state sleeve-id]} (with-sleeve)
        {:keys [effects state]} (run-action state actions/dismiss-attention sleeve-id "r1/late-exit/5")]
    (is (= #{"r1/late-exit/5"} (get-in state (conj contracts/sleeves-path sleeve-id :attention-read-ids))))
    (let [kept (assoc-in state (conj contracts/runs-path "r1") {:id "r1"})
          {:keys [state]} (run-action kept actions/dismiss-attention sleeve-id "r2/x/1")]
      (is (= #{"r1/late-exit/5" "r2/x/1"} (get-in state (conj contracts/sleeves-path sleeve-id :attention-read-ids))) "marks of runs still stored are kept")
      (let [{:keys [state]} (run-action state actions/dismiss-attention sleeve-id "r1/y/2")]
        (is (= #{"r1/late-exit/5" "r1/y/2"} (get-in state (conj contracts/sleeves-path sleeve-id :attention-read-ids))) "a mark of a run no longer stored is pruned")))
    (is (= 1 (count (io-effects effects))) "the mark is persisted with the sleeve")
    (is (= [] (actions/dismiss-attention state "missing" "x"))))
  (is (= [[:effects/save [:header-ui :strategies-inbox-open?] true]] (actions/set-inbox-open {} true))))

(deftest remove-sleeve-test
  (let [{:keys [state sleeve-id]} (with-sleeve)
        {:keys [effects state]} (run-action state actions/remove-sleeve sleeve-id)]
    (is (= {} (get-in state [:strategies :sleeves])))
    (is (nil? (get-in state [:strategies :ui :selected-sleeve-id])))
    (is (= [:effects/strategies-io :persist-sleeves {:sleeves {} :removed [sleeve-id]}] (last effects)))))

(deftest remove-sleeve-is-refused-while-a-run-is-open-test
  (let [{:keys [state sleeve-id]} (with-sleeve)
        sleeve-path (conj contracts/sleeves-path sleeve-id)
        with-run (fn [state run-state]
                   (assoc-in state (conj contracts/runs-path "r1")
                             {:id "r1" :sleeve-id sleeve-id :state run-state :provenance :live :cycle-start-ms 1}))
        error-of #(get-in % [:strategies :ui :parameter-errors sleeve-id :remove])]
    (doseq [run-state (remove contracts/terminal-run-state? contracts/run-states)]
      (testing (name run-state)
        (let [{:keys [effects state]} (run-action (with-run state run-state) actions/remove-sleeve sleeve-id)]
          (is (some? (get-in state sleeve-path)) "the sleeve stays, so its positions can still be closed")
          (is (empty? (io-effects effects)) "nothing is written to storage")
          (is (string? (error-of state))))))
    (testing "an armed sleeve is paused first"
      (let [{:keys [effects state]} (run-action (assoc-in state (conj sleeve-path :armed?) true) actions/remove-sleeve sleeve-id)]
        (is (some? (get-in state sleeve-path)))
        (is (empty? (io-effects effects)))
        (is (= "Pause the sleeve before you remove it." (error-of state)))))
    (testing "after the run has ended the sleeve goes, and the message with it"
      (let [refused (:state (run-action (with-run state :holding) actions/remove-sleeve sleeve-id))
            {:keys [state]} (run-action (with-run refused :aborted) actions/remove-sleeve sleeve-id)]
        (is (nil? (get-in state sleeve-path)))
        (is (nil? (error-of state)))))))

(deftest set-dev-clock-test
  (is (= [[:effects/save [:strategies :dev :clock-ms] 42]] (actions/set-dev-clock* true (base-state) 42)))
  (is (= [[:effects/save [:strategies :dev :clock-ms] nil]] (actions/set-dev-clock* true (base-state) nil)))
  (is (= [] (actions/set-dev-clock* false (base-state) 42)))
  (is (= 42 (actions/now-ms (assoc-in (base-state) [:strategies :dev :clock-ms] 42) 7)))
  (is (= 7 (actions/now-ms (base-state) 7))))
