(ns hyperopen.views.account-info.tabs.balances.location-filter-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-info.tabs.balances.location-filter :as location-filter]))

(def ^:private message-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap (fn [chars] (str "msg-" (apply str chars)))
                         (gen/vector gen/char-alphanumeric 1 12))]))

(def ^:private note-case-gen
  (gen/let [surface (gen/elements [:desktop :mobile :any])
            visible? gen/boolean
            status-line message-gen
            blocked-message message-gen
            checking? gen/boolean
            retry? gen/boolean]
    {:surface surface
     :visible? visible?
     :data {:status-line status-line
            :blocked-message blocked-message
            :checking? checking?
            :retry? retry?}}))

(defn- render-note
  [{:keys [surface visible? data]}]
  (location-filter/hyperevm-note surface visible? data))

(defn- note-has-something-to-say?
  [{:keys [visible? data]}]
  (boolean (and visible?
                (or (:status-line data) (:blocked-message data)))))

(defn- container-displayed?
  [surface classes]
  (if (= :desktop surface)
    (contains? classes "lg:block")
    (not (contains? classes "hidden"))))

(defn- displayed-node?
  [node]
  (not (contains? (hiccup/node-class-set node) "hidden")))

(defn- displayed-texts
  [node]
  (cond
    (string? node) [node]
    (and (vector? node) (displayed-node? node)) (mapcat displayed-texts (hiccup/node-children node))
    (seq? node) (mapcat displayed-texts node)
    :else []))

(defn- expected-displayed-texts
  [{:keys [visible? data]}]
  (if-not visible?
    []
    (let [{:keys [status-line blocked-message retry?]} data]
      (cond-> []
        status-line (conj status-line)
        (and status-line retry?) (conj "Retry")
        blocked-message (conj blocked-message)))))

(deftest hyperevm-note-is-displayed-only-when-it-has-something-to-say-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [case note-case-gen]
                  (let [classes (hiccup/node-class-set (render-note case))]
                    (= (note-has-something-to-say? case)
                       (container-displayed? (:surface case) classes)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest hyperevm-note-shows-only-supplied-messages-and-no-static-copy-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [case note-case-gen]
                  (let [node (render-note case)
                        supplied (set (remove nil? [(get-in case [:data :status-line])
                                                    (get-in case [:data :blocked-message])]))]
                    (and (= (expected-displayed-texts case)
                            (vec (remove empty? (mapcat displayed-texts (hiccup/node-children node)))))
                         (every? #(or (empty? %) (= "Retry" %) (contains? supplied %))
                                 (hiccup/collect-strings node))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
