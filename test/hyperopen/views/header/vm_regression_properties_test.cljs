(ns hyperopen.views.header.vm-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.views.header.navigation :as navigation]
            [hyperopen.views.header.settings :as settings]
            [hyperopen.views.header.vm :as vm]))

(def ^:private route-gen
  (gen/fmap #(str "/" %) gen/string-alphanumeric))

(def ^:private known-route-gen
  (gen/elements ["/API" "/trade" "/subAccounts" "/portfolio" "/vaults" "/fundingComparison"]))

(def ^:private any-route-gen
  (gen/one-of [route-gen known-route-gen]))

(def ^:private bool-or-absent-gen
  (gen/elements [true false nil]))

(def ^:private trading-settings-gen
  (gen/fmap
   (fn [flags]
     (into {}
           (keep (fn [[k v]] (when (some? v) [k v])))
           flags))
   (gen/hash-map :fill-alerts-enabled? bool-or-absent-gen
                 :sound-on-fill? bool-or-absent-gen
                 :animate-orderbook? bool-or-absent-gen
                 :show-chart-trades? bool-or-absent-gen
                 :confirm-open-orders? bool-or-absent-gen
                 :confirm-close-position? bool-or-absent-gen
                 :confirm-market-orders? bool-or-absent-gen)))

(def ^:private agent-gen
  (gen/hash-map :storage-mode (gen/elements [:local :session nil])
                :passkey-supported? (gen/elements [true false nil])
                :local-protection-mode (gen/elements [:plain :passkey])
                :status (gen/elements [nil :ready :locked :unlocking :approving :error])))

(def ^:private settings-state-gen
  (gen/let [settings trading-settings-gen
            agent agent-gen]
    {:trading-settings settings
     :wallet {:agent (into {} (remove (comp nil? val)) agent)}}))

(defn- all-rows
  [view-model]
  (mapcat :rows (get-in view-model [:settings :sections])))

(defn- row-by-id
  [view-model row-id]
  (some #(when (= row-id (:id %)) %) (all-rows view-model)))

(defn- find-more-menu
  [hiccup]
  (->> (tree-seq sequential? seq hiccup)
       (filter #(and (vector? %)
                     (= :details (first %))
                     (= "header-more-menu" (:data-role (second %)))))
       first))

(defn- placeholder-arg?
  [arg]
  (and (keyword? arg)
       (some? (namespace arg))
       (str/starts-with? (namespace arg) "event")))

(deftest more-menu-key-differs-for-distinct-routes-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [a any-route-gen
                               b any-route-gen]
                  (let [key-a (get-in (vm/header-vm {:router {:path a}}) [:more-nav :menu-key])
                        key-b (get-in (vm/header-vm {:router {:path b}}) [:more-nav :menu-key])]
                    (and (some? key-a)
                         (some? key-b)
                         (= (= a b) (= key-a key-b))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest rendered-more-menu-carries-route-dependent-replicant-key-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [a any-route-gen
                               b any-route-gen]
                  (let [render (fn [path]
                                 (let [view-model (vm/header-vm {:router {:path path}})
                                       menu (find-more-menu
                                             (navigation/render-desktop-nav
                                              (:desktop-nav-items view-model)
                                              (:more-nav view-model)))]
                                   (:replicant/key (second menu))))
                        key-a (render a)
                        key-b (render b)]
                    (and (some? key-a)
                         (some? key-b)
                         (= (= a b) (= key-a key-b))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest settings-toggle-actions-carry-concrete-inverted-value-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state settings-state-gen]
                  (let [view-model (vm/header-vm state)
                        toggles (remove #(= :choice (:kind %)) (all-rows view-model))]
                    (and (seq toggles)
                         (every?
                          (fn [{:keys [checked? on-change]}]
                            (let [args (rest (first on-change))]
                              (and (= 1 (count on-change))
                                   (= 1 (count args))
                                   (not-any? placeholder-arg? args)
                                   (let [arg (first args)]
                                     (if (boolean? arg)
                                       (= arg (not checked?))
                                       (= arg (if checked? :plain :passkey)))))))
                          toggles)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest settings-toggle-actions-flip-confirmation-state-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state settings-state-gen]
                  (let [view-model (vm/header-vm state)
                        flips? (fn [row-id action-id]
                                 (let [row (row-by-id view-model row-id)]
                                   (= [[action-id (not (:checked? row))]]
                                      (:on-change row))))]
                    (and (flips? :confirm-open-orders :actions/set-confirm-open-orders-enabled)
                         (flips? :confirm-close-position :actions/set-confirm-close-position-enabled)
                         (flips? :confirm-market-orders :actions/set-confirm-market-orders-enabled)
                         (flips? :fill-alerts :actions/set-fill-alerts-enabled)
                         (flips? :sound-on-fill :actions/set-sound-on-fill-enabled)
                         (flips? :animate-orderbook :actions/set-animate-orderbook-enabled)
                         (flips? :chart-trades :actions/set-chart-trades-enabled)
                         (flips? :storage-mode :actions/request-agent-storage-mode-change)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private generic-passkey-explainers
  ["Trading stays remembered" "Protect the remembered trading session"])

(defn- expected-passkey-reason
  [{:keys [storage-mode passkey-supported? local-protection-mode status]}]
  (let [remember? (or (nil? storage-mode) (= :local storage-mode))
        passkey? (= :passkey local-protection-mode)]
    (cond
      (not remember?) "Available when Remember session is on."
      (not (true? passkey-supported?)) "This browser does not support passkey-locked trading."
      (= :approving status) "Finish enabling trading before changing passkey protection."
      (and passkey? (= :locked status)) "Unlock trading before turning off passkey protection."
      (and passkey? (= :unlocking status)) "Finish unlocking before turning off passkey protection."
      :else nil)))

(deftest passkey-row-tooltip-is-never-blank-and-states-disabled-reason-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [agent agent-gen]
                  (let [agent* (into {} (remove (comp nil? val)) agent)
                        view-model (vm/header-vm {:wallet {:agent agent*}})
                        row (row-by-id view-model :local-protection-mode)
                        reason (expected-passkey-reason agent)
                        tooltip (:tooltip row)]
                    (and (string? tooltip)
                         (not (str/blank? tooltip))
                         (= (some? reason) (true? (:disabled? row)))
                         (if reason
                           (= reason tooltip)
                           (some #(str/starts-with? tooltip %) generic-passkey-explainers))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- passkey-row-view-model
  [agent]
  (row-by-id (vm/header-vm {:wallet {:agent (into {} (remove (comp nil? val)) agent)}})
             :local-protection-mode))

(defn- rendered-passkey-row-inline-text
  [agent]
  (let [view-model (vm/header-vm {:wallet {:agent (into {} (remove (comp nil? val)) agent)}})
        rendered (settings/render-shell (assoc (:settings view-model) :open? true))
        row-node (->> (tree-seq sequential? seq rendered)
                      (filter #(and (vector? %)
                                    (map? (second %))
                                    (= "trading-settings-local-protection-mode-row"
                                       (:data-role (second %)))))
                      first)]
    (->> (tree-seq sequential? seq row-node)
         (filter #(and (vector? %)
                       (map? (second %))
                       (some #{"ts-row-text"} (:class (second %)))))
         first
         (tree-seq sequential? seq)
         (filter string?)
         (str/join " "))))

(deftest passkey-row-inline-copy-is-agent-independent-and-omits-disabled-reason-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [agent-a agent-gen
                               agent-b agent-gen]
                  (let [row-a (passkey-row-view-model agent-a)
                        row-b (passkey-row-view-model agent-b)
                        text-a (rendered-passkey-row-inline-text agent-a)
                        text-b (rendered-passkey-row-inline-text agent-b)
                        omits-reason? (fn [row text]
                                        (or (not (:disabled? row))
                                            (and (not= (:tooltip row) (:hint row))
                                                 (not (str/includes? text (:tooltip row))))))]
                    (and (not (str/blank? text-a))
                         (= (:hint row-a) (:hint row-b))
                         (= text-a text-b)
                         (omits-reason? row-a text-a)
                         (omits-reason? row-b text-b)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
