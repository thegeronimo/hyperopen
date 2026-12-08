#!/usr/bin/env bb

(ns dev.check-with-redefs-arity-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is run-tests]]
            [dev.check-with-redefs-arity :as arity]))

(defn delete-recursive!
  [file]
  (when (.exists file)
    (doseq [child (reverse (file-seq file))]
      (.delete child))))

(defn with-temp-repo
  [f]
  (let [tmp-path (java.nio.file.Files/createTempDirectory
                  "with-redefs-arity-check"
                  (make-array java.nio.file.attribute.FileAttribute 0))
        root (.toFile tmp-path)]
    (try
      (f (.getCanonicalPath root))
      (finally
        (delete-recursive! root)))))

(defn write-file!
  [root rel-path text]
  (let [f (io/file root rel-path)]
    (when-let [parent (.getParentFile f)]
      (.mkdirs parent))
    (spit f text)))

(def src-text
  "(ns app.fx)
(defn multi
  ([a] a)
  ([a b] [a b]))
(defn single
  [a]
  a)
(defn orphan
  ([a] a)
  ([a b] [a b]))
(defn shadowed
  ([a] a)
  ([a b] [a b]))
(defn calls-self
  ([a] (calls-self a 1))
  ([a b] [a b]))
(defn- hidden
  \"doc\"
  ([a] a)
  ([a b] [a b]))
(defn viewed
  ([a] a)
  ([a b] [a b]))
(defn view
  [x]
  [:div (viewed x)])
")

(def caller-text
  "(ns app.caller (:require [app.fx :as fx :refer [multi]]))
(defn go [] (fx/multi 1) (multi 2) (fx/hidden 3))
(defn as-value [] (let [f fx/orphan] (f 1)))
(defn local [shadowed] (shadowed 1))
")

(defn check
  [test-text & [allowlist]]
  (with-temp-repo
    (fn [root]
      (write-file! root "src/app/fx.cljs" src-text)
      (write-file! root "src/app/caller.cljs" caller-text)
      (write-file! root "test/app/fx_test.cljs" test-text)
      (when allowlist
        (write-file! root "dev/allow.edn" allowlist))
      (arity/check-repo root {:src-dir "src"
                              :test-dir "test"
                              :allowlist-path "dev/allow.edn"}))))

(defn test-ns
  [require-spec body]
  (str "(ns app.fx-test (:require [clojure.test :refer [deftest is]] " require-spec "))\n"
       "(deftest t " body ")\n"))

(deftest ignores-vars-src-only-references-as-values
  (is (empty? (check (test-ns "[app.fx :as fx]"
                              "(with-redefs [fx/orphan (fn [a] a)] (is true))")))))

(deftest ignores-self-calls-and-shadowed-locals
  (is (empty? (check (test-ns "[app.fx :as fx]"
                              "(with-redefs [fx/calls-self (fn [a] a) fx/shadowed (fn [a] a)] (is true))")))))

(deftest body-vectors-are-not-parameter-vectors
  (is (= ["app.fx/viewed"]
         (map :var (check (test-ns "[app.fx :as fx]"
                                   "(with-redefs [fx/viewed (fn [a] a)] (is true))"))))))

(deftest flags-multi-arity-stub-missing-a-called-arity
  (let [errors (check (test-ns "[app.fx :as fx]"
                               "(with-redefs [fx/multi (fn ([a b] a) ([a b c] a))] (is true))"))]
    (is (= ["app.fx/multi"] (map :var errors)))
    (is (re-find #"lacking arity 1" (:message (first errors))))))

(deftest multi-arity-stub-covering-called-arities-passes
  (is (empty? (check (test-ns "[app.fx :as fx]"
                              "(with-redefs [fx/multi (fn ([a] a) ([a b c] a))] (is true))")))))

(deftest variadic-body-covers-higher-arities
  (is (empty? (check (test-ns "[app.fx :as fx]"
                              "(with-redefs [fx/multi (fn ([a] a) ([a & more] a))] (is true))")))))

(deftest reports-call-site-location
  (let [errors (check (test-ns "[app.fx :as fx]"
                               "(with-redefs [fx/multi (fn [a] a)] (is true))"))]
    (is (re-find #"src/app/caller\.cljs:2" (:message (first errors))))))

(deftest flags-single-arity-fn
  (let [errors (check (test-ns "[app.fx :as fx]"
                               "(with-redefs [fx/multi (fn [a] a)] (is true))"))]
    (is (= 1 (count errors)))
    (is (= :single-arity-stub (:code (first errors))))
    (is (= "app.fx/multi" (:var (first errors))))
    (is (= "test/app/fx_test.cljs" (:path (first errors))))))

(deftest flags-reader-lambda
  (is (= 1 (count (check (test-ns "[app.fx :as fx]"
                                  "(with-redefs [fx/multi #(vector %)] (is true))"))))))

(deftest flags-variadic-single-body-fn
  (is (= 1 (count (check (test-ns "[app.fx :as fx]"
                                  "(with-redefs [fx/multi (fn [& args] args)] (is true))"))))))

(deftest flags-private-multi-arity-defn
  (is (= 1 (count (check (test-ns "[app.fx :as fx]"
                                  "(with-redefs [fx/hidden (fn [a] a)] (is true))"))))))

(deftest allows-multi-arity-stub
  (is (empty? (check (test-ns "[app.fx :as fx]"
                              "(with-redefs [fx/multi (fn ([a] a) ([a b] b))] (is true))")))))

(deftest allows-non-literal-stubs
  (is (empty? (check (test-ns "[app.fx :as fx]"
                              "(with-redefs [fx/multi (constantly 1)] (is true))")))))

(deftest allows-symbol-stub
  (is (empty? (check (test-ns "[app.fx :as fx]"
                              "(with-redefs [fx/multi identity] (is true))")))))

(deftest allows-single-arity-source-var
  (is (empty? (check (test-ns "[app.fx :as fx]"
                              "(with-redefs [fx/single (fn [a] a)] (is true))")))))

(deftest resolves-alias-and-fully-qualified-names
  (is (= 1 (count (check (test-ns "[app.fx :as effects]"
                                  "(with-redefs [effects/multi (fn [a] a)] (is true))")))))
  (is (= 1 (count (check (test-ns "[app.fx]"
                                  "(with-redefs [app.fx/multi (fn [a] a)] (is true))"))))))

(deftest resolves-refer
  (is (= 1 (count (check (test-ns "[app.fx :refer [multi]]"
                                  "(with-redefs [multi (fn [a] a)] (is true))")))))
  (is (empty? (check (test-ns "[app.fx :refer [single]]"
                              "(with-redefs [multi (fn [a] a)] (is true))")))))

(deftest ignores-unrelated-namespaces
  (is (empty? (check (test-ns "[other.fx :as fx]"
                              "(with-redefs [fx/multi (fn [a] a)] (is true))")))))

(deftest checks-every-binding-in-a-vector
  (let [errors (check (test-ns "[app.fx :as fx]"
                               "(with-redefs [fx/single (fn [a] a) fx/multi (fn [a] a)] (is true))"))]
    (is (= ["app.fx/multi"] (map :var errors)))))

(deftest allowlist-suppresses-existing-violations
  (is (empty? (check (test-ns "[app.fx :as fx]"
                              "(with-redefs [fx/multi (fn [a] a)] (is true))")
                     "[{:path \"test/app/fx_test.cljs\" :var \"app.fx/multi\" :reason \"legacy\"}]"))))

(defn -main
  [& _args]
  (let [{:keys [fail error]} (run-tests 'dev.check-with-redefs-arity-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
