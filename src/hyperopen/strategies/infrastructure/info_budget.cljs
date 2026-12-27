(ns hyperopen.strategies.infrastructure.info-budget
  "A request-weight budget for the Strategies reads (HO-SPEC-015 sections 3
  and 7).

  Hyperliquid limits `/info` to 1200 weight per minute per IP, shared with
  every other screen of the app. A snapshot of the full trade.xyz stock
  universe is about a hundred markets, each costing an `l2Book` (weight 2) and
  a `recentTrades` (weight 20), so unpaced reads would spend two minutes of
  budget in a few seconds and come back as 429s. Every Strategies read takes
  its weight from this token bucket first: it holds at most `capacity`
  tokens and refills at `refill-per-minute`, so Strategies spends at most
  1000 weight in any minute and two thirds of the limit once the burst is
  gone, leaving the rest to the screens. Acquisitions are served in order,
  so a full snapshot of about a hundred markets takes several minutes. Only
  the reads that an order waits for go first (`acquire-first!`): behind a few
  replays they would take so long that the order is no longer sent.

  Weights follow Hyperliquid's documentation: `l2Book` 2; `candleSnapshot` 20
  plus one per 60 candles returned; everything else these reads use 20."
  (:require [hyperopen.platform :as platform]))

(def capacity 200)
(def refill-per-minute 800)

(def ^:private minute-ms 60000)

(def weights
  {:l2-book 2
   :recent-trades 20
   :meta-and-asset-ctxs 20
   :annotations 20})

(defn candle-weight
  "Weight of a `candleSnapshot` returning about `bars` candles."
  [bars]
  (+ 20 (js/Math.ceil (/ (max 0 (or bars 0)) 60))))

(defn- delay! [ms]
  (js/Promise. (fn [resolve _] (platform/set-timeout! resolve ms))))

(defn- refilled
  [{:keys [tokens at-ms]} now]
  (if (number? at-ms)
    {:tokens (min capacity (+ tokens (* (max 0 (- now at-ms)) (/ refill-per-minute minute-ms))))
     :at-ms now}
    {:tokens tokens :at-ms now}))

(defn new-bucket
  []
  (atom {:tokens capacity :at-ms nil}))

(defn- take!
  [bucket weight now-ms wait!]
  (let [weight (min capacity (max 0 weight))
        state (refilled @bucket (now-ms))]
    (if (>= (:tokens state) weight)
      (do (reset! bucket (update state :tokens - weight))
          (js/Promise.resolve nil))
      (let [deficit (- weight (:tokens state))
            ms (js/Math.ceil (* deficit (/ minute-ms refill-per-minute)))]
        (reset! bucket state)
        (.then (wait! ms) (fn [_] (take! bucket weight now-ms wait!)))))))

(defn- take-in-turn!
  [bucket queue weight now-ms wait!]
  (let [p (.then @queue (fn [_] (take! bucket weight now-ms wait!)))]
    (reset! queue p)
    p))

(defn acquirers
  "`{:acquire! :acquire-first!}` over one new bucket. Both take a weight and resolve
  once it is available. `:acquire!` serves in the order of the calls,
  `:acquire-first!` does not wait for the calls before. Tests may give `:now-ms` (a
  function) and `:wait!` (ms -> promise)."
  [{:keys [now-ms wait!] :or {now-ms #(platform/now-ms) wait! delay!}}]
  (let [bucket (new-bucket)
        queue (atom (js/Promise.resolve nil))]
    {:acquire! #(take-in-turn! bucket queue % now-ms wait!)
     :acquire-first! #(take! bucket % now-ms wait!)}))

(defonce ^:private shared (acquirers {}))

(defn acquirer
  "The `:acquire!` of new `acquirers`: `(acquire! weight)` resolves once the
  weight is available."
  ([] (acquirer {}))
  ([opts] (:acquire! (acquirers opts))))

(defn acquire!
  "Resolve once `weight` is available in the shared Strategies budget."
  [weight]
  ((:acquire! shared) weight))

(defn acquire-first!
  "As `acquire!`, without waiting for the reads that were asked for before."
  [weight]
  ((:acquire-first! shared) weight))

(defn unbudgeted
  "An acquire function that never waits, for callers that read through their
  own client."
  [_weight]
  (js/Promise.resolve nil))
