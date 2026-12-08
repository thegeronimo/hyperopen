(ns hyperopen.vaults.application.list-commands-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.runtime.collaborators.vaults :as vault-collaborators]
            [hyperopen.schema.runtime-registration.vaults :as vault-registration]
            [hyperopen.vaults.application.list-commands :as list-commands]
            [hyperopen.vaults.application.list-vm :as list-vm]
            [hyperopen.vaults.application.ui-state :as ui-state]
            [hyperopen.views.vaults.list-view.pagination :as pagination-view]))

(def ^:private open-path
  [:vaults-ui :user-vaults-page-size-dropdown-open?])

(defn- apply-effect
  [state [effect-id & args]]
  (case effect-id
    :effects/save (let [[path value] args] (assoc-in state path value))
    :effects/save-many (reduce (fn [acc [path value]] (assoc-in acc path value))
                               state
                               (first args))
    state))

(defn- apply-effects
  [state effects]
  (reduce apply-effect state effects))

(def ^:private flag-gen
  (gen/one-of [(gen/return nil)
               gen/boolean
               gen/keyword
               gen/small-integer
               gen/string-alphanumeric]))

(def ^:private page-size-gen
  (gen/one-of [gen/small-integer
               (gen/elements [5 10 25 50])
               (gen/elements ["5" "10" "25" "50"])
               gen/string-alphanumeric
               gen/keyword
               (gen/return nil)]))

(deftest set-page-size-always-closes-dropdown-and-resets-page-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [flag flag-gen
                               page (gen/choose 1 9)
                               page-size page-size-gen]
                  (let [state {:vaults-ui {:user-vaults-page-size-dropdown-open? flag
                                           :user-vaults-page page}}
                        next-state (apply-effects state (list-commands/set-vaults-user-page-size state page-size))]
                    (and (false? (get-in next-state open-path))
                         (= ui-state/default-vault-user-page
                            (get-in next-state [:vaults-ui :user-vaults-page]))
                         (contains? (set ui-state/vault-user-page-size-options)
                                    (get-in next-state [:vaults-ui :user-vaults-page-size]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest set-page-size-keeps-valid-sizes-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [flag flag-gen
                               size (gen/elements [5 10 25 50])
                               as-string? gen/boolean]
                  (let [state (assoc-in {} open-path flag)
                        input (if as-string? (str size) size)
                        next-state (apply-effects state (list-commands/set-vaults-user-page-size state input))]
                    (and (= size (get-in next-state [:vaults-ui :user-vaults-page-size]))
                         (false? (get-in next-state open-path))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest toggle-page-size-dropdown-flips-boolean-and-is-involutive-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [flag flag-gen]
                  (let [state (assoc-in {} open-path flag)
                        once (apply-effects state (list-commands/toggle-vaults-user-page-size-dropdown state))
                        twice (apply-effects once (list-commands/toggle-vaults-user-page-size-dropdown once))
                        expected (not (true? flag))]
                    (and (= expected (get-in once open-path))
                         (boolean? (get-in once open-path))
                         (= (get-in twice open-path) (not expected))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest close-page-size-dropdown-always-saves-false-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [flag flag-gen]
                  (let [state (assoc-in {} open-path flag)
                        next-state (apply-effects state (list-commands/close-vaults-user-page-size-dropdown state))]
                    (false? (get-in next-state open-path)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- vault-row
  [idx]
  {:vault-address (str "0x" (.padStart (str idx) 40 "0"))
   :name (str "User Vault " idx)
   :leader (str "0x" (.padStart (str (+ 100 idx)) 40 "0"))
   :tvl (* 1000 (inc idx))
   :apr 0.1})

(defn- list-state
  [flag source row-count]
  (let [rows (mapv vault-row (range row-count))
        base {:vaults-ui {:user-vaults-page-size-dropdown-open? flag}}]
    (case source
      :live (assoc-in base [:vaults :merged-index-rows] rows)
      :startup-preview (assoc-in base [:vaults :startup-preview]
                                 {:snapshot-range (ui-state/normalize-vault-snapshot-range nil)
                                  :protocol-rows []
                                  :user-rows rows}))))

(defn- hiccup-nodes
  [node]
  (tree-seq coll? seq node))

(defn- listbox-rendered?
  [hiccup]
  (boolean (some #(and (map? %) (= "listbox" (:role %))) (hiccup-nodes hiccup))))

(defn- toggle-button-expanded
  [hiccup]
  (->> (hiccup-nodes hiccup)
       (filter #(and (map? %) (= "vaults-user-page-size" (:id %))))
       first
       :aria-expanded))

(deftest list-vm-and-pagination-view-expose-page-size-dropdown-open-flag-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [flag flag-gen
                               source (gen/elements [:live :startup-preview])
                               row-count (gen/choose 1 12)]
                  (list-vm/reset-vault-list-vm-cache!)
                  (let [vm (list-vm/vault-list-vm (list-state flag source row-count) {:now-ms 1})
                        pagination (:user-pagination vm)
                        hiccup (pagination-view/user-vault-pagination-controls pagination)
                        open? (true? flag)]
                    (and (= open? (:page-size-dropdown-open? pagination))
                         (pos? (:total-rows pagination))
                         (= open? (listbox-rendered? hiccup))
                         (= open? (toggle-button-expanded hiccup))))))]
    (list-vm/reset-vault-list-vm-cache!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest list-vm-dropdown-flag-follows-toggle-and-page-size-selection-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [flag flag-gen
                               page-size (gen/elements [5 10 25 50 "25" "junk"])]
                  (list-vm/reset-vault-list-vm-cache!)
                  (let [state (list-state flag :live 6)
                        toggled (apply-effects state (list-commands/toggle-vaults-user-page-size-dropdown state))
                        selected (apply-effects toggled (list-commands/set-vaults-user-page-size toggled page-size))
                        open-in-vm (fn [s]
                                     (list-vm/reset-vault-list-vm-cache!)
                                     (get-in (list-vm/vault-list-vm s {:now-ms 1})
                                             [:user-pagination :page-size-dropdown-open?]))]
                    (and (= (not (true? flag)) (open-in-vm toggled))
                         (false? (open-in-vm selected))))))]
    (list-vm/reset-vault-list-vm-cache!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- registered-action-handler
  [action-id]
  (let [handler-key (some (fn [[id handler-key]] (when (= id action-id) handler-key))
                          vault-registration/action-binding-rows)]
    (get (vault-collaborators/action-deps) handler-key)))

(defn- dispatch-click
  [state actions]
  (when (seq actions)
    (reduce (fn [acc [action-id & args]]
              (let [handler (registered-action-handler action-id)]
                (if (and acc (fn? handler))
                  (apply-effects acc (apply handler acc args))
                  (reduced nil))))
            state
            actions)))

(defn- click-actions-where
  [hiccup pred]
  (->> (hiccup-nodes hiccup)
       (filter #(and (map? %) (pred %)))
       (mapv #(get-in % [:on :click]))))

(defn- toggle-click-actions
  [hiccup]
  (click-actions-where hiccup #(= "vaults-user-page-size" (:id %))))

(defn- backdrop-click-actions
  [hiccup]
  (click-actions-where hiccup #(= "Close rows per page menu" (:aria-label %))))

(defn- option-click-actions
  [hiccup]
  (click-actions-where hiccup #(= "option" (:role %))))

(defn- render-pagination
  [state]
  (list-vm/reset-vault-list-vm-cache!)
  (pagination-view/user-vault-pagination-controls
   (:user-pagination (list-vm/vault-list-vm state {:now-ms 1}))))

(def ^:private page-size-path
  [:vaults-ui :user-vaults-page-size])

(deftest pagination-clicks-drive-dropdown-through-registered-actions-property-test
  (let [options ui-state/vault-user-page-size-options
        result (tc/quick-check
                150
                (prop/for-all [flag gen/boolean
                               source (gen/elements [:live :startup-preview])
                               row-count (gen/choose 1 12)
                               current-size (gen/elements options)
                               option-index (gen/choose 0 (dec (count options)))]
                  (let [state (assoc-in (list-state flag source row-count) page-size-path current-size)
                        opened (assoc-in state open-path true)
                        closed (assoc-in state open-path false)
                        open-hiccup (render-pagination opened)
                        closed-hiccup (render-pagination closed)
                        toggle-clicks (toggle-click-actions (render-pagination state))
                        backdrop-clicks (backdrop-click-actions open-hiccup)
                        option-clicks (option-click-actions open-hiccup)
                        after-toggle (dispatch-click state (first toggle-clicks))
                        after-backdrop (dispatch-click opened (first backdrop-clicks))
                        after-option (dispatch-click opened (get option-clicks option-index))]
                    (and (= 1 (count toggle-clicks))
                         (= (not flag) (get-in after-toggle open-path))
                         (= 1 (count backdrop-clicks))
                         (false? (get-in after-backdrop open-path))
                         (= current-size (get-in after-backdrop page-size-path))
                         (= (count options) (count option-clicks))
                         (= (nth options option-index) (get-in after-option page-size-path))
                         (false? (get-in after-option open-path))
                         (empty? (backdrop-click-actions closed-hiccup))
                         (empty? (option-click-actions closed-hiccup))))))]
    (list-vm/reset-vault-list-vm-cache!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
