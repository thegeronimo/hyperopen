(ns hyperopen.strategies.contracts-test
  (:require [cljs.spec.alpha :as s]
            [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.validate :as validate]
            [hyperopen.strategies.registry :as registry]))

(deftest shipped-documents-conform-and-validate-test
  (doseq [document (registry/shipped-documents)]
    (testing (str (:id document))
      (is (s/valid? ::contracts/document document))
      (is (nil? (validate/validate-document document))))))

(deftest registry-lookups-test
  (let [v1 {:id :x :version 1}
        v2 {:id :x :version 2}
        other {:id :y :version 1}
        documents [v1 v2 other]]
    (is (= v2 (registry/document-by-id documents :x)))
    (is (nil? (registry/document-by-id documents :missing)))
    (is (= {[:x 1] v1 [:x 2] v2 [:y 1] other} (registry/registry-index documents)))))

(deftest run-state-ordering-test
  (is (contracts/run-state-after? :holding :entering))
  (is (contracts/run-state-after? :reconciled :scheduled))
  (is (not (contracts/run-state-after? :entering :holding)))
  (is (not (contracts/run-state-after? :holding :holding))))

(deftest terminal-run-state-test
  (is (contracts/terminal-run-state? :reconciled))
  (is (contracts/terminal-run-state? :skipped))
  (is (contracts/terminal-run-state? :aborted))
  (is (not (contracts/terminal-run-state? :holding)))
  (is (not (contracts/terminal-run-state? :flat))))

(deftest sleeve-gross-usd-test
  (is (= 2000 (contracts/sleeve-gross-usd {:allocated-usd 1000 :parameters {:leverage 2}} nil)))
  (is (= 3000 (contracts/sleeve-gross-usd {:allocated-usd 1000 :parameters {:leverage 2}} 1500)))
  (is (= 1000 (contracts/sleeve-gross-usd {:allocated-usd 1000 :parameters {}} nil)))
  (is (= 0 (contracts/sleeve-gross-usd {:parameters {:leverage 3}} nil))))
