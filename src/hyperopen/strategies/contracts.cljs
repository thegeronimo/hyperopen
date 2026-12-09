(ns hyperopen.strategies.contracts
  "Versioned Strategies contracts (HO-SPEC-015 v0.3).

  A strategy is a DOCUMENT: an EDN map the generic runtime interprets. Its
  universe, eligibility and targets are expressions in the closed language of
  `hyperopen.strategies.domain.expressions`; every other key is a literal. A
  sleeve is one funded account running one strategy document. A run is one
  pass through the document's schedule by one sleeve.

  Nothing in this namespace can construct a signable action. Order policy,
  risk limits, approval and the flatten control belong to the sleeve and the
  runtime, never to the document, so a wrong document is a bad basket inside
  bounds the user set elsewhere."
  (:require [cljs.spec.alpha :as s]))

(def document-schema-version 1)
(def sleeve-schema-version 1)
(def run-schema-version 1)
(def journal-schema-version 1)

(def state-path [:strategies])
(def registry-path [:strategies :registry])
(def sleeves-path [:strategies :sleeves])
(def runs-path [:strategies :runs])
(def ui-path [:strategies :ui])
(def dev-clock-path [:strategies :dev :clock-ms])

(def step-kinds #{:snapshot :enter :hold :exit :reconcile})
(def missed-step-rules #{:reconstruct :skip-run :resume})
(def weekdays #{:monday :tuesday :wednesday :thursday :friday :saturday :sunday})
(def transforms #{:none :demean :rank :zscore :winsorize})
(def weightings #{:proportional :rank :equal})
(def signs #{:follow :fade})
(def parameter-bases #{:backtest :suggested})
(def origins #{:shipped :imported})
(def sleeve-modes #{:paper :live})
(def run-provenances #{:paper :live :replay})
(def account-kinds #{:main :subaccount})

(def snapshot-fields
  "Per-market values a snapshot step records. `:last-trade-age-ms` comes from
  `recentTrades` for a live snapshot and is nil for a reconstructed one;
  `:candle-trades` is the hourly candle's `n` and stands in for staleness when
  a snapshot was reconstructed from candles. `:prior-volume-usd` is recorded
  only by a step that declares `:prior-volume`: the USD notional the market
  traded over that window of the previous cycle, nil when the market has no
  history covering the window's start."
  #{:mid :bid :ask :depth-within-bps :last-trade-age-ms
    :candle-open :candle-volume :candle-trades :provenance :prior-volume-usd})

(def market-fields
  "Per-market venue facts read from `metaAndAssetCtxs` for the document's dex,
  plus `:category`, the deployer's published asset class from
  `perpConciseAnnotations` (`:stocks`, `:indices`, `:commodities`, `:fx`,
  `:rates`, `:preipo`, `:crypto`, or nil when the deployer published none)."
  #{:coin :dex :idx :sz-decimals :max-leverage :only-isolated? :delisted?
    :growth-mode? :day-volume :open-interest :mark :category})

(def run-states
  "Order matters: a run only moves forward through this vector, except that
  any state may jump to `:skipped` or `:aborted`."
  [:scheduled :reference-taken :signal-taken :entry-pending :entry-approved
   :entering :holding :exit-submitted :flat :reconciled :skipped :aborted])

(def expression-operators
  "Every operator the expression evaluator accepts. The validator rejects any
  other vector head, so a document can never name a function the runtime did
  not intend to expose."
  #{:+ :- :* :/ :ln :abs :max :min :clamp
    :< :<= :> :>= := :and :or :not :in :some?
    :param :snapshot :market})

(defn expression?
  "Structural check only: a literal, or a vector whose head is a known
  operator. The validator checks arity and references."
  [x]
  (or (number? x) (boolean? x) (string? x) (keyword? x) (nil? x)
      (and (vector? x) (contains? expression-operators (first x)))))

(s/def ::expression expression?)
(s/def ::id keyword?)
(s/def ::name (s/and string? seq))
(s/def ::version pos-int?)
(s/def ::origin origins)
(s/def ::description string?)

(s/def ::zone (s/and string? seq))
(s/def :step/id keyword?)
(s/def :step/kind step-kinds)
(s/def :step/day weekdays)
(s/def :step/time (s/and string? #(re-matches #"\d{2}:\d{2}" %)))
(s/def :step/window-minutes nat-int?)
(s/def :step/missed missed-step-rules)
(s/def :prior-volume/from keyword?)
(s/def :prior-volume/to keyword?)
(s/def :step/prior-volume (s/keys :req-un [:prior-volume/from :prior-volume/to]))
(s/def ::step (s/keys :req-un [:step/id :step/kind :step/day :step/time :step/window-minutes :step/missed]
                      :opt-un [:step/prior-volume]))
(s/def ::steps (s/coll-of ::step :kind vector? :min-count 2))
(s/def ::schedule (s/keys :req-un [::zone ::steps]))

(s/def :universe/dex string?)
(s/def :universe/filter ::expression)
(s/def ::universe (s/keys :req-un [:universe/dex :universe/filter]))

(s/def :predicate/id keyword?)
(s/def :predicate/test ::expression)
(s/def ::predicate (s/keys :req-un [:predicate/id :predicate/test]))
(s/def :eligibility/predicates (s/coll-of ::predicate :kind vector?))
(s/def :eligibility/minimum-count ::expression)
(s/def ::eligibility (s/keys :req-un [:eligibility/predicates :eligibility/minimum-count]))

(s/def :targets/score ::expression)
(s/def :targets/transform transforms)
(s/def :targets/weighting weightings)
(s/def :targets/sign signs)
(s/def :targets/neutral? boolean?)
(s/def :targets/cap-share ::expression)
(s/def ::targets (s/keys :req-un [:targets/score :targets/transform :targets/weighting :targets/sign :targets/neutral?]
                         :opt-un [:targets/cap-share]))

(s/def :policy/order-type #{:ioc-limit})
(s/def :policy/slippage-cap-bps ::expression)
(s/def :policy/depth-cap-fraction ::expression)
(s/def :policy/depth-window-bps ::expression)
(s/def :policy/window-minutes ::expression)
(s/def :policy/imbalance-tolerance-fraction ::expression)
(s/def :policy/exit-reduce-only? #(true? %))
(s/def :policy/exit-cap-step-bps ::expression)
(s/def ::order-policy
  (s/keys :req-un [:policy/order-type :policy/slippage-cap-bps :policy/depth-cap-fraction
                   :policy/depth-window-bps :policy/window-minutes
                   :policy/imbalance-tolerance-fraction :policy/exit-reduce-only?
                   :policy/exit-cap-step-bps]))

(s/def :risk/run-loss-limit-fraction ::expression)
(s/def :risk/margin-ceiling-fraction ::expression)
(s/def :risk/net-exposure-tolerance-fraction ::expression)
(s/def :risk/cost-ceiling-bps ::expression)
(s/def :risk/drawdown-stop-fraction ::expression)
(s/def :risk/exclude-at-price-bound? boolean?)
(s/def ::risk-controls
  (s/keys :req-un [:risk/run-loss-limit-fraction :risk/margin-ceiling-fraction
                   :risk/net-exposure-tolerance-fraction :risk/cost-ceiling-bps
                   :risk/drawdown-stop-fraction :risk/exclude-at-price-bound?]))

(s/def :parameter/label (s/and string? seq))
(s/def :parameter/default any?)
(s/def :parameter/min number?)
(s/def :parameter/max number?)
(s/def :parameter/basis parameter-bases)
(s/def :parameter/kind #{:number :boolean :coin-list})
(s/def ::parameter (s/keys :req-un [:parameter/label :parameter/default :parameter/basis :parameter/kind]
                           :opt-un [:parameter/min :parameter/max]))
(s/def ::parameters (s/map-of keyword? ::parameter))

(s/def :expectation/return-bps-per-run number?)
(s/def :expectation/volatility-bps-per-run number?)
(s/def :expectation/cost-bps-per-run number?)
(s/def :expectation/sample (s/and string? seq))
(s/def ::expectation (s/keys :req-un [:expectation/return-bps-per-run :expectation/volatility-bps-per-run
                                      :expectation/cost-bps-per-run :expectation/sample]))

(s/def :report-field/id keyword?)
(s/def :report-field/label (s/and string? seq))
(s/def :report-field/value ::expression)
(s/def ::report-field (s/keys :req-un [:report-field/id :report-field/label :report-field/value]))
(s/def ::report-fields (s/coll-of ::report-field :kind vector?))

(s/def ::document
  (s/keys :req-un [::id ::name ::version ::origin ::description ::schedule ::universe
                   ::eligibility ::targets ::order-policy ::risk-controls ::parameters
                   ::expectation ::report-fields]))

(s/def :account/address string?)
(s/def :account/kind account-kinds)
(s/def :account/vault-address (s/nilable string?))
(s/def ::account (s/keys :req-un [:account/address :account/kind :account/vault-address]))
(s/def :sleeve/id string?)
(s/def :sleeve/strategy-id keyword?)
(s/def :sleeve/strategy-version pos-int?)
(s/def :sleeve/mode sleeve-modes)
(s/def :sleeve/armed? boolean?)
(s/def :sleeve/allocated-usd number?)
(s/def :sleeve/parameters (s/map-of keyword? any?))
(s/def :sleeve/created-at-ms number?)
(s/def ::sleeve
  (s/keys :req-un [:sleeve/id :sleeve/strategy-id :sleeve/strategy-version ::account :sleeve/mode
                   :sleeve/armed? :sleeve/allocated-usd :sleeve/parameters :sleeve/created-at-ms]))

(s/def :run/id string?)
(s/def :run/sleeve-id string?)
(s/def :run/provenance run-provenances)
(s/def :run/state (set run-states))
(s/def :run/cycle-start-ms number?)
(s/def ::run
  (s/keys :req-un [:run/id :run/sleeve-id :sleeve/strategy-id :sleeve/strategy-version
                   :run/provenance :run/state :run/cycle-start-ms]))

(defn document-key
  "Identity of one document version, written into every run so a changed rule
  never mixes with old runs."
  [document]
  [(:id document) (:version document)])

(defn sleeve-gross-usd
  "Gross exposure for a sleeve at the signal snapshot: allocated capital times
  the leverage parameter (HO-SPEC-015 section 5)."
  [sleeve equity-usd]
  (* (double (or equity-usd (:allocated-usd sleeve) 0))
     (double (get-in sleeve [:parameters :leverage] 1))))

(defn run-state-index [state]
  (.indexOf run-states state))

(def terminal-run-states #{:reconciled :skipped :aborted})

(defn terminal-run-state? [state]
  (contains? terminal-run-states state))

(def ^:private exit-run-states #{:skipped :aborted})

(defn run-state-after?
  "True when `a` is strictly later than `b` in the forward order. `:skipped` and
  `:aborted` are exits from the forward order: each is later than any
  non-terminal state, and neither is later than the other or than `:reconciled`."
  [a b]
  (cond
    (and (exit-run-states a) (exit-run-states b)) false
    (and (exit-run-states a) (= b :reconciled)) false
    (exit-run-states a) (not (terminal-run-state? b))
    (exit-run-states b) false
    :else (> (run-state-index a) (run-state-index b))))

