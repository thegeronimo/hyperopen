(ns hyperopen.subaccounts.saved-selection-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.subaccounts.actions :as subaccounts-actions]
            [hyperopen.subaccounts.saved-selection :as saved-selection]))

(def ^:private wallet "0x1111111111111111111111111111111111111111")
(def ^:private other-wallet "0x2222222222222222222222222222222222222222")
(def ^:private subaccount "0x3333333333333333333333333333333333333333")

(def ^:private own-account
  {:router {:path "/portfolio"}
   :wallet {:address wallet}
   :account-context {:subaccounts {:status :idle :selection-loaded? false}}})

(defn- with-subaccounts
  [subaccounts]
  (assoc-in own-account [:account-context :subaccounts] subaccounts))

(def ^:private loaded
  {:status :loaded :selection-loaded? true :loaded-for-owner wallet})

(defn- remembers
  [selection]
  #(get {(subaccounts-actions/selected-subaccount-storage-key wallet) selection} %))

(deftest a-saved-subaccount-is-waited-for-until-the-subaccounts-are-loaded-test
  (doseq [[label expected state] [["not loaded yet" true own-account]
                                  ["on the way" true
                                   (with-subaccounts {:status :loading
                                                      :selection-loaded? false
                                                      :loaded-for-owner wallet})]
                                  ["loaded" false (with-subaccounts loaded)]
                                  ["could not be loaded" false
                                   (with-subaccounts (assoc loaded :status :error))]
                                  ["loaded for another wallet" true
                                   (with-subaccounts (assoc loaded :loaded-for-owner other-wallet))]
                                  ["could not be loaded for another wallet" true
                                   (with-subaccounts (assoc loaded
                                                            :status :error
                                                            :loaded-for-owner other-wallet))]
                                  ["a trader's page" false
                                   (assoc-in own-account [:router :path]
                                             (str "/portfolio/trader/" wallet))]
                                  ["spectating" false
                                   (assoc-in own-account [:account-context :spectate-mode]
                                             {:active? true :address wallet})]]]
    (testing label
      (is (= expected (saved-selection/pending? state wallet (remembers subaccount)))))))

(deftest a-noted-wait-lasts-until-the-subaccounts-are-loaded-or-another-account-is-shown-test
  (let [noted (saved-selection/note-pending own-account wallet true)
        with-list #(update-in noted [:account-context :subaccounts] merge %)]
    (is (= own-account (saved-selection/note-pending own-account wallet false)))
    (is (= own-account (-> noted
                           (saved-selection/note-pending wallet false)
                           (update-in [:account-context :subaccounts] dissoc :awaited-by))))
    (doseq [[label expected state]
            [["not noted" false own-account]
             ["noted" true noted]
             ["no longer pending" false (saved-selection/note-pending noted wallet false)]
             ["loaded" false (with-list loaded)]
             ["could not be loaded" false (with-list (assoc loaded :status :error))]
             ["loaded for another wallet" true (with-list (assoc loaded :loaded-for-owner other-wallet))]
             ["another wallet" false (assoc-in noted [:wallet :address] other-wallet)]
             ["no wallet" false (dissoc noted :wallet)]
             ["a trader's page" false
              (assoc-in noted [:router :path] (str "/portfolio/trader/" other-wallet))]]]
      (testing label
        (is (= expected (saved-selection/awaited? state)))))))

(deftest a-saved-subaccount-is-late-when-its-wallet-had-stopped-waiting-for-it-test
  (let [rows [{:sub-account-user subaccount :master wallet}]
        with-rows #(update-in % [:account-context :subaccounts] merge
                              loaded
                              {:rows rows :selected-address subaccount})
        selected #(assoc-in % [:account-context :subaccounts :selected-address] subaccount)
        could-not-be-loaded (with-subaccounts (assoc loaded :status :error :rows []))
        on-a-traders-page #(assoc-in % [:router :path] (str "/portfolio/trader/" other-wallet))]
    (doseq [[label expected before after]
            [["after a request that failed" true
              could-not-be-loaded (with-rows could-not-be-loaded)]
             ["while another trader is shown" true
              (on-a-traders-page could-not-be-loaded)
              (on-a-traders-page (with-rows could-not-be-loaded))]
             ["none was saved" false
              could-not-be-loaded
              (assoc-in (with-rows could-not-be-loaded)
                        [:account-context :subaccounts :selected-address] nil)]
             ["the first answer" false own-account (with-rows own-account)]
             ["the first answer for another wallet" false
              (assoc-in could-not-be-loaded [:wallet :address] other-wallet)
              (with-rows could-not-be-loaded)]
             ["selected by the user" false
              (with-subaccounts (assoc loaded :rows rows))
              (selected (with-subaccounts (assoc loaded :rows rows)))]
             ["selected before" false
              (selected (with-subaccounts (assoc loaded :rows rows)))
              (with-rows (with-subaccounts loaded))]
             ["without a wallet" false
              (dissoc own-account :wallet) (with-rows own-account)]]]
      (testing label
        (is (= expected (saved-selection/replaced-late? before after)))))))

(deftest nothing-is-waited-for-without-a-saved-subaccount-test
  (doseq [selection [nil "" "0x12"]]
    (is (false? (saved-selection/pending? own-account wallet (remembers selection)))
        (pr-str selection)))
  (is (false? (saved-selection/pending? own-account subaccount (remembers subaccount)))
      "the subaccount itself")
  (is (false? (saved-selection/pending? (dissoc own-account :wallet) nil (constantly subaccount)))
      "no account"))
