(ns hyperopen.api.trading.signed-post
  "Posts one signed request until the exchange has given a definite answer to it.

  The exchange carries out a signed request at most once, because it remembers the
  nonce. The same request can therefore be posted again when its answer was lost. A
  request that may have arrived must never be signed anew: with a new nonce it would
  be carried out a second time."
  (:require [hyperopen.api.trading.http :as http]
            [hyperopen.platform :as platform]))

(def no-answer-message
  "No clear answer from the exchange. This may have gone through. Check your account before sending it again.")

(def already-received-message
  "The exchange already has this request. It may have gone through. Check your account before sending it again.")

(defn repeat-refused-message
  [refusal]
  (str "The exchange refused a repeat of this request: " refusal
       " The first one may have gone through. Check your account before sending it again."))

(def offline-message
  "You are offline. Nothing was sent.")

(def repeat-delays-ms
  [500 1000 2000 3000 4000])

(def ^:private repeat-window-ms 15000)

(def ^:private answer-window-ms 30000)

(def ^:private answer-grace-ms 5000)

(def ^:private minimum-wait-ms 1000)

(defn outcome-unknown?
  "True for the error of a request that may have been carried out."
  [err]
  (= :unknown (:delivery (ex-data err))))

(defn may-be-posted-again?
  "True for the error of a request whose nonce may still be unused."
  [err]
  (and (outcome-unknown? err)
       (contains? #{:no-answer :repeat-refused} (:reason (ex-data err)))))

(defn- no-answer-error
  [cause]
  (ex-info no-answer-message {:delivery :unknown :reason :no-answer} cause))

(defn- unclear-answer-error
  [body]
  (cond
    (http/duplicate-nonce-response? body)
    (ex-info already-received-message {:delivery :unknown :reason :already-received})

    (http/nonce-error-response? body)
    (ex-info no-answer-message {:delivery :unknown :reason :nonce-refused})

    :else
    (ex-info (repeat-refused-message (http/response-error-text body))
             {:delivery :unknown :reason :repeat-refused})))

(defn not-sent-error
  [message reason]
  (ex-info message {:delivery :not-sent :reason reason}))

(defn while-preparing
  "`step`, the promise of something that a request needs before it can be posted. When it
  is rejected, the error says that nothing was sent."
  [step]
  (.catch step
          (fn [err]
            (throw (ex-info (or (.-message err) (str err))
                            {:delivery :not-sent :reason :not-prepared}
                            err)))))

(defn- time-limits
  [now-ms valid-until-ms]
  (if (number? valid-until-ms)
    {:repeat-until-ms (- valid-until-ms minimum-wait-ms)
     :answer-by-ms (+ valid-until-ms answer-grace-ms)
     :final-at-ms valid-until-ms}
    {:repeat-until-ms (+ now-ms repeat-window-ms)
     :answer-by-ms (+ now-ms answer-window-ms)
     :final-at-ms now-ms}))

(defn- answer-kind
  [http-status body]
  (cond
    (contains? #{408 425 429} http-status) :turned-away
    (and (number? http-status) (<= 400 http-status 499)) :refused-by-gateway
    (and (number? http-status) (not (<= 200 http-status 299))) :lost
    (or (not (map? body)) (http/unreadable-body? body)) :lost
    :else :exchange))

(defn- verdict
  "What an answer says about the request. `lost?` means that an earlier post of the
  same request may have arrived. Only an \"ok\" is then still clear, because it means
  that the nonce was unused until now."
  [{:keys [kind body]} lost?]
  (case kind
    :lost :try-again
    :turned-away :try-again
    :refused-by-gateway (if lost? :try-again :answered)
    :exchange (cond
                (= "ok" (:status body)) :answered
                (or lost? (http/duplicate-nonce-response? body)) :not-known
                :else :answered)))

(defn- answer-deadline
  [answer-by-ms]
  (if (exists? js/AbortController)
    (let [controller (js/AbortController.)
          timer (platform/set-timeout! #(.abort controller)
                                       (max minimum-wait-ms
                                            (- answer-by-ms (platform/now-ms))))]
      {:signal (.-signal controller)
       :release! #(platform/clear-timeout! timer)})
    {:signal nil
     :release! (fn [] nil)}))

(defn- post-once!
  [post! answer-by-ms]
  (let [{:keys [signal release!]} (answer-deadline answer-by-ms)
        http-status (atom nil)
        posted (try
                 (post! signal)
                 (catch :default err
                   (release!)
                   (throw err)))]
    (-> posted
        (.then (fn [resp]
                 (reset! http-status (some-> resp .-status))
                 (http/parse-json! resp)))
        (.then (fn [body]
                 (release!)
                 {:kind (answer-kind @http-status body)
                  :body body}))
        (.catch (fn [err]
                  (release!)
                  {:kind :lost
                   :error err})))))

(defn- wait!
  [delay-ms]
  (js/Promise.
   (fn [resolve _reject]
     (platform/set-timeout! #(resolve nil) (max 0 delay-ms)))))

(defn post-until-answered!
  "Posts with `post!`, a function of an abort signal, and resolves to
  {:body answer :posts n}. The same request is posted again while its answer is lost
  and it is still valid. Rejects with an error for which `outcome-unknown?` holds when
  no definite answer came.

  `valid-until-ms` is the time after which the exchange no longer carries the request
  out; an unclear end is not reported before it. With `harmless-to-repeat?` an unclear
  answer is handed back as it is. `posted-before?` says that this very request got no
  clear answer earlier. `still-wanted?` is asked before each repeat."
  [post! {:keys [valid-until-ms harmless-to-repeat? posted-before? still-wanted?]
          :or {still-wanted? (constantly true)}}]
  (let [{:keys [repeat-until-ms answer-by-ms final-at-ms]}
        (time-limits (platform/now-ms) valid-until-ms)]
    (letfn [(not-known [body posts]
              (if harmless-to-repeat?
                {:body body :posts posts :harmless-to-repeat? true}
                (throw (unclear-answer-error body))))
            (give-up! [err]
              (let [error (no-answer-error err)
                    remaining-ms (- final-at-ms (platform/now-ms))]
                (if (pos? remaining-ms)
                  (-> (wait! remaining-ms)
                      (.then (fn [_] (throw error))))
                  (throw error))))
            (try-again! [posts delays lost? {:keys [kind body error]} offline?]
              (let [delay-ms (first delays)
                    lost?* (or lost? (= :lost kind))]
                (cond
                  (and offline? (platform/offline?) (not lost?) error)
                  (throw (not-sent-error offline-message :offline))

                  (and delay-ms
                       (< (+ (platform/now-ms) delay-ms) repeat-until-ms))
                  (-> (wait! delay-ms)
                      (.then #(if (still-wanted?)
                                (attempt! (inc posts) (rest delays) lost?*)
                                (give-up! error))))

                  lost?*
                  (give-up! error)

                  :else
                  {:body body :posts posts})))
            (attempt! [posts delays lost?]
              (let [offline? (platform/offline?)]
                (-> (post-once! post! answer-by-ms)
                    (.then
                     (fn [answer]
                       (case (verdict answer lost?)
                         :answered {:body (:body answer) :posts posts}
                         :not-known (not-known (:body answer) posts)
                         :try-again (try-again! posts delays lost? answer offline?)))))))]
      (attempt! 1 repeat-delays-ms (true? posted-before?)))))

(defn may-sign-again?
  "Only a request that was posted once, and refused for its nonce, has certainly not
  been carried out and may be signed anew. One that is harmless to repeat may be too
  when the exchange has seen it before."
  [{:keys [body posts harmless-to-repeat?]}]
  (and (not= "ok" (:status body))
       (http/nonce-error-response? body)
       (or harmless-to-repeat?
           (and (= 1 posts)
                (not (http/duplicate-nonce-response? body))))))
