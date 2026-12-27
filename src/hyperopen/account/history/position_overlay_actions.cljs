(ns hyperopen.account.history.position-overlay-actions
  (:require [hyperopen.account.guarded-effects :as guarded-effects]
            [hyperopen.account.history.position-margin :as position-margin]
            [hyperopen.account.history.position-reduce :as position-reduce]
            [hyperopen.account.history.position-tpsl :as position-tpsl]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.platform :as platform]
            [hyperopen.trading-settings :as trading-settings]))

(defn- tpsl-modal-with-locale
  [state]
  (assoc (or (get-in state [:positions-ui :tpsl-modal])
             (position-tpsl/default-modal-state))
         :locale (get-in state [:ui :locale])))

(defn- reduce-popover-with-locale
  [state]
  (assoc (or (get-in state [:positions-ui :reduce-popover])
             (position-reduce/default-popover-state))
         :locale (get-in state [:ui :locale])))

(defn- margin-modal-with-locale
  [state]
  (assoc (or (get-in state [:positions-ui :margin-modal])
             (position-margin/default-modal-state))
         :locale (get-in state [:ui :locale])))

(defn- full-market-metadata-loaded?
  [state]
  (= :full (get-in state [:asset-selector :phase])))

(defn- dialogs-with
  "The states of the three position dialogs, of which only `opened` is open."
  [state opened]
  (let [dialogs (merge {:tpsl-modal (position-tpsl/default-modal-state)
                        :reduce-popover (position-reduce/default-popover-state)
                        :margin-modal (position-margin/default-modal-state)}
                       (update-vals opened #(account-requests/for-this-account state %)))
        opened-key (key (first opened))]
    [[:effects/save-many
      (mapv (fn [dialog-key]
              [[:positions-ui dialog-key] (get dialogs dialog-key)])
            (cons opened-key (remove #{opened-key} [:tpsl-modal :reduce-popover :margin-modal])))]]))

(defn open-position-tpsl-modal
  ([state position-data]
   (open-position-tpsl-modal state position-data nil))
  ([state position-data trigger-bounds]
   (dialogs-with state
                 {:tpsl-modal (assoc (position-tpsl/from-position-row position-data trigger-bounds)
                                     :locale (get-in state [:ui :locale]))})))

(defn close-position-tpsl-modal [_state]
  [[:effects/save [:positions-ui :tpsl-modal]
    (position-tpsl/default-modal-state)]])

(defn handle-position-tpsl-modal-keydown [state key]
  (if (= key "Escape")
    (close-position-tpsl-modal state)
    []))

(defn set-position-tpsl-modal-field [state path value]
  (let [modal (tpsl-modal-with-locale state)
        path* (if (vector? path) path [path])]
    [[:effects/save [:positions-ui :tpsl-modal]
      (position-tpsl/set-modal-field modal path* value)]]))

(defn set-position-tpsl-configure-amount [state checked]
  (let [modal (tpsl-modal-with-locale state)]
    [[:effects/save [:positions-ui :tpsl-modal]
      (position-tpsl/set-configure-amount modal checked)]]))

(defn set-position-tpsl-limit-price [state checked]
  (let [modal (tpsl-modal-with-locale state)]
    [[:effects/save [:positions-ui :tpsl-modal]
      (position-tpsl/set-limit-price modal checked)]]))

(defn trigger-close-all-positions [_state]
  [])

(defn open-position-reduce-popover
  ([state position-data]
   (open-position-reduce-popover state position-data nil))
  ([state position-data trigger-bounds]
   (cond-> (dialogs-with state
                         {:reduce-popover
                          (assoc (position-reduce/from-position-row position-data trigger-bounds)
                                 :locale (get-in state [:ui :locale]))})
     (not (full-market-metadata-loaded? state))
     (conj [:effects/fetch-asset-selector-markets]))))

(defn close-position-reduce-popover [_state]
  [[:effects/save [:positions-ui :reduce-popover]
    (position-reduce/default-popover-state)]])

(defn handle-position-reduce-popover-keydown [state key]
  (if (= key "Escape")
    (close-position-reduce-popover state)
    []))

(defn set-position-reduce-popover-field [state path value]
  (let [popover (reduce-popover-with-locale state)
        path* (if (vector? path) path [path])]
    [[:effects/save [:positions-ui :reduce-popover]
      (position-reduce/set-popover-field popover path* value)]]))

(defn set-position-reduce-size-percent [state percent]
  (let [popover (reduce-popover-with-locale state)]
    [[:effects/save [:positions-ui :reduce-popover]
      (position-reduce/set-size-percent popover percent)]]))

(defn set-position-reduce-limit-price-to-mid [state]
  (let [popover (reduce-popover-with-locale state)]
    [[:effects/save [:positions-ui :reduce-popover]
      (position-reduce/set-limit-price-to-mid popover)]]))

(def ^:private confirm-close-position-message
  "Submit this close order?\n\nDisable close-position confirmation in Trading settings if you prefer one-click closes.")

(defn submit-position-reduce-close [state]
  (let [popover (reduce-popover-with-locale state)
        refusal (account-requests/dialog-refusal state popover)
        {:keys [ok? display-message request]} (position-reduce/prepare-submit state popover)
        held-back (when ok?
                    (guarded-effects/held-back
                     state
                     :effects/api-submit-order
                     request
                     {:error-path [:positions-ui :reduce-popover :error]
                      :now-ms (platform/now-ms)}))
        next-popover (assoc popover :error nil)]
    (cond
      (or refusal (not ok?))
      [[:effects/save [:positions-ui :reduce-popover]
        (assoc popover :error (or refusal display-message))]]

      held-back
      held-back

      (trading-settings/confirm-close-position? state)
      [[:effects/confirm-api-submit-order {:variant :close-position
                                           :message confirm-close-position-message
                                           :request request
                                           :path-values [[[:positions-ui :reduce-popover] next-popover]]}]]

      :else
      [[:effects/save [:positions-ui :reduce-popover] next-popover]
       [:effects/api-submit-order request]])))

(defn open-position-margin-modal
  ([state position-data]
   (open-position-margin-modal state position-data nil))
  ([state position-data trigger-bounds]
   (dialogs-with state
                 {:margin-modal
                  (position-margin/from-position-row state position-data trigger-bounds)})))

(defn close-position-margin-modal [_state]
  [[:effects/save [:positions-ui :margin-modal]
    (position-margin/default-modal-state)]])

(defn handle-position-margin-modal-keydown [state key]
  (if (= key "Escape")
    (close-position-margin-modal state)
    []))

(defn set-position-margin-modal-field [state path value]
  (let [modal (margin-modal-with-locale state)
        path* (if (vector? path) path [path])]
    [[:effects/save [:positions-ui :margin-modal]
      (position-margin/set-modal-field modal path* value)]]))

(defn set-position-margin-amount-percent [state percent]
  (let [modal (margin-modal-with-locale state)]
    [[:effects/save [:positions-ui :margin-modal]
      (position-margin/set-amount-percent modal percent)]]))

(defn set-position-margin-amount-to-max [state]
  (let [modal (margin-modal-with-locale state)]
    [[:effects/save [:positions-ui :margin-modal]
      (position-margin/set-amount-to-max modal)]]))

(defn- submit-from-dialog
  "What the submit button of the dialog at `path` does. `prepare-submit` checks the
  dialog and builds the request that `effect-id` sends."
  [state path default-modal-state prepare-submit effect-id]
  (let [modal (or (get-in state path) (default-modal-state))
        refusal (account-requests/dialog-refusal state modal)
        {:keys [ok? display-message request]} (prepare-submit state modal)
        submitting-path (conj path :submitting?)
        error-path (conj path :error)
        held-back (when ok?
                    (guarded-effects/held-back state effect-id request
                                               {:error-path error-path
                                                :now-ms (platform/now-ms)}))]
    (cond
      (true? (:submitting? modal))
      []

      (or refusal (not ok?))
      [[:effects/save-many [[submitting-path false]
                            [error-path (or refusal display-message)]]]]

      held-back
      held-back

      :else
      [[:effects/save-many [[submitting-path true]
                            [error-path nil]]]
       [effect-id request]])))

(defn submit-position-margin-update [state]
  (submit-from-dialog state
                      [:positions-ui :margin-modal]
                      position-margin/default-modal-state
                      position-margin/prepare-submit
                      :effects/api-submit-position-margin))

(defn submit-position-tpsl [state]
  (submit-from-dialog state
                      [:positions-ui :tpsl-modal]
                      position-tpsl/default-modal-state
                      position-tpsl/prepare-submit
                      :effects/api-submit-position-tpsl))
