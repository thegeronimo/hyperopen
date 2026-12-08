(ns hyperopen.account.spectate-mode-actions-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.context :as account-context]
            [hyperopen.account.spectate-mode-actions :as spectate-mode-actions]
            [hyperopen.views.spectate-mode-modal :as spectate-mode-modal]))

(def ^:private hex-char-gen
  (gen/elements (seq "0123456789abcdefABCDEF")))

(def ^:private address-gen
  (gen/fmap #(str "0x" (apply str %))
            (gen/vector hex-char-gen 40)))

(def ^:private label-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap #(apply str %)
                         (gen/vector (gen/elements (seq "abcdefghij")) 1 8))]))

(def ^:private watchlist-gen
  (gen/let [addresses (gen/fmap #(vec (distinct %)) (gen/vector address-gen 0 6))
            labels (gen/vector label-gen (count addresses))]
    (mapv (fn [address label] {:address address :label label}) addresses labels)))

(defn- random-case
  [text upper-mask]
  (apply str (map (fn [ch upper?] (if upper? (str/upper-case ch) (str/lower-case ch)))
                  text
                  (concat upper-mask (repeat false)))))

(def ^:private upper-mask-gen
  (gen/vector gen/boolean 42))

(defn- pick-address-gen
  [watchlist]
  (if (seq watchlist)
    (gen/one-of [(gen/elements (map :address watchlist)) address-gen])
    address-gen))

(def ^:private prior-flag-gen
  (gen/elements [true false :absent]))

(defn- apply-effects
  [state effects]
  (reduce (fn [state* [effect-id & args]]
            (case effect-id
              :effects/save-many (reduce (fn [acc [path value]] (assoc-in acc path value))
                                         state*
                                         (first args))
              :effects/save (assoc-in state* (first args) (second args))
              state*))
          state
          effects))

(defn- base-state
  [{:keys [watchlist spectating search prior-flag]}]
  (let [context (account-context/default-account-context-state)
        ui (cond-> (assoc (:spectate-ui context) :search search)
             (= :absent prior-flag) (dissoc :search-auto-prefilled?)
             (boolean? prior-flag) (assoc :search-auto-prefilled? prior-flag))]
    {:account-context (assoc context
                             :spectate-ui ui
                             :watchlist watchlist
                             :spectate-mode {:active? (some? spectating)
                                             :address spectating
                                             :started-at-ms (when spectating 1)})}))

(defn- modal-model
  [state]
  (#'spectate-mode-modal/modal-model state))

(defn- full-watchlist
  [state]
  (account-context/normalize-watchlist (get-in state [:account-context :watchlist])))

(defn- shows-full-watchlist?
  [state]
  (let [model (modal-model state)]
    (and (= (full-watchlist state) (:watchlist model))
         (not (:watchlist-filter-active? model)))))

(def ^:private scenario-gen
  (gen/let [watchlist watchlist-gen
            spectating (gen/one-of [(gen/return nil) (pick-address-gen watchlist)])
            search (gen/one-of [(gen/return "")
                                (pick-address-gen watchlist)
                                (gen/elements ["ab" "  " "0x"])])
            prior-flag prior-flag-gen
            upper-mask upper-mask-gen]
    {:watchlist watchlist
     :spectating (some-> spectating (random-case upper-mask) str/lower-case)
     :search search
     :prior-flag prior-flag}))

(deftest opening-modal-shows-every-saved-wallet-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario scenario-gen]
                  (let [state (base-state scenario)
                        opened (apply-effects state (spectate-mode-actions/open-spectate-mode-modal state))]
                    (shows-full-watchlist? opened))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- typed-text-gen
  [watchlist]
  (gen/let [address (pick-address-gen watchlist)
            upper-mask upper-mask-gen
            padding (gen/elements ["" " " "  "])
            kind (gen/elements [:address :address :blank])]
    (if (= kind :blank)
      padding
      (str padding (random-case address upper-mask) padding))))

(deftest typing-after-open-filters-watchlist-to-typed-address-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[scenario typed] (gen/bind scenario-gen
                                                          (fn [scenario]
                                                            (gen/tuple (gen/return scenario)
                                                                       (typed-text-gen (:watchlist scenario)))))]
                  (let [state (base-state scenario)
                        opened (apply-effects state (spectate-mode-actions/open-spectate-mode-modal state))
                        typed-state (apply-effects opened (spectate-mode-actions/set-spectate-mode-search opened typed))
                        query (str/lower-case (str/trim typed))
                        model (modal-model typed-state)]
                    (if (str/blank? query)
                      (shows-full-watchlist? typed-state)
                      (and (true? (boolean (:watchlist-filter-active? model)))
                           (= (filterv #(= query (:address %)) (full-watchlist typed-state))
                              (:watchlist model)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest typing-clears-and-opening-sets-auto-prefill-flag-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario scenario-gen
                               typed gen/string-ascii]
                  (let [state (base-state scenario)
                        opened (apply-effects state (spectate-mode-actions/open-spectate-mode-modal state))
                        typed-state (apply-effects opened (spectate-mode-actions/set-spectate-mode-search opened typed))]
                    (and (= (not (str/blank? (get-in opened [:account-context :spectate-ui :search])))
                            (get-in opened [:account-context :spectate-ui :search-auto-prefilled?]))
                         (false? (get-in typed-state [:account-context :spectate-ui :search-auto-prefilled?]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private start-scenario-gen
  (gen/let [scenario scenario-gen
            target (pick-address-gen (:watchlist scenario))
            upper-mask upper-mask-gen
            via-search? gen/boolean]
    (let [target* (random-case target upper-mask)]
      (assoc scenario
             :target target*
             :via-search? via-search?
             :search (if via-search? target* (:search scenario))))))

(deftest starting-spectate-keeps-whole-watchlist-visible-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [target via-search?] :as scenario} start-scenario-gen]
                  (let [state (base-state scenario)
                        effects (if via-search?
                                  (spectate-mode-actions/start-spectate-mode state)
                                  (spectate-mode-actions/start-spectate-mode state target))
                        started (apply-effects state effects)
                        address (str/lower-case target)
                        ui (get-in started [:account-context :spectate-ui])]
                    (and (= address (get-in started [:account-context :spectate-mode :address]))
                         (= address (:search ui))
                         (true? (:search-auto-prefilled? ui))
                         (some #(= address (:address %)) (full-watchlist started))
                         (shows-full-watchlist? started)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
