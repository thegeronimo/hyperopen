(ns hyperopen.position-risk.spot
  (:require [clojure.string :as str]
            [hyperopen.outcomes.names :as outcomes]
            [hyperopen.position-risk.trade :as trade]
            [hyperopen.position-risk.volatility :as vol]))

(defn eligible? [coin total]
  (and (string? coin) (seq coin) (not= coin "USDC")
       (not (outcomes/outcome-coin? coin)) (pos? (trade/decimal total))))

(defn- indexed-markets [meta token base]
  (when (some? token)
    (let [names (into {} (map (juxt :index :name)) (:tokens meta))]
      (for [{:keys [name tokens] :as pair} (:universe meta)
            :when (and (= token (first tokens)) (= base (get names token)))]
        {:coin name :quote (get names (second tokens)) :idx (:index pair)}))))

(defn holding [state {:keys [coin token total entryNtl entryNotional]}]
  (when (eligible? coin total)
    (let [meta (get-in state [:spot :meta])
          by-key (get-in state [:asset-selector :market-by-key])
          indexed (indexed-markets meta (trade/decimal token) coin)
          markets (or (seq indexed)
                      (filter #(and (= :spot (:market-type %)) (= coin (:base %))) (vals by-key)))
          candidates (keep (fn [m]
                             (when-let [id (vol/market-coin (:coin m) (assoc m :market-type :spot))]
                               (assoc m :coin id))) markets)
          pair (first (sort-by (juxt #(if (= "USDC" (:quote %)) 0 1) :coin) candidates))
          q (trade/decimal total)
          basis (trade/decimal (or entryNtl entryNotional))]
      (when (and pair (:quote pair))
        {:coin (:coin pair) :base coin :quote (:quote pair) :spot? true
         :pairs (set (map :coin candidates)) :szi q
         :entryPx (when (and (= "USDC" (:quote pair)) (pos? basis)) (/ basis q))}))))

(defn balances [state]
  (get-in state [:spot :clearinghouse-state :balances]))

(defn lookup [state base]
  (holding state (some #(when (= base (:coin %)) %) (balances state))))

(defn- same? [a b]
  (and (number? a) (number? b) (< (abs (- a b)) (max 1e-10 (* 1e-10 (abs b))))))

(defn- fill-event [{:keys [base quote coin]} row]
  (let [size (trade/decimal (:sz row))
        price (trade/decimal (:px row))
        start (trade/decimal (:startPosition row))
        fee (trade/decimal (:fee row))
        token (:feeToken row)
        buy? (= "B" (:side row))
        base-fee (if (= base token) fee 0)
        quote-fee (if (= quote token) fee 0)]
    (when (and (= coin (:coin row)) (:tid row) (pos? size) (pos? price)
               (number? start) (not (neg? start)) (#{"A" "B"} (:side row))
               fee (or (zero? fee) (#{base quote} token))
               (< (abs base-fee) size) (< (abs quote-fee) (* size price)))
      {:at (:time row) :id (:tid row) :start start :fee fee :token token
       :change (- (if buy? size (- size)) base-fee)
       :cash (+ (* (if buy? size (- size)) price) quote-fee)})))

(defn- transfer-event [address {:keys [time delta hash]}]
  (let [{:keys [type user destination token feeToken fee]} delta
        amount (trade/decimal (:amount delta))
        owner (str/lower-case address)
        sender? (= owner (some-> user str/lower-case))
        receiver? (= owner (some-> destination str/lower-case))]
    (when (and (#{"send" "spotTransfer" "withdraw"} type) (pos? amount))
      (let [event {:at time :id (str "transfer-" hash "-" time)}]
        (cond
          (or (= "withdraw" type) (and sender? (not receiver?)))
          (assoc event :withdrawal? true
                 :change (- (+ amount (if (= token feeToken) (or (trade/decimal fee) 0) 0))))
          (and receiver? (not sender?))
          (assoc event :unpriced? true :change amount))))))

(def unpriced-transfer "A transfer changed the holding without a verified purchase price.")

(defn transfer-base [row]
  (some-> (get-in row [:delta :token]) (str/split #":" 2) first))

(defn- events [{:keys [base pairs] :as holding} address fills ledger]
  (let [trades (distinct (filter #(pairs (:coin %)) fills))
        ids (frequencies (map :tid trades))
        transfers (filter #(= base (transfer-base %)) ledger)]
    (->> (concat (map #(assoc % :fill? true) trades) transfers)
         distinct
         (sort-by (juxt :time #(or (:tid %) 0)))
         (mapv (fn [row]
                 (or (if (:fill? row)
                       (when (= 1 (ids (:tid row))) (fill-event holding row))
                       (transfer-event address row))
                     {:at (:time row) :reason (if (:fill? row)
                                               "A fill has an unverified price, pair or fee currency."
                                               unpriced-transfer)}))))))

(defn- opening-chain [q rows]
  (loop [remaining (rseq rows) size q chain () ids #{}]
    (if-let [{:keys [at id start change reason] :as event} (first remaining)]
      (let [before (when change (- size change))]
        (cond
          reason {:reason reason}
          (or (not (pos? at)) (ids id) (and start (not (same? before start)))
              (< before -1e-10) (zero? change))
          {:reason "The available transactions do not reconcile to this balance."}
          (same? before 0) {:chain (conj chain event)}
          :else (recur (next remaining) before (conj chain event) (conj ids id))))
      {:reason "The first acquisition is outside the available history."})))

(defn- apply-event [{:keys [q entry realized fee-totals] :or {q 0 realized 0}}
                    {:keys [at id change cash withdrawal? token fee]}]
  (let [next-q (+ q change)
        buy? (pos? change)]
    {:q next-q :id id :at at
     :entry (if buy? (/ (+ (* q (or entry 0)) cash) next-q) entry)
     :fee-totals (cond-> (or fee-totals {}) (and token fee) (update token (fnil + 0) fee))
     :realized (if (or buy? withdrawal?) realized (+ realized (- (* change entry) cash)))}))

(defn reconcile [scope {:keys [coin szi] :as holding} fills ledger]
  (if (or (nil? ledger) (:partial? ledger))
    {:reason "Transfer history is incomplete."}
    (let [{:keys [chain reason]} (opening-chain szi (events holding (second scope) fills (:rows ledger)))]
      (cond
        reason {:reason reason}
        (some :unpriced? chain) {:reason unpriced-transfer :opened-at (:at (first chain))}
        :else
        (let [segments (vec (rest (reductions apply-event nil chain)))
              first-event (first chain)]
          (merge (peek segments)
                 (select-keys holding [:spot? :base :coin :quote])
                 {:scope scope :opened-at (:at first-event) :segments segments
                  :key (conj scope :spot coin (:id first-event) :long)}))))))
