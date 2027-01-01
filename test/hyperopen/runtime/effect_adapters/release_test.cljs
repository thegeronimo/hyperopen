(ns hyperopen.runtime.effect-adapters.release-test
  (:require [cljs.test :refer-macros [async deftest is use-fixtures]]
            [hyperopen.platform :as platform]
            [hyperopen.runtime.effect-adapters.release :as release]))

(def ^:private original-set-timeout (atom nil))
(def ^:private scheduled (atom []))

(use-fixtures :each
  {:before (fn []
             (reset! original-set-timeout platform/set-timeout!)
             (reset! scheduled [])
             (set! platform/set-timeout! (fn [f _ms] (swap! scheduled conj f))))
   :after (fn [] (set! platform/set-timeout! @original-set-timeout))})

(defn- copy! [store clipboard]
  (release/copy-build-info nil store "Build: abc" clipboard))

(defn- status [store]
  (get-in @store [:release :copy-status :kind]))

(deftest copied-is-only-said-once-the-browser-confirms-test
  (async done
    (let [written (atom nil)
          confirm! (atom nil)
          store (atom {})
          answer (copy! store #js {:writeText (fn [text]
                                                (reset! written text)
                                                (js/Promise. (fn [resolve] (reset! confirm! resolve))))})]
      (is (= "Build: abc" @written))
      (is (nil? (status store)))
      (@confirm!)
      (.then answer
             (fn [_]
               (is (= :copied (status store)))
               (doseq [f @scheduled] (f))
               (is (nil? (status store)) "the message goes away again")
               (done))))))

(deftest a-copy-that-fails-says-so-test
  (async done
    (let [refused (atom {})
          without-clipboard (atom {})]
      (-> (js/Promise.all #js [(copy! refused #js {:writeText #(js/Promise.reject (js/Error. "denied"))})
                               (copy! without-clipboard nil)])
          (.then (fn [_]
                   (is (= :failed (status refused)))
                   (is (= :failed (status without-clipboard)))
                   (done)))))))

(deftest an-older-timer-does-not-clear-a-newer-message-test
  (async done
    (let [store (atom {})
          clipboard #js {:writeText #(js/Promise.resolve nil)}]
      (-> (copy! store clipboard)
          (.then #(copy! store clipboard))
          (.then (fn [_]
                   ((first @scheduled))
                   (is (= :copied (status store)))
                   ((second @scheduled))
                   (is (nil? (status store)))
                   (done)))))))
