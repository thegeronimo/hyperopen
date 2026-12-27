(ns hyperopen.portfolio.optimizer.infrastructure.market-list-retry-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.api.projections :as api-projections]
            [hyperopen.portfolio.optimizer.infrastructure.draft-autosave :as draft-autosave]))

(def ^:private new-scenario "/portfolio/optimize/new")

(def ^:private full-list-request
  [[:effects/fetch-asset-selector-markets {:phase :full}]])

(defn- open!
  "Opens `path` with the optimizer's watchers. `before-entry` happens to the
   state before that, `before-watchers` between the two. Notes what is dispatched
   and the repeats that are scheduled, as `[surface failures ask-again!]`."
  ([path] (open! path {}))
  ([path {:keys [before-entry before-watchers]
          :or {before-entry identity
               before-watchers identity}}]
   (let [entered (before-entry {:router {:path path}})
         page {:store (atom (before-watchers entered))
               :dispatched (atom [])
               :repeats (atom [])}]
     (draft-autosave/install-optimizer-draft-watchers!
      {:store (:store page)
       :baseline-state entered
       :route-baseline-state entered
       :dispatch! (fn [_store _event effects] (swap! (:dispatched page) conj effects))
       :schedule-retry! (fn [& repeat] (swap! (:repeats page) conj (vec repeat)))})
     page)))

(defn- asked
  [state]
  (api-projections/begin-asset-selector-load state :full))

(defn- failed
  [state]
  (api-projections/apply-asset-selector-error state (js/Error. "HTTP 429")))

(defn- ask!
  "Asks for the list, as the page does, and has it answered by `answer`."
  [{:keys [store]} answer]
  (swap! store asked)
  (swap! store answer))

(defn- loaded
  [state]
  (api-projections/apply-asset-selector-success state :full {:markets [] :market-by-key {}}))

(defn- waits
  [{:keys [repeats]}]
  (mapv #(subvec % 0 2) @repeats))

(defn- run-last-repeat!
  [{:keys [repeats dispatched]}]
  (reset! dispatched [])
  ((peek (peek @repeats)))
  @dispatched)

(deftest a-failed-market-list-is-asked-for-again-until-it-is-there-test
  (doseq [path [new-scenario "/portfolio/optimize/scn_1"]]
    (testing path
      (let [{:keys [store] :as page} (open! path)]
        (swap! store asked)
        (is (= [] (waits page)))
        (swap! store failed)
        (swap! store assoc :unrelated 1)
        (is (= [[:market-list 1]] (waits page)))
        (is (= [full-list-request] (run-last-repeat! page)))
        (ask! page failed)
        (is (= [[:market-list 1] [:market-list 2]] (waits page)))
        (swap! store asked)
        (is (= [] (run-last-repeat! page)) "it is being asked for already")
        (swap! store loaded)
        (is (= [] (run-last-repeat! page)))
        (ask! page failed)
        (is (= 2 (count (waits page))) "a list that is there stays")))))

(deftest a-list-that-failed-before-the-watchers-came-is-asked-for-again-test
  (let [fails (comp failed asked)]
    (doseq [[label expected before] [["on this page" [[:market-list 1]] {:before-watchers fails}]
                                     ["on an earlier page" [[:market-list 1]] {:before-entry fails}]
                                     ["on both" [[:market-list 1]] {:before-entry fails
                                                                    :before-watchers fails}]
                                     ["and is being asked for" [] {:before-entry fails
                                                                   :before-watchers asked}]
                                     ["and came later" [] {:before-entry fails
                                                           :before-watchers (comp loaded asked)}]]]
      (testing label
        (let [{:keys [store] :as page} (open! new-scenario before)]
          (swap! store assoc :unrelated 1)
          (is (= expected (waits page))))))))

(deftest other-pages-do-not-ask-for-the-market-list-again-test
  (let [page (open! "/trade")]
    (ask! page failed)
    (is (= [] (waits page))))
  (let [{:keys [store] :as page} (open! new-scenario)]
    (ask! page failed)
    (swap! store assoc-in [:router :path] "/trade")
    (is (= [] (run-last-repeat! page)))))
