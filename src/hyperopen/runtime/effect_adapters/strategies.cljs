(ns hyperopen.runtime.effect-adapters.strategies
  "Runtime adapter for the Strategies section (HO-SPEC-015 v0.3):
  `[:effects/strategies-io op params]`. Milestone 2 ops read and write
  sleeves and imported documents through the shared IndexedDB boundary;
  Milestone 3 ops read the venue and journal runs; Milestone 4 ops hand
  orders to the executor, which signs and sends only through the shared
  delivery path and only past its refusal seam."
  (:require [nexus.registry :as nxr]
            [hyperopen.account.context :as account-context]
            [hyperopen.api.default.state :as api-state]
            [hyperopen.api.trading.delivery :as delivery]
            [hyperopen.platform :as platform]
            [hyperopen.platform.locks :as locks]
            [hyperopen.strategies.domain.live-cycle :as live-cycle]
            [hyperopen.strategies.infrastructure.execution-gate :as gate]
            [hyperopen.strategies.infrastructure.executor :as executor]
            [hyperopen.strategies.infrastructure.journal :as journal]
            [hyperopen.strategies.infrastructure.persistence :as persistence]
            [hyperopen.strategies.infrastructure.reads :as reads]
            [hyperopen.strategies.infrastructure.replay :as replay]))

(defn- error-text [e]
  (cond (instance? js/Error e) (.-message e) (some? e) (str e) :else "unknown error"))

(defn- load-persisted! [store]
  (-> (persistence/load-all!)
      (.then (fn [loaded]
               (nxr/dispatch store nil [[:actions/strategies-apply-persisted loaded]])))
      (.catch (fn [e]
                (nxr/dispatch store nil [[:actions/strategies-apply-persisted-error (error-text e)]])))))

(defn- persist-sleeves! [store params]
  (-> (persistence/persist-sleeves! (:sleeves params) (platform/now-ms))
      (.catch (fn [e]
                (swap! store assoc-in [:strategies :ui :load-error]
                       (str "Could not save sleeves: " (error-text e)))))))

(defn- persist-documents! [store params]
  (-> (persistence/persist-documents! (:documents params) (platform/now-ms))
      (.catch (fn [e]
                (swap! store assoc-in [:strategies :ui :load-error]
                       (str "Could not save strategy documents: " (error-text e)))))))

(defn- read-step! [store params]
  (let [{:keys [sleeve-id step-id]} params]
    (locks/with-exclusive-lock!
      (str "strategies:" sleeve-id)
      (fn []
        (-> (reads/read-step! params)
            (.then (fn [result]
                     (nxr/dispatch store nil
                                   [[:actions/strategies-apply-read sleeve-id step-id
                                     (assoc result :cycle-start-ms (:cycle-start-ms params))]])))
            (.catch (fn [e]
                      (nxr/dispatch store nil
                                    [[:actions/strategies-read-failed sleeve-id step-id (error-text e)]]))))))))

(defn- with-sleeve-lock [sleeve-id f]
  (locks/with-exclusive-lock! (str "strategies:" sleeve-id) f))

(defn- commit-run!
  "Commit `run` journal-first, under the sleeve lock and reconciled against
  the journal's own copy, so a tab working from a stale projection can never
  revive an ended run, move it backwards or drop the flatten latch; a refused
  commit replaces the tab's copy with the journal's. A flatten request is
  first written as its own row without the lock, so a send already past its
  first guard sees it before HTTP."
  [store {:keys [run step-id press?]}]
  (-> (if (and (live-cycle/flatten-latched? run) (live-cycle/live-run? run))
        (journal/commit-flatten-request! (:id run) (:flatten-requested-at-ms run))
        (js/Promise.resolve nil))
      (.then (fn [_]
               (with-sleeve-lock (:sleeve-id run)
                 (fn []
                   (-> (journal/load-run! (:id run))
                       (.then (fn [journaled]
                                (let [{:keys [refused] reconciled :run} (live-cycle/reconcile-commit (:run journaled) run (platform/now-ms) (true? press?))]
                                  (if refused
                                    (nxr/dispatch store nil
                                                  [[:actions/strategies-run-committed
                                                    (assoc (:run journaled) :runner-note (str "This tab was behind the journal (" (name refused) "); showing the journal's run."))]])
                                    (-> (journal/commit-run! reconciled step-id (platform/now-ms))
                                        (.then (fn [_] (nxr/dispatch store nil [[:actions/strategies-run-committed reconciled]])))))))))))))
      (.catch (fn [e]
                (nxr/dispatch store nil
                              [[:actions/strategies-commit-failed (:sleeve-id run) (error-text e)]])))))

(defn- commit-runs! [store {:keys [sleeve-id runs]}]
  (-> (journal/commit-runs! runs (platform/now-ms))
      (.then (fn [committed]
               (nxr/dispatch store nil [[:actions/strategies-runs-committed sleeve-id committed]])))
      (.catch (fn [e]
                (nxr/dispatch store nil
                              [[:actions/strategies-replay-failed sleeve-id (error-text e)]])))))

(defn- replay! [store params]
  (let [sleeve-id (:sleeve-id params)]
    (-> (replay/run-replay! store params)
        (.then (fn [result]
                 (nxr/dispatch store nil [[:actions/strategies-apply-replay sleeve-id result]])))
        (.catch (fn [e]
                  (nxr/dispatch store nil
                                [[:actions/strategies-replay-failed sleeve-id (error-text e)]]))))))

(defn live-inputs
  "What the executor's refusal seam reads, before any read and again before HTTP."
  [state]
  {:execution-enabled? (gate/enabled?)
   :read-only? (boolean (account-context/mutations-blocked-message state))
   :agent-ready? (= :ready (get-in state [:wallet :agent :status]))
   :owner-address (account-context/owner-address state)
   :subaccounts (keep :sub-account-user (get-in state [:account-context :subaccounts :rows]))})

(defn executor-deps [store]
  {:post-info! api-state/post-info!
   :send! (fn [action opts]
            (delivery/sign-and-post-with-delivery! store (account-context/owner-address @store) action opts))
   :live! (fn [] (live-inputs @store))
   :commit-attempt! journal/commit-attempt!
   :now-ms! platform/now-ms})

(defn- guarded-entry!
  "Under the sleeve lock the run is re-read from the journal before anything
  is sent, so a second tab, a stale tick or a flatten in flight cannot send a
  child twice."
  [store {:keys [run-id intents] :as params}]
  (let [before-send! (fn [] (-> (journal/load-run! run-id)
                                (.then executor/entry-send-guard)))]
    (-> (journal/load-run! run-id)
        (.then (fn [journaled]
                 (if-let [refused (executor/entry-guard journaled intents)]
                   {:delivery :not-sent :refused refused :outcomes []}
                   (executor/execute-entry! (executor-deps store) (assoc params :before-send-guard! before-send!))))))))

(defn- guarded-exit!
  "The closing pass works from the journal's copy of the run, never from the
  tab's projection, and its attempt index is at least the number of exit
  attempts the journal has committed, so no cloid is reused."
  [store {:keys [run-id] :as params}]
  (-> (journal/load-run! run-id)
      (.then (fn [{:keys [run attempt-counts] :as journaled}]
               (if-let [refused (executor/exit-guard journaled)]
                 {:refused refused :intents [] :outcomes []}
                 (executor/execute-exit! (executor-deps store)
                                         (assoc params :run (update run :exit-attempt #(max (or % 0) (get attempt-counts :exit 0))))))))))

(defn- guarded-flatten!
  "A flatten pass works from the journal's copy of the run, only while the
  journal holds the request, with cloids indexed by the number of flatten
  attempts the journal has committed."
  [store {:keys [run-id] :as params}]
  (-> (journal/load-run! run-id)
      (.then (fn [{:keys [run attempt-counts] :as journaled}]
               (if-let [refused (executor/flatten-guard journaled)]
                 {:refused refused :intents [] :outcomes []}
                 (executor/flatten! (executor-deps store)
                                    (assoc params :run run :cloid-index (get attempt-counts :flatten 0))))))))

(defn- execute-entry! [store {:keys [sleeve-id kind] :as params}]
  (with-sleeve-lock sleeve-id
    (fn []
      (-> (guarded-entry! store params)
          (.then (fn [result]
                   (nxr/dispatch store nil [[:actions/strategies-placement-applied sleeve-id kind result]])))
          (.catch (fn [e]
                    (nxr/dispatch store nil [[:actions/strategies-execution-failed sleeve-id (error-text e)]])))))))

(defn- execute-exit! [store {:keys [sleeve-id] :as params}]
  (with-sleeve-lock sleeve-id
    (fn []
      (-> (guarded-exit! store params)
          (.then (fn [result]
                   (nxr/dispatch store nil [[:actions/strategies-exit-pass-applied sleeve-id result]])))
          (.catch (fn [e]
                    (nxr/dispatch store nil [[:actions/strategies-execution-failed sleeve-id (error-text e)]])))))))

(defn- read-fills! [store {:keys [sleeve-id] :as params}]
  (-> (executor/read-fills! (executor-deps store) params)
      (.then (fn [fills]
               (nxr/dispatch store nil [[:actions/strategies-fills-read sleeve-id fills]])))
      (.catch (fn [e]
                (nxr/dispatch store nil [[:actions/strategies-execution-failed sleeve-id (error-text e)]])))))

(defn- flatten! [store {:keys [sleeve-id] :as params}]
  (with-sleeve-lock sleeve-id
    (fn []
      (-> (guarded-flatten! store params)
          (.then (fn [result]
                   (nxr/dispatch store nil [[:actions/strategies-flattened sleeve-id result]])))
          (.catch (fn [e]
                    (nxr/dispatch store nil [[:actions/strategies-execution-failed sleeve-id (error-text e)]])))))))

(defn- read-file-text!
  [file on-text]
  (let [reader (js/FileReader.)]
    (set! (.-onload reader) (fn [_] (on-text (.-result reader))))
    (set! (.-onerror reader) (fn [_] (on-text nil)))
    (.readAsText reader file)))

(defn- pick-document-file!
  [store]
  (when (exists? js/document)
    (let [input (.createElement js/document "input")]
      (set! (.-type input) "file")
      (set! (.-accept input) ".edn,text/plain,application/edn")
      (set! (.-onchange input)
            (fn [_]
              (when-let [file (some-> input .-files (aget 0))]
                (read-file-text! file
                                 (fn [text]
                                   (nxr/dispatch store nil [[:actions/strategies-document-picked text]]))))))
      (.click input)))
  (js/Promise.resolve nil))

(defn- download-text!
  [{:keys [filename text mime]}]
  (when (and (exists? js/document) (exists? js/URL))
    (let [blob (js/Blob. #js [text] #js {:type (or mime "text/plain;charset=utf-8")})
          url (.createObjectURL js/URL blob)
          link (.createElement js/document "a")]
      (set! (.-href link) url)
      (set! (.-download link) filename)
      (.appendChild (.-body js/document) link)
      (.click link)
      (.removeChild (.-body js/document) link)
      (.revokeObjectURL js/URL url)))
  (js/Promise.resolve nil))

(defn strategies-io
  "Effect `[:effects/strategies-io op params]`. Ops: :load-persisted {},
  :persist-sleeves {:sleeves {id sleeve}}, :persist-documents
  {:documents {[id version] document}}, :read-step, :commit-run, :commit-runs,
  :replay (run journal and read/replay ops), :execute-entry, :execute-exit,
  :read-fills, :flatten (executor ops), :download-text {:filename :text
  :mime} (a browser download of text built in the action),
  :pick-document-file {} (a file picker whose text comes back through
  `:actions/strategies-document-picked`)."
  [_ctx store op params]
  (case op
    :load-persisted (load-persisted! store)
    :persist-sleeves (persist-sleeves! store params)
    :persist-documents (persist-documents! store params)
    :read-step (read-step! store params)
    :commit-run (commit-run! store params)
    :commit-runs (commit-runs! store params)
    :replay (replay! store params)
    :execute-entry (execute-entry! store params)
    :execute-exit (execute-exit! store params)
    :read-fills (read-fills! store params)
    :flatten (flatten! store params)
    :download-text (download-text! params)
    :pick-document-file (pick-document-file! store)
    (js/Promise.resolve nil)))
