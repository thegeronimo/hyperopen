(ns hyperopen.funding.application.submit-dialog
  "How a request that was sent from a funding dialog ends in that dialog."
  (:require [clojure.string :as str]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.funding.dialog-claim :as dialog-claim]
            [hyperopen.funding.submit-guard :as submit-guard]
            [hyperopen.funding.submit-outcome :as submit-outcome]))

(def ^:private modal-path
  [:funding-ui :modal])

(defn claim!
  [store]
  (dialog-claim/claim! store modal-path submit-guard/of-its-account))

(defn own-dialog?
  [state request-id]
  (dialog-claim/holds? state modal-path request-id))

(defn settle!
  [store request-id changes]
  (dialog-claim/settle! store modal-path request-id changes))

(defn close!
  [{:keys [store close-funding-modal! default-funding-modal-state]} request-id]
  (when (own-dialog? @store request-id)
    (close-funding-modal! store default-funding-modal-state)))

(defn show-failure!
  "Shows `message` in the request's own dialog, with `changes` merged into it, and as a
  toast. Once that dialog is gone the toast is all there is."
  ([deps request-id message]
   (show-failure! deps request-id message nil))
  ([{:keys [store show-toast! set-funding-submit-error!]} request-id message changes]
   (if (own-dialog? @store request-id)
     (do
       (settle! store request-id changes)
       (set-funding-submit-error! store show-toast! message))
     (show-toast! store :error (submit-outcome/lasting-toast message)))))

(defn show-refusal!
  "Shows the exchange's refusal, which is certain: nothing was carried out."
  [{:keys [exchange-response-error] :as deps} request-id prefix resp]
  (let [text (str/trim (str (or (:error resp) (exchange-response-error resp))))]
    (show-failure! deps request-id
                   (str prefix (if (seq text) text "Unknown exchange error")))))

(defn show-error!
  "Ends a request that was rejected with `err`. The form stays filled in only while
  pressing the same again is safe. When the request may have been carried out, the
  account is read again."
  [{:keys [runtime-error-message refresh!] :as deps} request-id prefix err]
  (show-failure! deps
                 request-id
                 (submit-outcome/error-sentence prefix (runtime-error-message err) err)
                 (when-not (submit-outcome/same-again-is-safe? err)
                   {:amount-input ""}))
  (when (account-requests/outcome-unknown? err)
    (refresh!))
  nil)
