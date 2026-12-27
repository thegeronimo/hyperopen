#!/usr/bin/env bb

(ns dev.check-nested-tests-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is run-tests]]
            [dev.check-nested-tests :as nested]))

(defn- check
  [text]
  (let [root (.toFile (java.nio.file.Files/createTempDirectory
                       "nested-tests-check"
                       (make-array java.nio.file.attribute.FileAttribute 0)))
        file (io/file root "test/app/fx_test.cljs")]
    (try
      (io/make-parents file)
      (spit file text)
      (nested/check-repo (.getPath root))
      (finally
        (run! io/delete-file (reverse (file-seq root)))))))

(deftest reports-a-deftest-inside-another-form
  (is (= ["test/app/fx_test.cljs:3 - deftest inner-test stands inside another form, so it never runs; close the form before it"]
         (check "(ns app.fx-test)\n(deftest outer-test\n  (deftest inner-test (is true)))")))
  (is (= 1 (count (check "(let [x 1]\n  (cljs.test/deftest inner-test (is x)))")))))

(deftest allows-top-level-deftests
  (is (empty? (check "(deftest a-test (is true))\n(do (deftest b-test (is true)))\n#?(:cljs (deftest c-test (is true)))"))))

(deftest reports-a-file-it-cannot-parse
  (is (= 1 (count (check "(deftest a-test")))))

(defn -main
  [& _args]
  (let [{:keys [fail error]} (run-tests 'dev.check-nested-tests-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
