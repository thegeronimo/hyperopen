(ns hyperopen.views.footer-build-id-test
  (:require [clojure.string :as str]
            [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.release.check :as check]
            [hyperopen.views.footer.build-badge :as build-badge]
            [hyperopen.views.footer-view :as footer-view]))

(defn- find-node [pred node]
  (cond
    (vector? node)
    (or (when (pred node) node)
        (some #(find-node pred %) (rest node)))

    (seq? node)
    (some #(find-node pred %) node)

    :else nil))

(defn- collect-strings [node]
  (cond
    (string? node) [node]
    (vector? node) (mapcat collect-strings (rest node))
    (seq? node) (mapcat collect-strings node)
    :else []))

(defn- node-text [node]
  (str/join " " (collect-strings node)))

(defn- find-node-by-data-role
  [node data-role]
  (find-node #(and (vector? %)
                   (= data-role (get-in % [1 :data-role])))
             node))

(defn- with-global-property
  [property value f]
  (let [descriptor (js/Object.getOwnPropertyDescriptor js/globalThis property)
        had-property? (some? descriptor)]
    (js/Object.defineProperty js/globalThis
                              property
                              #js {:value value
                                   :configurable true
                                   :writable true})
    (try
      (f)
      (finally
        (if had-property?
          (js/Object.defineProperty js/globalThis property descriptor)
          (js/Reflect.deleteProperty js/globalThis property))))))

(defn- base-state []
  {:websocket {:health {:generated-at-ms 10000
                        :transport {:state :connected
                                    :freshness :live
                                    :last-recv-at-ms 9500
                                    :expected-traffic? true}
                        :groups {:orders_oms {:worst-status :idle}
                                 :market_data {:worst-status :live}
                                 :account {:worst-status :n-a}}
                        :streams {}}}
   :websocket-ui {:diagnostics-open? false}})

(defn- with-global-build-id
  [build-id f]
  (with-global-property "HYPEROPEN_BUILD_ID" build-id f))

(defn- with-global-build
  [build f]
  (with-global-property "HYPEROPEN_BUILD" build f))

(def ^:private now-ms (.getTime (js/Date. "2026-12-31T12:00:00Z")))

(def ^:private build
  {:sha "f18fbc2a3b00e4e324b39796ffdc1a9cd9cff7e6"
   :short "f18fbc2"
   :branch "main"
   :message "perf(portfolio): memoize returns chart series"
   :deployed-at "2026-12-31T11:53:00Z"
   :env "prod"
   :region "global"})

(def ^:private newer
  {:sha "0a1b2c3d" :deployed-at "2026-12-31T11:59:00Z" :env "prod"})

(defn- badge
  ([build* check*] (badge build* check* {}))
  ([build* check* {:keys [open? copy-status sending?] :or {open? true}}]
   (build-badge/render {:build build*
                        :now-ms now-ms
                        :sending? sending?
                        :release {:popover-open? open?
                                  :copy-status copy-status
                                  :check (merge check/default-check check*)}})))

(def ^:private checked {:checked-at-ms now-ms :latest build})
(def ^:private newer-out {:checked-at-ms now-ms :latest newer})

(defn- text-of [view data-role]
  (some-> (find-node-by-data-role view data-role) node-text))

(defn- click-of [view data-role]
  (get-in (find-node-by-data-role view data-role) [1 :on :click]))

(deftest badge-at-rest-says-how-old-the-release-is-test
  (let [view (badge build checked {:open? false})
        trigger (find-node-by-data-role view "footer-build-id")]
    (is (= "Released 7m ago" (node-text trigger)))
    (is (= "false" (get-in trigger [1 :aria-expanded])))
    (is (= "dialog" (get-in trigger [1 :aria-haspopup])))
    (is (= [[:actions/toggle-release-popover]] (click-of view "footer-build-id")))
    (is (nil? (find-node-by-data-role view "footer-build-popover")))
    (is (nil? (find-node-by-data-role view "footer-build-env")) "production is not labelled")))

(deftest badge-names-what-users-need-to-tell-apart-test
  (is (= "New release" (text-of (badge build newer-out) "footer-build-id")))
  (is (= "Staging Released 7m ago" (text-of (badge (assoc build :env "staging") checked)
                                            "footer-build-id")))
  (is (= "Development build" (text-of (badge (assoc build :env "dev") {}) "footer-build-id")))
  (is (= "Build f18fbc2" (text-of (badge (assoc build :deployed-at nil) checked) "footer-build-id"))
      "an unknown release time is not made up"))

(deftest popover-shows-the-latest-release-test
  (let [view (badge build checked)
        dialog (find-node-by-data-role view "footer-build-popover")
        title (find-node-by-data-role view "footer-build-title")]
    (is (= "true" (get-in (find-node-by-data-role view "footer-build-id") [1 :aria-expanded])))
    (is (= "dialog" (get-in dialog [1 :role])))
    (is (= (get-in title [1 :id]) (get-in dialog [1 :aria-labelledby])))
    (is (= "You're on the latest release" (node-text title)))
    (is (re-matches #"Released 7m ago, \S+ \S+ at .+" (text-of view "footer-build-age")))
    (is (= "What changed: Memoize returns chart series" (text-of view "footer-build-message")))
    (is (= "Build  f18fbc2" (text-of view "footer-build-sha")))
    (is (nil? (find-node-by-data-role view "footer-build-refresh")))
    (is (= [[:actions/close-release-popover]]
           (click-of view "footer-build-close")
           (click-of view "footer-build-backdrop")))))

(deftest popover-offers-a-refresh-when-a-newer-release-is-out-test
  (let [view (badge build newer-out)]
    (is (= "A newer release is out" (text-of view "footer-build-title")))
    (is (= "Yours was released 7m ago" (text-of view "footer-build-age")))
    (is (str/includes? (text-of view "footer-build-message") "will be cleared"))
    (is (= [[:actions/refresh-to-latest-release]] (click-of view "footer-build-refresh")))
    (is (= "Refresh" (text-of view "footer-build-refresh"))))
  (testing "with a warning while something is being sent"
    (let [view (badge build newer-out {:open? true :sending? true})]
      (is (= "Refresh anyway" (text-of view "footer-build-refresh")))
      (is (= [[:actions/refresh-to-latest-release]] (click-of view "footer-build-refresh")))
      (is (str/includes? (text-of view "footer-build-message") "still being sent")))))

(deftest popover-only-claims-what-was-checked-test
  (is (= "Checking for a newer release…" (text-of (badge build {}) "footer-build-title")))
  (is (= "Couldn't check for a newer release"
         (text-of (badge build {:failed? true}) "footer-build-title")))
  (let [view (badge (assoc build :env "dev") {})]
    (is (= "Development build" (text-of view "footer-build-title")))
    (is (= "Built 7m ago" (text-of view "footer-build-age")))))

(deftest copy-button-says-what-happened-test
  (let [view (badge build checked)
        [[action payload]] (click-of view "footer-build-copy")]
    (is (= :actions/copy-build-info action))
    (is (str/includes? payload "Build: f18fbc2a3b00e4e324b39796ffdc1a9cd9cff7e6"))
    (is (= "Copy build info" (text-of view "footer-build-copy"))))
  (is (= "Copied" (text-of (badge build checked {:open? true :copy-status {:kind :copied}}) "footer-build-copy")))
  (is (= "Couldn't copy"
         (text-of (badge build checked {:open? true :copy-status {:kind :failed}}) "footer-build-copy"))))

(deftest footer-reads-the-page-build-and-rises-above-the-page-when-open-test
  (with-global-build
    #js {:sha "f18fbc2a3b00e4e324b39796ffdc1a9cd9cff7e6" :deployedAt "2026-04-17T14:28:00.000Z" :env "prod"}
    (fn []
      (let [closed (footer-view/footer-view (base-state))
            open (footer-view/footer-view (assoc-in (base-state) [:release :popover-open?] true))
            classes #(set (get-in % [1 :class]))]
        (is (str/starts-with? (text-of closed "footer-build-id") "Released "))
        (is (contains? (classes closed) "z-[170]"))
        (is (some? (find-node-by-data-role open "footer-build-popover")))
        (is (contains? (classes open) "z-[260]"))))))

(deftest footer-without-a-usable-build-shows-no-badge-test
  (with-global-build-id
    "<!DOCTYPE html>"
    (fn []
      (let [utility-links (find-node-by-data-role (footer-view/footer-view (base-state))
                                                  "footer-utility-links")]
        (is (some? utility-links))
        (is (nil? (find-node-by-data-role utility-links "footer-build-id")))))))
