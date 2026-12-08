(ns hyperopen.views.spectate-mode-modal.search-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.spectate-mode-modal :as modal]
            [hyperopen.views.spectate-mode-modal.search :as search]
            [hyperopen.wallet.core :as wallet]))

(def ^:private active-address
  "0x1111111111111111111111111111111111111111")

(def ^:private edited-address
  "0x9999999999999999999999999999999999999999")

(def ^:private address-gen
  (gen/fmap #(str "0x" (apply str %))
            (gen/vector (gen/elements (seq "0123456789abcdef")) 40)))

(def ^:private label-gen
  (gen/one-of
   [(gen/return nil)
    (gen/fmap (fn [chars]
                (let [text (str/trim (apply str chars))]
                  (when (seq text) text)))
              (gen/vector (gen/elements (seq "abcXYZ019 ")) 0 16))]))

(def ^:private watchlist-gen
  (gen/bind
   (gen/vector-distinct address-gen {:min-elements 1 :max-elements 8})
   (fn [addresses]
     (gen/fmap (fn [labels]
                 (mapv (fn [address label] {:address address :label label})
                       addresses
                       labels))
               (gen/vector label-gen (count addresses))))))

(defn- cased
  [text mode]
  (case mode
    :upper (str/upper-case text)
    :lower (str/lower-case text)
    text))

(defn- non-blank-piece
  [source start len]
  (let [text (str source)]
    (if (empty? text)
      ""
      (let [from (mod start (count text))]
        (str/trim (subs text from (min (count text) (+ from len))))))))

(defn- substring-query-gen
  [watchlist]
  (gen/bind
   (gen/tuple (gen/choose 0 (dec (count watchlist)))
              (gen/elements [:label :address])
              (gen/elements [:upper :lower :same])
              (gen/choose 0 1000)
              (gen/choose 1 12))
   (fn [[idx field mode start len]]
     (let [entry (nth watchlist idx)
           piece (non-blank-piece (get entry field) start len)
           piece* (if (str/blank? piece)
                    (non-blank-piece (:address entry) start len)
                    piece)]
       (gen/return {:entry entry
                    :query (cased piece* mode)})))))

(def ^:private watchlist-with-query-gen
  (gen/bind watchlist-gen
            (fn [watchlist]
              (gen/fmap (fn [picked] [watchlist picked])
                        (substring-query-gen watchlist)))))

(def ^:private non-hex-label-gen
  (gen/one-of
   [(gen/return nil)
    (gen/fmap (fn [chars]
                (let [text (str/trim (apply str chars))]
                  (when (seq text) text)))
              (gen/vector (gen/elements (seq "ghijkmnpqrstuvwyzGHKMQZ ")) 1 16))]))

(def ^:private sparse-hex-address-gen
  (gen/bind (gen/not-empty (gen/set (gen/elements (seq "0123456789abcdef"))))
            (fn [alphabet]
              (gen/fmap #(str "0x" (apply str %))
                        (gen/vector (gen/elements (vec alphabet)) 40)))))

(def ^:private non-hex-label-watchlist-gen
  (gen/bind
   (gen/vector-distinct sparse-hex-address-gen {:min-elements 1 :max-elements 8})
   (fn [addresses]
     (gen/fmap (fn [labels]
                 (mapv (fn [address label] {:address address :label label})
                       addresses
                       labels))
               (gen/vector non-hex-label-gen (count addresses))))))

(defn- address-fragment-query-gen
  [watchlist]
  (gen/one-of
   [(gen/fmap (fn [{:keys [query]}] query)
              (gen/bind (gen/tuple (gen/choose 0 (dec (count watchlist)))
                                   (gen/elements [:upper :lower :same])
                                   (gen/choose 0 1000)
                                   (gen/choose 1 12))
                        (fn [[idx mode start len]]
                          (gen/return
                           {:query (cased (non-blank-piece (:address (nth watchlist idx)) start len)
                                          mode)}))))
    (gen/fmap #(apply str %)
              (gen/vector (gen/elements (seq "0123456789abcdefABCDEF")) 1 6))]))

(def ^:private non-hex-label-watchlist-with-address-query-gen
  (gen/bind non-hex-label-watchlist-gen
            (fn [watchlist]
              (gen/fmap (fn [query] [watchlist query])
                        (address-fragment-query-gen watchlist)))))

(defn- address-fragment-oracle
  [query entry]
  (let [lowered (str/lower-case query)]
    (or (str/includes? (str/lower-case (str (:label entry))) lowered)
        (str/includes? (:address entry) lowered))))

(def ^:private non-blank-query-gen
  (gen/such-that
   (complement str/blank?)
   (gen/one-of
    [(gen/fmap #(apply str %)
               (gen/vector (gen/elements (seq "abcXYZ019 #!")) 1 12))
     (gen/fmap #(str "0x" (apply str %))
               (gen/vector (gen/elements (seq "0123456789abcdef")) 0 40))])
   100))

(defn- modal-view
  [watchlist ui-overrides]
  (modal/spectate-mode-modal-view
   {:account-context {:spectate-mode {:active? true :address active-address}
                      :spectate-ui (merge {:modal-open? true
                                           :anchor {:left 32 :right 552 :top 84 :bottom 124
                                                    :viewport-width 1280 :viewport-height 900}
                                           :label ""
                                           :editing-watchlist-address nil
                                           :search-error nil}
                                          ui-overrides)
                      :watchlist watchlist}
    :wallet {}}))

(defn- row-nodes
  [view]
  (hiccup/find-all-nodes view #(= "spectate-mode-watchlist-row" (get-in % [1 :data-role]))))

(defn- row-address-texts
  [view]
  (mapv (fn [row]
          (apply str (hiccup/collect-strings
                      (hiccup/find-by-data-role row "spectate-mode-watchlist-address"))))
        (row-nodes view)))

(defn- short-addresses
  [entries]
  (mapv (comp wallet/short-addr :address) entries))

(deftest substring-of-label-or-address-always-matches-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[_ {:keys [entry query]}] watchlist-with-query-gen]
                  (and (not (str/blank? query))
                       (search/entry-matches-query? (search/normalized-query query) entry)
                       (search/entry-matches-query?
                        (search/normalized-query (str "  " query "  ")) entry))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest symbol-only-query-matches-no-entry-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [watchlist watchlist-gen]
                  (not-any? #(search/entry-matches-query? (search/normalized-query "#!") %)
                            watchlist)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest view-keeps-every-entry-containing-the-query-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [[watchlist {:keys [entry query]}] watchlist-with-query-gen]
                  (let [texts (set (row-address-texts (modal-view watchlist {:search query})))
                        lowered (str/lower-case query)
                        expected (filter (fn [e]
                                           (or (str/includes? (str/lower-case (str (:label e))) lowered)
                                               (str/includes? (:address e) lowered)))
                                         watchlist)]
                    (and (contains? texts (wallet/short-addr (:address entry)))
                         (every? #(contains? texts %) (short-addresses expected))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest view-drops-entries-when-query-matches-nothing-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [watchlist watchlist-gen]
                  (let [view (modal-view watchlist {:search "#!"})]
                    (and (empty? (row-nodes view))
                         (= "No saved addresses match this search."
                            (apply str (hiccup/collect-strings
                                        (hiccup/find-by-data-role view "spectate-mode-watchlist-empty"))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest view-keeps-all-rows-for-blank-edit-and-prefilled-search-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [watchlist watchlist-gen
                               blank (gen/fmap #(apply str %)
                                               (gen/vector (gen/elements [\space \tab]) 0 4))]
                  (let [all (short-addresses watchlist)]
                    (and (= all (row-address-texts (modal-view watchlist {:search blank})))
                         (= all (row-address-texts
                                 (modal-view watchlist {:search "#!"
                                                        :editing-watchlist-address edited-address})))
                         (= all (row-address-texts
                                 (modal-view watchlist {:search "#!"
                                                        :search-auto-prefilled? true})))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest empty-saved-watchlist-keeps-saved-nothing-message-under-search-property-test
  (let [result (tc/quick-check
                50
                (prop/for-all [query non-blank-query-gen]
                  (= "No spectated addresses saved yet."
                     (apply str (hiccup/collect-strings
                                 (hiccup/find-by-data-role
                                  (modal-view [] {:search query})
                                  "spectate-mode-watchlist-empty"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest address-fragment-query-matches-exactly-the-entries-containing-it-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[watchlist query] non-hex-label-watchlist-with-address-query-gen]
                  (every? (fn [entry]
                            (= (address-fragment-oracle query entry)
                               (search/entry-matches-query? (search/normalized-query query) entry)))
                          watchlist)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest view-renders-exactly-the-entries-containing-the-address-fragment-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [[watchlist query] non-hex-label-watchlist-with-address-query-gen]
                  (let [view (modal-view watchlist {:search query})
                        expected (filterv #(address-fragment-oracle query %) watchlist)
                        empty-text (apply str (hiccup/collect-strings
                                               (hiccup/find-by-data-role
                                                view "spectate-mode-watchlist-empty")))]
                    (and (= (short-addresses expected) (row-address-texts view))
                         (if (empty? expected)
                           (= "No saved addresses match this search." empty-text)
                           (= "" empty-text))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
