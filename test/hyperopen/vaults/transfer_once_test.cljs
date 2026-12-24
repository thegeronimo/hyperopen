(ns hyperopen.vaults.transfer-once-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.account.requests :as requests]
            [hyperopen.route-modules :as route-modules]
            [hyperopen.runtime.effect-adapters.vaults :as vault-adapters]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.press :as press]
            [hyperopen.vaults.actions :as actions]
            [hyperopen.vaults.detail.transfer :as transfer]))

(def ^:private vault "0x3333333333333333333333333333333333333333")
(def ^:private other-vault "0x4444444444444444444444444444444444444444")

(def ^:private unknown-outcome-message
  "No clear answer from the exchange. This may have gone through. Check your account before sending it again.")

(def ^:private page
  {:router {:path (str "/vaults/" vault)}
   :account {:mode :classic}
   :webdata2 {:clearinghouseState {:withdrawable "900"}}
   :portfolio {:vault-attribution {:status :ready :stale? false}}
   :vaults {:details-by-address {vault {:name "First" :allow-deposits? true}
                                 other-vault {:name "Second" :allow-deposits? true}}}})

(def ^:private handlers
  {:effects/api-submit-vault-transfer vault-adapters/api-submit-vault-transfer-effect})

(defn- modal
  [store k]
  (get-in @store [:vaults-ui :vault-transfer-modal k]))

(defn- toast
  [store]
  ((juxt :kind :message) (get-in @store [:ui :toast])))

(defn- shown
  [store address]
  (transfer/read-model @store {:vault-address address :vault-name "Vault"}))

(defn- open-and-fill!
  [store address mode amount]
  (press/press! store {} actions/open-vault-transfer-modal address mode)
  (press/press! store {} actions/set-vault-transfer-amount amount))

(defn- press-confirm!
  [store]
  (first (press/press! store handlers actions/submit-vault-transfer)))

(defn- run-test
  "Runs `f` with the stand-in exchange. `read-again!` stands in for the reload of the
  vault pages."
  [done options read-again! f]
  (let [dispatch-after-load! route-modules/dispatch-route-actions-after-load!]
    (set! route-modules/dispatch-route-actions-after-load! read-again!)
    (-> (exchange/with-exchange (merge {:state page} options) f)
        (.finally (fn []
                    (set! route-modules/dispatch-route-actions-after-load! dispatch-after-load!)))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(defn- ignore
  [& _]
  nil)

(deftest a-second-press-sends-nothing-test
  (async done
    (run-test
     done {:script [:ok]} ignore
     (fn [{:keys [store carried-out]}]
       (open-and-fill! store vault :deposit "5")
       (is (false? (:submit-disabled? (shown store vault))))
       (let [run (press-confirm! store)]
         (is (= [] (actions/submit-vault-transfer @store)))
         (is (= "Depositing..." (:confirm-label (shown store vault))))
         (is (true? (:submit-disabled? (shown store vault))))
         (press-confirm! store)
         (.then run
                (fn [_]
                  (is (= 1 (count @carried-out)))
                  (is (= [:success "Deposit submitted."] (toast store))
                      "The page tells the result.")
                  (is (false? (modal store :open?))))))))))

(deftest a-dialog-opened-again-shows-the-transfer-under-way-test
  (async done
    (run-test
     done {:script [:ok]} ignore
     (fn [{:keys [store carried-out]}]
       (open-and-fill! store vault :deposit "5")
       (let [run (press-confirm! store)]
         (doseq [mode [:deposit :withdraw]]
           (press/press! store {} actions/close-vault-transfer-modal)
           (open-and-fill! store vault mode "5")
           (testing mode
             (is (true? (:submitting? (shown store vault))))
             (is (true? (:submit-disabled? (shown store vault))))
             (is (= "Sending..." (:confirm-label (shown store vault))))
             (is (= "This is still being sent. Wait for the answer."
                    (:preview-message (shown store vault))))
             (is (= [] (actions/submit-vault-transfer @store)))))
         (open-and-fill! store other-vault :deposit "7")
         (is (false? (:submit-disabled? (shown store other-vault)))
             "Another vault is not held up.")
         (open-and-fill! store vault :deposit "6")
         (.then run
                (fn [_]
                  (is (= 1 (count @carried-out)))
                  (is (= [:success "Deposit submitted."] (toast store)))
                  (is (true? (modal store :open?)) "The answer closes only its own dialog.")
                  (is (= "6" (modal store :amount-input)))
                  (is (= "Deposit" (:confirm-label (shown store vault))))
                  (is (false? (:submit-disabled? (shown store vault)))))))))))

(deftest a-refusal-leaves-the-dialog-of-another-vault-alone-test
  (async done
    (run-test
     done {:script [:refused]} ignore
     (fn [{:keys [store]}]
       (open-and-fill! store vault :deposit "5")
       (let [run (press-confirm! store)]
         (open-and-fill! store other-vault :withdraw "7")
         (.then run
                (fn [_]
                  (is (= [:error "Deposit failed: Insufficient margin."] (toast store)))
                  (is (= other-vault (modal store :vault-address)))
                  (is (= "7" (modal store :amount-input)))
                  (is (nil? (modal store :error))))))))))

(deftest an-answer-does-not-free-the-dialog-of-another-transfer-test
  (async done
    (run-test
     done {:script [:refused :silent]} ignore
     (fn [{:keys [store]}]
       (open-and-fill! store vault :deposit "5")
       (let [run (press-confirm! store)]
         (open-and-fill! store other-vault :deposit "7")
         (press-confirm! store)
         (.then run
                (fn [_]
                  (is (true? (modal store :submitting?)))
                  (is (nil? (modal store :error)))
                  (is (= [] (actions/submit-vault-transfer @store))))))))))

(deftest a-refusal-keeps-the-form-for-another-try-test
  (async done
    (run-test
     done {:script [:refused]} ignore
     (fn [{:keys [store]}]
       (open-and-fill! store vault :deposit "5")
       (.then (press-confirm! store)
              (fn [_]
                (is (= "Deposit failed: Insufficient margin." (modal store :error)))
                (is (= "5" (modal store :amount-input)))
                (is (false? (:submit-disabled? (shown store vault))))
                (is (false? (get-in @store [:portfolio :vault-attribution :stale?])))))))))

(deftest a-lost-answer-is-not-called-failed-and-the-vaults-are-read-again-test
  (async done
    (let [read-again (atom [])]
      (run-test
       done {:script [:lost]} (fn [_store _dispatch! path actions*]
                                (swap! read-again conj [path actions*]))
       (fn [{:keys [store carried-out]}]
         (exchange/in-order
          (fn [[mode fill!]]
            (reset! read-again [])
            (reset! carried-out [])
            (swap! store assoc-in [:portfolio :vault-attribution :stale?] false)
            (swap! store assoc-in [:vaults :loading :user-equities?] false)
            (press/press! store {} actions/open-vault-transfer-modal vault mode)
            (fill!)
            (.then (press-confirm! store)
                   (fn [_]
                     (testing mode
                       (is (= 1 (count @carried-out)))
                       (is (= [:error unknown-outcome-message] (toast store)))
                       (is (= (requests/unconfirmed-notice (if (= :deposit mode) "Deposit" "Withdraw")
                                                           unknown-outcome-message)
                              (select-keys (get-in @store [:ui :toast])
                                           [:headline :detail :message :auto-timeout?])))
                       (is (= unknown-outcome-message (:error (shown store vault))))
                       (is (true? (modal store :open?)))
                       (is (= [[(str "/vaults/" vault) [[:actions/load-vault-detail vault]]]
                               ["/vaults" [[:actions/load-vaults]]]]
                              @read-again))
                       (is (true? (get-in @store [:vaults :loading :user-equities?])))
                       (is (true? (get-in @store [:portfolio :vault-attribution :stale?])))
                       (is (true? (:submit-disabled? (shown store vault))))
                       (is (nil? (press-confirm! store))
                           "The amount is gone, so a press by reflex sends nothing.")))))
          [[:deposit #(press/press! store {} actions/set-vault-transfer-amount "5")]
           [:withdraw #(press/press! store {} actions/set-vault-transfer-withdraw-all true)]]))))))

(deftest an-error-after-the-success-does-not-call-the-transfer-failed-test
  (async done
    (run-test
     done {:script [:ok]} (fn [& _] (throw (js/Error. "boom")))
     (fn [{:keys [store]}]
       (open-and-fill! store vault :deposit "5")
       (.then (exchange/outcome-of (press-confirm! store))
              (fn [_]
                (is (= [:success "Deposit submitted."] (toast store)))
                (is (nil? (modal store :error)))
                (is (false? (modal store :open?)))))))))
