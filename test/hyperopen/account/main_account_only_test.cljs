(ns hyperopen.account.main-account-only-test
  "Sends, withdrawals and vault transfers go from the main account whichever one is
  selected, while the screen shows the money of the selected one."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.funding.actions :as funding-actions]
            [hyperopen.funding.effects :as funding-effects]
            [hyperopen.funding.test-support.clicks :as clicks]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.vaults.actions :as vault-actions]
            [hyperopen.vaults.detail.transfer :as vault-transfer]
            [hyperopen.vaults.effects :as vault-effects]
            [hyperopen.views.funding-modal :as funding-modal]
            [hyperopen.views.vaults.detail.transfer-modal :as transfer-modal]))

(def ^:private subaccount "0x5555555555555555555555555555555555555555")
(def ^:private vault "0x3333333333333333333333333333333333333333")

(defn- with-subaccount
  ([state] (with-subaccount state clicks/owner))
  ([state master]
   (assoc state :account-context
          {:subaccounts {:selected-address subaccount
                         :rows [{:sub-account-user subaccount :master master}]}})))

(defn- spectating
  [state]
  (assoc-in state [:account-context :spectate-mode]
            {:active? true :address "0x9999999999999999999999999999999999999999"}))

(def ^:private send-refusal
  "Switch to your main account to send. Funds in a subaccount have to be transferred to it first.")

(def ^:private withdraw-refusal
  "Switch to your main account to withdraw. Funds in a subaccount have to be transferred to it first.")

(def ^:private vault-refusal
  "Switch to your main account to use vaults. Its money is the one that moves in and out of them.")

(deftest what-only-the-main-account-can-do-is-refused-for-a-subaccount-test
  (doseq [[kind message] {:send send-refusal
                          :withdraw withdraw-refusal
                          :vault-transfer vault-refusal}]
    (testing (name kind)
      (is (= message (account-context/main-account-only-message
                      (with-subaccount clicks/funded-state) kind)))
      (is (nil? (account-context/main-account-only-message clicks/funded-state kind)))))
  (testing "what does not depend on the account has no refusal"
    (is (nil? (account-context/main-account-only-message
               (with-subaccount clicks/funded-state) :deposit))))
  (testing "where nothing at all can be sent, that is what is said"
    (doseq [state [(spectating (with-subaccount clicks/funded-state))
                   (with-subaccount clicks/funded-state clicks/other-owner)]]
      (is (some? (account-context/mutations-blocked-message state)))
      (is (nil? (account-context/main-account-only-message state :send))))))

(defn- on-screen
  [state]
  (str/join " " (hiccup/collect-strings (funding-modal/funding-modal-view state))))

(defn- played
  "The state after the first `n` steps that fill in the dialog `id`."
  [state id n]
  (reduce (fn [state* step] (clicks/after state* (step state*)))
          state
          (take n (get-in clicks/dialogs [id :steps]))))

(deftest the-dialog-says-so-as-soon-as-it-is-opened-and-sends-nothing-test
  (doseq [[id refusal] {:send send-refusal
                        :withdraw withdraw-refusal
                        :withdraw-btc withdraw-refusal}
          steps (range 1 (inc (count (get-in clicks/dialogs [id :steps]))))]
    (testing (str (name id) ", " steps " steps")
      (let [submit (get-in clicks/dialogs [id :submit])
            state (played (with-subaccount clicks/funded-state) id steps)
            pressed (submit state)]
        (is (= 1 (count (re-seq (re-pattern refusal) (on-screen state)))))
        (is (true? (:submit-disabled? (funding-actions/funding-modal-view-model state))))
        (is (= [] (clicks/sending pressed)))
        (is (= 1 (count (re-seq (re-pattern refusal) (on-screen (clicks/after state pressed))))))
        (is (not (str/includes? (on-screen (played clicks/funded-state id steps)) refusal)))))))

(deftest a-transfer-and-a-deposit-go-on-with-a-subaccount-test
  (doseq [id [:transfer :deposit-usdc :deposit-usdt :deposit-usdh :deposit-btc]
          :let [steps (count (get-in clicks/dialogs [id :steps]))
                submit (get-in clicks/dialogs [id :submit])]]
    (testing (name id)
      (is (= 1 (count (clicks/sending (submit (played (with-subaccount clicks/funded-state) id steps)))))))))

(deftest a-request-that-meets-a-subaccount-on-its-way-is-not-signed-test
  (async done
    (let [signed (atom [])
          sign! (fn [& args] (swap! signed conj args) (js/Promise.resolve {:status "ok"}))
          refused (atom [])
          requests {:send [funding-effects/api-submit-funding-send! send-refusal]
                    :withdraw [funding-effects/api-submit-funding-withdraw! withdraw-refusal]
                    :withdraw-btc [funding-effects/api-submit-funding-withdraw! withdraw-refusal]}]
      (-> (js/Promise.all
           (into-array
            (for [[id [effect! refusal]] requests
                  :let [filled (played clicks/funded-state id 9)
                        [[_ request]] (clicks/sending ((get-in clicks/dialogs [id :submit]) filled))
                        store (atom (with-subaccount filled))]]
              (do
                (is (some? request))
                (effect! {:store store
                          :request request
                          :dispatch! (fn [& _])
                          :submit-send-asset! sign!
                          :submit-withdraw3! sign!
                          :submit-hyperunit-send-asset-withdraw-request-fn sign!
                          :show-toast! (fn [_ kind message] (swap! refused conj [kind message]))})
                (is (str/includes? (str (get-in @store [:funding-ui :modal :error])) refusal))))))
          (.then (fn [_]
                   (is (= [] @signed))
                   (done)))
          (.catch (async-support/unexpected-error done))))))

(def ^:private vault-page
  (assoc clicks/funded-state
         :router {:path (str "/vaults/" vault)}
         :account {:mode :classic}
         :webdata2 {:clearinghouseState {:withdrawable "900"}}
         :vaults {:details-by-address {vault {:name "First" :allow-deposits? true}}}))

(defn- vault-dialog
  [state mode amount]
  (let [opened (clicks/after state (vault-actions/open-vault-transfer-modal state vault mode))]
    (cond-> opened
      amount (clicks/after (vault-actions/set-vault-transfer-amount opened amount)))))

(defn- vault-screen
  [state]
  (str/join " " (hiccup/collect-strings
                 (transfer-modal/vault-transfer-modal-view
                  (vault-transfer/read-model state {:vault-address vault :vault-name "First"})))))

(deftest a-vault-dialog-says-so-as-soon-as-it-is-opened-and-sends-nothing-test
  (doseq [mode [:deposit :withdraw]
          amount [nil "5"]]
    (testing (str (name mode) " " amount)
      (let [state (vault-dialog (with-subaccount vault-page) mode amount)
            pressed (vault-actions/submit-vault-transfer state)]
        (is (str/includes? (vault-screen state) vault-refusal))
        (is (true? (:submit-disabled? (vault-transfer/read-model state {:vault-address vault
                                                                        :vault-name "First"}))))
        (is (not-any? #(= :effects/api-submit-vault-transfer (first %)) pressed))
        (is (= vault-refusal (get-in (clicks/after state pressed)
                                     [:vaults-ui :vault-transfer-modal :error])))
        (is (not (str/includes? (vault-screen (vault-dialog vault-page mode amount))
                                vault-refusal)))))))

(deftest a-vault-transfer-that-meets-a-subaccount-on-its-way-is-not-signed-test
  (let [ready (assoc-in vault-page [:wallet :agent] {:status :ready})
        filled (vault-dialog ready :deposit "5")
        request (second (last (vault-actions/submit-vault-transfer filled)))
        signed (atom [])
        toasts (atom [])
        send! (fn [state]
                (vault-effects/api-submit-vault-transfer!
                 {:store (atom state)
                  :request request
                  :dispatch! (fn [& _])
                  :submit-vault-transfer! (fn [& args]
                                            (swap! signed conj args)
                                            (js/Promise. (fn [_ _])))
                  :show-toast! (fn [_ kind message] (swap! toasts conj [kind message]))}))]
    (is (= vault (:vault-address request)))
    (send! (with-subaccount filled))
    (is (= [] @signed))
    (is (= [[:error vault-refusal]] @toasts))
    (send! filled)
    (is (= 1 (count @signed)))))
