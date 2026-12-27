(ns hyperopen.funding.application.account-switch-test
  "A funding dialog that stays open while another account is chosen, in the wallet or in
  the app."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [clojure.string :as str]
            [hyperopen.funding.actions :as funding-actions]
            [hyperopen.funding.application.hyperunit-query :as hyperunit-query]
            [hyperopen.funding.effects.common :as common]
            [hyperopen.funding.test-support.clicks :as clicks]
            [hyperopen.funding.test-support.hyperevm-transfer :as support]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.funding-modal :as funding-modal]))

(def ^:private refusal
  "The account was changed. Nothing was sent. Close this window and open it again.")

(def ^:private subaccount
  "0x5555555555555555555555555555555555555555")

(def ^:private switches
  {"another wallet" #(assoc-in % [:wallet :address] clicks/other-owner)
   "a subaccount" #(assoc % :account-context
                          {:subaccounts {:selected-address subaccount
                                         :rows [{:sub-account-user subaccount
                                                 :master clicks/owner}]}})})

(def ^:private from-the-wallet
  "Dialogs that act for the main account, whichever subaccount is selected."
  #{:deposit-usdc :deposit-usdt :deposit-usdh :deposit-btc})

(def ^:private main-account-only
  "Dialogs that act for the main account and show the money of the selected one."
  #{:send :withdraw :withdraw-btc})

(def ^:private before-connecting
  (dissoc clicks/funded-state :wallet))

(defn- connect
  [state]
  (assoc state :wallet (:wallet clicks/funded-state)))

(defn- filled
  [state id]
  @(:store (clicks/open-filled! (clicks/user (atom state)) id)))

(defn- on-screen
  [state]
  (str/join " " (hiccup/collect-strings (funding-modal/funding-modal-view state))))

(deftest a-dialog-works-only-for-the-account-it-was-opened-for-test
  (doseq [[id {:keys [submit]}] clicks/dialogs
          [label switch] switches
          :when (not (and (from-the-wallet id) (= "a subaccount" label)))]
    (testing (str (name id) ", " label)
      (let [switched (switch (filled clicks/funded-state id))
            pressed (submit switched)
            refused (clicks/after switched pressed)]
        (is (= [] (clicks/sending pressed)))
        (is (str/includes? (on-screen refused) refusal))
        (is (not (true? (get-in refused [:funding-ui :modal :submitting?]))))
        (if (and (main-account-only id) (= "a subaccount" label))
          (testing "opened again it says that the main account has to be selected"
            (let [reopened (filled refused id)
                  pressed-again (submit reopened)]
              (is (= [] (clicks/sending pressed-again)))
              (is (str/includes? (on-screen reopened) "Switch to your main account"))
              (is (str/includes? (on-screen (clicks/after reopened pressed-again))
                                 "Switch to your main account"))))
          (testing "opened again it works"
            (is (= 1 (count (clicks/sending (submit (filled refused id))))))))))))

(deftest a-deposit-goes-on-when-a-subaccount-is-selected-meanwhile-test
  (doseq [id from-the-wallet
          :let [submit (get-in clicks/dialogs [id :submit])
                opened (filled clicks/funded-state id)
                switched ((get switches "a subaccount") opened)]]
    (testing (name id)
      (is (= 1 (count (clicks/sending (submit switched)))))
      (is (= (clicks/sending (submit opened)) (clicks/sending (submit switched)))
          "it is the same deposit into the main account"))))

(deftest a-dialog-opened-before-the-wallet-was-connected-works-afterwards-test
  (doseq [[id {:keys [submit]}] clicks/dialogs]
    (testing (name id)
      (is (= 1 (count (clicks/sending (submit (connect (filled before-connecting id))))))))))

(deftest a-dialog-opened-before-connecting-belongs-to-the-first-account-that-uses-it-test
  (doseq [[id {[open & fill-in] :steps :keys [submit]}] clicks/dialogs
          :let [play (fn [state step] (clicks/after state (step state)))
                opened (connect (play before-connecting open))]
          used (range 1 (inc (count fill-in)))
          :let [[with-the-first with-the-other] (split-at used fill-in)
                switched ((get switches "another wallet") (reduce play opened with-the-first))
                pressed (submit (reduce play switched with-the-other))]]
    (testing (str (name id) ", used " used " times")
      (is (= [] (clicks/sending pressed)))
      (is (str/includes? (on-screen (clicks/after switched pressed)) refusal)))))

(deftest a-transfer-opened-before-connecting-goes-between-the-accounts-it-shows-test
  (doseq [[label select] {"the main account" identity
                          "a saved subaccount" (get switches "a subaccount")}
          mode [nil {:mode :unified :abstraction-raw "unifiedAccount"}]
          :let [[open & fill-in] (get-in clicks/dialogs [:transfer :steps])
                play (fn [state step] (clicks/after state (step state)))
                before (assoc before-connecting :account mode)
                connected (comp select connect)
                sent #(clicks/sending (funding-actions/submit-funding-transfer
                                       (reduce play % fill-in)))
                opened-before (sent (connected (play before open)))]]
    (testing (str label ", " (:mode mode "classic"))
      (is (= 1 (count opened-before)))
      (is (= (sent (play (connected before) open)) opened-before)))))

(deftest funds-never-go-to-the-account-that-was-connected-before-test
  (let [unified (assoc clicks/funded-state :account {:mode :unified
                                                     :abstraction-raw "unifiedAccount"})
        opened (filled unified :transfer)
        submit funding-actions/submit-funding-transfer
        destination #(get-in (first (clicks/sending %)) [1 :action :destination])]
    (is (= clicks/owner (destination (submit opened))))
    (is (= [] (clicks/sending (submit ((get switches "another wallet") opened)))))))

(deftest a-gas-top-up-is-only-sent-for-the-account-of-the-dialog-test
  (let [state (support/state)
        opened (clicks/after state (funding-actions/open-funding-transfer-modal
                                    state nil nil {:from :hyperevm :to :spot
                                                   :asset support/purr-index}))
        switched (assoc-in opened [:wallet :address] clicks/other-owner)
        refused (clicks/after switched (funding-actions/submit-funding-transfer-gas-topup switched))]
    (is (= 1 (count (clicks/sending (funding-actions/submit-funding-transfer-gas-topup opened)))))
    (is (= [] (clicks/sending (funding-actions/submit-funding-transfer-gas-topup switched))))
    (is (= {:status :failed :error refusal}
           (get-in refused [:funding-ui :modal :transfer-gas-topup])))))

(deftest a-deposit-address-is-shown-only-to-the-account-it-was-made-for-test
  (let [address "bc1qmadeforthefirstaccountxyz0p4y0p4y0p4y"
        opened (update-in (filled clicks/funded-state :deposit-btc) [:funding-ui :modal] merge
                          {:deposit-generated-asset-key :btc
                           :deposit-generated-address address
                           :deposit-generated-signatures ["signature"]})]
    (is (str/includes? (on-screen opened) address))
    (is (str/includes? (on-screen ((get switches "a subaccount") opened)) address)
        "it was made for the main account")
    (is (not (str/includes? (on-screen ((get switches "another wallet") opened)) address)))))

(defn- fetch-address-ahead!
  "What the dialog does when BTC is chosen. `answered` is the promise of the address."
  [store asked answered]
  (hyperunit-query/prefetch-selected-hyperunit-deposit-address!
   {:funding-modal-view-model-fn funding-actions/funding-modal-view-model
    :normalize-asset-key common/normalize-asset-key
    :non-blank-text common/non-blank-text
    :canonical-chain-token common/canonical-chain-token
    :normalize-address common/normalize-address
    :resolve-hyperunit-base-urls common/resolve-hyperunit-base-urls
    :request-existing-hyperunit-deposit-address! (fn [_ _ address _ _]
                                                   (swap! asked conj address)
                                                   answered)}
   store))

(deftest an-address-fetched-for-one-account-never-reaches-the-dialog-of-another-test
  (async done
    (let [address "bc1qmadeforthefirstaccountxyz0p4y0p4y0p4y"
          store (atom (filled clicks/funded-state :deposit-btc))
          asked (atom [])
          answer! (atom nil)
          fetched (fetch-address-ahead! store asked
                                        (js/Promise. (fn [resolve _] (reset! answer! resolve))))]
      (swap! store assoc-in [:wallet :address] clicks/other-owner)
      (swap! store filled :deposit-btc)
      (@answer! {:address address :signatures []})
      (-> fetched
          (.then (fn [_]
                   (is (= [clicks/owner] @asked))
                   (is (nil? (get-in @store [:funding-ui :modal :deposit-generated-address])))
                   (is (not (str/includes? (on-screen @store) address)))
                   (done)))
          (.catch (async-support/unexpected-error done))))))

(deftest an-address-ties-a-dialog-opened-before-connecting-to-its-account-test
  (async done
    (let [address "bc1qmadeforthefirstaccountxyz0p4y0p4y0p4y"
          answer {:status "ok" :keep-modal-open? true :asset "btc"
                  :deposit-address address :deposit-signatures []}
          dialog #(atom (connect (filled before-connecting :deposit-btc)))
          fetched (dialog)
          pressed (dialog)
          user (clicks/user pressed
                            {:submit-hyperunit-address-request! (fn [& _] (js/Promise.resolve answer))
                             :request-hyperunit-operations! (fn [_] (js/Promise. (fn [_ _])))})]
      (-> (js/Promise.all
           #js [(fetch-address-ahead! fetched (atom []) (js/Promise.resolve {:address address
                                                                             :signatures []}))
                (clicks/submit! user :deposit-btc)])
          (.then (fn [_]
                   (doseq [[label store] {"fetched ahead" fetched "asked for" pressed}
                           :let [switched (assoc-in @store [:wallet :address] clicks/other-owner)]]
                     (testing label
                       (is (str/includes? (on-screen @store) address))
                       (is (not (str/includes? (on-screen switched) address)))))
                   (done)))
          (.catch (async-support/unexpected-error done))))))

(deftest no-address-is-fetched-into-the-dialog-of-an-account-left-since-test
  (let [asked (atom [])
        switched (assoc-in (filled clicks/funded-state :deposit-btc)
                           [:wallet :address] clicks/other-owner)]
    (fetch-address-ahead! (atom switched) asked (js/Promise.resolve nil))
    (is (= [] @asked))))
