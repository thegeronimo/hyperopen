(ns hyperopen.views.header-nav-overflow-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.string :as str]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.header-view :as header-view]
            [hyperopen.views.header.vm :as vm]))

(def ^:private themes
  ["dark" "institutional" "hyperdegen"])

(defn- state
  [theme path]
  {:wallet {} :ui {:theme theme} :router {:path path}})

(defn- role
  [view data-role]
  (hiccup/find-first-node view #(= data-role (get-in % [1 :data-role]))))

(defn- row-link
  [view href]
  (hiccup/find-first-node view #(and (= href (get-in % [1 :href]))
                                     (nil? (get-in % [1 :data-role])))))

(defn- classes
  [node]
  (set (get-in node [1 :class])))

(defn- limit
  [prefix node]
  (some (fn [token]
          (when-let [[_ named px] (re-matches (re-pattern (str prefix "-?(?:(lg|xl)|\\[(\\d+)px\\]):hidden")) token)]
            (or (get {"lg" 1024 "xl" 1280} named) (js/parseInt px 10))))
        (classes node)))

(deftest every-page-is-offered-exactly-once-at-every-width-test
  (doseq [theme themes
          :let [app-state (state theme "/trade")
                view (header-view/header-view app-state)]
          {:keys [id href shown-from]} (:desktop-nav-items (vm/header-vm app-state))
          :let [link (row-link view href)
                more-link (role view (str "header-more-link-" (name id)))]]
    (testing (str theme " " id)
      (is (some? link))
      (if shown-from
        (let [row-until (limit "max" link)
              more-until (or (limit "min" more-link) (limit "" more-link))]
          (is (= shown-from more-until))
          (is (contains? #{shown-from (dec shown-from)} row-until)))
        (do (is (nil? more-link))
            (is (not-any? #(str/includes? % ":hidden") (classes link))))))))

(deftest longer-labels-move-to-the-more-menu-earlier-test
  (let [limits (fn [theme]
                 (into {} (map (juxt :id #(or (:shown-from %) 0)))
                       (:desktop-nav-items (vm/header-vm (state theme "/trade")))))
        short-labels (limits "dark")
        long-labels (limits "hyperdegen")]
    (is (= short-labels (limits "institutional")))
    (is (every? (fn [[id shown-from]] (>= (long-labels id) shown-from)) short-labels))
    (is (> (long-labels :optimize) (short-labels :optimize)))))

(deftest links-leave-the-row-from-the-right-test
  (doseq [theme themes]
    (let [limits (map #(or (:shown-from %) 0)
                      (:desktop-nav-items (vm/header-vm (state theme "/trade"))))]
      (is (= limits (sort limits)) theme))))

(deftest more-is-highlighted-only-while-it-holds-the-open-page-test
  (let [trigger #(classes (role (header-view/header-view (state "dark" %)) "header-more-trigger"))]
    (is (contains? (trigger "/leaderboard") "max-[1439px]:header-nav-link-active"))
    (is (not (contains? (trigger "/leaderboard") "header-nav-link-active")))
    (is (not-any? #(str/includes? % "header-nav-link-active") (trigger "/trade")))
    (is (contains? (trigger "/api") "header-nav-link-active"))))

(deftest only-subaccount-names-are-shortened-test
  (let [owner "0x1111111111111111111111111111111111111111"
        subaccount "0x2222222222222222222222222222222222222222"
        label (fn [selected]
                (nth (role (header-view/header-view
                            {:wallet {:connected? true :address owner}
                             :account-context {:subaccounts {:rows [{:name "Market Making 01"
                                                                     :master owner
                                                                     :sub-account-user subaccount}]
                                                             :selected-address selected}}})
                           "wallet-menu-trigger")
                     2))]
    (is (contains? (classes (label subaccount)) "truncate"))
    (is (= "Sub: Market Making 01" (get-in (label subaccount) [1 :title])))
    (is (not (contains? (classes (label nil)) "truncate")))))
