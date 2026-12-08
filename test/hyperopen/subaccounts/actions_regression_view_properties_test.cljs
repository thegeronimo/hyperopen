(ns hyperopen.subaccounts.actions-regression-view-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.subaccounts-view :as view]))

(def ^:private hex-char-gen
  (gen/elements (seq "0123456789abcdef")))

(def ^:private address-gen
  (gen/fmap #(apply str "0x" %) (gen/vector hex-char-gen 40)))

(defn- flip-last-hex-char
  [address]
  (str (subs address 0 (dec (count address)))
       (if (= \0 (last address)) "1" "0")))

(def ^:private wallet-and-spectate-gen
  (gen/fmap (fn [[wallet spectate]]
              [wallet (if (= wallet spectate) (flip-last-hex-char spectate) spectate)])
            (gen/tuple address-gen address-gen)))

(def ^:private status-gen
  (gen/elements [:idle :loading :loaded :error nil]))

(defn- data-role-nodes
  [node]
  (hiccup/find-all-nodes node #(string? (get-in % [1 :data-role]))))

(defn- data-role-of
  [node]
  (get-in node [1 :data-role]))

(defn- node-with-role
  [view-node role]
  (hiccup/find-first-node view-node #(= role (data-role-of %))))

(def ^:private refresh-scenario-gen
  (gen/let [[wallet spectate] wallet-and-spectate-gen
            connected? gen/boolean
            spectating? gen/boolean
            status status-gen
            refreshing? (gen/elements [true false nil])]
    {:viewed-master? (or connected? spectating?)
     :refreshing? (true? refreshing?)
     :loading? (= :loading status)
     :state (cond-> {:account-context
                     {:spectate-mode {:active? spectating? :address spectate}
                      :subaccounts {:status status
                                    :rows []
                                    :refreshing? refreshing?}}}
              connected? (assoc :wallet {:address wallet}))}))

(deftest refresh-button-dispatches-force-refresh-and-locks-while-refreshing-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [viewed-master? refreshing? loading? state]} refresh-scenario-gen]
                  (let [button (node-with-role (view/subaccounts-view state) "subaccounts-refresh")]
                    (and (= [[:actions/refresh-subaccounts]]
                            (get-in button [1 :on :click]))
                         (= (or (not viewed-master?) refreshing?)
                            (true? (get-in button [1 :disabled])))
                         (= (if (or loading? refreshing?) "Refreshing..." "Refresh")
                            (hiccup/node-text button))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private spectated-view-scenario-gen
  (gen/let [[wallet spectate] wallet-and-spectate-gen
            connected? gen/boolean
            sub-addresses (gen/vector address-gen 1 3)
            names (gen/vector gen/string-alphanumeric 3)
            transfer-row? gen/boolean
            rename-row? gen/boolean
            create-open? gen/boolean
            unified? gen/boolean]
    (let [rows (mapv (fn [address name]
                       {:name name
                        :master spectate
                        :sub-account-user address})
                     sub-addresses
                     names)]
      {:spectate spectate
       :state (cond-> {:account {:mode (if unified? :unified :classic)}
                       :account-context
                       {:spectate-mode {:active? true :address spectate}
                        :subaccounts {:status :loaded
                                      :loaded-for-owner spectate
                                      :rows rows
                                      :create-popover-open? create-open?
                                      :transferring-address (when transfer-row?
                                                              (first sub-addresses))
                                      :renaming-address (when rename-row?
                                                          (first sub-addresses))}}}
                connected? (assoc :wallet {:address wallet}))})))

(def ^:private mutating-role-prefixes
  ["subaccounts-rename-" "subaccounts-transfer-" "subaccounts-create-name" "subaccounts-create-submit"])

(defn- mutating-role?
  [role]
  (some #(str/starts-with? role %) mutating-role-prefixes))

(defn- select-role?
  [role]
  (str/starts-with? role "subaccounts-select-"))

(deftest spectated-sub-accounts-page-shows-the-spectated-master-read-only-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [spectate state]} spectated-view-scenario-gen]
                  (let [view-node (view/subaccounts-view state)
                        role-nodes (data-role-nodes view-node)
                        roles (map data-role-of role-nodes)
                        select-buttons (filter (comp select-role? data-role-of) role-nodes)
                        create-open (node-with-role view-node "subaccounts-open-create-popover")
                        copy-master (node-with-role view-node "subaccounts-copy-master")]
                    (and (= [[:actions/copy-subaccount-address spectate]]
                            (get-in copy-master [1 :on :click]))
                         (= (inc (count (get-in state [:account-context :subaccounts :rows])))
                            (count select-buttons))
                         (every? #(true? (get-in % [1 :disabled])) select-buttons)
                         (true? (get-in create-open [1 :disabled]))
                         (not-any? mutating-role? roles)
                         (some? (node-with-role view-node "subaccounts-read-only-message"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
