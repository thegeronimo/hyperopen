(ns hyperopen.portfolio.optimizer.application.holdings-readiness
  "Whether enough of the shown account has arrived to fill the draft from its
  holdings, or to work out orders. The leverage limits follow from what the
  account is worth and from every position it has, and each asset keeps the name
  its market has then."
  (:require [hyperopen.account.context :as account-context]
            [hyperopen.account.surface-arrival :as surface-arrival]
            [hyperopen.account.surface-policy :as surface-policy]
            [hyperopen.portfolio.optimizer.application.current-portfolio :as current-portfolio]
            [hyperopen.subaccounts.saved-selection :as saved-selection]))

(def wait-limit-ms
  "How long to wait at most for holdings that may never arrive. The first repeat
  of a failed request falls within that time."
  20000)

(def ^:private wait-over-path
  "Beside the account type, so that a change of account clears it."
  [:account :holdings-wait-over?])

(defn end-wait
  "Has the shown account's holdings count as arrived without what is still
  missing about its venues and names. What the account is worth is waited for
  all the same."
  [state]
  (assoc-in state wait-over-path true))

(defn inputs
  "Every place of `state` that decides the answers of this namespace."
  [state]
  [(account-context/effective-account-address state)
   (:account-data-for state)
   (saved-selection/awaited? state)
   (:account state)
   (get-in state [:spot :clearinghouse-state])
   (get-in state [:spot :meta])
   (get-in state [:webdata2 :clearinghouseState])
   (:perp-dexs state)
   (:perp-dex-clearinghouse state)
   (get-in state [:asset-selector :loaded-phase])
   (get-in state [:asset-selector :market-by-key])])

(defn- full-market-list?
  "True once the full market list is there. What it lacks will not come."
  [state]
  (= :full (get-in state [:asset-selector :loaded-phase])))

(defn- own-market-priced?
  [state {:keys [instrument-id]}]
  (some? (current-portfolio/market-mark-price
          (get-in state [:asset-selector :market-by-key instrument-id]))))

(defn- spot-tokens-priced?
  "A token whose own market is unknown, or has no price, can carry the price of a
  perp that only shares its name."
  [state]
  (or (full-market-list? state)
      (let [{:keys [exposures warnings]} (current-portfolio/current-portfolio-snapshot state)]
        (and (not-any? #(= :missing-spot-price (:code %)) warnings)
             (every? #(own-market-priced? state %)
                     (filter #(= :spot (:market-type %)) exposures))))))

(defn- holdings-named?
  [state]
  (or (full-market-list? state)
      (every? :symbol
              (:exposures (current-portfolio/current-portfolio-snapshot state)))))

(defn- listed-venues
  [state]
  (surface-policy/normalize-dex-names (:perp-dexs state)))

(defn- venue-answered?
  [state venue]
  (surface-arrival/answered? state (surface-arrival/venue-surface venue)))

(defn- venues-known?
  [state]
  (let [venues (listed-venues state)]
    (and (pos? (count venues))
         (every? #(venue-answered? state %) venues))))

(defn- account-value-known?
  "False as well while a saved subaccount is about to replace the shown account."
  [state]
  (and (not (saved-selection/awaited? state))
       (surface-arrival/account-answered? state)
       (spot-tokens-priced? state)))

(defn- complete?
  [state]
  (and (account-value-known? state)
       (or (true? (get-in state wait-over-path))
           (and (venues-known? state)
                (holdings-named? state)))))

(defn arrived?
  "True once the holdings of the shown account are there. False without one."
  [state]
  (and (some? (account-context/effective-account-address state))
       (complete? state)))

(defn waiting?
  "True while the shown account's holdings are on their way. False without one."
  [state]
  (and (some? (account-context/effective-account-address state))
       (not (complete? state))))

(defn- venue-of
  "The named venue of a perp, nil for any other asset."
  [{:keys [instrument-id]}]
  (second (re-matches #"perp:([^:]+):.+" (str instrument-id))))

(defn- venue-missing?
  "False for a venue the exchange no longer lists, since nobody asks for it."
  [state venue]
  (let [listed (listed-venues state)]
    (and (or (empty? listed)
             (contains? (set listed) venue))
         (not (venue-answered? state venue)))))

(defn positions-missing?
  "True while it is unknown what the shown account is worth, or what it holds of
  the assets in `universe`. Orders worked out by then would be wrong. False
  without an account."
  [state universe]
  (and (some? (account-context/effective-account-address state))
       (or (not (account-value-known? state))
           (boolean (some #(venue-missing? state %)
                          (distinct (keep venue-of universe)))))))

(defn draft-fillable?
  "True when the draft can take over the holdings now. An untouched draft waits
  for all of them, since it is filled only once. Any other takes what is there as
  soon as the value of the account is known."
  [state untouched?]
  (if untouched?
    (not (waiting? state))
    (account-value-known? state)))
