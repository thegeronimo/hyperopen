(ns hyperopen.strategies.domain.schedule
  "Zone-aware schedule arithmetic for strategy documents (HO-SPEC-015 section 7).

  A document's `:schedule` is `{:zone \"America/New_York\" :steps [step ...]}`
  where a step is `{:id :kind :day :time \"HH:MM\" :window-minutes :missed}`.
  A cycle is identified by the zone week (Monday 00:00 to the next Monday
  00:00) that contains it. Every conversion between an instant and a wall
  clock goes through `js/Intl.DateTimeFormat` with an explicit `timeZone`, so
  results never depend on the process time zone and no offset is hard-coded.
  Each step instant is converted from its own wall-clock date and time, so a
  daylight-saving change inside the week moves only the steps after it.

  Everything here is pure: the caller passes the instant."
  (:require [clojure.string :as str]
            [goog.object :as gobj]))

(def ^:private minute-ms 60000)
(def ^:private day-ms 86400000)

(def weekday-order
  [:monday :tuesday :wednesday :thursday :friday :saturday :sunday])

(def ^:private weekday-index
  (into {} (map-indexed (fn [i d] [d i])) weekday-order))

(def ^:private short-weekdays
  {"Mon" :monday "Tue" :tuesday "Wed" :wednesday "Thu" :thursday
   "Fri" :friday "Sat" :saturday "Sun" :sunday})

(def ^:private weekday-labels
  {:monday "Mon" :tuesday "Tue" :wednesday "Wed" :thursday "Thu"
   :friday "Fri" :saturday "Sat" :sunday "Sun"})

(def ^:private formatter
  (memoize
   (fn [zone]
     (js/Intl.DateTimeFormat.
      "en-US"
      #js {:timeZone zone
           :hourCycle "h23"
           :weekday "short"
           :year "numeric"
           :month "numeric"
           :day "numeric"
           :hour "2-digit"
           :minute "2-digit"}))))

(defn- pad2 [n]
  (if (< n 10) (str "0" n) (str n)))

(defn- format-parts [zone now-ms]
  (reduce (fn [acc part]
            (assoc acc (gobj/get part "type") (gobj/get part "value")))
          {}
          (array-seq (.formatToParts (formatter zone) (js/Date. now-ms)))))

(defn zone-wall-clock
  "Wall clock of the UTC instant `now-ms` in `zone`:
  `{:weekday :friday :year 2027 :month 1 :day 15 :hour 16 :minute 0
  :label \"Fri 16:00\"}`. Month and day are 1-based."
  [zone now-ms]
  (let [parts (format-parts zone now-ms)
        weekday (get short-weekdays (get parts "weekday"))
        hour (mod (js/parseInt (get parts "hour") 10) 24)
        minute (js/parseInt (get parts "minute") 10)]
    {:weekday weekday
     :year (js/parseInt (get parts "year") 10)
     :month (js/parseInt (get parts "month") 10)
     :day (js/parseInt (get parts "day") 10)
     :hour hour
     :minute minute
     :label (str (get weekday-labels weekday) " " (pad2 hour) ":" (pad2 minute))}))

(defn- wall->naive-ms
  "The wall clock read as if it were UTC."
  [{:keys [year month day hour minute]}]
  (js/Date.UTC year (dec month) day (or hour 0) (or minute 0)))

(defn- zone-offset-ms
  "Zone offset at `instant-ms`: wall clock read as UTC minus the instant,
  truncated to the minute."
  [zone instant-ms]
  (- (wall->naive-ms (zone-wall-clock zone instant-ms))
     (* minute-ms (js/Math.floor (/ instant-ms minute-ms)))))

(defn- same-wall? [zone instant-ms {:keys [year month day hour minute]}]
  (let [w (zone-wall-clock zone instant-ms)]
    (and (= year (:year w)) (= month (:month w)) (= day (:day w))
         (= hour (:hour w)) (= minute (:minute w)))))

(defn zone-local->utc-ms
  "UTC instant whose wall clock in `zone` is `wall`
  (`{:year :month :day :hour :minute}`). An ambiguous wall clock (the repeated
  hour when clocks go back) resolves to the earlier matching candidate, which
  is the first occurrence for zones west of UTC such as New York. A wall clock
  inside the skipped hour when clocks go forward resolves to the later
  candidate, which reads as the same clock time after the change."
  [zone wall]
  (let [naive (wall->naive-ms wall)
        first-guess (- naive (zone-offset-ms zone naive))
        second-guess (- naive (zone-offset-ms zone first-guess))
        matches (filter #(same-wall? zone % wall) [first-guess second-guess])]
    (if (seq matches)
      (apply min matches)
      (max first-guess second-guess))))

(defn- civil-date-plus-days
  "Calendar date `days` after `{:year :month :day}`, without any zone."
  [{:keys [year month day]} days]
  (let [d (js/Date. (js/Date.UTC year (dec month) (+ day days)))]
    {:year (.getUTCFullYear d) :month (inc (.getUTCMonth d)) :day (.getUTCDate d)}))

(defn- monday-date
  "Zone calendar date of the Monday of the week containing `now-ms`."
  [zone now-ms]
  (let [wall (zone-wall-clock zone now-ms)]
    (civil-date-plus-days wall (- (get weekday-index (:weekday wall))))))

(defn week-anchor-ms
  "UTC instant of Monday 00:00 in `zone` for the zone week containing `now-ms`."
  [zone now-ms]
  (zone-local->utc-ms zone (assoc (monday-date zone now-ms) :hour 0 :minute 0)))

(defn iso-week-id
  "ISO-8601 week string (\"2027-W02\") of a zone calendar date. The week-year
  is the year of that week's Thursday."
  [date]
  (let [monday (civil-date-plus-days date (- (mod (+ 6 (.getUTCDay (js/Date. (wall->naive-ms date)))) 7)))
        thursday (civil-date-plus-days monday 3)
        day-of-year (/ (- (wall->naive-ms thursday) (js/Date.UTC (:year thursday) 0 1)) day-ms)]
    (str (:year thursday) "-W" (pad2 (inc (js/Math.floor (/ day-of-year 7)))))))

(defn- parse-time [time-string]
  (let [[h m] (str/split (or time-string "00:00") #":")]
    {:hour (js/parseInt h 10) :minute (js/parseInt m 10)}))

(defn- step-sort-key [step]
  (let [{:keys [hour minute]} (parse-time (:time step))]
    [(get weekday-index (:day step) 7) hour minute]))

(defn steps-in-order
  "The schedule's steps sorted by weekday (Monday first) then time."
  [schedule]
  (vec (sort-by step-sort-key (:steps schedule))))

(defn step-by-id
  "The step whose `:id` is `id`, or nil."
  [schedule id]
  (some #(when (= id (:id %)) %) (:steps schedule)))

(defn step-instant-ms
  "UTC instant of `step` in the zone week that starts at `week-anchor-ms`.
  The step's date is the week's Monday plus its weekday offset; its time is
  converted from that zone date, so a daylight-saving change earlier in the
  week is honoured."
  [schedule week-anchor-ms step]
  (let [zone (:zone schedule)
        monday (select-keys (zone-wall-clock zone week-anchor-ms) [:year :month :day])
        date (civil-date-plus-days monday (get weekday-index (:day step) 0))]
    (zone-local->utc-ms zone (merge date (parse-time (:time step))))))

(defn- window-ms [step]
  (* minute-ms (or (:window-minutes step) 0)))

(defn- timed-steps [schedule anchor]
  (mapv (fn [step]
          {:id (:id step)
           :kind (:kind step)
           :at-ms (step-instant-ms schedule anchor step)
           :step step})
        (steps-in-order schedule)))

(defn- public-step [timed]
  (when timed (select-keys timed [:id :kind :at-ms])))

(defn step-at
  "Where `now-ms` sits in the schedule's cycle for its zone week:

  `{:cycle-id \"2027-W02\" :week-anchor-ms :current {:id :kind :at-ms}
  :next {:id :kind :at-ms} :in-window? :missed [{:id :at-ms :rule}]
  :wall-clock \"Sat 11:00\"}`

  `:current` is the latest step at or before now (nil before the first step);
  `:next` the first step after now (nil after the last). `:in-window?` is true
  when now is within `[at, at + window]` of the current step, both ends
  inclusive. `:missed` lists, in schedule order, steps of this week whose
  window closed strictly before now and whose id is not in `done-ids`, each
  with the step's `:missed` rule. Steps of earlier weeks are never reported."
  ([schedule now-ms]
   (step-at schedule now-ms #{}))
  ([schedule now-ms done-ids]
   (let [zone (:zone schedule)
         anchor (week-anchor-ms zone now-ms)
         timed (timed-steps schedule anchor)
         current (last (filter #(<= (:at-ms %) now-ms) timed))
         upcoming (first (filter #(> (:at-ms %) now-ms) timed))
         done (set done-ids)]
     {:cycle-id (iso-week-id (monday-date zone now-ms))
      :week-anchor-ms anchor
      :current (public-step current)
      :next (public-step upcoming)
      :in-window? (boolean (and current
                                (<= now-ms (+ (:at-ms current) (window-ms (:step current))))))
      :missed (into []
                    (comp (filter #(< (+ (:at-ms %) (window-ms (:step %))) now-ms))
                          (remove #(contains? done (:id %)))
                          (map (fn [t] {:id (:id t) :at-ms (:at-ms t) :rule (get-in t [:step :missed])})))
                    timed)
      :wall-clock (:label (zone-wall-clock zone now-ms))})))
