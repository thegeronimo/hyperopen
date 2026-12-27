(ns hyperopen.views.account-info-view-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-info.test-support.fixtures :as fixtures]
            [hyperopen.views.account-info-view :as view]
            [hyperopen.views.portfolio.account-tabs :as portfolio-account-tabs]
            [hyperopen.views.portfolio.optimize.view :as optimize-view]
            [hyperopen.views.portfolio.test-support :as portfolio-support]
            [hyperopen.views.portfolio-view :as portfolio-view]))

(def ^:private style-gen
  (gen/let [height (gen/elements ["10rem" "min(44rem, calc(100dvh - 24rem))" "50vh" "320px"])
            max-height (gen/elements ["10rem" "60vh" "480px"])
            extra (gen/elements [{} {:overflow "hidden"} {:min-height "0"}])]
    (merge {:height height :max-height max-height} extra)))

(def ^:private standard-tab-gen
  (gen/elements [:balances :positions :open-orders :order-history :trade-history :funding-history]))

(def ^:private extra-tab-id :custom-extra-tab)

(defn- extra-tab
  [panel-style]
  (cond-> {:id extra-tab-id
           :label "Custom"
           :render (fn [_] [:div "custom"])}
    panel-style (assoc :panel-style panel-style)))

(defn- shell-style
  [selected-tab options]
  (-> (view/account-info-panel fixtures/sample-account-info-state
                               (assoc options :selected-tab-override selected-tab))
      (hiccup/find-by-parity-id "account-tables")
      (get-in [1 :style])))

(deftest default-panel-style-applies-to-standard-tab-shell-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [style style-gen
                               tab standard-tab-gen
                               with-unrelated-extra? gen/boolean
                               unrelated-style style-gen]
                  (let [options (cond-> {:default-panel-style style}
                                  with-unrelated-extra? (assoc :extra-tabs [(extra-tab unrelated-style)]))]
                    (= style (shell-style tab options)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest selected-extra-tab-panel-style-wins-over-default-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [default-style style-gen
                               extra-style style-gen]
                  (= extra-style
                     (shell-style extra-tab-id
                                  {:default-panel-style default-style
                                   :extra-tabs [(extra-tab extra-style)]}))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest selected-extra-tab-without-panel-style-falls-back-to-default-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [default-style style-gen]
                  (= default-style
                     (shell-style extra-tab-id
                                  {:default-panel-style default-style
                                   :extra-tabs [(extra-tab nil)]}))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest absent-default-panel-style-leaves-shell-unstyled-property-test
  (let [result (tc/quick-check
                50
                (prop/for-all [tab standard-tab-gen]
                  (nil? (shell-style tab {}))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- portfolio-account-panel
  [tab trader?]
  (let [state (assoc-in fixtures/sample-account-info-state [:portfolio-ui :account-info-tab] tab)
        options (portfolio-account-tabs/account-info-options state {} trader?)]
    {:options options
     :panel (view/account-info-panel state options)}))

(defn- tab-pressed?
  [panel tab]
  (true? (get-in (hiccup/find-by-data-role panel (str "account-info-tab-" (name tab)))
                 [1 :aria-pressed])))

(deftest portfolio-standard-tab-shell-uses-portfolio-panel-height-property-test
  (let [portfolio-style @#'portfolio-account-tabs/portfolio-account-panel-style
        result (tc/quick-check
                120
                (prop/for-all [tab standard-tab-gen
                               trader? gen/boolean]
                  (let [{:keys [options panel]} (portfolio-account-panel tab trader?)
                        shell (hiccup/find-by-parity-id panel "account-tables")
                        shell-classes (hiccup/node-class-set shell)
                        metrics-style (some #(when (= :performance-metrics (:id %)) (:panel-style %))
                                            (:extra-tabs options))]
                    (and (tab-pressed? panel tab)
                         (not-any? #(= tab (:id %)) (:extra-tabs options))
                         (map? portfolio-style)
                         (some? (:height portfolio-style))
                         (= portfolio-style (get-in shell [1 :style]))
                         (= metrics-style (get-in shell [1 :style]))
                         (contains? shell-classes "min-h-0")
                         (not (contains? shell-classes "h-96"))
                         (not (contains? shell-classes "lg:h-[29rem]"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private trader-address "0x3333333333333333333333333333333333333333")

(def ^:private portfolio-page-path-gen
  (gen/elements ["/portfolio" (str "/portfolio/trader/" trader-address)]))

(def ^:private portfolio-tab-gen
  (gen/elements [:balances :positions :open-orders :order-history :trade-history
                 :funding-history :performance-metrics :deposits-withdrawals]))

(defn- rem-amount
  [css-length]
  (when-let [[_ amount] (and (string? css-length) (re-matches #"(\d+(?:\.\d+)?)rem" css-length))]
    (js/parseFloat amount)))

(defn- portfolio-root
  [path tab]
  (-> portfolio-support/sample-state
      (assoc-in [:router :path] path)
      (assoc-in [:portfolio-ui :account-info-tab] tab)
      portfolio-view/portfolio-view
      (hiccup/find-by-parity-id "portfolio-root")))

(defn- optimizer-frame-footer-clearance-rem
  []
  (-> (optimize-view/route-view (assoc-in portfolio-support/sample-state
                                          [:router :path]
                                          "/portfolio/optimize/new"))
      (get-in [1 :style :padding-bottom])
      rem-amount))

(deftest portfolio-root-reserves-fixed-footer-clearance-below-account-tables-property-test
  (let [footer-clearance-rem (optimizer-frame-footer-clearance-rem)
        result (tc/quick-check
                100
                (prop/for-all [path portfolio-page-path-gen
                               tab portfolio-tab-gen]
                  (let [root (portfolio-root path tab)
                        bottom-rem (rem-amount (get-in root [1 :style :padding-bottom]))]
                    (and (some? (hiccup/find-by-parity-id root "account-tables"))
                         (number? bottom-rem)
                         (>= bottom-rem footer-clearance-rem)))))]
    (is (and (number? footer-clearance-rem) (pos? footer-clearance-rem)))
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private minimum-page-chrome-around-portfolio-panel-rem 24)

(defn- viewport-offset-rem
  [css-height]
  (when-let [[_ amount] (and (string? css-height)
                             (re-find #"calc\(100dvh - (\d+(?:\.\d+)?)rem\)" css-height))]
    (js/parseFloat amount)))

(deftest portfolio-panel-height-leaves-room-for-page-chrome-and-footer-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [tab standard-tab-gen
                               trader? gen/boolean]
                  (let [{:keys [panel]} (portfolio-account-panel tab trader?)
                        {:keys [height max-height]} (get-in (hiccup/find-by-parity-id panel "account-tables")
                                                            [1 :style])
                        offset-rem (viewport-offset-rem height)]
                    (and (= height max-height)
                         (str/starts-with? (str height) "min(")
                         (number? offset-rem)
                         (>= offset-rem minimum-page-chrome-around-portfolio-panel-rem)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
