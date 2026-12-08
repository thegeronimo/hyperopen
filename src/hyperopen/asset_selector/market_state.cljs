(ns hyperopen.asset-selector.market-state
  "The asset selector's market state — every perp, spot and outcome market
   with its key lookups — built from venue metadata as a work plan
   (`hyperopen.utils.work-plan`). The full catalog is a few hundred
   milliseconds of work on a slow phone, so `build-market-state!` spreads it
   over short main-thread tasks; `build-market-state` runs the same plan at
   once. Both return equal state."
  (:require [hyperopen.asset-selector.markets :as markets]
            [hyperopen.utils.work-plan :as work-plan]))

(def ^:private no-outcome-meta
  {:outcomes [] :questions []})

(defn- perp-sources
  [phase dexs perp-results]
  (let [dexs-with-default (if (= phase :bootstrap)
                            [nil]
                            (vec (cons nil (vec dexs))))]
    (vec (map-indexed vector (map vector dexs-with-default perp-results)))))

(defn- perp-stage
  [phase dexs spot-meta perp-results]
  (let [token-by-index (into {}
                             (map (fn [{:keys [index name]}]
                                    [index name]))
                             (:tokens spot-meta))]
    {:items (fn [_] (perp-sources phase dexs perp-results))
     :step (fn [acc [perp-dex-index [dex [meta asset-ctxs]]]]
             (update acc :perp-markets into (markets/build-perp-markets
                                             meta
                                             asset-ctxs
                                             token-by-index
                                             :dex dex
                                             :perp-dex-index perp-dex-index)))}))

(defn- conj-some
  [acc k value]
  (if (some? value)
    (update acc k conj value)
    acc))

(defn- spot-stages
  [spot-meta spot-asset-ctxs]
  [(fn [acc]
     (assoc acc :spot-context (markets/spot-market-context spot-meta spot-asset-ctxs)))
   {:items (fn [_] (or (:universe spot-meta) []))
    :step (fn [acc entry]
            (conj-some acc :spot-markets (markets/build-spot-market (:spot-context acc) entry)))}])

(defn- outcome-stages
  [outcome-meta spot-asset-ctxs]
  [(fn [acc]
     (assoc acc :outcome-ctx-by-coin (markets/outcome-ctx-by-coin spot-asset-ctxs)))
   {:items (fn [_] (map-indexed vector (:outcomes outcome-meta)))
    :step (fn [acc [idx entry]]
            (update acc :outcome-specs conj
                    (markets/build-outcome-spec (:outcome-ctx-by-coin acc) idx entry)))}
   {:items (fn [_] (map-indexed vector (:questions outcome-meta)))
    :step (fn [acc [idx entry]]
            (update acc :question-specs conj (markets/build-question-spec idx entry)))}
   (fn [{:keys [outcome-specs question-specs] :as acc}]
     (assoc acc :outcome-graph (markets/outcome-meta-graph-from-specs outcome-specs question-specs)))
   {:items (fn [acc] (vals (get-in acc [:outcome-graph :question-spec-by-id])))
    :step (fn [acc question-spec]
            (conj-some acc :question-markets
                       (markets/build-question-market-entry
                        question-spec
                        (get-in acc [:outcome-graph :outcome-spec-by-id]))))}
   {:items (fn [acc] (markets/binary-outcome-specs (:outcome-graph acc)))
    :step (fn [acc outcome-spec]
            (update acc :binary-entries conj (markets/build-binary-outcome-market-entry outcome-spec)))}
   (fn [{:keys [outcome-graph question-markets binary-entries] :as acc}]
     (assoc acc :outcome-markets (markets/outcome-markets-from-entries outcome-graph
                                                                       question-markets
                                                                       binary-entries)))])

(defn- build-market-index-by-key
  [markets]
  (reduce-kv (fn [acc idx market]
               (if-let [market-key (:key market)]
                 (assoc acc market-key idx)
                 acc))
             {}
             (vec (or markets []))))

(defn- assembly-stages
  [active-asset]
  [(fn [{:keys [perp-markets spot-markets outcome-markets] :as acc}]
     (assoc acc :markets (vec (concat perp-markets spot-markets outcome-markets))))
   (fn [acc]
     (assoc acc :market-by-key (into {}
                                     (map (fn [m] [(:key m) m]))
                                     (:markets acc))))
   (fn [acc]
     (assoc acc
            :market-index-by-key (build-market-index-by-key (:markets acc))
            :active-market (when active-asset
                             (markets/resolve-market-by-coin
                              (:market-by-key acc)
                              active-asset))))])

(def ^:private initial-acc
  {:perp-markets []
   :spot-markets []
   :outcome-specs []
   :question-specs []
   :question-markets []
   :binary-entries []})

(defn- market-state-plan
  [active-asset phase dexs spot-meta spot-asset-ctxs perp-results outcome-meta]
  (vec (concat [(perp-stage phase dexs spot-meta perp-results)]
               (spot-stages spot-meta spot-asset-ctxs)
               (outcome-stages (or outcome-meta no-outcome-meta) spot-asset-ctxs)
               (assembly-stages active-asset))))

(defn- market-state
  [now-ms-fn acc]
  {:markets (:markets acc)
   :market-by-key (:market-by-key acc)
   :market-index-by-key (:market-index-by-key acc)
   :active-market (:active-market acc)
   :loaded-at-ms (now-ms-fn)})

(defn build-market-state
  "Market state built at once: {:markets :market-by-key :market-index-by-key
   :active-market :loaded-at-ms}."
  [now-ms-fn active-asset phase dexs spot-meta spot-asset-ctxs perp-results outcome-meta]
  (market-state now-ms-fn
                (work-plan/run-plan initial-acc
                                    (market-state-plan active-asset phase dexs spot-meta
                                                       spot-asset-ctxs perp-results outcome-meta))))

(defn build-market-state!
  "A promise of the state `build-market-state` returns, built across tasks per
   `run-opts` (`work-plan/run-plan!` options: `:yield!`, `:now-ms`,
   `:budget-ms`)."
  [run-opts now-ms-fn active-asset phase dexs spot-meta spot-asset-ctxs perp-results outcome-meta]
  (-> (work-plan/run-plan! initial-acc
                           (market-state-plan active-asset phase dexs spot-meta
                                              spot-asset-ctxs perp-results outcome-meta)
                           run-opts)
      (.then #(market-state now-ms-fn %))))
