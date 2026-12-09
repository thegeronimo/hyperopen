(ns hyperopen.views.account-info.tabs.trade-history.pnl-share
  "The share affordance on a closing fill's Closed PNL cell.

   A fill earns the button only when the round trip it closed can be rebuilt
   exactly from the loaded fills (see hyperopen.pnl-share.round-trips). The
   click hands the share modal a snapshot of that round trip, so the card
   survives the table's fill list being trimmed while the modal is open."
  (:require [hyperopen.pnl-share.round-trips :as round-trips]
            [hyperopen.views.account-info.shared :as shared]
            [hyperopen.views.account-info.tabs.trade-history.shared :as trade-shared]))

(defonce ^:private lookup-cache
  (atom nil))

(defn share-lookup
  "The round-trip lookup for the table, or nil when sharing is off: spectating
   someone else's account, or a table that is not Trade History. Rebuilt only
   when one of the fill stores is replaced."
  [rows {:keys [pnl-share? pnl-share-history-fills]}]
  (when pnl-share?
    (let [cached @lookup-cache]
      (if (and cached
               (identical? rows (:rows cached))
               (identical? pnl-share-history-fills (:history cached)))
        (:lookup cached)
        (let [lookup (round-trips/round-trip-lookup [rows pnl-share-history-fills]
                                                    trade-shared/trade-history-row-id)]
          (reset! lookup-cache {:rows rows
                                :history pnl-share-history-fills
                                :lookup lookup})
          lookup)))))

(defn share-snapshot
  "What the share modal is opened with for `row`, or nil when the row did not
   close a round trip that can be rebuilt."
  [lookup row market-by-key]
  (when lookup
    (when-let [trip (round-trips/round-trip-for lookup row trade-shared/trade-history-row-id)]
      (let [coin (:coin trip)
            {:keys [base-label prefix-label]} (shared/resolve-coin-display coin market-by-key)]
        {:closed-trade (assoc trip
                              :coin-label base-label
                              :dex-label prefix-label)
         :position {:coin coin}
         :dex (:prefix (shared/parse-coin-namespace coin))}))))

(def ^:private trigger-title
  "Share this closed position")

(defn closed-pnl-cell
  "The desktop Closed PNL cell: the figure itself is the button, with the same
   glyph the Positions PNL cell carries."
  [figure pnl-class snapshot]
  (if snapshot
    [:div {:class ["text-left" "min-w-0" "num" "whitespace-nowrap" pnl-class]}
     [:button {:type "button"
               :data-role "pnl-share-trigger"
               :title trigger-title
               :aria-label (str trigger-title ", " figure)
               :class ["inline-flex" "max-w-full" "items-center" "gap-1"
                       "overflow-hidden" "bg-transparent" "p-0" "num" pnl-class
                       "whitespace-nowrap" "transition-opacity" "hover:opacity-80"
                       "focus:outline-none" "focus-visible:underline"]
               :on {:click [[:actions/open-pnl-share-card snapshot]]}}
      [:span figure]
      (shared/external-link-icon ["h-3.5" "w-3.5" "shrink-0" "text-ho-accent"]
                                 {:stroke-width 2})]]
    [:div {:class ["text-left" "num" "whitespace-nowrap" pnl-class]}
     figure]))

(defn mobile-share-button
  "On a phone the Closed PNL value already links to the explorer, so sharing is
   its own control beside it rather than a button nested inside a link."
  [snapshot]
  (when snapshot
    [:button {:type "button"
              :data-role "pnl-share-trigger"
              :title trigger-title
              :aria-label trigger-title
              :class ["inline-flex" "min-h-6" "items-center" "gap-1" "rounded"
                      "bg-transparent" "px-1" "text-xs" "text-ho-accent"
                      "focus:outline-none" "focus-visible:underline"]
              :on {:click [[:actions/open-pnl-share-card snapshot]]}}
     "Share"]))
