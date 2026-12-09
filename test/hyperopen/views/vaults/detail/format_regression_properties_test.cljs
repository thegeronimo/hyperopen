(ns hyperopen.views.vaults.detail.format-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.vaults.detail.format :as vf]
            [hyperopen.views.vaults.detail.hero :as hero]
            [hyperopen.wallet.core :as wallet]))

(def ^:private hex-char-gen
  (gen/elements (vec "0123456789abcdefABCDEF")))

(def ^:private address-gen
  (gen/fmap #(str "0x" (apply str %))
            (gen/vector hex-char-gen 40)))

(def ^:private whitespace-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements [\space \tab \newline]) 0 3)))

(def ^:private case-flip-mask-gen
  (gen/vector gen/boolean 42))

(defn- flip-case
  [text mask]
  (apply str
         (map (fn [ch flip?]
                (if flip?
                  (if (= ch (str/upper-case ch)) (str/lower-case ch) (str/upper-case ch))
                  ch))
              text
              (concat mask (repeat false)))))

(def ^:private address-echo-gen
  (gen/let [address address-gen
            mask case-flip-mask-gen
            before whitespace-gen
            after whitespace-gen]
    {:address address
     :name (str before (flip-case address mask) after)}))

(def ^:private plain-name-gen
  (gen/let [text (gen/such-that #(seq (str/trim %)) gen/string-alphanumeric)
            before whitespace-gen
            after whitespace-gen]
    (str before text after)))

(def ^:private name-case-gen
  (gen/let [address address-gen
            mask case-flip-mask-gen
            before whitespace-gen
            after whitespace-gen
            plain plain-name-gen
            blank whitespace-gen
            pick (gen/elements [:nil :blank :echo :exact :plain])]
    {:address address
     :name (case pick
             :nil nil
             :blank blank
             :echo (str before (flip-case address mask) after)
             :exact address
             :plain plain)
     :pick pick}))

(deftest resolved-vault-name-is-nil-for-blank-or-address-echo-and-trimmed-otherwise-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [address name pick]} name-case-gen]
                  (let [resolved (vf/resolved-vault-name name address)]
                    (case pick
                      (:nil :blank :exact) (nil? resolved)
                      :echo (nil? resolved)
                      :plain (= resolved (str/trim name))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest resolved-vault-name-never-equals-address-case-insensitively-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [address name]} (gen/one-of [address-echo-gen
                                                                   (gen/fmap (fn [[a n]] {:address a :name n})
                                                                             (gen/tuple address-gen plain-name-gen))])]
                  (let [resolved (vf/resolved-vault-name name address)]
                    (or (nil? resolved)
                        (not= (str/lower-case resolved) (str/lower-case address))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest resolved-vault-name-hides-address-echo-in-any-case-and-padding-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [address name]} address-echo-gen]
                  (nil? (vf/resolved-vault-name name address))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- tree-nodes
  [tree]
  (tree-seq coll? seq tree))

(defn- has-role?
  [tree role]
  (boolean (some #(and (vector? %)
                       (map? (second %))
                       (= role (:data-role (second %))))
                 (tree-nodes tree))))

(deftest hero-shows-title-skeleton-iff-loading-and-name-unresolved-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [address name pick]} name-case-gen
                               loading? gen/boolean]
                  (let [tree (hero/hero-section {:loading? loading?
                                                 :name name
                                                 :vault-address address
                                                 :metrics {}}
                                                {})
                        expected? (and loading?
                                       (contains? #{:nil :blank :echo :exact} pick))]
                    (and (= expected? (has-role? tree "vault-detail-title-skeleton"))
                         (= expected? (has-role? tree "vault-detail-breadcrumb-skeleton"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- first-node-with-tag
  [tree tag]
  (some #(when (and (vector? %) (= tag (first %))) %)
        (tree-nodes tree)))

(defn- breadcrumb-label
  [tree]
  (some #(when (and (vector? %)
                    (= :span (first %))
                    (= {:class ["truncate"]} (second %)))
           (last %))
        (tree-nodes tree)))

(deftest hero-shows-trimmed-name-or-short-address-whenever-no-skeleton-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [address name pick]} name-case-gen
                               loading? gen/boolean]
                  (let [tree (hero/hero-section {:loading? loading?
                                                 :name name
                                                 :vault-address address
                                                 :metrics {}}
                                                {})
                        title (last (first-node-with-tag tree :h1))
                        crumb (breadcrumb-label tree)
                        skeleton? (has-role? tree "vault-detail-title-skeleton")
                        expected (if (= :plain pick)
                                   (str/trim name)
                                   (wallet/short-addr address))]
                    (or skeleton?
                        (and (= expected title)
                             (= expected crumb))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
