(ns hyperopen.vaults.screener.saved-views-surfaces-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.vaults.application.saved-views-vm :as saved-views-vm]
            [hyperopen.vaults.screener.model :as model]
            [hyperopen.vaults.screener.view-commands :as view-commands]
            [hyperopen.views.vaults.list-view.saved-views :as saved-views-view]
            [hyperopen.views.vaults.screener-view.results :as results-view]))

(def address-pool
  ["0xa" "0xb" "0xc" "0xd"])

(def now-ms
  1800000000000)

(def ten-minutes-ms
  (* 10 60 1000))

(defn- count-phrase
  [n]
  (str n (if (= 1 n) " vault" " vaults") " couldn't be loaded"))

(def gen-view
  (gen/let [membership (gen/elements [:fixed :update])
            min-history (gen/elements [nil 0 10 20])
            members (gen/fmap (comp vec distinct) (gen/vector (gen/elements address-pool) 0 4))
            unfetched (gen/fmap (comp vec distinct) (gen/vector (gen/elements address-pool) 0 4))
            diff? gen/boolean
            joined (gen/vector (gen/elements address-pool) 0 2)
            left (gen/vector (gen/elements address-pool) 0 2)
            recent? gen/boolean
            age-ms (gen/choose 0 (dec ten-minutes-ms))
            old-age-ms (gen/choose (inc ten-minutes-ms) (* 12 60 60 1000))]
    (let [config (model/normalize-config {:criteria [{:metric :sharpe :value "1.0"}]
                                          :min-history-points (or min-history 0)})]
      {:id "v"
       :name "View"
       :scope :pass
       :membership membership
       :config (if (nil? min-history) (dissoc config :min-history-points) config)
       :members members
       :metrics-by-address {}
       :unfetched unfetched
       :created-at-ms (- now-ms (* 24 60 60 1000))
       :refreshed-at-ms (- now-ms (if recent? age-ms old-age-ms))
       :last-diff (when diff? {:joined joined :left left})})))

(defn- state-with-view
  [view]
  {:vaults {:saved-views [view]}
   :vaults-ui {:active-saved-view (:id view)}})

(deftest vm-shows-history-rule-chip-and-points-iff-positive-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [view gen-view]
                  (let [active (:active (saved-views-vm/saved-views-vm (state-with-view view) now-ms))
                        points (get-in view [:config :min-history-points])
                        history-chips (filter #(str/starts-with? (:text %) "History") (:chips active))]
                    (and (= (or points 0) (:min-history-points active))
                         (if (pos? (or points 0))
                           (= [{:text (str "History ≥ " points " points") :accent? true}] history-chips)
                           (empty? history-chips))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest vm-status-reports-unfetched-members-as-kept-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [view gen-view]
                  (let [status (get-in (saved-views-vm/saved-views-vm (state-with-view view) now-ms)
                                       [:active :status])
                        text (:text status)
                        n (count (:unfetched view))
                        just-refreshed? (and (some? (:last-diff view))
                                             (< (- now-ms (:refreshed-at-ms view)) ten-minutes-ms))]
                    (if just-refreshed?
                      (and (= :success (:tone status))
                           (= (pos? n) (str/includes? text (str (count-phrase n) " (members kept)")))
                           (= (pos? n) (str/includes? text "(members kept)")))
                      (and (not= :success (:tone status))
                           (= (pos? n)
                              (str/includes? text (str " · " (count-phrase n)
                                                       " last time (members kept) — Refresh to retry")))
                           (= (pos? n) (str/includes? text "Refresh to retry")))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def min-history-command->points
  {:min-history-0 0 :min-history-10 10 :min-history-20 20
   "min-history-0" 0 "min-history-10" 10 "min-history-20" 20})

(deftest min-history-command-saves-rule-and-refreshes-view-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [view gen-view
                               command (gen/elements (keys min-history-command->points))
                               menu-open? gen/boolean]
                  (let [points (min-history-command->points command)
                        state (assoc-in (state-with-view view) view-commands/menu-path {:open? menu-open?})
                        effects (view-commands/vault-saved-view-command state command now-ms)
                        view* (assoc-in view [:config :min-history-points] points)
                        refresh (view-commands/vault-saved-view-command
                                 (assoc-in state view-commands/saved-views-path [view*])
                                 :refresh
                                 now-ms)]
                    (and (= [:effects/save-many [[view-commands/saved-views-path [view*]]
                                                 [view-commands/menu-path nil]]]
                            (first effects))
                         (= [:effects/persist-vault-saved-views] (second effects))
                         (= refresh (vec (drop 2 effects)))
                         (= (boolean (and (= :fixed (:membership view)) (seq (:members view))))
                            (boolean (some #(= :effects/run-vault-screener (first %)) effects)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- min-history-radios
  [header]
  (hiccup/find-all-nodes header #(= "menuitemradio" (get-in % [1 :role]))))

(deftest view-menu-offers-each-history-rule-with-current-checked-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [view gen-view
                               current (gen/elements [0 10 20])
                               menu-open? gen/boolean]
                  (let [header (saved-views-view/view-header {:name "View"
                                                              :count 2
                                                              :chips []
                                                              :status {:tone :muted :text "Saved"}
                                                              :membership (:membership view)
                                                              :menu-open? menu-open?
                                                              :confirm-delete? false
                                                              :min-history-points current})
                        radios (min-history-radios header)
                        state (state-with-view (assoc view :membership :fixed :members ["0xa"]))]
                    (if-not menu-open?
                      (empty? radios)
                      (and (= ["vaults-saved-view-menu-min-history-0"
                               "vaults-saved-view-menu-min-history-10"
                               "vaults-saved-view-menu-min-history-20"]
                              (mapv #(get-in % [1 :data-role]) radios))
                           (= (mapv #(= current %) [0 10 20])
                              (mapv #(get-in % [1 :aria-checked]) radios))
                           (every? true?
                                   (map (fn [radio points]
                                          (let [[[action-id command]] (get-in radio [1 :on :click])
                                                effects (view-commands/vault-saved-view-command state command now-ms)]
                                            (and (= :actions/vault-saved-view-command action-id)
                                                 (= points (get-in effects [0 1 0 1 0 :config :min-history-points])))))
                                        radios
                                        [0 10 20])))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest run-panel-offers-retry-for-failed-vaults-only-when-run-stopped-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [status (gen/elements [:running :paused :done :cancelled])
                               failed (gen/one-of [(gen/return nil) (gen/choose 0 4)])
                               total (gen/choose 4 30)]
                  (let [panel (#'results-view/progress-panel
                               {:run {:status status :done 2 :total total :failed failed :chips []
                                      :cached 1 :fetched 1 :queued 0 :cached-pct 10 :fetched-pct 10
                                      :eta-label "1 min" :interval-label "2 s"}
                                :criteria-summary []
                                :tab-counts {:pass 1}
                                :closed-count 0})
                        banner (hiccup/find-by-data-role panel "vault-screener-failed")
                        shown? (and (pos? (or failed 0)) (not (#{:running :paused} status)))
                        text (some-> banner hiccup/node-text)]
                    (if shown?
                      (and (some? banner)
                           (str/includes? text (str failed (if (= 1 failed) " vault's " " vaults' ")
                                                    "history couldn't be loaded after 3 tries"))
                           (= [[:actions/run-vault-screener]]
                              (get-in (hiccup/find-by-data-role banner "vault-screener-failed-rerun")
                                      [1 :on :click])))
                      (nil? banner)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
