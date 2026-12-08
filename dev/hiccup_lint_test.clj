#!/usr/bin/env bb

(ns dev.hiccup-lint-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [dev.hiccup-lint :as lint]))

(def ^:private style-entries-gen
  (gen/vector-distinct-by
   first
   (gen/tuple (gen/fmap #(str "--" %) (gen/not-empty gen/string-alphanumeric))
              gen/boolean
              (gen/fmap #(str % "%") (gen/choose 0 100)))
   {:min-elements 1 :max-elements 6}))

(def ^:private enclosing-forms
  {:top-level {:open [] :close []}
   :defn-let-when {:open ["(defn slider [pct]"
                          "  (let [progress (str pct \"%\")]"
                          "    (when (pos? pct)"]
                   :close ["    )))"]}
   :for-body {:open ["(for [pct [0 25 50 75 100]]"] :close [")"]}
   :cond-arrow {:open ["(cond-> [:div]" "  open?"] :close [")"]}
   :hiccup-child {:open ["[:div {:class [\"relative\" \"flex-1\"]}"] :close ["]"]}
   :set-member {:open ["#{"] :close ["}"]}
   :map-value {:open ["{:slider"] :close ["}"]}})

(def ^:private style-layout-gen
  (gen/hash-map :entries style-entries-gen
                :leading-blank-lines (gen/choose 0 4)
                :enclosing (gen/vector (gen/elements (keys enclosing-forms)) 0 3)
                :preceding-ns? gen/boolean
                :decoy-attr? gen/boolean
                :decoy-comment? gen/boolean))

(defn- style-entry-line
  [[name string-key? value]]
  (str "         "
       (if string-key? (pr-str name) (str ":" name))
       " "
       (pr-str value)))

(defn- style-source-lines
  [{:keys [entries leading-blank-lines enclosing preceding-ns? decoy-attr? decoy-comment?]}]
  (let [wrappers (map enclosing-forms enclosing)]
    (vec (concat (when preceding-ns?
                   ["(ns sample.view"
                    "  (:require [clojure.string :as str]))"])
                 (repeat leading-blank-lines "")
                 (when decoy-comment?
                   ["; [:input {:style {\"--commented-progress\" \"1%\"}}]"])
                 (mapcat :open wrappers)
                 ["[:input {:type \"range\""]
                 (when decoy-attr?
                   ["        :data-attrs {\"--decoy-progress\" \"1%\"}"])
                 ["        :style {"]
                 (map (fn [entry] [::entry entry]) entries)
                 ["        }}]"]
                 (mapcat :close (reverse wrappers))))))

(defn- render-style-source
  [lines]
  (->> lines
       (map (fn [line]
              (if (vector? line)
                (style-entry-line (second line))
                line)))
       (str/join "\n")))

(defn- expected-string-key-violations
  [file-path lines]
  (set (keep-indexed (fn [idx line]
                       (when (vector? line)
                         (let [[name string-key? _] (second line)]
                           (when string-key?
                             {:file-path file-path
                              :line (inc idx)
                              :literal name}))))
                     lines)))

(defn- keyword-keys-only
  [layout]
  (update layout :entries #(mapv (fn [[name _ value]] [name false value]) %)))

(defn- violations-in-temp-source-file
  [source]
  (let [file (java.io.File/createTempFile "hiccup-lint-style" ".cljs")
        file-path (.getPath file)]
    (try
      (spit file source)
      {:file-path file-path
       :violations (lint/style-map-string-key-violations-in-file file-path)}
      (finally
        (.delete file)))))

(deftest nested-style-map-string-keys-are-reported-with-line-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [layout style-layout-gen]
                  (let [lines (style-source-lines layout)
                        {:keys [file-path violations]} (violations-in-temp-source-file
                                                        (render-style-source lines))
                        expected (expected-string-key-violations file-path lines)]
                    (and (= (count expected) (count violations))
                         (= expected (set violations))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest nested-style-map-keyword-only-custom-properties-pass-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [layout (gen/fmap keyword-keys-only style-layout-gen)]
                  (empty? (lint/style-map-string-key-violations-in-text
                           "sample.cljs"
                           (render-style-source (style-source-lines layout))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest class-attrs-detects-space-separated-string-literals
  (let [text (str "[:div {:class [\"opacity-0 scale-y-95\" \"opacity-0\"]}]\n"
                  "[:div {:class :some-token}]")
        violations (lint/class-violations-in-text "sample.cljs" text)]
    (is (= [{:file-path "sample.cljs"
             :line 1
             :literal "opacity-0 scale-y-95"}]
           violations))))

(deftest class-attrs-ignores-comments-and-non-space-literals
  (let [text (str "; :class [\"opacity-0 scale-y-95\"]\n"
                  "[:div {:title \":class \\\"opacity-0 scale-y-95\\\"\""
                  "       :class [\"opacity-0\" class-token]}]\n")
        violations (lint/class-violations-in-text "sample.cljs" text)]
    (is (empty? violations))))

(deftest style-map-detects-string-keys-only-in-literal-style-maps
  (let [text (str "[:div {:style {\"--slider-progress\" \"10%\" :color \"red\"}}]\n"
                  "[:div {:style style-map-token}]\n"
                  "[:div {:style {:--order-size-slider-progress \"10%\"}}]\n")
        violations (lint/style-map-string-key-violations-in-text "sample.cljs" text)]
    (is (= [{:file-path "sample.cljs"
             :line 1
             :literal "--slider-progress"}]
           violations))))

(deftest style-map-ignores-comments-and-strings
  (let [text (str "; :style {\"--slider-progress\" \"10%\"}\n"
                  "[:div {:title \":style {\\\"--slider-progress\\\" \\\"10%\\\"}\""
                  "       :style {:color \"red\"}}]\n")
        violations (lint/style-map-string-key-violations-in-text "sample.cljs" text)]
    (is (empty? violations))))

(deftest fragment-tags-are-reported-with-their-line
  (let [text (str "(defn render [links]\n"
                  "  [:div\n"
                  "   (when (seq links)\n"
                  "     [:<>\n"
                  "      [:span \"a\"]\n"
                  "      [:span \"b\"]])])\n")
        violations (lint/fragment-violations-in-text "sample.cljs" text)]
    (is (= [{:file-path "sample.cljs" :line 4 :literal ":<>"}]
           violations))))

(deftest fragment-check-ignores-comments-and-strings
  (let [text (str ";; never write [:<> [:span \"a\"]]\n"
                  "(defn render []\n"
                  "  [:div {:title \"[:<>]\"}\n"
                  "   [:span \"ok\"]])\n")
        violations (lint/fragment-violations-in-text "sample.cljs" text)]
    (is (empty? violations))))

(deftest fragment-check-finds-every-occurrence-including-nested
  (let [text (str "[:div\n"
                  " [:<>\n"
                  "  [:section\n"
                  "   [:<> [:span \"x\"]]]]]\n")
        violations (lint/sort-violations
                    (lint/fragment-violations-in-text "sample.cljs" text))]
    (is (= [2 4] (mapv :line violations)))))

(deftest the-repo-source-tree-has-no-fragment-tags
  (is (zero? (lint/check-hiccup-fragments!))))

(deftest misspelled-attrs-are-reported-in-literal-maps-and-assoc-calls
  (let [text (str "[:div {:tab-index 0}]\n"
                  "(cond-> attrs\n"
                  "  disabled? (assoc :tab-index -1))\n"
                  "[:div {:tabindex 0}]\n")
        violations (lint/sort-violations
                    (lint/misspelled-attr-violations-in-text "sample.cljs" text))]
    (is (= [{:file-path "sample.cljs" :line 1 :literal ":tab-index"}
            {:file-path "sample.cljs" :line 3 :literal ":tab-index"}]
           violations))))

(deftest misspelled-attrs-ignore-comments-and-strings
  (let [text (str ";; never write {:tab-index 0}\n"
                  "[:div {:title \":tab-index\" :tabindex \"0\"}]\n")]
    (is (empty? (lint/misspelled-attr-violations-in-text "sample.cljs" text)))))

(deftest the-repo-source-tree-has-no-misspelled-attrs
  (is (zero? (lint/check-misspelled-attrs!))))

(defn -main
  [& _args]
  (let [{:keys [fail error]} (run-tests 'dev.hiccup-lint-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
