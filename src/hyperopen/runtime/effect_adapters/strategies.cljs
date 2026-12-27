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
            [hyperopen.strategies.actions :as actions]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.attempts :as attempts]
            [hyperopen.strategies.domain.live-cycle :as live-cycle]
            [hyperopen.strategies.domain.run-commits :as run-commits]
            [hyperopen.strategies.domain.settings :as settings]
            [hyperopen.strategies.domain.settlement :as settlement]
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

(defn- with-settings-lock [f]
  (locks/with-exclusive-lock! "strategies:settings" f))

(defn- show-stored!
  "Put the stored sleeves `ids` and their runs back into the tab."
  [store ids]
  (-> (persistence/load-all!)
      (.then (fn [{:keys [sleeves runs]}]
               (let [ids (set ids)
                     theirs (into {} (filter #(contains? ids (:sleeve-id (val %)))) runs)]
                 (swap! store #(-> %
                                   (update-in contracts/sleeves-path merge (select-keys sleeves ids))
                                   (update-in contracts/runs-path merge theirs))))))
      (.catch (fn [_] nil))))

(defn- persist-sleeves!
  "Store what a tab changed. A sleeve that could not be removed is shown
  again, so that this tab too closes the positions of its open run."
  [store {:keys [removed] :as changes}]
  (-> (with-settings-lock #(persistence/persist-changes! changes (platform/now-ms)))
      (.catch (fn [e]
                (swap! store assoc-in [:strategies :ui :load-error]
                       (str "Could not save sleeves: " (error-text e)))
                (when (seq removed) (show-stored! store removed))))))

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
  "Commit `run` journal-first, under the sleeve lock and settled against
  everything the journal holds about it, so a tab working from a stale
  projection can never revive an ended run, move it backwards, drop the
  flatten latch or decide without knowing about an attempt; a refused commit
  replaces the tab's copy with the journal's. A flatten request is first
  written as its own row without the lock, so a send already past its first
  guard sees it before HTTP."
  [store {:keys [run step-id] :as params}]
  (-> (if (and (live-cycle/flatten-latched? run) (live-cycle/live-run? run))
        (journal/commit-flatten-request! (:id run) (:flatten-requested-at-ms run))
        (js/Promise.resolve nil))
      (.then (fn [_]
               (with-sleeve-lock (:sleeve-id run)
                 (fn []
                   (-> (journal/load-run! (:id run))
                       (.then (fn [journaled]
                                (let [{:keys [refused] settled :run} (run-commits/settle journaled run (platform/now-ms) params)]
                                  (if refused
                                    (nxr/dispatch store nil
                                                  [[:actions/strategies-run-committed
                                                    (assoc settled :runner-note (str "This tab was behind the journal (" (name refused) "); showing the journal's run."))]])
                                    (-> (journal/commit-run! settled step-id (platform/now-ms))
                                        (.then (fn [_] (nxr/dispatch store nil [[:actions/strategies-run-committed settled]])))))))))))))
      (.catch (fn [e]
                (nxr/dispatch store nil
                              [[:actions/strategies-commit-failed (:sleeve-id run) (error-text e)]])))))

(defn- commit-approval!
  "Store the user's approval, unless this build or browser places no orders or
  another tab has moved the strategy to another account. The lock lets this
  tab's own settings writes finish first."
  [store {:keys [run] :as params}]
  (-> (with-settings-lock #(persistence/load-sleeve! (:sleeve-id run)))
      (.then (fn [stored]
               (if-let [refused (if (gate/enabled?) (settings/approval-refusal stored run) :entry/not-approved)]
                 (nxr/dispatch store nil [[:actions/strategies-placement-applied (:sleeve-id run) :entry
                                           {:delivery :not-sent :refused refused :outcomes []}]])
                 (commit-run! store params))))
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

(defn- now-ms
  "The instant the Strategies actions act at."
  [store]
  (actions/now-ms @store (platform/now-ms)))

(defn- on-run-account
  "`params` with the account the journal's run was approved on. A run stored
  without one keeps the account the action named."
  [params run]
  (cond-> params (:account run) (assoc :account (:account run))))

(defn- with-known-orders
  "`journaled` whose run also names the orders only its attempts tell of."
  [journaled]
  (cond-> journaled
    (:run journaled) (update :run attempts/with-attempts journaled)))

(defn- refused-by-journal
  "The result of a send the journal refused. When the tab is behind the
  journal it also carries what the journal holds, for the tab to show."
  [refused journaled]
  (cond-> {:delivery :not-sent :refused refused :intents [] :outcomes []}
    (contains? #{:run/stale :run/already-sent} refused) (assoc :journaled (with-known-orders journaled))))

(defn- load-for-entry!
  "Promise of what the journal holds about the run. When the orders open
  positions the settings are under `:sleeves`: as they are stored, and as this
  tab has them, for a change that is not stored yet."
  [store {:keys [sleeve-id run-id kind]}]
  (-> (js/Promise.all #js [(journal/load-run! run-id)
                           (when (= :entry kind) (persistence/load-sleeve! sleeve-id))])
      (.then (fn [loaded]
               (cond-> (aget loaded 0)
                 (= :entry kind) (assoc :sleeves [(aget loaded 1)
                                                  (get-in @store (conj contracts/sleeves-path sleeve-id))]))))))

(defn- guarded-entry!
  "Under the sleeve lock the run is re-read from the journal before anything
  is sent, so a second tab, a stale tick or a flatten in flight cannot send a
  child twice, and once more right before HTTP, so that nothing leaves after
  its window. The settings are re-read as well, so that a pause in any tab
  stops the entry."
  [store {:keys [kind intents] :as params}]
  (let [before-send! (fn [] (-> (load-for-entry! store params)
                                (.then #(executor/entry-send-guard % kind intents (now-ms store)))))]
    (-> (load-for-entry! store params)
        (.then (fn [journaled]
                 (if-let [refused (executor/entry-guard journaled kind intents (now-ms store))]
                   (refused-by-journal refused journaled)
                   (executor/execute-entry! (executor-deps store)
                                            (-> params
                                                (on-run-account (:run journaled))
                                                (assoc :before-send-guard! before-send!)))))))))

(defn- next-attempt-index
  "An index no stored attempt of `kind` has used; one that cannot be read
  counts as well."
  [{:keys [attempt-counts unreadable-attempts]} kind]
  (+ (get attempt-counts kind 0) (or unreadable-attempts 0)))

(defn- store-closes!
  "Add what a closing pass sent to the journal's `run` while the pass still
  holds the lock, so that the pass of another tab counts it. The revision
  stays, the tab's own commit of the pass follows."
  [run {:keys [intents outcomes] :as result} at-ms]
  (if (seq outcomes)
    (-> (journal/commit-runs! [(live-cycle/record-closes run intents outcomes at-ms)] at-ms)
        (.then (fn [_] result) (fn [_] result)))
    result))

(defn- settled-run!
  "Promise of the journal's `run` once it is certain what every order did that
  was sent without an answer. That is stored at once, for every tab."
  [store {:keys [account dex]} {:keys [run unsettled]}]
  (if (empty? unsettled)
    (js/Promise.resolve run)
    (-> (executor/read-settled! (executor-deps store) {:address (:address account) :dex dex :unsettled unsettled})
        (.then (fn [records] (journal/commit-runs! [(settlement/with-answers run records)] (now-ms store))))
        (.then first))))

(defn- closing-pass!
  [store params {:keys [run] :as journaled}]
  (-> (executor/execute-exit! (executor-deps store)
                              (assoc params :run (update run :exit-attempt #(max (or % 0) (next-attempt-index journaled :exit)))))
      (.then #(store-closes! run % (now-ms store)))
      (.then #(assoc % :known-orders (vec (vals (:orders run)))))))

(defn- guarded-exit!
  "The closing pass works from the journal's copy of the run, never from the
  tab's projection, and its attempt index is at least the number of exit
  attempts the journal has committed, so no cloid is reused. It waits until
  no earlier order can be carried out any more and counts what these did, so
  that it closes neither more nor less than the run holds. Nothing is closed
  when the exchange can no longer tell what they did."
  [store {:keys [run-id] :as params}]
  (-> (journal/load-run! run-id)
      (.then with-known-orders)
      (.then (fn [{:keys [run unsettled] :as journaled}]
               (let [refused (executor/exit-guard journaled)
                     params (on-run-account params run)]
                 (cond
                   refused (refused-by-journal refused journaled)
                   (settlement/under-way? unsettled (platform/now-ms)) (refused-by-journal :run/awaiting-answers journaled)
                   :else (-> (settled-run! store params journaled)
                             (.then #(closing-pass! store params (assoc journaled :run %)))
                             (.catch (fn [e]
                                       (if (executor/fills-lost? e)
                                         (refused-by-journal :run/fills-lost journaled)
                                         (throw e)))))))))))

(defn- guarded-flatten!
  "A flatten pass works from the journal's copy of the run, only while the
  journal holds the request, with cloids indexed by the number of flatten
  attempts the journal has committed. The result says whether an entry order
  could still be carried out after the pass had looked."
  [store {:keys [run-id] :as params}]
  (-> (journal/load-run! run-id)
      (.then with-known-orders)
      (.then (fn [{:keys [run unsettled] :as journaled}]
               (if-let [refused (executor/flatten-guard journaled)]
                 {:refused refused :intents [] :outcomes []}
                 (let [entry-under-way? (settlement/entry-under-way? unsettled (platform/now-ms))]
                   (-> (executor/flatten! (executor-deps store)
                                          (-> params
                                              (on-run-account run)
                                              (assoc :run run :cloid-index (next-attempt-index journaled :flatten))))
                       (.then #(assoc % :entry-under-way? entry-under-way?)))))))))

(defn- result-action
  "What the `result` of a send means for the tab: `applied`, or for a tab
  that was behind the journal's run, which names the orders already tried."
  [{{:keys [run unanswered]} :journaled} applied]
  (if run
    [:actions/strategies-run-committed
     (cond-> run
       (seq unanswered) (assoc :runner-note "The answer to some orders is not known. They are not sent again."))]
    applied))

(defn- execute-entry! [store {:keys [sleeve-id kind] :as params}]
  (with-sleeve-lock sleeve-id
    (fn []
      (-> (guarded-entry! store params)
          (.then (fn [result]
                   (nxr/dispatch store nil [(result-action result [:actions/strategies-placement-applied sleeve-id kind result])])))
          (.catch (fn [e]
                    (nxr/dispatch store nil [[:actions/strategies-execution-failed sleeve-id (error-text e)]])))))))

(defn- execute-exit! [store {:keys [sleeve-id] :as params}]
  (with-sleeve-lock sleeve-id
    (fn []
      (-> (guarded-exit! store params)
          (.then (fn [result]
                   (nxr/dispatch store nil [(result-action result [:actions/strategies-exit-pass-applied sleeve-id result])])))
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

(defn- begun-now
  "A closing pass is judged by when it was due, so that one the computer slept
  through closes nothing by itself, also when it had not read anything yet."
  [params]
  (assoc params :began-at-ms (platform/now-ms)))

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
  :persist-sleeves (what a tab changed, see `settings/changes`), :persist-documents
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
    :commit-run (if (:approval? params) (commit-approval! store params) (commit-run! store params))
    :commit-runs (commit-runs! store params)
    :replay (replay! store params)
    :execute-entry (execute-entry! store params)
    :execute-exit (execute-exit! store (begun-now params))
    :read-fills (read-fills! store params)
    :flatten (flatten! store (begun-now params))
    :download-text (download-text! params)
    :pick-document-file (pick-document-file! store)
    (js/Promise.resolve nil)))
