#!/usr/bin/env bb

(ns dev.check-nested-tests
  (:require [clojure.java.io :as io]
            [dev.check-with-redefs-arity :as source]))

(defn- deftest-form?
  [form]
  (and (seq? form)
       (symbol? (first form))
       (= "deftest" (name (first form)))))

(defn- nested-deftests
  [form]
  (if (and (seq? form) (= 'do (first form)))
    (mapcat nested-deftests (rest form))
    (->> (tree-seq coll? seq form)
         rest
         (filter deftest-form?))))

(defn- file-errors
  [root path]
  (try
    (vec (for [form (source/read-forms (io/file root path))
               nested (nested-deftests form)]
           (str path ":" (:row (meta nested)) " - deftest " (second nested)
                " stands inside another form, so it never runs; close the form before it")))
    (catch Exception ex
      [(str path ":1 - could not parse: " (ex-message ex))])))

(defn check-repo
  [root]
  (vec (mapcat #(file-errors root %) (source/source-files-under root "test"))))

(defn -main
  [& [root]]
  (let [errors (check-repo (or root "."))]
    (run! println errors)
    (when (empty? errors)
      (println "nested deftest check passed."))
    (System/exit (if (empty? errors) 0 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
