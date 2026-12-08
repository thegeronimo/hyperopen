(ns hyperopen.funding.application.modal-state-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.funding.actions :as funding-actions]
            [hyperopen.funding.application.modal-state :as modal-state]
            [hyperopen.funding.effects :as funding-effects]
            [hyperopen.views.account-equity.funding-actions :as account-equity-funding-actions]
            [hyperopen.views.portfolio.header :as portfolio-header]
            [hyperopen.views.ui.focus-return :as focus-return]))

(def ^:private modal-path
  [:funding-ui :modal])

(def ^:private opener-roles
  ["portfolio-action-deposit" "funding-action-withdraw" "trade-send-button" "account-equity-transfer"])

(def ^:private opener-role-gen
  (gen/one-of
   [(gen/elements [nil "" "   " "\t"])
    (gen/fmap (fn [[role left right]] (str left role right))
              (gen/tuple (gen/elements opener-roles)
                         (gen/elements ["" " " "  "])
                         (gen/elements ["" " " "\n"])))]))

(def ^:private stored-token-gen
  (gen/one-of [(gen/elements [nil -1 -7 "x" "3"])
               gen/nat]))

(defn- expected-role
  [raw]
  (when (string? raw)
    (not-empty (str/trim raw))))

(defn- expected-token
  [raw]
  (if (and (number? raw) (not (neg? raw))) raw 0))

(def ^:private op-gen
  (gen/one-of
   [(gen/fmap (fn [[mode role]] [:open mode role])
              (gen/tuple (gen/elements [:send :deposit :withdraw :transfer]) opener-role-gen))
    (gen/return [:close-action])
    (gen/return [:close-escape])
    (gen/return [:close-after-submit])
    (gen/return [:keydown-other])]))

(defn- apply-saves
  [state effects]
  (reduce (fn [acc [effect-id path value]]
            (if (and (= :effects/save effect-id) (= modal-path path))
              (assoc-in acc modal-path value)
              acc))
          state
          effects))

(defn- open-effects
  [state mode role]
  (case mode
    :send (funding-actions/open-funding-send-modal state nil nil role)
    :deposit (funding-actions/open-funding-deposit-modal state nil role)
    :withdraw (funding-actions/open-funding-withdraw-modal state nil role)
    :transfer (funding-actions/open-funding-transfer-modal state nil role)))

(defn- close-after-submit
  [state]
  (let [store (atom state)]
    (funding-effects/close-funding-modal! store funding-actions/default-funding-modal-state)
    @store))

(defn- run-op
  [state [kind mode role]]
  (case kind
    :open {:state (apply-saves state (open-effects state mode role))}
    :close-action (let [effects (funding-actions/close-funding-modal state)]
                    {:state (apply-saves state effects) :effects effects})
    :close-escape (let [effects (funding-actions/handle-funding-modal-keydown state "Escape")]
                    {:state (apply-saves state effects) :effects effects})
    :close-after-submit {:state (close-after-submit state)}
    :keydown-other {:state (apply-saves state (funding-actions/handle-funding-modal-keydown state "Tab"))}))

(defn- step-model
  [{:keys [opener token] :as model} [kind _ role]]
  (case kind
    :open (assoc model :opener (expected-role role) :return-role nil :open? true)
    (:close-action :close-escape :close-after-submit)
    {:opener nil
     :return-role opener
     :token (if opener (inc token) token)
     :open? false}
    :keydown-other model))

(defn- modal-matches-model?
  [modal {:keys [opener return-role token open?]}]
  (and (= opener (:opener-data-role modal))
       (= return-role (:focus-return-data-role modal))
       (= token (:focus-return-token modal))
       (= open? (true? (:open? modal)))))

(defn- close-effects-ok?
  [[kind] effects]
  (or (not (contains? #{:close-action :close-escape} kind))
      (some #(= [:effects/restore-dialog-focus] %) effects)))

(defn- focus-return-props-ok?
  [modal]
  (let [return-role (:focus-return-data-role modal)
        token (:focus-return-token modal)]
    (every? (fn [role]
              (let [props (focus-return/data-role-return-focus-props role return-role token)
                    focuses? (contains? props :replicant/on-render)]
                (= focuses? (and (some? return-role) (= role return-role)))))
            opener-roles)))

(deftest open-close-sequences-record-the-opener-and-advance-the-focus-token-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [stored-token stored-token-gen
                               stored-opener opener-role-gen
                               ops (gen/vector op-gen 0 10)]
                  (let [initial-state {:wallet {:address "0x1234567890abcdef1234567890abcdef12345678"}
                                       :funding-ui {:modal {:open? true
                                                            :mode :deposit
                                                            :focus-return-token stored-token
                                                            :opener-data-role stored-opener}}}
                        initial-model {:opener (expected-role stored-opener)
                                       :return-role nil
                                       :token (expected-token stored-token)
                                       :open? true}]
                    (loop [state initial-state
                           model initial-model
                           remaining ops]
                      (if-let [op (first remaining)]
                        (let [{state* :state effects :effects} (run-op state op)
                              model* (step-model model op)
                              modal (get-in state* modal-path)]
                          (if (and (if (= :keydown-other (first op))
                                     (= state state*)
                                     (and (modal-matches-model? modal model*)
                                          (>= (:focus-return-token modal) (:token model))))
                                   (close-effects-ok? op effects)
                                   (or (:open? model*) (focus-return-props-ok? modal)))
                            (recur state* model* (rest remaining))
                            false))
                        true)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private focus-metadata-keys
  [:focus-return-data-role :focus-return-token])

(deftest closing-resets-the-modal-and-reopening-clears-the-return-role-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [stored-token stored-token-gen
                               stored-opener opener-role-gen
                               next-opener opener-role-gen
                               amount (gen/elements ["" "12" "abc"])
                               mode (gen/elements [:send :deposit :withdraw :transfer nil])]
                  (let [current {:open? true
                                 :mode mode
                                 :amount-input amount
                                 :focus-return-token stored-token
                                 :opener-data-role stored-opener}
                        role (expected-role stored-opener)
                        prior-token (expected-token stored-token)
                        closed (modal-state/closed-funding-modal-state
                                funding-actions/default-funding-modal-state
                                current)
                        token-advance (- (:focus-return-token closed) prior-token)
                        reopened (modal-state/with-open-focus-metadata
                                  closed
                                  closed
                                  next-opener)]
                    (and (false? (:open? closed))
                         (= (apply dissoc (funding-actions/default-funding-modal-state) focus-metadata-keys)
                            (apply dissoc closed focus-metadata-keys))
                         (= role (:focus-return-data-role closed))
                         (= (if role 1 0) token-advance)
                         (= (expected-role next-opener) (:opener-data-role reopened))
                         (nil? (:focus-return-data-role reopened))
                         (= (:focus-return-token closed) (:focus-return-token reopened))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private open-modal-action-handlers
  {:actions/open-funding-deposit-modal funding-actions/open-funding-deposit-modal
   :actions/open-funding-withdraw-modal funding-actions/open-funding-withdraw-modal
   :actions/open-funding-transfer-modal funding-actions/open-funding-transfer-modal})

(defn- hiccup-button-attrs
  [tree]
  (->> (tree-seq #(or (vector? %) (seq? %)) seq tree)
       (filter #(and (vector? %) (= :button (first %)) (map? (second %))))
       (map second)))

(defn- rendered-button-attrs
  [state]
  (concat (hiccup-button-attrs (portfolio-header/header-actions state))
          (hiccup-button-attrs (account-equity-funding-actions/funding-actions-view state))))

(defn- click-action
  [attrs]
  (first (get-in attrs [:on :click])))

(defn- funding-opener-buttons
  [state]
  (filterv #(contains? open-modal-action-handlers (first (click-action %)))
           (rendered-button-attrs state)))

(defn- dispatch-click
  [state [action-id _bounds & args]]
  (apply-saves state (apply (get open-modal-action-handlers action-id) state nil args)))

(defn- button-key
  [state data-role]
  (some #(when (= data-role (:data-role %)) (:replicant/key %))
        (rendered-button-attrs state)))

(defn- buttons-focusing-on-render
  [state]
  (set (keep #(when (contains? % :replicant/on-render) (:data-role %))
             (rendered-button-attrs state))))

(def ^:private view-opener-roles
  ["portfolio-action-deposit" "portfolio-action-withdraw" "portfolio-action-perps-spot"
   "funding-action-deposit" "funding-action-withdraw" "funding-action-transfer"])

(deftest clicking-a-funding-opener-then-closing-refocuses-exactly-that-button-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [stored-return-role (gen/elements (cons nil view-opener-roles))
                               stored-token gen/nat
                               clicks (gen/vector (gen/tuple gen/nat (gen/elements [:close-action :close-escape])) 1 5)]
                  (let [initial-state {:wallet {:address "0x1234567890abcdef1234567890abcdef12345678"}
                                       :funding-ui {:modal (assoc (funding-actions/default-funding-modal-state)
                                                                  :focus-return-data-role stored-return-role
                                                                  :focus-return-token stored-token)}}]
                    (loop [state initial-state
                           remaining clicks]
                      (if-let [[index close-kind] (first remaining)]
                        (let [buttons (funding-opener-buttons state)
                              button (nth buttons (mod index (count buttons)))
                              role (:data-role button)
                              key-before (button-key state role)
                              opened (dispatch-click state (click-action button))
                              closed (apply-saves opened
                                                  (case close-kind
                                                    :close-action (funding-actions/close-funding-modal opened)
                                                    :close-escape (funding-actions/handle-funding-modal-keydown opened "Escape")))]
                          (if (and (= 6 (count buttons))
                                   (= #{role} (buttons-focusing-on-render closed))
                                   (not= key-before (button-key closed role)))
                            (recur closed (rest remaining))
                            false))
                        true)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
