(ns hyperopen.release.build-test
  (:require [cljs.test :refer-macros [are deftest is testing]]
            [clojure.string :as str]
            [hyperopen.release.build :as build]))

(def ^:private deployed-at "2026-12-31T15:11:55.431Z")
(def ^:private deployed-ms (.getTime (js/Date. deployed-at)))

(deftest normalize-build-reads-maps-and-page-objects-test
  (let [expected {:sha "c0e39fc51aa" :short "c0e39fc" :branch "main" :message "Fix it"
                  :deployed-at deployed-at :env "prod" :region "global"}]
    (is (= expected (build/normalize-build {:sha "c0e39fc51aa" :branch "main" :message "Fix it"
                                            :deployedAt deployed-at :env "PROD"}
                                           nil)))
    (is (= expected (build/normalize-build #js {:sha "c0e39fc51aa" :branch "main" :message "Fix it"
                                                :deployedAt deployed-at :env "prod"}
                                           nil)))))

(deftest normalize-build-does-not-invent-what-it-does-not-know-test
  (testing "no release time stays unknown"
    (is (nil? (:deployed-at (build/normalize-build nil "c0e39fc51aa"))))
    (is (nil? (:deployed-at (build/normalize-build {:sha "c0e39fc51aa" :deployedAt "soon"} nil)))))
  (testing "a page that is not a hash is no build"
    (is (nil? (build/normalize-build nil "<!DOCTYPE html>")))
    (is (nil? (build/normalize-build nil nil)))))

(deftest relative-time-shows-the-largest-whole-unit-test
  (are [minutes text] (= text (build/relative-time (+ deployed-ms (* minutes 60000)) deployed-at))
    -5 "just now"
    0 "just now"
    7 "7m ago"
    59 "59m ago"
    60 "1h ago"
    119 "1h ago"
    1439 "23h ago"
    1440 "1d ago"
    4000 "2d ago")
  (is (nil? (build/relative-time deployed-ms nil)))
  (is (nil? (build/relative-time deployed-ms "soon"))))

(deftest later-release-needs-another-hash-and-a-later-time-test
  (let [running {:sha "aaaaaaa" :deployed-at "2026-12-31T10:00:00Z"}]
    (are [expected candidate] (= expected (build/later-release? running candidate))
      true {:sha "bbbbbbb" :deployed-at "2026-12-31T10:00:01Z"}
      false {:sha "bbbbbbb" :deployed-at "2026-12-31T09:59:59Z"}
      false {:sha "aaaaaaa" :deployed-at "2026-12-31T11:00:00Z"}
      false {:sha "bbbbbbb" :deployed-at nil}
      false nil)
    (is (false? (build/later-release? (dissoc running :deployed-at)
                                      {:sha "bbbbbbb" :deployed-at "2026-12-31T10:00:01Z"})))))

(deftest what-changed-turns-commit-subjects-into-sentences-test
  (are [text subject] (= text (build/what-changed {:message subject}))
    "Look up vault history points without walking the whole list"
    "Look up vault history points without walking the whole list"

    "The risk view's tooltips, loading state and reliable reminders"
    "Merge the risk view's tooltips, loading state and reliable reminders"

    "Keep orders per account"
    "Merge branch 'feature/orders' of origin: keep orders per account"

    "Prevent stale rows on ws reconnect"
    "fix(orderbook): prevent stale rows on ws reconnect"

    "Add TWAP slicing preview"
    "feat!: add TWAP slicing preview")
  (testing "nothing is said when the subject means nothing to users"
    (are [subject] (nil? (build/what-changed {:message subject}))
      nil
      " "
      "Build metadata unavailable"
      "Merge remote-tracking branch 'origin/main'"
      "Merge feature/orders into main"
      "chore: update test and coverage badges [skip ci]"
      "Update badges [skip ci]"
      "test(views): cover the footer")))

(deftest copy-text-holds-the-whole-hash-test
  (let [text (build/copy-text (build/normalize-build {:sha "c0e39fc51aa" :branch "main" :env "prod"
                                                      :message "fix(x): y" :deployedAt deployed-at}
                                                     nil))]
    (is (= ["Build: c0e39fc51aa" "Env: prod (global)" (str "Deployed: " deployed-at)
            "Branch: main" "Message: fix(x): y"]
           (str/split-lines text))))
  (is (str/includes? (build/copy-text (build/normalize-build nil "c0e39fc51aa"))
                     "Deployed: unknown")))
