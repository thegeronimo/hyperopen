(ns hyperopen.funding.submit-guard
  "What has to hold before a submit button of the funding dialogs does anything."
  (:require [hyperopen.account.requests :as account-requests]))

(defn of-its-account
  "`dialog` with the account it belongs to. A deposit goes from the wallet to its main
  account, so a subaccount that is selected meanwhile changes nothing about it."
  [state dialog]
  (cond-> (account-requests/opened-for-this-account state dialog)
    (= :deposit (:mode dialog)) account-requests/for-this-wallet))

(defn opened-for-this-account
  "`effects` that open a dialog at `path`, with that dialog tied to the account of
  `state`."
  [state path effects]
  (mapv (fn [[effect-id path* dialog :as effect]]
          (if (and (= :effects/save effect-id) (= path path*))
            [effect-id path* (of-its-account state dialog)]
            effect))
        effects))

(defn submit-effects
  "The effects of `submit` for the `dialog` at `path`: none while its request is being
  sent, a refusal when it was opened for another account. The flag is in the store
  before the next click is handled, a button drawn as disabled is not."
  [state path dialog submit]
  (if (true? (:submitting? dialog))
    []
    (if-let [message (account-requests/dialog-refusal state dialog)]
      [[:effects/save-many [[(conj path :submitting?) false]
                            [(conj path :error) message]]]]
      (submit))))
