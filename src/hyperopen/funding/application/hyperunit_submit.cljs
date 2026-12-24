(ns hyperopen.funding.application.hyperunit-submit
  (:require [clojure.string :as str]
            [hyperopen.funding.submit-outcome :as submit-outcome]))

(defn submit-hyperunit-address-deposit-request!
  [{:keys [normalize-address
           non-blank-text
           resolve-hyperunit-base-urls
           request-existing-hyperunit-deposit-address!
           fetch-hyperunit-address-with-source-fallbacks!
           hyperunit-request-error-message]}
   store
   owner-address
   action]
  (let [destination-address (normalize-address owner-address)
        from-chain (some-> (:fromChain action) str str/trim str/lower-case)
        asset (some-> (:asset action) str str/trim str/lower-case)
        network-label (or (non-blank-text (:network action))
                          (some-> from-chain str/capitalize))
        base-urls (resolve-hyperunit-base-urls store)
        base-url (first base-urls)]
    (cond
      (nil? destination-address)
      (js/Promise.resolve {:status "err"
                           :error "Connect your wallet before generating a deposit address."})

      (not (seq from-chain))
      (js/Promise.resolve {:status "err"
                           :error "Deposit source chain is missing for this asset."})

      (not (seq asset))
      (js/Promise.resolve {:status "err"
                           :error "Deposit asset is missing for this request."})

      :else
      (let [to-success-response (fn [{:keys [address signatures]} reused-address?]
                                  {:status "ok"
                                   :keep-modal-open? true
                                   :network network-label
                                   :asset asset
                                   :from-chain from-chain
                                   :deposit-address address
                                   :deposit-signatures signatures
                                   :reused-address? (true? reused-address?)})
            generate-address! (fn []
                                (-> (fetch-hyperunit-address-with-source-fallbacks! base-url
                                                                                    base-urls
                                                                                    from-chain
                                                                                    "hyperliquid"
                                                                                    asset
                                                                                    destination-address)
                                    (.then (fn [{:keys [address signatures]}]
                                             (to-success-response {:address address
                                                                   :signatures signatures}
                                                                  false)))))
            lookup-existing-address! (fn []
                                       (request-existing-hyperunit-deposit-address!
                                        base-url
                                        base-urls
                                        destination-address
                                        from-chain
                                        asset))
            fallback-after-generate-error!
            (fn [generate-error]
              (-> (lookup-existing-address!)
                  (.then (fn [fallback-address]
                           (if (map? fallback-address)
                             (to-success-response fallback-address true)
                             (js/Promise.reject generate-error))))))]
        (-> (lookup-existing-address!)
            (.then (fn [existing-address]
                     (if (map? existing-address)
                       (js/Promise.resolve (to-success-response existing-address true))
                       (.catch (generate-address!) fallback-after-generate-error!))))
            (.catch (fn [err]
                      {:status "err"
                       :error (hyperunit-request-error-message err
                                                               {:asset asset
                                                                :source-chain from-chain})})))))))

(defn- unanswered-path
  [source-address action]
  [:funding-ui :unanswered-hyperunit-withdrawals [source-address action]])

(defn- remember-unanswered!
  [store path address]
  (swap! store assoc-in path address))

(defn- forget-unanswered!
  [store path]
  (swap! store update-in (pop path) dissoc (peek path)))

(defn- lookup-protocol-address!
  "Where the withdrawal has to be sent. The same withdrawal without a clear answer goes
  to the same address again, so that the sender recognises the request it still holds."
  [store path lookup!]
  (if-let [address (get-in @store path)]
    (js/Promise.resolve {:address address})
    (lookup!)))

(defn submit-hyperunit-send-asset-withdraw-request!
  "Looks up the address of HyperUnit and sends the asset there. Resolves to an \"err\" when
  the lookup fails, because then nothing was sent. An error of the exchange request is
  passed on as it is."
  [{:keys [normalize-address
           non-blank-text
           resolve-hyperunit-base-urls
           fetch-hyperunit-address-with-source-fallbacks!
           fallback-exchange-response-error
           hyperunit-request-error-message]}
   store
   owner-address
   action
   submit-send-asset!]
  (let [source-address (normalize-address owner-address)
        destination-address (non-blank-text (:destination action))
        destination-chain (some-> (:destinationChain action) str str/trim str/lower-case)
        asset (some-> (:asset action) str str/trim str/lower-case)
        token (non-blank-text (:token action))
        amount (some-> (:amount action) str str/trim)
        network-label (or (non-blank-text (:network action))
                          (some-> destination-chain str/capitalize))
        base-urls (resolve-hyperunit-base-urls store)
        base-url (first base-urls)
        path (unanswered-path source-address action)]
    (letfn [(send! [address]
              (.then (submit-send-asset! store
                                         source-address
                                         {:type "sendAsset"
                                          :destination address
                                          :sourceDex "spot"
                                          :destinationDex "spot"
                                          :token token
                                          :amount amount
                                          :fromSubAccount ""})
                     (fn [exchange-resp]
                       (forget-unanswered! store path)
                       (if (= "ok" (:status exchange-resp))
                         {:status "ok"
                          :keep-modal-open? true
                          :network network-label
                          :asset asset
                          :token token
                          :destination destination-address
                          :destination-chain destination-chain
                          :protocol-address address}
                         (let [error-text (str/trim (str (fallback-exchange-response-error exchange-resp)))]
                           {:status "err"
                            :error (if (seq error-text)
                                     error-text
                                     "Unknown exchange error")})))
                     (fn [err]
                       (if (submit-outcome/held-by-sender? err)
                         (remember-unanswered! store path address)
                         (forget-unanswered! store path))
                       (throw err))))]
      (cond
        (nil? source-address)
        (js/Promise.resolve {:status "err"
                             :error "Connect your wallet before withdrawing."})

        (not (seq destination-address))
        (js/Promise.resolve {:status "err"
                             :error "Enter a valid destination address."})

        (not (seq destination-chain))
        (js/Promise.resolve {:status "err"
                             :error "Withdrawal destination chain is missing for this asset."})

        (not (seq asset))
        (js/Promise.resolve {:status "err"
                             :error "Withdrawal asset is missing for this request."})

        (not (seq token))
        (js/Promise.resolve {:status "err"
                             :error "Withdrawal token symbol is missing for this request."})

        (not (seq amount))
        (js/Promise.resolve {:status "err"
                             :error "Enter a valid withdrawal amount."})

        :else
        (.then (lookup-protocol-address!
                store
                path
                #(fetch-hyperunit-address-with-source-fallbacks! base-url
                                                                 base-urls
                                                                 "hyperliquid"
                                                                 destination-chain
                                                                 asset
                                                                 destination-address))
               (fn [{:keys [address]}]
                 (send! address))
               (fn [err]
                 {:status "err"
                  :error (hyperunit-request-error-message err
                                                          {:asset asset
                                                           :source-chain destination-chain})}))))))
