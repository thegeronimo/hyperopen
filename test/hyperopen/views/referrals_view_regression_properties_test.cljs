(ns hyperopen.views.referrals-view-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.referrals-view :as referrals-view]))

(def ^:private owner-address
  "0x1234567890abcdef1234567890abcdef12345678")

(def ^:private hex-gen
  (gen/elements (vec "0123456789abcdef")))

(def ^:private address-gen
  (gen/fmap #(str "0x" (apply str %)) (gen/vector hex-gen 40)))

(def ^:private cents-gen
  (gen/choose 1 99999999999))

(defn- cents->text
  [cents]
  (let [whole (quot cents 100)
        frac (rem cents 100)]
    (str whole "." (if (< frac 10) (str "0" frac) frac))))

(defn- group-thousands
  [digits]
  (->> (reverse digits)
       (partition-all 3)
       (map #(apply str (reverse %)))
       reverse
       (str/join ",")))

(defn- cents->usd
  [cents]
  (let [frac (rem cents 100)]
    (str "$" (group-thousands (str (quot cents 100)))
         "." (if (< frac 10) (str "0" frac) frac))))

(defn- short-address
  [address]
  (str (subs address 0 6) "…" (subs address (- (count address) 4))))

(def ^:private referral-state-gen
  (gen/fmap (fn [[address vlm fees rewards joined]]
              {:user address
               :cumVlm (cents->text vlm)
               :cumRewardedFeesSinceReferred (cents->text fees)
               :cumFeesRewardedToReferrer (cents->text rewards)
               :timeJoined joined
               :cents {:vlm vlm :fees fees :rewards rewards}})
            (gen/tuple address-gen cents-gen cents-gen cents-gen
                       (gen/choose 1600000000000 1800000000000))))

(def ^:private referral-states-gen
  (gen/fmap (fn [states]
              (vec (vals (into (sorted-map) (map (juxt :user identity)) states))))
            (gen/vector referral-state-gen 1 8)))

(defn- referrals-state
  [tab raw-payload]
  {:wallet {:address owner-address}
   :referrals {:raw raw-payload}
   :referrals-ui {:active-tab tab
                  :form {:code "" :new-code ""}}})

(defn- row-cells
  [view role]
  (->> (hiccup/find-all-nodes view #(= role (get-in % [1 :data-role])))
       (mapv (fn [row] (mapv hiccup/node-text (hiccup/node-children row))))))

(defn- passes?
  [result]
  (is (true? (:pass? result)) (pr-str (:shrunk result))))

(deftest referral-rows-render-each-rows-own-api-fields-property-test
  (passes?
   (tc/quick-check
    100
    (prop/for-all [states referral-states-gen]
      (let [payload {:referrerState
                     {:stage "ready"
                      :data {:code "MYCODE"
                             :nReferrals (count states)
                             :referralStates (mapv #(dissoc % :cents) states)}}}
            view (referrals-view/referrals-view (referrals-state :referrals payload))
            rendered (row-cells view "referrals-row")
            expected (into {}
                           (map (fn [{:keys [user cents]}]
                                  [(short-address user)
                                   [(cents->usd (:vlm cents))
                                    (cents->usd (:fees cents))
                                    (cents->usd (:rewards cents))]]))
                           states)
            years (into {}
                        (map (fn [{:keys [user timeJoined]}]
                               [(short-address user)
                                (.getFullYear (js/Date. timeJoined))]))
                        states)]
        (and (= (count states) (count rendered))
             (every? (fn [[address date vlm fees rewards]]
                       (and (= (get expected address) [vlm fees rewards])
                            (str/includes? date (str (get years address)))))
                     rendered)
             (= (set (keys expected))
                (set (map first rendered)))))))))

(def ^:private legacy-row-gen
  (gen/fmap (fn [[time user-cents referral-cents total-cents]]
              {:time time
               :userVlm (cents->text user-cents)
               :referralVlm (cents->text referral-cents)
               :totalRewards (cents->text total-cents)})
            (gen/tuple (gen/choose 1600000000000 1800000000000)
                       cents-gen cents-gen cents-gen)))

(deftest legacy-reward-rows-render-their-own-fields-in-order-property-test
  (passes?
   (tc/quick-check
    100
    (prop/for-all [rows (gen/vector legacy-row-gen 1 8)]
      (let [payload {:referrerState {:stage "ready" :data {:code "MYCODE"}}
                     :rewardHistory rows}
            view (referrals-view/referrals-view
                  (referrals-state :legacy-reward-history payload))
            rendered (row-cells view "referrals-legacy-row")]
        (= (mapv (fn [{:keys [time userVlm referralVlm totalRewards]}]
                   [(str time) userVlm referralVlm totalRewards])
                 rows)
           rendered))))))
