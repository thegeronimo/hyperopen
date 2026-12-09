(ns hyperopen.views.spectate-mode-modal-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.spectate-mode-modal :as modal]))

(def ^:private hex-digit-gen
  (gen/elements (vec "0123456789abcdef")))

(def ^:private address-gen
  (gen/fmap #(str "0x" (apply str %))
            (gen/vector hex-digit-gen 40)))

(def ^:private watchlist-gen
  (gen/let [addresses (gen/vector-distinct address-gen {:min-elements 1 :max-elements 8})
            labels (gen/vector (gen/elements ["" "Desk" "Cold" "Fund"])
                               (count addresses))
            active-index (gen/choose 0 (dec (count addresses)))]
    {:watchlist (mapv (fn [address label] {:address address :label label})
                      addresses
                      labels)
     :active-address (nth addresses active-index)}))

(defn- modal-state
  [{:keys [watchlist active-address]}]
  {:account-context {:spectate-mode {:active? true
                                      :address active-address}
                     :spectate-ui {:modal-open? true
                                   :anchor {:left 32
                                            :right 552
                                            :top 84
                                            :bottom 124
                                            :viewport-width 1280
                                            :viewport-height 900}
                                   :search ""
                                   :label ""
                                   :editing-watchlist-address nil
                                   :search-error nil}
                     :watchlist watchlist}
   :wallet {}})

(defn- watchlist-node
  [view-node]
  (hiccup/find-first-node
   view-node
   #(= "spectate-mode-watchlist" (get-in % [1 :data-role]))))

(deftest watchlist-rows-render-as-direct-li-children-of-the-ul-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [model watchlist-gen]
                  (let [view-node (modal/spectate-mode-modal-view (modal-state model))
                        ul (watchlist-node view-node)
                        children (vec (hiccup/node-children ul))
                        strings (hiccup/collect-strings view-node)]
                    (and (= :ul (first ul))
                         (= (count (:watchlist model)) (count children))
                         (every? #(and (vector? %) (= :li (first %))) children)
                         (not-any? #(str/starts-with? % "[[:li") strings)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
