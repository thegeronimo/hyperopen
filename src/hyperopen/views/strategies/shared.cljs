(ns hyperopen.views.strategies.shared
  "Buttons, badges, stat cards, banners and number formatting shared by the
  Strategies screens."
  (:require [clojure.string :as str]))

(def focus-classes
  ["focus:outline-none" "focus:ring-2" "focus:ring-ho-accent" "focus:ring-offset-0"])

(defn button
  "A real button. Options: `:label :data-role :action :primary? :disabled?
  :title :active?`. `:action` is a vector of effects."
  [{:keys [label data-role action primary? disabled? title active?]}]
  [:button (cond-> {:type "button"
                    :class (into ["h-9" "rounded-lg" "border" "px-4" "text-sm" "font-normal"
                                  "transition-colors" "whitespace-nowrap"]
                                 (concat focus-classes
                                         (cond
                                           disabled? ["border-ho-surface" "text-ho-text-dim" "cursor-not-allowed"]
                                           (or primary? active?) ["border-ho-accent" "bg-ho-accent" "text-ho-bg-deep" "hover:bg-ho-accent-hi"]
                                           :else ["border-ho-border-accent" "bg-ho-accent-soft" "text-ho-accent-bright" "hover:bg-ho-accent-soft-hi"])))
                    :data-role data-role
                    :disabled (boolean disabled?)}
             title (assoc :title title)
             active? (assoc :aria-pressed "true")
             (and action (not disabled?)) (assoc :on {:click action}))
   label])

(defn chip
  [{:keys [label data-role tone]}]
  [:span {:class (into ["inline-flex" "items-center" "rounded-full" "border" "px-2" "py-0.5" "text-xs"]
                       (case tone
                         :good ["border-ho-border-accent" "bg-ho-accent-soft" "text-ho-accent-bright"]
                         :warn ["border-ho-warn" "bg-ho-bg-deep" "text-ho-warn"]
                         :bad ["border-ho-border-sell" "bg-ho-sell-soft-deep" "text-ho-sell-hi"]
                         ["border-ho-surface" "bg-ho-bg" "text-ho-text-secondary"]))
          :data-role data-role}
   label])

(defn mode-badge
  [mode]
  (chip {:label (if (= :live mode) "Live" "Paper")
         :tone (if (= :live mode) :warn :neutral)
         :data-role "strategies-mode-badge"}))

(defn armed-badge
  [armed?]
  (chip {:label (if armed? "Armed" "Paused")
         :tone (if armed? :good :neutral)
         :data-role "strategies-armed-badge"}))

(defn stat-card
  [label value role]
  [:div {:class ["rounded-lg" "border" "border-ho-surface" "bg-ho-bg" "p-3"] :data-role role}
   [:div {:class ["text-xs" "uppercase" "tracking-[0.08em]" "text-ho-text-secondary"]} label]
   [:div {:class ["mt-1" "text-lg" "text-ho-text" "num"]} value]])

(defn banner
  [{:keys [tone data-role text]}]
  [:div {:class (into ["rounded-lg" "border" "px-3" "py-2" "text-sm"]
                      (case tone
                        :bad ["border-ho-border-sell" "bg-ho-sell-soft-deep" "text-ho-sell-hi"]
                        :warn ["border-ho-warn" "bg-ho-bg-deep" "text-ho-warn"]
                        ["border-ho-border" "bg-ho-surface" "text-ho-text-secondary"]))
         :role (if (= :bad tone) "alert" "note")
         :data-role data-role}
   text])

(defn section-header
  [title]
  [:h2 {:class ["text-sm" "font-medium" "text-ho-text"]} title])

(defn- group-thousands
  [digits]
  (str/replace digits #"\B(?=(\d{3})+(?!\d))" ","))

(defn- rounded-abs
  [n decimals]
  (.toFixed (js/Math.abs n) decimals))

(defn- with-grouping
  [fixed]
  (let [[whole frac] (str/split fixed #"\.")]
    (str (group-thousands whole) (when frac (str "." frac)))))

(defn format-usd
  "\"$12,000\" with no decimals; \"-$1,500\" for negatives; \"-\" for nil."
  [n]
  (if (number? n)
    (str (when (neg? (js/Math.round n)) "-") "$" (with-grouping (rounded-abs n 0)))
    "-"))

(defn format-signed-usd
  "Like `format-usd` with an explicit plus sign on positives."
  [n]
  (if (number? n)
    (let [rounded (js/Math.round n)]
      (str (cond (pos? rounded) "+" (neg? rounded) "-" :else "") "$" (with-grouping (rounded-abs n 0))))
    "-"))

(defn format-share
  "A fraction as a percentage with one decimal: 0.1 reads \"10.0%\"."
  [n]
  (if (number? n)
    (str (.toFixed (* 100 n) 1) "%")
    "-"))

(defn format-usd-compact
  "\"$1.2M\", \"$250K\", \"$900\"; \"-\" for nil."
  [n]
  (if (number? n)
    (let [a (js/Math.abs n)
          sign (when (neg? n) "-")]
      (cond
        (>= a 1e9) (str sign "$" (.toFixed (/ a 1e9) 1) "B")
        (>= a 1e6) (str sign "$" (.toFixed (/ a 1e6) 1) "M")
        (>= a 1e3) (str sign "$" (.toFixed (/ a 1e3) 0) "K")
        :else (str sign "$" (.toFixed a 0))))
    "-"))

(defn format-usd-cents
  "\"$1,234.50\" with two decimals; \"-\" for nil."
  [n]
  (if (number? n)
    (str (when (neg? n) "-") "$" (with-grouping (rounded-abs n 2)))
    "-"))

(def ^:private reason-labels
  {:prior-weekend-volume "low previous-weekend volume"
   :read-failed "read failed"
   :reference-fresh "stale at Friday snapshot"
   :signal-fresh "stale at Saturday snapshot"})

(defn humanize-reason
  "An exclusion keyword as words: `:below-minimum` reads \"below minimum\";
  a few reasons have their own wording."
  [reason]
  (cond
    (contains? reason-labels reason) (get reason-labels reason)
    (keyword? reason) (str/replace (name reason) "-" " ")
    (string? reason) reason
    :else "Excluded"))

(defn format-bps
  "One decimal with a sign: \"+12.3\", \"-4.0\"."
  [n]
  (if (number? n)
    (let [fixed (rounded-abs n 1)]
      (str (cond (pos? n) "+" (neg? n) "-" :else "") fixed))
    "-"))

(defn format-mid
  "Up to four decimals, trailing zeros dropped."
  [n]
  (if (number? n)
    (let [fixed (with-grouping (rounded-abs n 4))
          trimmed (if (str/includes? fixed ".")
                    (-> fixed (str/replace #"0+$" "") (str/replace #"\.$" ""))
                    fixed)]
      (str (when (neg? n) "-") trimmed))
    "-"))

(defn format-size
  [n]
  (if (number? n) (format-mid n) "-"))

(def ^:private run-state-tones
  {:reconciled :good :skipped :warn :failed :bad :error :bad :entry-pending :warn})

(def ^:private run-state-labels
  {:entry-pending "Awaiting approval"
   :entry-approved "Approved"
   :entering "Entering"
   :exit-submitted "Closing"
   :flat "Flat"
   :aborted "Flattened"})

(defn run-state-label
  [state]
  (cond
    (nil? state) "No run yet"
    (contains? run-state-labels state) (get run-state-labels state)
    :else (str/capitalize (str/replace (name state) "-" " "))))

(defn run-state-chip
  "A chip for a run's state keyword; \"No run yet\" when nil."
  [state data-role]
  (chip {:label (run-state-label state)
         :tone (get run-state-tones state :neutral)
         :data-role data-role}))

(defn gate-label
  "The execution gate's status in words."
  [gate-status]
  (case gate-status
    :on "Placement on"
    :not-armed "Placement not armed in this browser"
    "Placement off in this build"))
