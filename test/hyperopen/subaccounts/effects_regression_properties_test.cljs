(ns hyperopen.subaccounts.effects-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.funding.domain.spot-tokens :as spot-tokens]
            [hyperopen.subaccounts.actions :as actions]
            [hyperopen.subaccounts.effects :as effects]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.subaccounts-view :as view]))

(def ^:private hex-char-gen
  (gen/elements (seq "0123456789abcdef")))

(def ^:private address-gen
  (gen/fmap #(apply str "0x" %) (gen/vector hex-char-gen 40)))

(defn- flip-last-hex-char
  [address]
  (str (subs address 0 (dec (count address)))
       (if (= \0 (last address)) "1" "0")))

(def ^:private owner-and-subaccount-gen
  (gen/fmap (fn [[owner sub]]
              [owner (if (= owner sub) (flip-last-hex-char sub) sub)])
            (gen/tuple address-gen address-gen)))

(def ^:private usdc-meta
  {:tokens [{:name "USDC" :index 0 :tokenId "0x6d1e7cde53ba9467b783cb7c530ce054"}
            {:name "HYPE" :index 150 :tokenId "0x0d01dc56dcaaca66ad901c959b4011ec"}]})

(def ^:private decimal-amount-gen
  (gen/fmap (fn [[whole frac]]
              (if (seq frac)
                (str whole "." (apply str frac))
                (str whole)))
            (gen/tuple gen/nat
                       (gen/vector (gen/elements (seq "0123456789")) 0 6))))

(def ^:private spot-balances
  {:balances [{:coin "USDC" :token 0 :total "25.5" :hold "0"}
              {:coin "HYPE" :token 150 :total "3" :hold "0"}]})

(def ^:private unified-owner-state-gen
  (gen/let [[owner sub] owner-and-subaccount-gen
            unified-source (gen/elements [:account-mode :owner-mode])
            spot-meta (gen/elements [nil usdc-meta])
            sub-name gen/string-alphanumeric]
    {:owner owner
     :sub sub
     :state (cond-> {:wallet {:address owner}
                     :spot {:meta spot-meta}
                     :account-context
                     {:subaccounts {:rows [{:name sub-name
                                            :master owner
                                            :sub-account-user sub
                                            :spot-state spot-balances}]
                                    :owner-snapshot {:owner owner
                                                     :clearinghouse-state {:marginSummary {:accountValue "40"}
                                                                           :withdrawable "40"}
                                                     :spot-state spot-balances}}}}
              (= :account-mode unified-source)
              (assoc :account {:mode :unified})

              (= :owner-mode unified-source)
              (-> (assoc :account {:mode :classic})
                  (assoc-in [:account-context :subaccounts :owner-mode]
                            {:owner owner :mode :unified})))}))

(def ^:private resolvable-token-gen
  (gen/elements [nil "" "USDC" " usdc " "USDC:0x6d1e7cde53ba9467b783cb7c530ce054"
                 "HYPE:0x0d01dc56dcaaca66ad901c959b4011ec"]))

(defn- recording-transfer-deps
  [store request calls]
  {:store store
   :request request
   :transfer-sub-account! (fn [& args]
                            (swap! calls update :l1 conj args)
                            (js/Promise.resolve {:status "err" :response "Action disabled"}))
   :transfer-sub-account-spot! (fn [& args]
                                 (swap! calls update :spot conj args)
                                 (js/Promise.resolve {:status "err" :response "Action disabled"}))
   :submit-send-asset! (fn [_store owner action]
                         (swap! calls update :send-asset conj [owner action])
                         (js/Promise.resolve {:status "ok"}))
   :load-subaccounts! (fn [_] (js/Promise.resolve nil))
   :dispatch! (fn [_ _ _] nil)
   :show-toast! (fn [_ _ _] nil)
   :runtime-error-message str})

(defn- send-asset-routes-through-spot-dex?
  [{:keys [owner sub]} is-deposit? amount [send-owner action]]
  (and (= owner send-owner)
       (= "sendAsset" (:type action))
       (= "spot" (:sourceDex action))
       (= "spot" (:destinationDex action))
       (= (if is-deposit? sub owner) (:destination action))
       (= (if is-deposit? "" sub) (:fromSubAccount action))
       (= (str amount) (:amount action))
       (spot-tokens/wire-token-id? (:token action))))

(deftest unified-subaccount-transfer-always-uses-spot-send-asset-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario unified-owner-state-gen
                               is-deposit? gen/boolean
                               amount decimal-amount-gen
                               usd gen/nat
                               account-kind (gen/elements [:trading :spot nil])
                               token resolvable-token-gen
                               spell-sub (gen/elements [identity str/upper-case])]
                  (let [store (atom (:state scenario))
                        calls (atom {:l1 [] :spot [] :send-asset []})
                        request {:sub-account-user (spell-sub (:sub scenario))
                                 :is-deposit is-deposit?
                                 :usd usd
                                 :amount amount
                                 :token token
                                 :account-kind account-kind}]
                    (effects/transfer-subaccount! (recording-transfer-deps store request calls))
                    (let [{:keys [l1 spot send-asset]} @calls]
                      (and (empty? l1)
                           (empty? spot)
                           (= 1 (count send-asset))
                           (send-asset-routes-through-spot-dex? scenario
                                                                is-deposit?
                                                                amount
                                                                (first send-asset)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private transfer-account-field-gen
  (gen/elements [:transfer-account :transferAccount "transferAccount" "transfer_account"]))

(def ^:private transfer-account-value-gen
  (gen/one-of [(gen/elements ["spot" "Spot" "SPOT" :spot "trading" "Trading" :trading :Spot])
               gen/string-alphanumeric]))

(defn- saved-transfer-account
  [state field value]
  (some (fn [[effect-id path-values]]
          (when (= :effects/save-many effect-id)
            (some (fn [[path saved]]
                    (when (= [:account-context :subaccounts :transfer-account] path)
                      saved))
                  path-values)))
        (actions/set-subaccount-form-field state field value)))

(deftest unified-owner-transfer-account-ignores-the-chosen-account-kind-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario unified-owner-state-gen
                               field transfer-account-field-gen
                               first-choice transfer-account-value-gen
                               second-choice transfer-account-value-gen]
                  (let [state (:state scenario)
                        first-saved (saved-transfer-account state field first-choice)
                        second-saved (saved-transfer-account state field second-choice)]
                    (and (contains? #{:spot :trading} first-saved)
                         (= first-saved second-saved)
                         (= first-saved
                            (saved-transfer-account state field "trading")
                            (saved-transfer-account state field "spot"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- account-option-nodes
  [view-node]
  (hiccup/find-all-nodes view-node
                         #(some-> (get-in % [1 :data-role])
                                  (str/starts-with? "subaccounts-transfer-account-option-"))))

(defn- open-transfer-dialog
  [{:keys [state sub]} stored-kind direction]
  (update-in state [:account-context :subaccounts] merge
             {:transferring-address sub
              :transfer-direction direction
              :transfer-account stored-kind
              :transfer-account-menu-open? true
              :transfer-token-menu-open? true}))

(deftest unified-transfer-dialog-renders-the-same-whatever-account-kind-is-stored-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [scenario unified-owner-state-gen
                               stored-kind (gen/elements [:trading :spot nil])
                               direction (gen/elements [:deposit :withdraw])]
                  (let [stored-view (view/subaccounts-view
                                     (open-transfer-dialog scenario stored-kind direction))
                        trading-view (view/subaccounts-view
                                      (open-transfer-dialog scenario :trading direction))
                        spot-view (view/subaccounts-view
                                   (open-transfer-dialog scenario :spot direction))]
                    (and (= 1 (count (account-option-nodes stored-view)))
                         (= stored-view trading-view spot-view)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private sized-spot-meta
  {:tokens [{:name "USDC" :index 0 :szDecimals 2 :weiDecimals 8
             :tokenId "0x6d1e7cde53ba9467b783cb7c530ce054"}
            {:name "HYPE" :index 150 :szDecimals 2 :weiDecimals 8
             :tokenId "0x0d01dc56dcaaca66ad901c959b4011ec"}]})

(def ^:private spot-token-choice-gen
  (gen/elements ["USDC" "HYPE" " HYPE " "hype" "USDC:0x6d1e7cde53ba9467b783cb7c530ce054"
                 "HYPE:0x0d01dc56dcaaca66ad901c959b4011ec"]))

(def ^:private spot-sized-amount-gen
  (gen/fmap (fn [[whole frac]]
              (if (seq frac)
                (str whole "." (apply str frac))
                (str whole)))
            (gen/tuple gen/s-pos-int
                       (gen/vector (gen/elements (seq "0123456789")) 0 2))))

(defn- submit-with-stored-kind
  [{:keys [state sub]} stored-kind token amount direction]
  (actions/submit-transfer-subaccount
   (-> state
       (assoc-in [:spot :meta] sized-spot-meta)
       (update-in [:account-context :subaccounts] merge
                  {:transfer-account stored-kind
                   :transfer-token token
                   :transfer-amount amount
                   :transfer-direction direction}))
   sub))

(defn- transfer-payloads
  [effects]
  (keep (fn [[effect-id payload]]
          (when (= :effects/api-transfer-subaccount effect-id)
            payload))
        effects))

(deftest unified-owner-submits-spot-transfers-whatever-account-kind-is-stored-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario unified-owner-state-gen
                               token spot-token-choice-gen
                               amount spot-sized-amount-gen
                               direction (gen/elements [:deposit :withdraw])]
                  (let [submit #(submit-with-stored-kind scenario % token amount direction)
                        default-kind-effects (submit :trading)
                        payloads (transfer-payloads default-kind-effects)]
                    (and (= 1 (count payloads))
                         (every? (fn [payload]
                                   (and (= :spot (:account-kind payload))
                                        (= (str/trim token) (:token payload))
                                        (= (:sub scenario) (:sub-account-user payload))
                                        (= (= :deposit direction) (:is-deposit payload))))
                                 payloads)
                         (= default-kind-effects (submit :spot) (submit nil))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
