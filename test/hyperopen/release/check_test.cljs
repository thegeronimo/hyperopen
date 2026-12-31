(ns hyperopen.release.check-test
  (:require [cljs.test :refer-macros [are deftest is testing]]
            [hyperopen.release.check :as check]))

(def ^:private running
  {:sha "aaaaaaa1" :deployed-at "2026-12-31T10:00:00Z" :env "prod"})

(def ^:private newer
  {:sha "bbbbbbb2" :deployed-at "2026-12-31T11:00:00Z" :env "prod"})

(defn- metadata
  [build]
  {:buildId (:sha build) :build build})

(deftest live-release-accepts-only-a-release-test
  (is (= "bbbbbbb2" (:sha (check/live-release (metadata {:sha "bbbbbbb2"
                                                        :deployedAt "2026-12-31T11:00:00Z"})))))
  (are [answer] (nil? (check/live-release answer))
    nil
    "<!DOCTYPE html>"
    {}
    (metadata {:sha "bbbbbbb2"})
    (metadata {:sha "bbbbbbb2" :deployedAt "soon"})
    (metadata {:sha "not-a-hash" :deployedAt "2026-12-31T11:00:00Z"})))

(deftest verdict-only-claims-what-was-checked-test
  (are [expected change] (= expected (check/verdict running (merge check/default-check change)))
    :checking {}
    :checking {:checking? true :started-at-ms 1}
    :latest {:checked-at-ms 1 :latest running}
    :failed {:failed? true}
    :failed {:failed? true :checked-at-ms 1 :latest running}
    :newer {:checked-at-ms 1 :latest newer})
  (testing "a newer release that was seen stays newer when a later check fails"
    (is (= :newer (check/verdict running (check/failed {:checked-at-ms 1 :latest newer})))))
  (testing "or finds the previous release again"
    (let [seen (check/answered check/default-check newer 1)]
      (is (= newer (:latest (check/answered seen running 2))))
      (is (= :newer (check/verdict running (check/answered seen running 2))))))
  (testing "a repeat after a failure is a check, not a failure or an old answer"
    (is (= :checking (check/verdict running (-> (check/answered check/default-check running 1)
                                                check/failed
                                                (check/started 2))))))
  (testing "a rollback is not called newer"
    (is (= :latest (check/verdict newer {:checked-at-ms 1 :latest running}))))
  (is (= :development (check/verdict (assoc running :env "dev") {:checked-at-ms 1 :latest newer}))))

(deftest checks-keep-their-distance-test
  (let [started (check/started check/default-check 1000)]
    (is (check/due? check/default-check 0))
    (is (not (check/due? started 1001)))
    (is (not (check/due? (check/answered started running 2000) 60999)))
    (is (check/due? (check/answered started running 2000) 61000))
    (is (check/due? (check/failed started) 1002) "a failed check can be repeated at once")
    (is (not (check/due? (check/started (check/failed started) 1002) 1003))
        "but not while its repeat is running")))
