#!/usr/bin/env bb

(ns dev.check-namespace-boundaries-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
            [dev.check-namespace-boundaries :as boundaries]))

(def test-today
  (java.time.LocalDate/of 2026 3 25))

(defn test-config
  ([] (test-config {}))
  ([overrides]
   (merge {:exceptions-path "dev/namespace_boundary_exceptions.edn"
           :source-dirs ["src"]
           :today test-today}
          overrides)))

(defn delete-recursive!
  [file]
  (when (.exists file)
    (doseq [child (reverse (file-seq file))]
      (.delete child))))

(defn with-temp-repo
  [f]
  (let [tmp-path (java.nio.file.Files/createTempDirectory "namespace-boundary-check" (make-array java.nio.file.attribute.FileAttribute 0))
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

(defn ns-form
  [ns-name require-vectors]
  (str "(ns " ns-name "\n"
       "  (:require " (str/join "\n            " require-vectors) "))\n"))

(defn write-boundary-exceptions!
  [root entries]
  (write-file! root "dev/namespace_boundary_exceptions.edn" (str (pr-str entries) "\n")))

(deftest required-namespaces-ignores-nested-refer-vectors
  (let [text (ns-form "hyperopen.sample"
                      ["[clojure.string :as str]"
                       "[hyperopen.views.chart.hover :as hover]"
                       "[hyperopen.foo :refer [a b]]"])]
    (is (= ["clojure.string" "hyperopen.views.chart.hover" "hyperopen.foo"]
           (boundaries/required-namespaces text)))))

(deftest passing-repo-has-no-errors
  (with-temp-repo
    (fn [root]
      (write-file! root
                   "src/hyperopen/views/app_view.cljs"
                   (ns-form "hyperopen.views.app-view" ["[hyperopen.views.chart.hover :as hover]"]))
      (write-file! root
                   "src/hyperopen/app/bootstrap.cljs"
                   (ns-form "hyperopen.app.bootstrap" ["[hyperopen.views.app-view :as app-view]"]))
      (write-file! root
                   "src/hyperopen/app/other.cljs"
                   (ns-form "hyperopen.app.other" ["[hyperopen.ui.chart.hover :as hover]"]))
      (write-boundary-exceptions! root [{:path "src/hyperopen/app/bootstrap.cljs"
                                         :import-ns "hyperopen.views.app-view"
                                         :owner "platform"
                                         :reason "Temporary bridge to root view"
                                         :retire-by "2026-06-30"}])
      (is (empty? (boundaries/check-repo root (test-config)))))))

(deftest forbidden-non-view-import-to-views-is-reported
  (with-temp-repo
    (fn [root]
      (write-file! root
                   "src/hyperopen/portfolio/actions.cljs"
                   (ns-form "hyperopen.portfolio.actions" ["[hyperopen.views.chart.hover :as hover]"]))
      (write-boundary-exceptions! root [])
      (let [codes (set (map :code (boundaries/check-repo root (test-config))))]
        (is (contains? codes :missing-boundary-exception))))))

(deftest forbidden-domain-import-to-views-is-reported-even-with-exception
  (with-temp-repo
    (fn [root]
      (write-file! root
                   "src/hyperopen/funding/domain/modal_state.cljs"
                   (ns-form "hyperopen.funding.domain.modal-state" ["[hyperopen.views.chart.hover :as hover]"]))
      (write-boundary-exceptions! root [{:path "src/hyperopen/funding/domain/modal_state.cljs"
                                         :import-ns "hyperopen.views.chart.hover"
                                         :owner "platform"
                                         :reason "Should never be allowed"
                                         :retire-by "2026-06-30"}])
      (let [codes (set (map :code (boundaries/check-repo root (test-config))))]
        (is (contains? codes :forbidden-domain-view-import))
        (is (contains? codes :boundary-exception-forbidden))))))

(deftest malformed-boundary-exception-entry-is-reported
  (with-temp-repo
    (fn [root]
      (write-file! root
                   "src/hyperopen/portfolio/actions.cljs"
                   (ns-form "hyperopen.portfolio.actions" ["[hyperopen.views.chart.hover :as hover]"]))
      (write-boundary-exceptions! root [{:path "src/hyperopen/portfolio/actions.cljs"
                                         :import-ns "hyperopen.foo"
                                         :owner ""
                                         :reason " "
                                         :retire-by "nope"}])
      (let [codes (set (map :code (boundaries/check-repo root (test-config))))]
        (is (contains? codes :invalid-boundary-exception))))))

(deftest expired-boundary-exception-is-reported
  (with-temp-repo
    (fn [root]
      (write-file! root
                   "src/hyperopen/portfolio/actions.cljs"
                   (ns-form "hyperopen.portfolio.actions" ["[hyperopen.views.chart.hover :as hover]"]))
      (write-boundary-exceptions! root [{:path "src/hyperopen/portfolio/actions.cljs"
                                         :import-ns "hyperopen.views.chart.hover"
                                         :owner "platform"
                                         :reason "Temporary bridge"
                                         :retire-by "2026-03-01"}])
      (let [findings (boundaries/check-repo root (test-config))]
        (is (= [:expired-boundary-exception] (mapv :code findings)))
        (is (boundaries/passed? findings))))))

(deftest stale-boundary-exception-is-reported-when-import-is-removed
  (with-temp-repo
    (fn [root]
      (write-file! root
                   "src/hyperopen/portfolio/actions.cljs"
                   (ns-form "hyperopen.portfolio.actions" ["[hyperopen.ui.chart.hover :as hover]"]))
      (write-boundary-exceptions! root [{:path "src/hyperopen/portfolio/actions.cljs"
                                         :import-ns "hyperopen.views.chart.hover"
                                         :owner "platform"
                                         :reason "Temporary bridge"
                                         :retire-by "2026-06-30"}])
      (let [codes (set (map :code (boundaries/check-repo root (test-config))))]
        (is (contains? codes :stale-boundary-exception))))))

(deftest boundary-exception-must-match-exact-import
  (with-temp-repo
    (fn [root]
      (write-file! root
                   "src/hyperopen/portfolio/actions.cljs"
                   (ns-form "hyperopen.portfolio.actions" ["[hyperopen.views.chart.hover :as hover]"]))
      (write-boundary-exceptions! root [{:path "src/hyperopen/portfolio/actions.cljs"
                                         :import-ns "hyperopen.views.account-info.sort-kernel"
                                         :owner "platform"
                                         :reason "Temporary bridge"
                                         :retire-by "2026-06-30"}])
      (let [codes (set (map :code (boundaries/check-repo root (test-config))))]
        (is (contains? codes :missing-boundary-exception))
        (is (contains? codes :stale-boundary-exception))))))

(defn rule-errors
  [root files]
  (doseq [[rel-path text] files]
    (write-file! root rel-path text))
  (write-boundary-exceptions! root [])
  (boundaries/check-repo root (test-config)))

(defn rule-codes
  [root files]
  (set (map :code (rule-errors root files))))

(defn flagged-paths
  [errors code]
  (set (keep #(when (= code (:code %)) (:path %)) errors)))

(defn ns-with-body
  [ns-name require-vectors body]
  (str (ns-form ns-name require-vectors) "\n" body "\n"))

(deftest required-namespaces-reads-strings-macros-and-prefix-lists
  (let [text (str "(ns hyperopen.sample\n"
                  "  (:require [\"osqp\" :as osqp-js]\n"
                  "            (hyperopen.util [alpha :as alpha] beta))\n"
                  "  (:require-macros [hyperopen.workbench.macros :as m]))\n")]
    (is (= ["osqp" "hyperopen.util.alpha" "hyperopen.util.beta" "hyperopen.workbench.macros"]
           (boundaries/required-namespaces text)))))

(deftest unparseable-namespace-is-reported
  (with-temp-repo
    (fn [root]
      (is (contains? (rule-codes root {"src/hyperopen/broken.cljs" "(ns hyperopen.broken\n  (:require [clojure.string :as str])"})
                     :unparseable-namespace)))))

(deftest workbench-import-from-src-is-reported
  (with-temp-repo
    (fn [root]
      (is (contains? (rule-codes root {"src/hyperopen/portfolio/actions.cljs"
                                       (ns-form "hyperopen.portfolio.actions" ["[hyperopen.workbench.support.state :as ws]"])})
                     :forbidden-workbench-import)))))

(deftest workbench-like-name-outside-workbench-tree-is-allowed
  (with-temp-repo
    (fn [root]
      (is (empty? (rule-codes root {"src/hyperopen/portfolio/actions.cljs"
                                    (ns-form "hyperopen.portfolio.actions" ["[hyperopen.workbenches.state :as ws]"])}))))))

(deftest core-entrypoint-import-is-reported
  (with-temp-repo
    (fn [root]
      (is (contains? (rule-codes root {"src/hyperopen/views/header.cljs"
                                       (ns-form "hyperopen.views.header" ["[hyperopen.core :as core]"])})
                     :forbidden-core-import)))))

(deftest core-compat-import-is-allowed
  (with-temp-repo
    (fn [root]
      (is (empty? (rule-codes root {"src/hyperopen/views/header.cljs"
                                    (ns-form "hyperopen.views.header" ["[hyperopen.core.compat :as compat]"])}))))))

(deftest solver-import-outside-worker-is-reported
  (with-temp-repo
    (fn [root]
      (let [errors (rule-errors root {"src/hyperopen/views/portfolio/optimizer.cljs"
                                    (ns-form "hyperopen.views.portfolio.optimizer" ["[\"osqp\" :as osqp-js]"])
                                    "src/hyperopen/portfolio/optimizer/application/run.cljs"
                                    (ns-form "hyperopen.portfolio.optimizer.application.run"
                                             ["[hyperopen.portfolio.optimizer.infrastructure.solver-adapter :as solver]"])})]
        (is (= #{"src/hyperopen/views/portfolio/optimizer.cljs"
                 "src/hyperopen/portfolio/optimizer/application/run.cljs"}
               (flagged-paths errors :forbidden-solver-import)))))))

(deftest solver-import-from-worker-and-infrastructure-is-allowed
  (with-temp-repo
    (fn [root]
      (is (empty? (rule-codes root {"src/hyperopen/portfolio/optimizer/worker.cljs"
                                    (ns-form "hyperopen.portfolio.optimizer.worker"
                                             ["[hyperopen.portfolio.optimizer.infrastructure.solver-adapter :as solver]"])
                                    "src/hyperopen/portfolio/optimizer/infrastructure/quadprog.cljs"
                                    (ns-form "hyperopen.portfolio.optimizer.infrastructure.quadprog" ["[\"quadprog\" :as quadprog-js]"])}))))))

(deftest domain-effectful-import-is-reported
  (with-temp-repo
    (fn [root]
      (let [errors (rule-errors root {"src/hyperopen/funding/domain/policy.cljs"
                                    (ns-form "hyperopen.funding.domain.policy" ["[hyperopen.api.default :as api]"])
                                    "src/hyperopen/trade/domain/rules.cljs"
                                    (ns-form "hyperopen.trade.domain.rules" ["[hyperopen.trade.infrastructure.http :as http]"])})]
        (is (= #{"src/hyperopen/funding/domain/policy.cljs"
                 "src/hyperopen/trade/domain/rules.cljs"}
               (flagged-paths errors :forbidden-domain-effect-import)))))))

(deftest domain-pure-import-is-allowed
  (with-temp-repo
    (fn [root]
      (is (empty? (rule-codes root {"src/hyperopen/funding/domain/policy.cljs"
                                    (ns-form "hyperopen.funding.domain.policy"
                                             ["[hyperopen.funding.domain.math :as math]"
                                              "[hyperopen.application.platform-free :as free]"])}))))))

(deftest domain-side-effect-global-is-reported
  (with-temp-repo
    (fn [root]
      (is (contains? (rule-codes root {"src/hyperopen/funding/domain/policy.cljs"
                                       (ns-with-body "hyperopen.funding.domain.policy" []
                                                     "(defn later [f] (js/setTimeout f 10))")})
                     :forbidden-domain-js-global)))))

(deftest domain-property-access-global-is-reported
  (with-temp-repo
    (fn [root]
      (is (= #{"src/hyperopen/funding/domain/a.cljs"
               "src/hyperopen/funding/domain/b.cljs"
               "src/hyperopen/funding/domain/c.cljs"}
             (flagged-paths
              (rule-errors root {"src/hyperopen/funding/domain/a.cljs"
                                 (ns-with-body "hyperopen.funding.domain.a" []
                                               "(defn a [g] (.-document g))")
                                 "src/hyperopen/funding/domain/b.cljs"
                                 (ns-with-body "hyperopen.funding.domain.b" []
                                               "(defn b [g] (.-fetch g))")
                                 "src/hyperopen/funding/domain/c.cljs"
                                 (ns-with-body "hyperopen.funding.domain.c" []
                                               "(defn c [g f] (.setTimeout g f 1))")})
              :forbidden-domain-js-global))))))

(deftest solver-import-uses-npm-package-root
  (with-temp-repo
    (fn [root]
      (is (= #{"src/hyperopen/views/a.cljs" "src/hyperopen/views/b.cljs"}
             (flagged-paths
              (rule-errors root {"src/hyperopen/views/a.cljs"
                                 (ns-form "hyperopen.views.a" ["[\"osqp/dist/osqp.js\" :as o]"])
                                 "src/hyperopen/views/b.cljs"
                                 (ns-form "hyperopen.views.b" ["[\"quadprog/lib/x\" :as q]"])})
              :forbidden-solver-import))))))

(deftest npm-package-root-strips-subpaths
  (is (= "@scope/pkg" (boundaries/npm-package-root "@scope/pkg/x")))
  (is (= "osqp" (boundaries/npm-package-root "osqp/dist/osqp.js"))))

(deftest solver-import-from-unrelated-infrastructure-is-reported
  (with-temp-repo
    (fn [root]
      (is (= #{"src/hyperopen/portfolio/optimizer/infrastructure/persistence.cljs"}
             (flagged-paths
              (rule-errors root {"src/hyperopen/portfolio/optimizer/infrastructure/persistence.cljs"
                                 (ns-form "hyperopen.portfolio.optimizer.infrastructure.persistence"
                                          ["[hyperopen.portfolio.optimizer.infrastructure.solver-adapter :as s]"])})
              :forbidden-solver-import))))))

(deftest domain-pure-global-is-allowed
  (with-temp-repo
    (fn [root]
      (is (empty? (rule-codes root {"src/hyperopen/funding/domain/policy.cljs"
                                    (ns-with-body "hyperopen.funding.domain.policy" []
                                                  "(defn root [x] (js/Math.sqrt x))\n(def note \"js/setTimeout in a string\")")}))))))

(deftest browser-storage-outside-platform-is-reported
  (with-temp-repo
    (fn [root]
      (doseq [body ["(defn read [] (.getItem js/localStorage \"k\"))"
                    "(defn read [] (.getItem js/window.sessionStorage \"k\"))"
                    "(defn open [] (.open (.-indexedDB js/globalThis) \"db\"))"
                    "(defn read [] (.. js/globalThis -localStorage (getItem \"k\")))"]]
        (is (contains? (rule-codes root {"src/hyperopen/trade/settings.cljs"
                                         (ns-with-body "hyperopen.trade.settings" [] body)})
                       :forbidden-browser-storage)
            body)))))

(deftest browser-storage-in-platform-and-allowlist-is-allowed
  (with-temp-repo
    (fn [root]
      (is (empty? (rule-codes root {"src/hyperopen/platform/indexed_db.cljs"
                                    (ns-with-body "hyperopen.platform.indexed-db" []
                                                  "(defn open [] (.open (.-indexedDB js/globalThis) \"db\"))")
                                    "src/hyperopen/wallet/agent_session.cljs"
                                    (ns-with-body "hyperopen.wallet.agent-session" []
                                                  "(defn storage [] (.-sessionStorage js/globalThis))")
                                    "src/hyperopen/trade/settings.cljs"
                                    (ns-with-body "hyperopen.trade.settings" []
                                                  "(defn read [localStorage] (:k localStorage))")}))))))

(deftest view-import-exceptions-warn-without-failing
  (with-temp-repo
    (fn [root]
      (doseq [file ["no_entry" "twice"]]
        (write-file! root
                     (str "src/hyperopen/example/" file ".cljs")
                     (ns-form (str "hyperopen.example." file) ["[hyperopen.views.chart.hover :as hover]"])))
      (write-file! root
                   "src/hyperopen/example/cleaned.cljs"
                   (ns-form "hyperopen.example.cleaned" ["[clojure.string :as str]"]))
      (let [entry (fn [file]
                    {:path (str "src/hyperopen/example/" file ".cljs")
                     :import-ns "hyperopen.views.chart.hover"
                     :owner "platform"
                     :reason "Temporary bridge"
                     :retire-by "2026-06-30"})]
        (write-boundary-exceptions! root [(entry "twice") (entry "twice")
                                          (entry "cleaned") (entry "gone")]))
      (let [findings (boundaries/check-repo root (test-config))]
        (is (= #{:missing-boundary-exception :duplicate-boundary-exception
                 :stale-boundary-exception :invalid-boundary-exception}
               (set (map :code findings))))
        (is (boundaries/passed? findings))))))

(deftest boundary-rules-without-exceptions-still-fail
  (doseq [[code path text]
          [[:forbidden-domain-view-import
            "src/hyperopen/funding/domain/modal_state.cljs"
            (ns-form "hyperopen.funding.domain.modal-state" ["[hyperopen.views.chart.hover :as hover]"])]
           [:forbidden-domain-effect-import
            "src/hyperopen/funding/domain/policy.cljs"
            (ns-form "hyperopen.funding.domain.policy" ["[hyperopen.platform :as platform]"])]
           [:forbidden-domain-js-global
            "src/hyperopen/funding/domain/clock.cljs"
            "(ns hyperopen.funding.domain.clock)\n(defn later [f] (js/setTimeout f 1))\n"]
           [:forbidden-browser-storage
            "src/hyperopen/trade/settings.cljs"
            "(ns hyperopen.trade.settings)\n(defn read [] (.getItem js/localStorage \"k\"))\n"]
           [:forbidden-workbench-import
            "src/hyperopen/example/a.cljs"
            (ns-form "hyperopen.example.a" ["[hyperopen.workbench.scenes :as scenes]"])]
           [:forbidden-core-import
            "src/hyperopen/example/b.cljs"
            (ns-form "hyperopen.example.b" ["[hyperopen.core :as core]"])]
           [:forbidden-solver-import
            "src/hyperopen/example/c.cljs"
            (ns-form "hyperopen.example.c" ["[\"osqp\" :as osqp]"])]
           [:unparseable-namespace
            "src/hyperopen/example/d.cljs"
            "(ns hyperopen.example.d"]]]
    (with-temp-repo
      (fn [root]
        (let [findings (do (write-file! root path text)
                           (write-boundary-exceptions! root [])
                           (boundaries/check-repo root (test-config)))]
          (is (= #{code} (set (map :code findings))))
          (is (not (boundaries/passed? findings))))))))

(deftest unusable-boundary-exceptions-file-fails
  (with-temp-repo
    (fn [root]
      (is (not (boundaries/passed? (boundaries/check-repo root (test-config)))))
      (write-file! root "dev/namespace_boundary_exceptions.edn" "[{:path")
      (is (not (boundaries/passed? (boundaries/check-repo root (test-config)))))
      (write-boundary-exceptions! root {})
      (is (not (boundaries/passed? (boundaries/check-repo root (test-config))))))))

(deftest report-groups-expired-exceptions-and-counts-errors
  (is (= ["Namespace boundary check passed."]
         (boundaries/report-lines [])))
  (is (= ["warning [expired-boundary-exception] 1 entry - boundary exception expired on 2026-03-01"
          "warning [stale-boundary-exception] src/b.cljs - remove it"
          "error [forbidden-core-import] src/a.cljs - not here"
          "Namespace boundary check failed: 1 error, 2 warnings."]
         (boundaries/report-lines
          [(boundaries/err :forbidden-core-import "src/a.cljs" "not here")
           (boundaries/err :stale-boundary-exception "src/b.cljs" "remove it")
           (boundaries/err :expired-boundary-exception "src/c.cljs" "boundary exception expired on 2026-03-01")]))))

(defn -main
  [& _args]
  (let [{:keys [fail error]} (run-tests 'dev.check-namespace-boundaries-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
