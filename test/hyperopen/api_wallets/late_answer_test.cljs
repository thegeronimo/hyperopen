(ns hyperopen.api-wallets.late-answer-test
  "The wallet can answer about an API wallet after its dialog was closed and another one
  was opened."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.api-wallets.actions :as actions]
            [hyperopen.api-wallets.application.ui-state :as ui-state]
            [hyperopen.api-wallets.effects :as effects]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.press :as press]))

(def ^:private owner "0x1111111111111111111111111111111111111111")
(def ^:private first-address "0x2222222222222222222222222222222222222222")
(def ^:private second-address "0x3333333333333333333333333333333333333333")

(defn- deps
  [store prompts]
  {:store store
   :approve-agent-request! (fn [{:keys [agent-address]}]
                             (let [answer (press/answer-later)]
                               (swap! prompts conj (assoc answer :agent-address agent-address))
                               (:promise answer)))
   :load-api-wallets! (fn [_] (js/Promise.resolve nil))
   :runtime-error-message #(.-message %)})

(defn- press-in-dialog!
  [store prompts action & args]
  (apply press/press! store
         {:effects/api-authorize-api-wallet
          (fn [_ store] (effects/api-authorize-api-wallet! (deps store prompts)))
          :effects/api-remove-api-wallet
          (fn [_ store] (effects/api-remove-api-wallet! (deps store prompts)))}
         action args))

(defn- authorizes!
  "Generates the API wallet `address`, opens its dialog and confirms it."
  [store prompts name address]
  (effects/generate-api-wallet! {:store store
                                 :create-agent-credentials! (constantly {:agent-address address
                                                                         :private-key (str address "-key")})
                                 :runtime-error-message str})
  (press-in-dialog! store prompts actions/set-api-wallet-form-field :name name)
  (press-in-dialog! store prompts actions/open-api-wallet-authorize-modal)
  (press-in-dialog! store prompts actions/confirm-api-wallet-modal))

(defn- removes!
  [store prompts name address]
  (press-in-dialog! store prompts actions/open-api-wallet-remove-modal
                    {:row-kind :named :name name :address address})
  (press-in-dialog! store prompts actions/confirm-api-wallet-modal))

(defn- new-store
  []
  (atom {:wallet {:address owner}
         :api-wallets-ui {:form (ui-state/default-form)
                          :modal (ui-state/default-modal-state)
                          :generated (ui-state/default-generated-state)}}))

(def ^:private answers
  {"approved" (fn [{:keys [resolve!]}] (resolve! {:status "ok"}))
   "rejected" (fn [{:keys [reject!]}] (reject! (js/Error. "User rejected the request.")))})

(deftest a-late-answer-leaves-the-next-dialog-alone-test
  (async done
    (-> (exchange/in-order
         (fn [[asks-first! [label answer!]]]
           (let [store (new-store)
                 prompts (atom [])
                 dialogs #(:api-wallets-ui @store)
                 runs (vec (asks-first! store prompts "Desk" first-address))]
             (press-in-dialog! store prompts actions/close-api-wallet-modal)
             (let [runs (into runs (authorizes! store prompts "Laptop" second-address))
                   before (dialogs)
                   [late awaited] @prompts]
               (answer! late)
               (-> (first runs)
                   (.then (fn [_]
                            (testing label
                              (is (= before (dialogs)))
                              (is (= (str second-address "-key") (get-in (dialogs) [:generated :private-key])))
                              (is (true? (get-in (dialogs) [:modal :submitting?]))))
                            ((:resolve! awaited) {:status "ok"})
                            (second runs)))
                   (.then (fn [_]
                            (is (= {:form (ui-state/default-form)
                                    :modal (ui-state/default-modal-state)
                                    :generated (ui-state/default-generated-state)
                                    :form-error nil}
                                   (dialogs)))))))))
         (for [asks-first! [authorizes! removes!]
               answer answers]
           [asks-first! answer]))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest a-rejection-is-told-in-the-dialog-that-asked-test
  (async done
    (-> (exchange/in-order
         (fn [asks!]
           (let [store (new-store)
                 prompts (atom [])
                 [run] (asks! store prompts "Desk" first-address)]
             ((get answers "rejected") (first @prompts))
             (.then run
                    (fn [_]
                      (is (= {:open? true :submitting? false :error "User rejected the request."}
                             (select-keys (get-in @store [:api-wallets-ui :modal])
                                          [:open? :submitting? :error])))))))
         [authorizes! removes!])
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))
