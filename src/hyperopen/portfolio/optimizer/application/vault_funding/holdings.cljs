(ns hyperopen.portfolio.optimizer.application.vault-funding.holdings
  "What the account holds in the vaults of a funding run, before the run and now. It tells
  whether money was moved elsewhere meanwhile, and what became of a transfer that got no
  answer. Pure.

  A deposit shows for certain, because it restarts the lock-up of the whole position. What a
  position is worth also moves with the market, so amounts are compared with a tolerance."
  (:require [clojure.string :as str]))

(def ^:private market-move
  "The part of a position by which the market alone may have changed it."
  0.01)

(def ^:private large-market-move
  "The same, where a wrong guess would put cash in twice."
  0.05)

(defn- finite? [x] (and (number? x) (js/isFinite x)))

(defn by-address
  "`{address holding}` from the rows of a holdings read, nil when that gave no list."
  [rows]
  (when (sequential? rows)
    (into {} (map (juxt #(str/lower-case (str (:vault-address %))) identity)) rows)))

(defn of-rows
  "The part of `held` that the transfers `rows` change."
  [held rows]
  (into {}
        (keep (fn [{:keys [address]}]
                (when-let [holding (get held address)]
                  [address (select-keys holding [:equity :locked-until-ms])])))
        rows))

(defn readable?
  "False when `held` lists a vault of `rows` without saying what is in it."
  [held rows]
  (every? (fn [{:keys [address]}]
            (or (nil? (get held address)) (finite? (:equity (get held address)))))
          rows))

(defn- equity
  [holding]
  (if (finite? (:equity holding)) (max 0 (:equity holding)) 0))

(defn- lock-ms
  [holding]
  (or (:locked-until-ms holding) 0))

(defn- deposited-since?
  [before now]
  (or (and (zero? (equity before)) (pos? (equity now)))
      (> (lock-ms now) (lock-ms before))))

(defn- unlike-the-plan?
  [held-before held {:keys [address usd]}]
  (let [before (get held-before address)
        now (get held address)]
    (or (deposited-since? before now)
        (>= (js/Math.abs (- (equity now) (equity before)))
            (max (/ usd 2) (* market-move (equity before)))))))

(defn moved-elsewhere?
  "True when a vault of a transfer that `run` has still to send is not as it was when the run
  was planned, so that the transfer may have been made already."
  [{:keys [held-before rows]} held]
  (boolean (some #(and (= :queued (:status %)) (unlike-the-plan? held-before held %)) rows)))

(defn- came-in
  [before now]
  (- (equity now) (equity before)))

(defn- shows?
  "Whether the holdings show that a transfer was made: true, false, or nil when nobody can
  tell, because it is too small a part of the position to tell it from the market, or because
  another amount may have been put in."
  [held-before held {:keys [kind address usd]}]
  (let [before (get held-before address)
        now (get held address)
        deposit? (= :deposit kind)
        change (* (if deposit? 1 -1) (came-in before now))
        small? (<= usd (* 2 market-move (equity before)))]
    (cond
      (and deposit? (deposited-since? before now))
      (when (or small? (>= change (- usd (* market-move (+ usd (equity before))))))
        true)

      (and deposit? (pos? (lock-ms before)) (= (lock-ms before) (lock-ms now))) false
      small? nil
      :else (>= change (/ usd 2)))))

(defn- smaller-deposit
  "The most that can have been put in since where the deposit `row` was to go, when that is
  clearly less than its amount, so that somebody made another deposit there. Else nil."
  [held-before held {:keys [kind address usd]}]
  (let [before (get held-before address)
        now (get held address)
        most (+ (max 0 (came-in before now)) (* large-market-move (equity before)))]
    (when (and (= :deposit kind) (deposited-since? before now) (< most (/ usd 2)))
      most)))

(defn- may-have-sent?
  [row]
  (contains? #{:done :unknown :sending} (:status row)))

(defn- came-out
  "How much cash a withdrawal brought. One without an answer brought no more than the position
  has lost since; the rest may still be in the vault."
  [{:keys [held-before]} held {:keys [status address usd commission]}]
  (let [cash (- usd (or commission 0))]
    (if (or (= :done status) (nil? held-before) (nil? held))
      cash
      (min cash (came-in (get held address) (get held-before address))))))

(defn- settled
  "`row` with `:made?`, whether its transfer was made by now, by the run or elsewhere, or nil
  when nobody can tell, and `:put-in`, how much of a deposit counts as being in the vault."
  [{:keys [held-before]} held {:keys [status kind address usd] :as row}]
  (let [known? (and held-before held)
        smaller (when (and known? (not= :done status)) (smaller-deposit held-before held row))
        shown (when known? (shows? held-before held row))
        put-in-since? (and known? (= :deposit kind)
                           (deposited-since? (get held-before address) (get held address)))
        made? (cond
                (= :done status) true
                smaller false
                (or put-in-since? (may-have-sent? row)) shown
                :else (true? shown))]
    (assoc row :made? made? :put-in (cond
                                      (= :withdraw kind) 0
                                      smaller smaller
                                      (false? made?) 0
                                      :else usd))))

(defn cash-left
  "What an ended `run` still had to put into vaults, going by what the account holds now:
  the new cash it was planned with and what it took out, less what is in the vaults since. A
  deposit counts whoever made it, for the same plan may have been sent from another tab. A
  withdrawal counts only when the run may have made it.

    :usd        nil while `held` is not known and it matters
    :complete?  every transfer was made
    :untouched? none was made, nor may have been
    :unclear    the transfers nobody can tell about; they are counted so that rather too
                little is left than too much"
  [{:keys [cash rows] :as run} held]
  (let [rows* (mapv #(settled run held %) rows)
        complete? (every? (comp true? :made?) rows*)
        taken-out (transduce (comp (filter #(and (= :withdraw (:kind %)) (may-have-sent? %) (true? (:made? %))))
                                   (map #(came-out run held %)))
                             + 0 rows*)
        put-in (transduce (map :put-in) + 0 rows*)]
    {:complete? complete?
     :untouched? (every? #(and (false? (:made? %)) (zero? (:put-in %))) rows*)
     :unclear (filterv (comp nil? :made?) rows*)
     :usd (cond
            complete? 0
            (nil? held) nil
            :else (max 0 (- (+ (or cash 0) taken-out) put-in)))}))
