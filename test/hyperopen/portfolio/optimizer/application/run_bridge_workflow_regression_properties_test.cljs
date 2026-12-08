(ns hyperopen.portfolio.optimizer.application.run-bridge-workflow-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.run-bridge-workflow :as workflow]
            [hyperopen.portfolio.optimizer.application.run-identity :as run-identity]))

(def ^:private universe-gen
  (gen/fmap (fn [ids] (mapv (fn [id] {:instrument-id id}) (distinct ids)))
            (gen/vector (gen/elements ["perp:BTC" "perp:ETH" "perp:SOL"]) 1 3)))

(defn- request-for
  [scenario-id universe objective-kind]
  {:scenario-id scenario-id
   :universe universe
   :requested-universe universe
   :objective {:kind objective-kind}
   :return-model {:kind :historical-mean}
   :risk-model {:kind :diagonal-shrink}})

(def ^:private run-gen
  (gen/let [run-id (gen/elements ["run-1" "run-2" "run-3"])
            scenario-id (gen/elements [nil "draft" "scn_a" "scn_b"])
            universe universe-gen
            objective-kind (gen/elements [:minimum-variance :max-sharpe])]
    {:run-id run-id
     :scenario-id scenario-id
     :request (request-for scenario-id universe objective-kind)}))

(def ^:private draft-gen
  (gen/let [dirty? (gen/elements [true false nil :absent])
            extra (gen/map (gen/elements [:name :id :status :notes])
                           (gen/elements ["a" "b" 1 2])
                           {:max-elements 3})]
    (cond-> extra
      (not= :absent dirty?) (assoc :metadata {:dirty? dirty?
                                              :updated-at-ms 5}))))

(def ^:private solved-payload-gen
  (gen/let [expected-return (gen/choose -50 50)
            volatility (gen/choose 1 80)
            weights (gen/vector (gen/choose 0 100) 1 3)]
    {:status :solved
     :expected-return (/ expected-return 100)
     :volatility (/ volatility 100)
     :target-weights weights}))

(def ^:private message-type-gen
  (gen/elements ["optimizer-result" :optimizer-result]))

(defn- in-flight-state
  [{:keys [run-id scenario-id request]} draft active-loaded-id previous-run]
  {:router {:path "/portfolio/optimize/draft"}
   :portfolio
   {:optimizer
    (cond-> {:draft draft
             :run-state {:status :running
                         :run-id run-id
                         :scenario-id scenario-id
                         :request-signature (run-identity/build-request-signature request)
                         :started-at-ms 100
                         :error nil}
             :optimization-progress {:run-id run-id :status :running :steps []}
             :last-successful-run previous-run}
      active-loaded-id (assoc :active-scenario {:loaded-id active-loaded-id}))}})

(def ^:private previous-run-gen
  (gen/elements [nil {:request-signature {:scenario-id "old"}
                      :result {:status :solved :old? true}
                      :computed-at-ms 1}]))

(def ^:private delivery-gen
  (gen/let [delivery (gen/frequency [[3 (gen/return :applies)]
                                     [1 (gen/return :other-run-id)]
                                     [1 (gen/return :other-active-scenario)]])
            run run-gen
            active-when-applies (gen/elements [nil :same-scenario])]
    (let [run* (if (= :other-active-scenario delivery)
                 (-> run
                     (assoc :scenario-id "scn_a")
                     (assoc-in [:request :scenario-id] "scn_a"))
                 run)]
      {:delivery delivery
       :run run*
       :message-id (if (= :other-run-id delivery) "run-9" (:run-id run*))
       :active-loaded-id (case delivery
                           :other-active-scenario "scn_other"
                           :other-run-id (:scenario-id run*)
                           (when (= :same-scenario active-when-applies)
                             (:scenario-id run*)))})))

(deftest solved-result-clears-dirty-draft-unless-message-is-stale-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [delivery run message-id active-loaded-id]} delivery-gen
                               draft draft-gen
                               previous-run previous-run-gen
                               message-type message-type-gen
                               payload solved-payload-gen]
                  (let [state (in-flight-state run draft active-loaded-id previous-run)
                        {state* :state commands :commands}
                        (workflow/handle-worker-message
                         {:state state
                          :message {:id message-id :type message-type :payload payload}
                          :computed-at-ms 900})
                        optimizer* (get-in state* [:portfolio :optimizer])]
                    (if (= :applies delivery)
                      (and (false? (get-in optimizer* [:draft :metadata :dirty?]))
                           (= (dissoc draft :metadata)
                              (dissoc (:draft optimizer*) :metadata))
                           (= :succeeded (get-in optimizer* [:run-state :status]))
                           (= payload (get-in optimizer* [:last-successful-run :result]))
                           (= (get-in state [:portfolio :optimizer :run-state :request-signature])
                              (get-in optimizer* [:last-successful-run :request-signature]))
                           (seq commands))
                      (and (= state state*) (= [] commands))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest applied-solved-result-is-completed-and-never-stale-for-any-readiness-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [run run-gen
                               draft draft-gen
                               message-type message-type-gen
                               payload solved-payload-gen
                               readiness-universe universe-gen
                               readiness-objective (gen/elements [:minimum-variance :max-sharpe])]
                  (let [state (in-flight-state run draft nil nil)
                        state* (:state (workflow/handle-worker-message
                                        {:state state
                                         :message {:id (:run-id run)
                                                   :type message-type
                                                   :payload payload}
                                         :computed-at-ms 900}))
                        optimizer* (get-in state* [:portfolio :optimizer])
                        ctx {:draft (:draft optimizer*)
                             :readiness {:request (request-for (:scenario-id run)
                                                               readiness-universe
                                                               readiness-objective)}
                             :run-state (:run-state optimizer*)
                             :running? false
                             :last-successful-run (:last-successful-run optimizer*)}]
                    (and (true? (boolean (run-identity/completed-run? ctx)))
                         (true? (boolean (run-identity/current-solved-run? ctx)))
                         (false? (boolean (run-identity/stale-run? ctx)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest unsolved-result-leaves-draft-dirtiness-and-last-run-untouched-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [run run-gen
                               draft draft-gen
                               previous-run previous-run-gen
                               message-type message-type-gen
                               status (gen/elements [:infeasible :failed :error])]
                  (let [state (in-flight-state run draft nil previous-run)
                        state* (:state (workflow/handle-worker-message
                                        {:state state
                                         :message {:id (:run-id run)
                                                   :type message-type
                                                   :payload {:status status}}
                                         :computed-at-ms 900}))
                        optimizer (get-in state [:portfolio :optimizer])
                        optimizer* (get-in state* [:portfolio :optimizer])]
                    (and (= (:draft optimizer) (:draft optimizer*))
                         (= (:last-successful-run optimizer) (:last-successful-run optimizer*))
                         (= status (get-in optimizer* [:run-state :status]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
