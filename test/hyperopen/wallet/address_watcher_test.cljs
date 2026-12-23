(ns hyperopen.wallet.address-watcher-test
  (:require [clojure.string :as str]
            [cljs.test :refer-macros [deftest is testing use-fixtures]]
            [hyperopen.telemetry :as telemetry]
            [hyperopen.wallet.address-watcher :as watcher]))

(defn- reset-watcher-state! []
  (reset! @#'hyperopen.wallet.address-watcher/address-watcher-state
          {:handlers []
           :current-address nil
           :watching? false
           :pending-subscription nil
           :ws-connected? false}))

(defn- watcher-state []
  (deref @#'hyperopen.wallet.address-watcher/address-watcher-state))

(defn- state-with-address
  [address]
  {:wallet {:address address}})

(use-fixtures
  :each
  {:before (fn []
             (reset-watcher-state!))
   :after (fn []
            (reset-watcher-state!))})

(deftest sync-current-address-notifies-handlers-test
  (let [store (atom {:wallet {:address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}})
        calls (atom [])]
    (with-redefs [hyperopen.wallet.address-watcher/notify-handlers!
                  (fn [old-state new-state]
                    (swap! calls conj [(get-in old-state [:wallet :address])
                                       (get-in new-state [:wallet :address])]))]
      (watcher/sync-current-address! store)
      (is (= [[nil "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"]] @calls)))))

(deftest add-handler-precondition-rejects-invalid-handlers-test
  (is (thrown? js/Error
               (watcher/add-handler! {}))))

(deftest sync-current-address-skips-notify-when-address-is-nil-test
  (let [store (atom {:wallet {:address nil}})
        calls (atom [])
        handler (reify watcher/IAddressChangeHandler
                  (on-address-changed [_ old-address new-address]
                    (swap! calls conj [old-address new-address]))
                  (get-handler-name [_]
                    "sync-current-address-nil"))]
    (watcher/add-handler! handler)
    (watcher/on-websocket-connected!)
    (watcher/sync-current-address! store)
    (is (empty? @calls))
    (is (nil? (:current-address (watcher-state))))))

(deftest pending-subscription-still-processes-on-connect-test
  (let [store (atom {:wallet {:address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}})
        calls (atom [])
        handler-name "address-watcher-pending-test"
        handler (reify watcher/IAddressChangeHandler
                  (on-address-changed [_ old-address new-address]
                    (swap! calls conj [old-address new-address]))
                  (get-handler-name [_] handler-name))]
    (watcher/add-handler! handler)
    (watcher/on-websocket-disconnected!)
    (watcher/sync-current-address! store)
    (is (empty? @calls))
    (watcher/on-websocket-connected!)
    (is (= [[nil "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"]] @calls))
    (watcher/remove-handler! handler-name)))

(deftest notify-handlers-catches-errors-and-continues-other-handlers-test
  (let [calls (atom [])
        logs (atom [])
        throwing-handler (reify watcher/IAddressChangeHandler
                           (on-address-changed [_ _ _]
                             (throw (js/Error. "handler boom")))
                           (get-handler-name [_]
                             "throwing-handler"))
        healthy-handler (reify watcher/IAddressChangeHandler
                          (on-address-changed [_ old-address new-address]
                            (swap! calls conj [old-address new-address]))
                          (get-handler-name [_]
                            "healthy-handler"))]
    (watcher/add-handler! throwing-handler)
    (watcher/add-handler! healthy-handler)
    (watcher/on-websocket-connected!)
    (with-redefs [hyperopen.telemetry/log! (fn [& args]
                                             (swap! logs conj args))]
      (@#'hyperopen.wallet.address-watcher/notify-handlers!
       (state-with-address "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
       (state-with-address "0xcccccccccccccccccccccccccccccccccccccccc")))
    (is (= [["0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" "0xcccccccccccccccccccccccccccccccccccccccc"]] @calls))
    (is (some #(str/includes? (str (first %)) "Error in address change handler")
              @logs))))

(deftest private-address-change-listener-gates-on-watching-and-actual-change-test
  (let [notify-calls (atom [])
        handler (reify watcher/IAddressChangeHandler
                  (on-address-changed [_ _ _] nil)
                  (get-handler-name [_]
                    "listener-gate-handler"))]
    (watcher/add-handler! handler)
    (with-redefs [hyperopen.wallet.address-watcher/notify-handlers!
                  (fn [old-state new-state]
                    (swap! notify-calls conj [(get-in old-state [:wallet :address])
                                              (get-in new-state [:wallet :address])]))]
      (@#'hyperopen.wallet.address-watcher/address-change-listener
       nil nil
       {:wallet {:address "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}}
       {:wallet {:address "0xcccccccccccccccccccccccccccccccccccccccc"}})
      (is (empty? @notify-calls))
      (swap! @#'hyperopen.wallet.address-watcher/address-watcher-state
             assoc :watching? true)
      (@#'hyperopen.wallet.address-watcher/address-change-listener
       nil nil
       {:wallet {:address "0xdddddddddddddddddddddddddddddddddddddddd"}}
       {:wallet {:address "0xdddddddddddddddddddddddddddddddddddddddd"}})
      (is (empty? @notify-calls))
      (@#'hyperopen.wallet.address-watcher/address-change-listener
       nil nil
       {:wallet {:address "0xdddddddddddddddddddddddddddddddddddddddd"}}
       {:wallet {:address "0xeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"}})
      (is (= [["0xdddddddddddddddddddddddddddddddddddddddd" "0xeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"]] @notify-calls)))))

(deftest private-address-change-listener-tracks-effective-address-when-spectate-mode-toggles-test
  (let [notify-calls (atom [])
        handler (reify watcher/IAddressChangeHandler
                  (on-address-changed [_ _ _] nil)
                  (get-handler-name [_]
                    "spectate-toggle-handler"))]
    (watcher/add-handler! handler)
    (with-redefs [hyperopen.wallet.address-watcher/notify-handlers!
                  (fn [old-state new-state]
                    (swap! notify-calls conj [(get-in old-state [:wallet :address])
                                              (get-in new-state [:account-context :spectate-mode :address])]))]
      (swap! @#'hyperopen.wallet.address-watcher/address-watcher-state
             assoc :watching? true)
      (@#'hyperopen.wallet.address-watcher/address-change-listener
       nil nil
       {:wallet {:address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}
        :account-context {:spectate-mode {:active? false
                                       :address "0xdddddddddddddddddddddddddddddddddddddddd"}}}
       {:wallet {:address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}
        :account-context {:spectate-mode {:active? true
                                       :address "0xdddddddddddddddddddddddddddddddddddddddd"}}})
      (is (= [["0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
               "0xdddddddddddddddddddddddddddddddddddddddd"]]
             @notify-calls)))))

(deftest process-pending-subscription-noops-when-empty-and-clears-when-processed-test
  (let [calls (atom [])
        handler (reify watcher/IAddressChangeHandler
                  (on-address-changed [_ old-address new-address]
                    (swap! calls conj [old-address new-address]))
                  (get-handler-name [_]
                    "pending-handler"))]
    (watcher/add-handler! handler)
    (@#'hyperopen.wallet.address-watcher/process-pending-subscription!)
    (is (empty? @calls))
    (swap! @#'hyperopen.wallet.address-watcher/address-watcher-state
           assoc :pending-subscription {:old-state (state-with-address "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
                                        :new-state (state-with-address "0xcccccccccccccccccccccccccccccccccccccccc")
                                        :old-address "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
                                        :new-address "0xcccccccccccccccccccccccccccccccccccccccc"})
    (@#'hyperopen.wallet.address-watcher/process-pending-subscription!)
    (is (= [["0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" "0xcccccccccccccccccccccccccccccccccccccccc"]] @calls))
    (is (nil? (:pending-subscription (watcher-state))))))

(deftest process-pending-subscription-catches-handler-errors-test
  (let [logs (atom [])
        handler (reify watcher/IAddressChangeHandler
                  (on-address-changed [_ _ _]
                    (throw (js/Error. "pending boom")))
                  (get-handler-name [_]
                    "pending-thrower"))]
    (watcher/add-handler! handler)
    (swap! @#'hyperopen.wallet.address-watcher/address-watcher-state
           assoc :pending-subscription {:old-state (state-with-address "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
                                        :new-state (state-with-address "0xcccccccccccccccccccccccccccccccccccccccc")
                                        :old-address "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
                                        :new-address "0xcccccccccccccccccccccccccccccccccccccccc"})
    (with-redefs [hyperopen.telemetry/log! (fn [& args]
                                             (swap! logs conj args))]
      (@#'hyperopen.wallet.address-watcher/process-pending-subscription!))
    (is (some #(str/includes? (str (first %)) "Error in pending subscription handler")
              @logs))
    (is (nil? (:pending-subscription (watcher-state))))))

(deftest disconnected-notify-handlers-stores-pending-even-for-nil-new-address-test
  (watcher/on-websocket-disconnected!)
  (watcher/add-handler!
   (reify watcher/IAddressChangeHandler
     (on-address-changed [_ _ _] nil)
     (get-handler-name [_] "disconnect-pending")))
  (@#'hyperopen.wallet.address-watcher/notify-handlers!
   (state-with-address "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
   (state-with-address nil))
  (is (= {:old-state (state-with-address "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
          :new-state (state-with-address nil)
          :old-address "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
          :new-address nil}
         (:pending-subscription (watcher-state)))))

(deftest an-outage-is-told-to-each-handler-as-one-change-test
  (let [address-a "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        address-b "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        address-c "0xcccccccccccccccccccccccccccccccccccccccc"
        store (atom nil)
        calls (atom [])
        handler (fn [handler-name watched]
                  (reify
                    watcher/IAddressChangeHandler
                    (on-address-changed [_ old-address new-address]
                      (swap! calls conj [handler-name old-address new-address]))
                    (get-handler-name [_] handler-name)

                    watcher/IWatchedValueHandler
                    (watched-value [_ state] (watched state))))
        show! #(swap! store assoc-in [:wallet :address] %)]
    (watcher/add-handler! (handler "streams" #(when (:streams? %) (get-in % [:wallet :address]))))
    (watcher/add-handler! (handler "account" #(get-in % [:wallet :address])))
    (watcher/start-watching! store)
    (doseq [[label told changes]
            [["the last change concerns one of them"
              [["streams" address-a nil] ["account" address-a address-b]]
              [#(show! address-b) #(swap! store assoc :streams? false)]]
             ["two accounts later"
              [["streams" address-a address-c] ["account" address-a address-c]]
              [#(show! address-b) #(show! address-c)]]
             ["three accounts later"
              [["streams" address-a nil] ["account" address-a nil]]
              [#(show! address-b) #(show! address-c) #(show! nil)]]
             ["back again"
              [["streams" address-a address-a] ["account" address-a address-a]]
              [#(show! address-b) #(show! address-a)]]]]
      (testing label
        (watcher/on-websocket-connected!)
        (reset! store (assoc (state-with-address address-a) :streams? true))
        (reset! calls [])
        (watcher/on-websocket-disconnected!)
        (run! #(%) changes)
        (is (= [] @calls))
        (watcher/on-websocket-connected!)
        (is (= told @calls))
        (watcher/on-websocket-connected!)
        (is (= told @calls) "it is told once")))
    (watcher/stop-watching! store)))

(defn- early-recording-handler
  [calls]
  (reify
    watcher/IAddressChangeHandler
    (on-address-changed [_ _ new-address]
      (swap! calls conj [:connected new-address]))
    (get-handler-name [_] "early-recording")

    watcher/IEarlyAddressHandler
    (on-early-address-changed [_ new-address]
      (swap! calls conj [:early new-address]))))

(deftest early-handlers-hear-of-an-address-only-until-the-first-connection-test
  (let [address-a "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        address-b "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        store (atom (state-with-address nil))
        calls (atom [])
        take-calls! (fn [] (let [seen @calls] (reset! calls []) seen))]
    (watcher/add-handler! (early-recording-handler calls))
    (watcher/start-watching! store)
    (reset! store (state-with-address address-a))
    (is (= [[:early address-a]] (take-calls!)))
    (reset! store (state-with-address nil))
    (is (= [[:early nil]] (take-calls!)))
    (reset! store (state-with-address address-b))
    (is (= [[:early address-b]] (take-calls!)))
    (watcher/on-websocket-connected!)
    (is (= [[:connected address-b]] (take-calls!))
        "the usual handling still follows the connection")
    (reset! store (state-with-address address-a))
    (is (= [[:connected address-a]] (take-calls!)))
    (watcher/on-websocket-disconnected!)
    (reset! store (state-with-address address-b))
    (is (= [] (take-calls!)) "an outage waits for the connection to return")
    (watcher/on-websocket-connected!)
    (is (= [[:connected address-b]] (take-calls!)))
    (watcher/stop-watching! store)))

(deftest a-failing-early-handler-keeps-the-pending-change-and-the-other-handlers-test
  (let [address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        calls (atom [])
        logs (atom [])]
    (watcher/add-handler!
     (reify
       watcher/IAddressChangeHandler
       (on-address-changed [_ _ _] nil)
       (get-handler-name [_] "failing")

       watcher/IEarlyAddressHandler
       (on-early-address-changed [_ _] (throw (js/Error. "boom")))))
    (watcher/add-handler! (early-recording-handler calls))
    (with-redefs [telemetry/log! (fn [& args] (swap! logs conj args))]
      (watcher/sync-current-address! (atom (state-with-address address))))
    (is (= [[:early address]] @calls))
    (is (= address (get-in (watcher-state) [:pending-subscription :new-address])))
    (is (some #(str/includes? (str (first %)) "Error in early address change handler failing: boom")
              @logs))))

(deftest empty-handler-and-no-match-removal-branches-test
  (watcher/on-websocket-connected!)
  (@#'hyperopen.wallet.address-watcher/notify-handlers! nil (state-with-address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"))
  (is (nil? (:pending-subscription (watcher-state))))
  (watcher/on-websocket-disconnected!)
  (swap! @#'hyperopen.wallet.address-watcher/address-watcher-state
         assoc :handlers []
         :pending-subscription {:old-state (state-with-address "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
                                :new-state (state-with-address "0xcccccccccccccccccccccccccccccccccccccccc")
                                :old-address "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
                                :new-address "0xcccccccccccccccccccccccccccccccccccccccc"})
  (@#'hyperopen.wallet.address-watcher/process-pending-subscription!)
  (is (nil? (:pending-subscription (watcher-state))))
  (watcher/remove-handler! "missing-handler")
  (is (empty? (:handlers (watcher-state)))))

(deftest remove-handler-preserves-vector-order-when-readding-test
  (let [make-handler (fn [handler-name]
                       (reify watcher/IAddressChangeHandler
                         (on-address-changed [_ _ _] nil)
                         (get-handler-name [_]
                           handler-name)))]
    (watcher/add-handler! (make-handler "first-handler"))
    (watcher/add-handler! (make-handler "second-handler"))
    (watcher/remove-handler! "first-handler")
    (watcher/add-handler! (make-handler "replacement-handler"))
    (is (vector? (:handlers (watcher-state))))
    (is (= ["second-handler" "replacement-handler"]
           (mapv watcher/get-handler-name
                 (:handlers (watcher-state)))))))

(deftest custom-watched-value-handler-reacts-when-policy-flips-with-same-address-test
  (let [calls (atom [])
        handler (reify
                  watcher/IAddressChangeHandler
                  (on-address-changed [_ old-value new-value]
                    (swap! calls conj [old-value new-value]))
                  (get-handler-name [_]
                    "custom-watch-handler")

                  watcher/IWatchedValueHandler
                  (watched-value [_ state]
                    (when-not (true? (get-in state [:route-policy :disabled?]))
                      (get-in state [:wallet :address]))))]
    (watcher/add-handler! handler)
    (watcher/on-websocket-connected!)
    (swap! @#'hyperopen.wallet.address-watcher/address-watcher-state
           assoc :watching? true)
    (@#'hyperopen.wallet.address-watcher/address-change-listener
     nil nil
     {:wallet {:address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}
      :route-policy {:disabled? false}}
     {:wallet {:address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}
      :route-policy {:disabled? true}})
    (is (= [["0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" nil]]
           @calls))))

(deftest start-and-stop-watching-are-idempotent-test
  (let [store (atom {:wallet {:address nil}})
        calls (atom [])
        handler-name "address-watcher-listener-test"
        handler (reify watcher/IAddressChangeHandler
                  (on-address-changed [_ old-address new-address]
                    (swap! calls conj [old-address new-address]))
                  (get-handler-name [_] handler-name))]
    (watcher/add-handler! handler)
    (watcher/on-websocket-connected!)
    (watcher/start-watching! store)
    (watcher/start-watching! store)
    (swap! store assoc-in [:wallet :address] "0xffffffffffffffffffffffffffffffffffffffff")
    (is (= [[nil "0xffffffffffffffffffffffffffffffffffffffff"]] @calls))
    (watcher/stop-watching! store)
    (watcher/stop-watching! store)
    (swap! store assoc-in [:wallet :address] "0x1111111111111111111111111111111111111111")
    (is (= [[nil "0xffffffffffffffffffffffffffffffffffffffff"]] @calls))
    (watcher/remove-handler! handler-name)))

(deftest websocket-disconnect-updates-state-flag-test
  (watcher/on-websocket-connected!)
  (is (true? (:ws-connected? (watcher-state))))
  (watcher/on-websocket-disconnected!)
  (is (false? (:ws-connected? (watcher-state)))))
