(ns hyperopen.strategies.simulator
  "A Strategies runtime for tests: the real actions and the real effect adapter
  over a journal in memory and a venue that carries out what it is sent. Nothing
  leaves the process. Each tab has a state of its own; the journal, the locks,
  the clock and the venue are shared.

  Each order action is handled by the next step of `:answers`; the last step
  goes on for ever.

  :ok      carried out and answered
  :lost    carried out, no answer
  :closed  carried out, and the tab is closed before the answer
  :unsent  the tab is closed after the send was recorded, before it left"
  (:require [cljs.test :refer-macros [is]]
            [clojure.string :as str]
            [nexus.registry :as nxr]
            [hyperopen.api.default.state :as api-state]
            [hyperopen.api.trading.delivery :as delivery]
            [hyperopen.platform :as platform]
            [hyperopen.platform.indexed-db :as idb]
            [hyperopen.platform.locks :as locks]
            [hyperopen.runtime.collaborators.strategies :as collaborators]
            [hyperopen.runtime.effect-adapters.strategies :as adapter]
            [hyperopen.schema.contracts.assertions :as assertions]
            [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.defaults :as defaults]
            [hyperopen.strategies.domain.cycle :as cycle]
            [hyperopen.strategies.domain.live-cycle :as live-cycle]
            [hyperopen.strategies.fixtures :as fx]
            [hyperopen.strategies.infrastructure.execution-gate :as gate]
            [hyperopen.strategies.infrastructure.journal :as journal]
            [hyperopen.strategies.infrastructure.persistence :as persistence]
            [hyperopen.strategies.infrastructure.reads :as reads]))

(def owner "0x1111111111111111111111111111111111111111")
(def other-account "0x2222222222222222222222222222222222222222")
(def sleeve-id "sleeve-weekend-reversal-live")
(def ^:private first-asset-id 110000)

(def sleeve
  {:id sleeve-id :strategy-id :weekend-reversal :strategy-version 1
   :account {:address owner :kind :main :vault-address nil}
   :mode :live :armed? true :allocated-usd 5000 :parameters {} :created-at-ms 1})

(def anchor (- (:friday-16-00 fx/january) (* 4 86400000) (* 16 3600000)))
(def steps (into {} (map (juxt :id identity)) (cycle/timed-steps (:schedule fx/document) anchor)))
(def coins (vec (take 10 (:universe-coins fx/default-parameters))))

(def markets
  (into {} (map-indexed (fn [i coin] [coin {:coin coin :dex "xyz" :idx i :sz-decimals 3 :max-leverage 10
                                            :only-isolated? false :delisted? false}])) coins))

(defn- snapshot [f]
  (into {} (map-indexed (fn [i coin] [coin {:mid (f i) :last-trade-age-ms 1
                                            :ask-depth-within-bps 1e9 :bid-depth-within-bps 1e9}])) coins))

(def books (snapshot (fn [i] (* (+ 100 i) (if (even? i) 1.01 0.99)))))

(defn signal-taken-run
  "A live run of the January weekend with its signal table built."
  []
  (-> (cycle/new-run fx/document sleeve anchor :live)
      (as-> r (cycle/apply-step fx/document sleeve r (:reference steps)
                                {:markets markets :snapshots (snapshot (fn [i] (+ 100 i)))} (:friday-16-00 fx/january)))
      (as-> r (cycle/apply-step fx/document sleeve r (:signal steps)
                                {:markets markets :snapshots books} (:saturday-11-00 fx/january)))))

(def run-id (:id (signal-taken-run)))

(def ^:private action-fns
  (delay (into {} (map (fn [[k f]] [(keyword "actions" (name k)) f])) (collaborators/action-deps))))

(defn- clean [x] (js/Number (.toFixed x 6)))
(defn- as-stored [value] (js->clj (clj->js value) :keywordize-keys true))
(defn- coin-of [asset-id] (nth coins (- asset-id first-asset-id) nil))

(defn- tab-of [{:keys [tabs]} store]
  (first (filter #(identical? store (:store %)) @tabs)))

(defn- track! [{:keys [pending]} promise]
  (let [watched (.catch promise (fn [e] (is false (str "an effect rejected: " e " " (.-stack e)))))]
    (swap! pending conj watched)
    (.then watched (fn [_] (swap! pending disj watched)))))

(defn- run-effect! [tab [effect-id & args]]
  (let [store (:store tab)]
    (case effect-id
      :effects/save (swap! store assoc-in (first args) (second args))
      :effects/save-many (swap! store (fn [state] (reduce (fn [acc [path value]] (assoc-in acc path value)) state (first args))))
      :effects/strategies-io (track! tab (adapter/strategies-io nil store (first args) (second args)))
      (is false (str "unexpected effect " effect-id)))))

(defn- dispatch-now! [tab actions]
  (when-not @(:closed? tab)
    (doseq [[action-id & args] actions]
      (assertions/assert-action-args! action-id (vec args) {:phase :test})
      (let [effects (apply (get @action-fns action-id) @(:store tab) args)]
        (assertions/assert-emitted-effects! effects {:phase :test :action action-id})
        (doseq [effect effects] (run-effect! tab effect))))))

(defn settled!
  "Promise that resolves to `tab` once nothing it started is running, or once
  it is closed."
  [{:keys [pending closed] :as tab}]
  (if-let [open (seq @pending)]
    (-> (js/Promise.race #js [closed (js/Promise.all (into-array open))])
        (.then (fn [_] (settled! tab))))
    (js/Promise.resolve tab)))

(defn dispatch!
  "Run `actions` in `tab`; resolves to the tab once their effects are done."
  [tab & actions]
  (dispatch-now! tab actions)
  (settled! tab))

(defn close-tab! [{:keys [locks]} tab]
  (reset! (:closed? tab) true)
  (reset! (:pending tab) #{})
  (reset! locks {})
  ((:close! tab)))

(defn open-tab!
  "Promise of a tab that has loaded what is stored."
  [{:keys [tabs]}]
  (let [close! (atom nil)
        closed (js/Promise. (fn [resolve _] (reset! close! resolve)))
        tab {:store (atom {:wallet {:address owner :agent {:status :ready}}
                           :account-context {:subaccounts {:rows [{:name "Second" :sub-account-user other-account}]}}
                           :strategies (defaults/state)})
             :pending (atom #{}) :closed? (atom false) :closed closed :close! @close!}]
    (swap! tabs conj tab)
    (run-effect! tab [:effects/strategies-io :load-persisted {}])
    (settled! tab)))

(defn at! [{:keys [now]} at-ms] (reset! now at-ms))

(defn tick!
  "Move the clock to `at-ms` and let the tab's watcher tick once."
  [sim tab at-ms]
  (at! sim at-ms)
  (dispatch! tab [:actions/strategies-tick]))

(defn run-of
  "The run as the tab shows it."
  [tab]
  (get-in @(:store tab) [:strategies :runs run-id]))

(defn busy? [tab] (contains? (get-in @(:store tab) [:strategies :busy]) sleeve-id))

(defn stored-rows [{:keys [tables]} store-name] (vec (vals (get @tables store-name))))

(defn stored-run
  "The run as the journal holds it."
  [sim]
  (journal/journaled-run (stored-rows sim idb/strategies-journal-store) run-id))

(defn attempts [sim] (journal/attempt-counts (stored-rows sim idb/strategies-journal-store) run-id))

(defn positions
  "`{coin size}` the account holds at the venue."
  [{:keys [venue]} address]
  (into {} (remove (comp zero? val)) (get-in @venue [address :positions])))

(defn orders-sent
  "Every order the venue was sent: `{:address :coin :side :size :reduce-only?}`."
  [{:keys [posts]}]
  (into [] (mapcat :orders) (filter #(= "order" (:type %)) @posts)))

(defn- fill-order!
  [{:keys [venue next-id now fill]} address {:keys [a b p s r c]}]
  (let [coin (coin-of a)
        held (get-in @venue [address :positions coin] 0)
        sign (if b 1 -1)
        wanted (js/Number s)
        lots (* (js/Math.round (* 1000 wanted (@fill {:coin coin :buy? b :reduce-only? r :size wanted}))) 0.001)
        size (clean (if r (max 0 (min lots (- (* sign held)))) lots))
        oid (swap! next-id inc)]
    (if (pos? size)
      (do (swap! venue update address
                 #(-> %
                      (update-in [:positions coin] (fn [x] (clean (+ (or x 0) (* sign size)))))
                      (update :fills (fnil conj []) {:coin coin :px p :sz (str size) :side (if b "B" "A") :time @now
                                                     :closedPnl (if r "1" "0") :fee "0.1" :cloid c :oid oid})))
          {:filled {:oid oid :cloid c :totalSz (str size) :avgPx p}})
      {:error (if r "Reduce only order would increase position."
                  "Order could not immediately match against any resting orders.")})))

(defn- new-cloid!
  "An order that takes up the id of an earlier one could not be told from it."
  [{:keys [cloids]} {:keys [c]}]
  (is (not (contains? @cloids c)) (str "the client order id " c " was used before"))
  (swap! cloids conj c))

(defn- carry-out! [{:keys [venue] :as sim} address action]
  (case (:type action)
    "order" (mapv (fn [order]
                    (new-cloid! sim order)
                    (fill-order! sim address order))
                  (:orders action))
    "cancel" (let [oids (into #{} (map :o) (:cancels action))]
               (swap! venue update-in [address :open-orders] #(filterv (comp not oids :oid) %))
               (mapv (constantly "success") (:cancels action)))))

(defn- next-answer! [answers action]
  (if (= "order" (:type action))
    (let [[step & more] @answers]
      (when (seq more) (reset! answers (vec more)))
      step)
    :ok))

(defn- never [] (js/Promise. (fn [_ _])))

(defn hold-back-next-order!
  "The next order leaves and is still on its way when its tab is closed.
  Returns a function that lets the exchange carry it out."
  [{:keys [held-back]}]
  (reset! held-back (fn [] (is false "no order has left yet")))
  (fn [] (@held-back)))

(defn- deliver!
  [{:keys [next-id posts answers on-attempt held-back] :as sim} store owner-address action {:keys [vault-address expires-after on-send-attempt! before-send!]}]
  (let [nonce (swap! next-id inc)
        address (or vault-address owner-address)
        base {:nonce nonce :expires-after expires-after :attempt-recorded? true}]
    (-> (js/Promise.resolve nil)
        (.then (fn [_] (on-send-attempt! {:nonce nonce :expires-after expires-after})))
        (.then (fn [_] (@on-attempt)))
        (.then (fn [_] (if before-send! (before-send! {:nonce nonce}) true)))
        (.then (fn [ok]
                 (cond
                   (not (true? ok))
                   (merge base {:delivery :not-sent :phase :final-guard :error "false"})

                   (and @held-back (= "order" (:type action)))
                   (do (reset! held-back (fn [] (reset! held-back nil) (carry-out! sim address action)))
                       (close-tab! sim (tab-of sim store))
                       (never))

                   :else
                   (let [step (next-answer! answers action)
                         statuses (when-not (= :unsent step)
                                    (swap! posts conj {:address address :type (:type action)
                                                       :orders (mapv (fn [{:keys [a b s r]}]
                                                                       {:address address :coin (coin-of a) :side (if b :buy :sell)
                                                                        :size (js/Number s) :reduce-only? r})
                                                                     (:orders action))
                                                       :cancels (mapv :o (:cancels action))})
                                    (carry-out! sim address action))]
                     (case step
                       :ok (merge base {:delivery :response :http-status 200
                                        :body {:status "ok" :response {:type (:type action) :data {:statuses statuses}}}})
                       :lost (merge base {:delivery :unknown :error "No exchange response before the timeout"})
                       (:closed :unsent) (do (close-tab! sim (tab-of sim store)) (never)))))))
        (.catch (fn [e] (merge base {:delivery :not-sent :phase :send-attempt-record :attempt-recorded? false
                                     :error (str e)}))))))

(defn- fills-between [account {start-ms "startTime" end-ms "endTime"}]
  (filterv #(<= start-ms (:time %) end-ms) (:fills account)))

(defn- read-info [{:keys [venue account-reads answer-fills]} body]
  (let [account (get @venue (get body "user"))]
    (when (= "clearinghouseState" (get body "type")) (swap! account-reads conj (get body "user")))
    (js/Promise.resolve
     (case (get body "type")
       "perpDexs" [nil {:name "xyz"}]
       "clearinghouseState" {:assetPositions (into [] (comp (remove (comp zero? val))
                                                            (map (fn [[coin size]] {:position {:coin coin :szi (str size)}})))
                                                   (:positions account))}
       "frontendOpenOrders" (vec (:open-orders account))
       "userFillsByTime" (@answer-fills (fills-between account body))
       nil))))

(defn- locked! [{:keys [locks]} lock-name f]
  (let [run (.then (get @locks lock-name (js/Promise.resolve nil)) (fn [_] (f)))]
    (swap! locks assoc lock-name (.catch run (fn [_] nil)))
    run))

(defn seed!
  "Store `sleeve*` (and `run`, when given) as an earlier session left them."
  ([sim sleeve*] (seed! sim sleeve* nil))
  ([{:keys [now]} sleeve* run]
   (-> (persistence/persist-sleeves! {(:id sleeve*) sleeve*} @now)
       (.then (fn [_] (when run (journal/commit-run! run :seed @now)))))))

(defn put-row!
  "Write one raw journal row, as an older version or a damaged store has it."
  [{:keys [tables]} row]
  (swap! tables assoc-in [idb/strategies-journal-store (:record-id row)] (as-stored row)))

(defn- install! [{:keys [now tables gate-on? on-read] :as sim}]
  (let [table-of (fn [store-name] (get @tables store-name))
        rows (fn [store-name] (js/Promise.resolve (vec (vals (table-of store-name)))))
        put! (fn [store-name entries]
               (swap! tables update store-name (fnil into {}) (map (fn [[k v]] [k (as-stored v)])) entries)
               (js/Promise.resolve true))
        get-one (fn [store-name k] (js/Promise.resolve (get (table-of store-name) k)))
        delete! (fn [store-name k] (swap! tables update store-name dissoc k) (js/Promise.resolve true))
        read-books (fn [{:keys [coins*]}]
                     (@on-read)
                     (js/Promise.resolve {:markets (if coins* (select-keys markets coins*) markets)
                                          :snapshots (if coins* (select-keys books coins*) books)
                                          :provenance :live :read-at-ms @now}))]
    (set! platform/now-ms (fn [] @now))
    (set! (.-now js/Date) (fn [] @now))
    (set! idb/get-all-json-strict! (fn ([store-name] (rows store-name)) ([store-name _] (rows store-name))))
    (set! idb/put-many-committed! (fn ([store-name entries] (put! store-name entries)) ([store-name entries _] (put! store-name entries))))
    (set! idb/get-json! (fn ([store-name k] (get-one store-name k)) ([store-name k _] (get-one store-name k))))
    (set! idb/delete-key! (fn ([store-name k] (delete! store-name k)) ([store-name k _] (delete! store-name k))))
    (set! locks/with-exclusive-lock! (fn [lock-name f] (locked! sim lock-name f)))
    (set! reads/read-step! (fn ([params] (read-books {:coins* (:coins params)}))
                             ([_ params] (read-books {:coins* (:coins params)}))))
    (set! api-state/post-info! (fn [body & _] (read-info sim body)))
    (set! delivery/sign-and-post-with-delivery! (fn [store address action opts] (deliver! sim store address action opts)))
    (set! gate/enabled? (fn [] @gate-on?))
    (set! nxr/dispatch (fn [store _ actions] (dispatch-now! (tab-of sim store) actions)))))

(defn with-runtime
  "Run `(f sim)` (a promise) and put everything back when it settles. `opts`:
  `:positions` `{address {coin size}}` held before, `:open-orders`
  `{address [raw order]}`, `:answers`, `:gate-on?` (default true)."
  [{:keys [open-orders answers gate-on?] held :positions :or {answers [:ok] gate-on? true}} f]
  (let [originals [platform/now-ms (.-now js/Date) idb/get-all-json-strict! idb/put-many-committed! idb/get-json! idb/delete-key!
                   locks/with-exclusive-lock! reads/read-step! api-state/post-info! delivery/sign-and-post-with-delivery!
                   gate/enabled? nxr/dispatch]
        sim {:now (atom (:saturday-11-00 fx/january)) :tables (atom {}) :tabs (atom []) :locks (atom {})
             :venue (atom (into {} (map (fn [address] [address {:positions (get held address {})
                                                                :open-orders (get open-orders address [])}]))
                                [owner other-account]))
             :cloids (atom #{}) :posts (atom []) :account-reads (atom []) :answers (atom (vec answers)) :next-id (atom 100)
             :fill (atom (constantly 1)) :gate-on? (atom gate-on?) :on-read (atom (fn [] nil)) :on-attempt (atom (fn [] nil))
             :answer-fills (atom identity) :held-back (atom nil)}]
    (install! sim)
    (-> (js/Promise.resolve nil)
        (.then (fn [_] (f sim)))
        (.catch (fn [e] (is false (str "the scenario stopped: " e " " (some-> e .-stack)))))
        (.finally (fn []
                    (let [[now date-now get-all put! get-one delete! lock! read! post! send! enabled? dispatch] originals]
                      (set! platform/now-ms now)
                      (set! (.-now js/Date) date-now)
                      (set! idb/get-all-json-strict! get-all)
                      (set! idb/put-many-committed! put!)
                      (set! idb/get-json! get-one)
                      (set! idb/delete-key! delete!)
                      (set! locks/with-exclusive-lock! lock!)
                      (set! reads/read-step! read!)
                      (set! api-state/post-info! post!)
                      (set! delivery/sign-and-post-with-delivery! send!)
                      (set! gate/enabled? enabled?)
                      (set! nxr/dispatch dispatch)))))))

(defn update-sleeve!
  "Change the sleeve in the tab's state only."
  [tab f & args]
  (swap! (:store tab) update-in (conj [:strategies :sleeves] sleeve-id) #(apply f % args)))

(defn log-text
  "The run's step log as text, newest last."
  [run]
  (str/join " | " (map (fn [{:keys [step-id outcome note]}] (str (name step-id) " " (name outcome) " " note)) (:step-log run))))

(defn current-run [tab] (sleeves/current-run @(:store tab) sleeve-id))

(def minute-ms 60000)
(def saturday-12-00 (:saturday-12-00 fx/january))
(def sunday-20-00 (:sunday-20-00 fx/january))
(def sunday-20-30 (:sunday-20-30 fx/january))
(def window-end-ms (+ saturday-12-00 (* 10 minute-ms)))

(defn approved-tab!
  "A tab whose weekend basket has just been approved at noon on Saturday."
  [s]
  (-> (seed! s sleeve (signal-taken-run))
      (.then (fn [_] (open-tab! s)))
      (.then (fn [tab] (tick! s tab saturday-12-00)))
      (.then (fn [tab] (dispatch! tab [:actions/strategies-approve-entry sleeve-id])))))

(defn ticks!
  "Let the tab's timer fire at each of `instants`."
  [s tab instants]
  (reduce (fn [promise at-ms] (.then promise (fn [tab] (tick! s tab at-ms))))
          (js/Promise.resolve tab)
          instants))

(defn every-20s [from-ms n]
  (map #(+ from-ms 1000 (* 20000 %)) (range n)))

(defn sunday-exit!
  "Close the weekend: the exit begins, sends and reads until the run is flat,
  then the result is read."
  [s tab]
  (ticks! s tab (concat (every-20s sunday-20-00 4) (every-20s sunday-20-30 2))))

(defn entered-tab!
  "A tab whose approved basket has filled and is held."
  [s]
  (-> (approved-tab! s)
      (.then (fn [tab] (tick! s tab (+ saturday-12-00 1000))))
      (.then (fn [tab] (tick! s tab (+ window-end-ms 1000))))
      (.then (fn [tab] (tick! s tab (+ window-end-ms 21000))))))

(def five-minutes-ms (* 5 minute-ms))

(defn approved-run
  "An approved run whose orders on the `late-side` are due five minutes after
  the others."
  [late-side]
  (-> (live-cycle/begin-entry fx/document sleeve (signal-taken-run) (:entry steps) saturday-12-00)
      (update-in [:intents :entry] (partial mapv #(cond-> % (= late-side (:side %)) (update :scheduled-at-ms + five-minutes-ms))))
      (live-cycle/approve-entry saturday-12-00 (:account sleeve))))

(defn tab-with-late-orders!
  [s late-side]
  (-> (seed! s sleeve (approved-run late-side))
      (.then (fn [_] (open-tab! s)))))

(defn statuses
  "`{status count}` of the orders of `kind`, else of the entry orders, that the
  tab knows about."
  ([tab] (statuses tab :entry))
  ([tab kind]
   (frequencies (map :status (filter #(= kind (:kind %)) (vals (:orders (run-of tab))))))))

(defn sent
  "`{[side reduce-only?] count}` of the orders the exchange was sent."
  [s]
  (frequencies (map (juxt :side :reduce-only?) (orders-sent s))))

(defn damage-attempts!
  "Make the stored send attempts unreadable."
  [{:keys [tables]}]
  (swap! tables update idb/strategies-journal-store
         (fn [rows]
           (into {} (map (fn [[k row]] [k (cond-> row (str/includes? k "/attempt/") (assoc :edn "{"))])) rows))))
