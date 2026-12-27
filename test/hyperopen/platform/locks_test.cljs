(ns hyperopen.platform.locks-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.platform.locks :as locks]
            [hyperopen.test-support.web-locks :as web-locks]))

(def ^:private refused "Access to the Locks API is denied in this context.")

(deftest a-browser-that-refuses-locks-is-treated-like-one-without-them-test
  (async done
    (locks/reset-in-tab-state!)
    (let [restore! (web-locks/stand-in! {:request #(js/Promise.reject (js/Error. refused))})
          release (atom nil)
          runs (atom 0)
          held (locks/alone-as-far-as-known! "a" #(js/Promise. (fn [resolve _] (reset! release resolve))))]
      (-> (js/Promise.resolve nil)
          (.then (fn [_] (locks/alone-as-far-as-known! "b" (fn [] (swap! runs inc) :ran))))
          (.then (fn [r]
                   (is (= {:acquired? true :value :ran} r))
                   (locks/alone-as-far-as-known! "a" (fn [] :ran))))
          (.then (fn [r]
                   (is (= {:acquired? false} r) "this tab still knows of itself")
                   (@release :done)
                   held))
          (.then (fn [r]
                   (is (= {:acquired? true :value :done} r))
                   (locks/with-exclusive-lock-if-available! "a" (fn [] (swap! runs inc)))))
          (.then #(is false "who needs a lock between tabs is told that there is none")
                 #(is (= refused (.-message %))))
          (.then (fn [_] (is (= 1 @runs))))
          (.finally (fn [] (restore!) (done)))))))

(deftest work-that-fails-under-a-lock-is-not-done-again-test
  (async done
    (locks/reset-in-tab-state!)
    (let [restore! (web-locks/stand-in!
                    {:request (fn [_ _ f] (js/Promise. (fn [resolve _] (resolve (f #js {})))))})
          runs (atom 0)]
      (-> (locks/alone-as-far-as-known! "a" (fn [] (swap! runs inc) (throw (js/Error. "boom"))))
          (.then #(is false "it must be told")
                 #(is (= "boom" (.-message %))))
          (.then (fn [_] (is (= 1 @runs))))
          (.finally (fn [] (restore!) (done)))))))

(deftest a-lock-that-another-tab-holds-is-not-taken-test
  (async done
    (locks/reset-in-tab-state!)
    (let [restore! (web-locks/stand-in!
                    {:request (fn [_ _ f] (js/Promise. (fn [resolve _] (resolve (f nil)))))})
          runs (atom 0)]
      (-> (locks/alone-as-far-as-known! "a" (fn [] (swap! runs inc)))
          (.then (fn [r]
                   (testing "the browser did answer, so nothing else is tried"
                     (is (= [{:acquired? false} 0] [r @runs])))))
          (.finally (fn [] (restore!) (done)))))))
