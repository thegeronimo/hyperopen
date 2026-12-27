(ns hyperopen.views.portfolio.vm.benchmarks.market-signature)

(def ^:private empty-benchmark-markets-signature
  {:count 0
   :rolling-hash 1
   :xor-hash 0})

(defn mix-benchmark-markets-hash
  [rolling market-hash]
  (let [rolling* (bit-or rolling 0)
        raw-market-hash (if (map? market-hash)
                          (hash [(some-> (:coin market-hash) str)
                                 (some-> (:symbol market-hash) str)
                                 (some-> (:dex market-hash) str)
                                 (:market-type market-hash)
                                 (:openInterest market-hash)
                                 (:cache-order market-hash)
                                 (some-> (:key market-hash) str)])
                          market-hash)
        market-hash* (bit-or raw-market-hash 0)]
    (bit-or
     (+ (bit-xor rolling* market-hash*)
        0x9e3779b9
        (bit-shift-left rolling* 6)
        (unsigned-bit-shift-right rolling* 2))
     0)))

(defn benchmark-market-signature
  [market]
  (hash [(some-> (:coin market) str)
         (some-> (:symbol market) str)
         (some-> (:dex market) str)
         (:market-type market)
         (:openInterest market)
         (:cache-order market)
         (some-> (:key market) str)]))

(defn benchmark-markets-signature
  [markets]
  (reduce (fn [{:keys [count rolling-hash xor-hash] :as signature} market]
            (if (map? market)
              (let [market-hash (benchmark-market-signature market)]
                {:count (inc count)
                 :rolling-hash (mix-benchmark-markets-hash rolling-hash market-hash)
                 :xor-hash (bit-xor (bit-or xor-hash 0) (bit-or market-hash 0))})
              signature))
          empty-benchmark-markets-signature
          (or markets [])))

(defn same-market-names?
  "True when two market lists name the same markets in the same order."
  [a b]
  (and (= (count a) (count b))
       (every? true?
               (map (fn [x y]
                      (or (identical? x y)
                          (and (= (:coin x) (:coin y))
                               (= (:symbol x) (:symbol y))
                               (= (:dex x) (:dex y))
                               (= (:market-type x) (:market-type y)))))
                    a
                    b))))
