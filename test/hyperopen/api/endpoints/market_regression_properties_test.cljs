(ns hyperopen.api.endpoints.market-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.test.check.generators :as gen]
            [hyperopen.api.endpoints.market :as market]
            [hyperopen.api.info-client.flow :as flow]))

(def ^:private call-budget
  100)

(def ^:private caller-keys-gen
  (gen/elements [:none :dedupe :cache :both]))

(def ^:private rows-and-page-gen
  (gen/let [times (gen/set (gen/choose 1 400) {:max-elements 40})
            page-size (gen/choose 1 8)
            use-start? gen/boolean
            use-end? gen/boolean
            start-pick (gen/choose 0 400)
            end-pick (gen/choose 0 400)
            caller-keys caller-keys-gen
            page-size-encoding (gen/elements [:number :string])]
    (let [start-ms (when use-start? start-pick)
          end-ms (when use-end? (+ (or start-ms 0) end-pick))]
      {:times (vec (sort times))
       :page-size page-size
       :start-ms start-ms
       :end-ms end-ms
       :caller-keys caller-keys
       :page-size-encoding page-size-encoding
       :server :honest})))

(def ^:private exact-multiple-gen
  (gen/let [page-size (gen/choose 1 6)
            pages (gen/choose 1 6)
            caller-keys caller-keys-gen]
    {:times (vec (range 1 (inc (* page-size pages))))
     :page-size page-size
     :start-ms 1
     :end-ms 100000
     :caller-keys caller-keys
     :server :honest}))

(def ^:private end-on-capped-page-boundary-gen
  (gen/let [times (gen/set (gen/choose 1 400) {:min-elements 2 :max-elements 40})
            page-size (gen/choose 1 6)
            pages-pick (gen/choose 1 40)
            caller-keys caller-keys-gen]
    (let [sorted-times (vec (sort times))
          max-pages (max 1 (quot (count sorted-times) page-size))
          pages (inc (mod pages-pick max-pages))
          last-index (dec (min (count sorted-times) (* pages page-size)))]
      {:times sorted-times
       :page-size page-size
       :start-ms (first sorted-times)
       :end-ms (nth sorted-times last-index)
       :caller-keys caller-keys
       :server :honest})))

(def ^:private overlapping-pages-gen
  (gen/let [base rows-and-page-gen
            overlap-pick (gen/choose 0 7)]
    (assoc base
           :server :overlapping
           :overlap (mod overlap-pick (:page-size base)))))

(def ^:private stuck-server-gen
  (gen/let [base rows-and-page-gen]
    (assoc base :server :stuck)))

(def ^:private default-page-size-gen
  (gen/let [n (gen/choose 501 1600)
            caller-keys caller-keys-gen]
    {:times (vec (range 1 (inc n)))
     :page-size nil
     :server-page-size 500
     :start-ms nil
     :end-ms nil
     :caller-keys caller-keys
     :server :honest}))

(defn- raw-row
  [time-ms]
  {:coin "BTC"
   :fundingRate (str "0.0000" (mod time-ms 10))
   :premium "0.0001"
   :time time-ms})

(defn- in-window?
  [start-ms end-ms time-ms]
  (and (or (nil? start-ms) (<= start-ms time-ms))
       (or (nil? end-ms) (<= time-ms end-ms))))

(defn- first-index-at-or-after
  [times t]
  (or (first (keep-indexed (fn [idx time] (when (<= t time) idx)) times))
      (count times)))

(defn- page-times
  [{:keys [times start-ms end-ms server overlap] :as case*} page-size body]
  (let [window-times (filterv #(in-window? start-ms end-ms %) times)
        request-start (get body "startTime")]
    (case server
      :stuck
      (vec (take page-size window-times))

      :overlapping
      (let [from (first-index-at-or-after window-times (or request-start start-ms 0))
            from* (if (and (number? request-start)
                           (not= request-start start-ms))
                    (max 0 (- from overlap))
                    from)]
        (vec (take page-size (drop from* window-times))))

      (->> times
           (filter #(in-window? request-start (get body "endTime") %))
           (take page-size)
           vec))))

(defn- caching-server
  [case* page-size calls]
  (let [cache (atom {})]
    (fn [body opts]
      (swap! calls conj {:body body :opts opts})
      (if (> (count @calls) call-budget)
        (js/Promise.reject (js/Error. "call budget exhausted"))
        (let [cache-key (flow/cache-key-token opts)]
          (if (and (some? cache-key) (contains? @cache cache-key))
            (js/Promise.resolve (get @cache cache-key))
            (let [payload (mapv raw-row (page-times case* page-size body))]
              (when (some? cache-key)
                (swap! cache assoc cache-key payload))
              (js/Promise.resolve payload))))))))

(defn- caller-opts
  [{:keys [caller-keys start-ms end-ms]}]
  (cond-> {}
    (#{:dedupe :both} caller-keys)
    (assoc :dedupe-key [:portfolio-optimizer :funding "BTC" start-ms end-ms])

    (#{:cache :both} caller-keys)
    (assoc :cache-key [:portfolio-optimizer :funding-cache "BTC" start-ms end-ms])))

(defn- request-windows-valid?
  [calls]
  (every? (fn [{:keys [body]}]
            (let [start (get body "startTime")
                  end (get body "endTime")]
              (or (nil? start) (nil? end) (<= start end))))
          calls))

(defn- expected-times
  [{:keys [times start-ms end-ms server]} page-size]
  (let [window-times (filterv #(in-window? start-ms end-ms %) times)]
    (if (= :stuck server)
      (vec (take page-size window-times))
      window-times)))

(defn- max-calls
  [{:keys [server overlap]} expected-count page-size]
  (case server
    :stuck 2
    :overlapping (inc (js/Math.ceil (/ expected-count (- page-size overlap))))
    (inc (js/Math.ceil (/ expected-count page-size)))))

(defn- run-case
  [{:keys [page-size page-size-encoding server-page-size start-ms end-ms] :as case*}]
  (let [calls (atom [])
        effective-page-size (or page-size server-page-size)
        opts (cond-> (caller-opts case*)
               page-size (assoc :market-funding-history-page-size
                                (if (= :string page-size-encoding) (str page-size) page-size))
               start-ms (assoc :start-time-ms start-ms)
               end-ms (assoc :end-time-ms end-ms))
        summary (fn [extra]
                  (merge {:case (dissoc case* :times)
                          :row-count (count (:times case*))
                          :calls (count @calls)}
                         extra))]
    (-> (js/Promise.resolve nil)
        (.then (fn [_]
                 (market/request-market-funding-history!
                  (caching-server case* effective-page-size calls) "BTC" opts)))
        (.then (fn [rows]
                 (let [expected (expected-times case* effective-page-size)
                       got (mapv :time-ms rows)]
                   (summary
                    {:ok? (and (= expected got)
                               (= (count got) (count (distinct got)))
                               (request-windows-valid? @calls)
                               (<= (count @calls)
                                   (max-calls case* (count expected) effective-page-size)))
                     :got-count (count got)
                     :expected-count (count expected)}))))
        (.catch (fn [err]
                  (summary {:ok? false :error (str err)}))))))

(defn- run-cases-then
  [cases done]
  (-> (js/Promise.all (clj->js (mapv run-case cases)))
      (.then (fn [results]
               (let [failures (remove :ok? (js->clj results :keywordize-keys true))]
                 (is (empty? failures) (pr-str (first failures)))
                 (done))))
      (.catch (fn [err]
                (is false (str "Unexpected error: " err))
                (done)))))

(deftest funding-history-pagination-returns-every-row-in-window-property-test
  (async done
    (run-cases-then (gen/sample rows-and-page-gen 120) done)))

(deftest funding-history-pagination-handles-row-counts-that-are-exact-page-multiples-property-test
  (async done
    (run-cases-then (gen/sample exact-multiple-gen 60) done)))

(deftest funding-history-pagination-never-requests-past-the-window-end-property-test
  (async done
    (run-cases-then (gen/sample end-on-capped-page-boundary-gen 80) done)))

(deftest funding-history-pagination-dedupes-rows-from-overlapping-pages-property-test
  (async done
    (run-cases-then (gen/sample overlapping-pages-gen 100) done)))

(deftest funding-history-pagination-stops-when-the-server-does-not-advance-property-test
  (async done
    (run-cases-then (gen/sample stuck-server-gen 60) done)))

(deftest funding-history-pagination-uses-a-default-page-size-no-larger-than-the-server-cap-property-test
  (async done
    (run-cases-then (gen/sample default-page-size-gen 30) done)))

(deftest funding-history-pagination-recovers-rows-past-the-first-capped-page-test
  (async done
    (run-cases-then [{:times [1 2 3 4 5 6 7]
                      :page-size 3
                      :start-ms 1
                      :end-ms 100
                      :caller-keys :dedupe
                      :server :honest}]
                    done)))
