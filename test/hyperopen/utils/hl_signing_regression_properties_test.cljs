(ns hyperopen.utils.hl-signing-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.utils.hl-signing :as signing]
            ["../vendor/msgpack" :as msgpack]))

(def ^:private max-safe-integer 9007199254740991)

(def ^:private min-safe-integer (- max-safe-integer))

(def ^:private two-pow-32 4294967296)

(def ^:private two-pow-31 2147483648)

(def ^:private integer-boundaries
  [0 1 127 128 255 256 65535 65536
   (dec two-pow-31) two-pow-31 (dec two-pow-32) two-pow-32 (inc two-pow-32)
   max-safe-integer
   -1 -32 -33 -128 -129 -32768 -32769
   (- two-pow-31) (- (inc two-pow-31)) (- two-pow-32)
   min-safe-integer
   1707600000000 1770824619171 317776454141])

(defn- clamp-to-safe-range
  [n]
  (-> n (max min-safe-integer) (min max-safe-integer)))

(def ^:private near-boundary-integer-gen
  (gen/fmap (fn [[base offset]] (clamp-to-safe-range (+ base offset)))
            (gen/tuple (gen/elements integer-boundaries)
                       (gen/choose -3 3))))

(def ^:private beyond-32-bit-integer-gen
  (gen/fmap (fn [[magnitude negative?]]
              (let [n (clamp-to-safe-range (Math/floor magnitude))]
                (if negative? (- n) n)))
            (gen/tuple (gen/double* {:min two-pow-32
                                     :max max-safe-integer
                                     :infinite? false
                                     :NaN? false})
                       gen/boolean)))

(def ^:private safe-integer-gen
  (gen/one-of [near-boundary-integer-gen
               beyond-32-bit-integer-gen
               (gen/large-integer* {:min min-safe-integer :max max-safe-integer})]))

(def ^:private wide-integer-gen
  (gen/one-of [beyond-32-bit-integer-gen
               (gen/elements [two-pow-32 (inc two-pow-32) max-safe-integer
                              (- (inc two-pow-31)) (- two-pow-32) min-safe-integer
                              1707600000000 317776454141])]))

(def ^:private ascii-key-gen
  (gen/fmap #(apply str %)
            (gen/vector gen/char-alpha 1 6)))

(def ^:private scalar-gen
  (gen/frequency [[6 safe-integer-gen]
                  [2 gen/string-ascii]
                  [1 gen/boolean]
                  [1 (gen/return nil)]]))

(def ^:private payload-gen
  (gen/recursive-gen
   (fn [inner]
     (gen/one-of [(gen/vector inner 0 5)
                  (gen/fmap #(into {} %)
                            (gen/vector (gen/tuple ascii-key-gen inner) 0 5))]))
   scalar-gen))

(defn- read-uint-be
  [bytes start width]
  (let [hex (apply str (map (fn [i]
                              (.padStart (.toString (aget bytes (+ start i)) 16) 2 "0"))
                            (range width)))]
    (js/BigInt (str "0x" hex))))

(defn- read-int-be
  [bytes start width]
  (js/Number (.asIntN js/BigInt (* 8 width) (read-uint-be bytes start width))))

(defn- read-float64-be
  [bytes start]
  (let [view (js/DataView. (.-buffer bytes) (+ (.-byteOffset bytes) start) 8)]
    (.getFloat64 view 0 false)))

(defn- read-utf8
  [bytes start len]
  (.decode (js/TextDecoder.) (.subarray bytes start (+ start len))))

(declare decode-at)

(defn- decode-items
  [bytes start n]
  (loop [i 0
         pos start
         acc []]
    (if (= i n)
      [acc pos]
      (let [[v next-pos] (decode-at bytes pos)]
        (recur (inc i) next-pos (conj acc v))))))

(defn- decode-entries
  [bytes start n]
  (let [[flat pos] (decode-items bytes start (* 2 n))]
    [(into {} (map vec (partition 2 flat))) pos]))

(defn- decode-at
  [bytes pos]
  (let [tag (aget bytes pos)
        body (inc pos)]
    (cond
      (<= tag 0x7f) [tag body]
      (>= tag 0xe0) [(- tag 256) body]
      (<= 0xa0 tag 0xbf) (let [len (- tag 0xa0)] [(read-utf8 bytes body len) (+ body len)])
      (<= 0x90 tag 0x9f) (decode-items bytes body (- tag 0x90))
      (<= 0x80 tag 0x8f) (decode-entries bytes body (- tag 0x80))
      :else
      (case tag
        0xc0 [nil body]
        0xc2 [false body]
        0xc3 [true body]
        0xcc [(js/Number (read-uint-be bytes body 1)) (+ body 1)]
        0xcd [(js/Number (read-uint-be bytes body 2)) (+ body 2)]
        0xce [(js/Number (read-uint-be bytes body 4)) (+ body 4)]
        0xcf [(js/Number (read-uint-be bytes body 8)) (+ body 8)]
        0xd0 [(read-int-be bytes body 1) (+ body 1)]
        0xd1 [(read-int-be bytes body 2) (+ body 2)]
        0xd2 [(read-int-be bytes body 4) (+ body 4)]
        0xd3 [(read-int-be bytes body 8) (+ body 8)]
        0xcb [{::float64 (read-float64-be bytes body)} (+ body 8)]
        0xd9 (let [len (aget bytes body)] [(read-utf8 bytes (inc body) len) (+ body 1 len)])
        0xda (let [len (js/Number (read-uint-be bytes body 2))]
               [(read-utf8 bytes (+ body 2) len) (+ body 2 len)])
        0xdc (decode-items bytes (+ body 2) (js/Number (read-uint-be bytes body 2)))
        0xde (decode-entries bytes (+ body 2) (js/Number (read-uint-be bytes body 2)))
        [{::unknown-tag tag} body]))))

(defn- decode-msgpack
  [bytes]
  (let [[value end] (decode-at bytes 0)]
    {:value value
     :consumed-all? (= end (.-length bytes))}))

(defn- encode-value
  [value]
  (.encode msgpack (clj->js value)))

(defn- byte-vector
  [bytes]
  (vec (array-seq (js/Array.from bytes))))

(defn- u64-two-complement-be-bytes
  [n]
  (let [padded (.padStart (.toString (.asUintN js/BigInt 64 (js/BigInt n)) 16) 16 "0")]
    (mapv #(js/parseInt (subs padded (* 2 %) (+ 2 (* 2 %))) 16)
          (range 8))))

(defn- spec-int-bytes
  [n]
  (cond
    (<= 0 n 0x7f) [n]
    (<= -32 n -1) [(+ 256 n)]
    (<= 0 n 0xff) [0xcc n]
    (<= 0 n 0xffff) (into [0xcd] (subvec (u64-two-complement-be-bytes n) 6))
    (<= 0 n 0xffffffff) (into [0xce] (subvec (u64-two-complement-be-bytes n) 4))
    (<= 0 n) (into [0xcf] (u64-two-complement-be-bytes n))
    (<= -128 n) (into [0xd0] (subvec (u64-two-complement-be-bytes n) 7))
    (<= -32768 n) (into [0xd1] (subvec (u64-two-complement-be-bytes n) 6))
    (<= (- two-pow-31) n) (into [0xd2] (subvec (u64-two-complement-be-bytes n) 4))
    :else (into [0xd3] (u64-two-complement-be-bytes n))))

(defn- spec-fixstr-bytes
  [s]
  (into [(+ 0xa0 (count s))] (map #(.charCodeAt % 0) s)))

(defn- spec-cancel-action-bytes
  [cancels]
  (-> [0x82]
      (into (spec-fixstr-bytes "type"))
      (into (spec-fixstr-bytes "cancel"))
      (into (spec-fixstr-bytes "cancels"))
      (conj (+ 0x90 (count cancels)))
      (into (mapcat (fn [{:keys [a o]}]
                      (concat [0x82]
                              (spec-fixstr-bytes "a")
                              (spec-int-bytes a)
                              (spec-fixstr-bytes "o")
                              (spec-int-bytes o)))
                    cancels))))

(defn- spec-connection-id
  [cancels nonce]
  (let [combined (-> (spec-cancel-action-bytes cancels)
                     (into (u64-two-complement-be-bytes nonce))
                     (conj 0))]
    (str "0x" (signing/bytes->hex (#'signing/keccak-bytes (js/Uint8Array.from (clj->js combined)))))))

(deftest msgpack-round-trips-every-safe-integer-as-an-integer-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [n safe-integer-gen]
                  (= {:value n :consumed-all? true}
                     (decode-msgpack (encode-value n)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest msgpack-integers-beyond-32-bits-use-64-bit-integer-formats-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [n wide-integer-gen]
                  (let [encoded (byte-vector (encode-value n))]
                    (= (into [(if (neg? n) 0xd3 0xcf)] (u64-two-complement-be-bytes n))
                       encoded))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest msgpack-never-encodes-a-safe-integer-as-float64-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [n safe-integer-gen]
                  (not= 0xcb (aget (encode-value n) 0))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest msgpack-round-trips-nested-action-payloads-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [payload payload-gen]
                  (= {:value payload :consumed-all? true}
                     (decode-msgpack (encode-value payload)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest connection-id-hashes-spec-encoded-cancel-action-property-test
  (let [cancel-gen (gen/hash-map :a safe-integer-gen :o safe-integer-gen)
        result (tc/quick-check
                150
                (prop/for-all [cancels (gen/vector cancel-gen 1 4)
                               nonce (gen/one-of [(gen/large-integer* {:min 0 :max max-safe-integer})
                                                  (gen/elements [1707600000000 1770824619171])])]
                  (let [action {:type "cancel"
                                :cancels (mapv #(array-map :a (:a %) :o (:o %)) cancels)}]
                    (= (spec-connection-id cancels nonce)
                       (signing/compute-connection-id action nonce)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
