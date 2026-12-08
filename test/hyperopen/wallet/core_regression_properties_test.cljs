(ns hyperopen.wallet.core-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is use-fixtures]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.chart.d3.hover-state :as chart-hover-state]
            [hyperopen.views.footer.build-badge :as build-badge]
            [hyperopen.views.footer.links :as footer-links]
            [hyperopen.views.portfolio.test-support :as portfolio-support]
            [hyperopen.views.portfolio-view :as portfolio-view]
            [hyperopen.wallet.core :as wallet]
            [hyperopen.wallet.provider-registry :as provider-registry]))

(use-fixtures
  :each
  {:before (fn []
             (chart-hover-state/clear-hover-state!)
             (wallet/reset-provider-registry!))
   :after (fn []
            (chart-hover-state/clear-hover-state!)
            (wallet/reset-provider-registry!))})

(def ^:private hex-char-gen
  (gen/elements (vec "0123456789abcdef")))

(def ^:private address-gen
  (gen/fmap #(str "0x" (apply str %)) (gen/vector hex-char-gen 40)))

(defn- fragment-free-element?
  [node]
  (letfn [(fragment-free? [x]
            (cond
              (vector? x) (and (not= :<> (first x))
                               (every? fragment-free? x))
              (map? x) true
              (seq? x) (every? fragment-free? x)
              :else true))]
    (and (vector? node)
         (keyword? (first node))
         (not= :<> (first node))
         (fragment-free? node))))

(def ^:private wallet-state-gen
  (gen/hash-map :error (gen/one-of [(gen/return nil)
                                    (gen/fmap #(str "boom " %) gen/string-alphanumeric)])
                :connecting? gen/boolean
                :connected? gen/boolean
                :address address-gen
                :chain-id (gen/one-of [(gen/return nil)
                                       (gen/elements ["0x1" "0xa4b1" "0x66eee"])])))

(defn- expected-wallet-status-texts
  [{:keys [error connecting? connected? address chain-id]}]
  (cond
    error [(str "Wallet error: " error)]
    connecting? ["Connecting…"]
    connected? (cond-> [(str "Connected " (wallet/short-addr address))]
                 chain-id (conj (str " chain " chain-id)))
    :else ["Not connected"]))

(deftest wallet-status-renders-real-elements-without-fragments-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [wallet-state wallet-state-gen]
                  (let [view (wallet/wallet-status {:wallet wallet-state})]
                    (and (fragment-free-element? view)
                         (= :div.flex.items-center.gap-2 (first view))
                         (= (expected-wallet-status-texts wallet-state)
                            (hiccup/collect-strings view))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private footer-links-gen
  (gen/fmap (fn [labels]
              (mapv (fn [label] {:label label :href (str "https://example.test/" label)})
                    (distinct labels)))
            (gen/vector (gen/fmap #(str "Link" %) gen/string-alphanumeric) 0 4)))

(def ^:private footer-build-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap (fn [sha]
                           (build-badge/normalize-build {:sha sha
                                                         :env "production"
                                                         :deployedAt "2026-01-01T00:00:00Z"}
                                                        nil))
                         (gen/fmap #(apply str %) (gen/vector hex-char-gen 12 40)))]))

(deftest footer-links-render-real-elements-without-fragments-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [links footer-links-gen
                               build footer-build-gen]
                  (let [view (footer-links/render {:links links
                                                   :build build
                                                   :now-ms 1767225600000})
                        strings (set (hiccup/collect-strings view))
                        divider (hiccup/find-by-data-role view "footer-links-divider")]
                    (and (fragment-free-element? view)
                         (every? #(contains? strings (:label %)) links)
                         (= (boolean (seq links)) (some? divider))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private portfolio-route-gen
  (gen/elements ["/portfolio"
                 "/portfolio/trader/0x3333333333333333333333333333333333333333"]))

(def ^:private portfolio-tab-gen
  (gen/elements [:balances :positions :open-orders :trade-history :funding-history :order-history]))

(defn- portfolio-route-view
  [route tab]
  (portfolio-view/route-view
   (-> portfolio-support/sample-state
       (assoc :router {:path route})
       (assoc-in [:portfolio-ui :account-info-tab] tab)
       (assoc-in [:account-info :selected-tab] tab))))

(deftest portfolio-route-renders-real-elements-without-fragments-property-test
  (let [render-once (memoize portfolio-route-view)
        result (tc/quick-check
                100
                (prop/for-all [route portfolio-route-gen
                               tab portfolio-tab-gen]
                  (let [view (render-once route tab)]
                    (and (fragment-free-element? view)
                         (= "portfolio-root" (:data-parity-id (hiccup/node-attrs view)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- sync-resolved
  [value]
  (js-obj "then" (fn [f] (sync-resolved (f value)))
          "catch" (fn [_] (sync-resolved value))))

(defn- sync-rejected
  [err]
  (js-obj "then" (fn [_] (sync-rejected err))
          "catch" (fn [g] (sync-resolved (g err)))))

(defn- fake-provider
  [index {:keys [outcome account]}]
  (let [chain-id (str "0x" (.toString (+ 100 index) 16))]
    (js-obj "request"
            (fn [payload]
              (case (aget payload "method")
                "eth_accounts" (case outcome
                                 :empty (sync-resolved #js [])
                                 :accounts (sync-resolved #js [account])
                                 :reject (sync-rejected (js/Error. (str "provider " index " rejected"))))
                "eth_chainId" (sync-resolved chain-id)
                (sync-resolved nil))))))

(defn- provider-id
  [index]
  (if (zero? index)
    "legacy:browser"
    (str "legacy:browser-" (inc index))))

(def ^:private provider-outcome-gen
  (gen/one-of [(gen/return {:outcome :empty})
               (gen/return {:outcome :reject})
               (gen/fmap (fn [account] {:outcome :accounts :account account}) address-gen)]))

(def ^:private restore-scenario-gen
  (gen/let [outcomes (gen/vector provider-outcome-gen 1 4)
            selected (gen/one-of [(gen/return nil)
                                  (gen/return "legacy:unknown")
                                  (gen/fmap provider-id (gen/choose 0 (dec (count outcomes))))])]
    {:outcomes outcomes
     :selected selected}))

(defn- selected-first-order
  [outcomes selected]
  (let [indexed (map-indexed (fn [index outcome] (assoc outcome :index index :id (provider-id index)))
                             outcomes)
        chosen (filter #(= selected (:id %)) indexed)]
    (concat chosen (remove #(= selected (:id %)) indexed))))

(defn- expected-restore
  [outcomes selected]
  (let [ordered (selected-first-order outcomes selected)
        winner (first (filter #(= :accounts (:outcome %)) ordered))
        first-rejection (first (filter #(= :reject (:outcome %)) ordered))]
    (cond
      winner {:connected? true
              :address (:account winner)
              :chain-id (str "0x" (.toString (+ 100 (:index winner)) 16))
              :selected-provider-id (:id winner)
              :error nil}
      first-rejection {:connected? false
                       :address nil
                       :error (str "provider " (:index first-rejection) " rejected")}
      :else {:connected? false
             :address nil
             :error nil})))

(defn- with-browser-providers
  [providers f]
  (let [original-window (aget js/globalThis "window")
        original-ethereum (aget js/globalThis "ethereum")
        singleton (first providers)
        window* #js {}]
    (aset singleton "providers" (into-array providers))
    (aset window* "ethereum" singleton)
    (aset js/globalThis "window" window*)
    (aset js/globalThis "ethereum" singleton)
    (try
      (f)
      (finally
        (wallet/reset-provider-registry!)
        (if (some? original-window)
          (aset js/globalThis "window" original-window)
          (js-delete js/globalThis "window"))
        (if (some? original-ethereum)
          (aset js/globalThis "ethereum" original-ethereum)
          (js-delete js/globalThis "ethereum"))))))

(defn- restored-wallet
  [outcomes selected]
  (let [store (atom {:wallet {:connected? false
                              :address nil
                              :connecting? false
                              :error nil
                              :agent {:status :not-ready
                                      :storage-mode :session}}})
        providers (vec (map-indexed fake-provider outcomes))]
    (with-browser-providers
      providers
      (fn []
        (wallet/reset-provider-registry!)
        (reset! @#'provider-registry/selected-provider-id selected)
        (wallet/check-connection! store)
        (:wallet @store)))))

(deftest connection-restore-uses-first-authorized-provider-in-selected-first-order-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [outcomes selected]} restore-scenario-gen]
                  (let [expected (expected-restore outcomes selected)
                        wallet-state (restored-wallet outcomes selected)]
                    (= expected
                       (select-keys wallet-state (keys expected))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest selected-provider-is-moved-first-without-losing-records-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [ids (gen/fmap (comp vec distinct)
                                             (gen/vector (gen/fmap #(str "id-" %) gen/string-alphanumeric) 0 5))
                               selected-index (gen/choose 0 6)
                               selected-kind (gen/elements [:member :nil :unknown])]
                  (let [records (mapv (fn [id] {:id id}) ids)
                        selected (case selected-kind
                                   :member (get ids selected-index)
                                   :nil nil
                                   :unknown "id-unknown!")
                        _ (reset! @#'provider-registry/selected-provider-id selected)
                        ordered (@#'hyperopen.wallet.core/prioritize-selected-provider records)]
                    (and (= (frequencies records) (frequencies ordered))
                         (if (some #(= selected (:id %)) records)
                           (and (= selected (:id (first ordered)))
                                (= (remove #(= selected (:id %)) records)
                                   (rest ordered)))
                           (= records ordered))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
