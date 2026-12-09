(ns hyperopen.portfolio.optimizer.application.instrument-labels-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.portfolio.optimizer.application.engine :as engine]
            [hyperopen.portfolio.optimizer.application.instrument-labels :as labels]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.frontier-overlay-markers :as overlay-markers]
            [hyperopen.views.portfolio.optimize.frontier-vault-markers :as vault-markers]))

(def ^:private lower-word-gen
  (gen/fmap str/join
            (gen/vector (gen/elements (seq "abcdefghijklmnopqrstuvwxyz0123456789"))
                        1 8)))

(def ^:private padded-word-gen
  (gen/fmap (fn [[left word right]] (str left word right))
            (gen/tuple (gen/elements ["" " " "  "])
                       lower-word-gen
                       (gen/elements ["" " " "\t"]))))

(def ^:private maybe-text-gen
  (gen/one-of [(gen/return nil)
               (gen/elements ["" " " "   " "\t"])
               padded-word-gen]))

(def ^:private hex-address-gen
  (gen/fmap #(str "0x" (str/join %))
            (gen/vector (gen/elements (seq "0123456789abcdef")) 40)))

(defn- trimmed-or-nil
  [value]
  (let [text (some-> value str str/trim)]
    (when (seq text)
      text)))

(defn- first-text
  [values fallback]
  (or (some trimmed-or-nil values) fallback))

(def ^:private vault-spec-gen
  (gen/hash-map :market-type (gen/elements [:vault :perp :spot nil])
                :name maybe-text-gen
                :symbol maybe-text-gen
                :coin maybe-text-gen))

(defn- vault-universe
  [specs]
  (vec (map-indexed (fn [idx spec]
                      (assoc spec
                             :instrument-id (str "vault:0xabc" idx)
                             :market-type (if (= :perp (:market-type spec))
                                            nil
                                            (:market-type spec))))
                    specs)))

(deftest vault-instruments-prefer-name-then-symbol-then-coin-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [specs (gen/vector vault-spec-gen 1 5)]
                  (let [universe (vault-universe specs)
                        ids (mapv :instrument-id universe)
                        label-map (labels/labels-by-instrument universe ids)]
                    (and (= (set ids) (set (keys label-map)))
                         (every? (fn [instrument]
                                   (= (first-text [(:name instrument)
                                                   (:symbol instrument)
                                                   (:coin instrument)]
                                                  (:instrument-id instrument))
                                      (get label-map (:instrument-id instrument))))
                                 universe)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest vault-typed-instruments-with-plain-ids-use-vault-name-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [name-text padded-word-gen
                               coin-text padded-word-gen]
                  (let [universe [{:instrument-id "PLAIN1"
                                   :market-type :vault
                                   :name name-text
                                   :coin coin-text}]
                        label (get (labels/labels-by-instrument universe ["PLAIN1"])
                                   "PLAIN1")]
                    (= (str/trim name-text) label))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest vault-label-is-never-the-address-when-a-name-exists-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [name-text padded-word-gen
                               address (gen/fmap #(str "0x" (str/join %))
                                                 (gen/vector (gen/elements (seq "0123456789abcdef"))
                                                             8 40))]
                  (let [instrument-id (str "vault:" address)
                        universe [{:instrument-id instrument-id
                                   :market-type :vault
                                   :name name-text
                                   :coin address}]
                        label (get (labels/labels-by-instrument universe [instrument-id])
                                   instrument-id)]
                    (and (= (str/trim name-text) label)
                         (not= address label)
                         (not= instrument-id label)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private vault-name-gen
  (gen/fmap (fn [[left words right]]
              (str left (str/join " " words) right))
            (gen/tuple (gen/elements ["" " "])
                       (gen/vector (gen/fmap str/capitalize lower-word-gen) 1 4)
                       (gen/elements ["" " "]))))

(defn- vault-engine-request
  [vault-address vault-name coin-form]
  (let [vault-id (str "vault:" vault-address)]
    (fixtures/sample-engine-request
     {:draft (fixtures/sample-draft
              {:id "vault-label-property"
               :universe [{:instrument-id "perp:BTC"
                           :market-type :perp
                           :coin "BTC"
                           :shortable? true}
                          {:instrument-id vault-id
                           :market-type :vault
                           :coin (if (= :address coin-form) vault-address vault-id)
                           :vault-address vault-address
                           :name vault-name
                           :shortable? false}]
               :objective {:kind :minimum-variance}
               :return-model {:kind :historical-mean}
               :risk-model {:kind :diagonal-shrink}
               :constraints {:long-only? true
                             :max-asset-weight 0.8
                             :rebalance-tolerance 0.001}})
      :current-portfolio (fixtures/sample-current-portfolio
                          {:by-instrument {"perp:BTC" {:weight 0.45
                                                      :market-type :perp
                                                      :coin "BTC"}}})
      :history-data {:candle-history-by-coin
                     {"BTC" [{:time-ms 1000 :close "100"}
                             {:time-ms 2000 :close "110"}
                             {:time-ms 3000 :close "121"}
                             {:time-ms 4000 :close "133.1"}]}
                     :funding-history-by-coin
                     {"BTC" [{:time-ms 1000 :funding-rate-raw 0.0001}]}
                     :vault-details-by-address
                     {vault-address
                      {:portfolio
                       {:month
                        {:accountValueHistory [[1000 100] [2000 106] [3000 114] [4000 125]]
                         :pnlHistory [[1000 0] [2000 6] [3000 14] [4000 25]]}}}}}
      :market-cap-by-coin {"BTC" 600}
      :as-of-ms 5000})))

(defn- overlay-label-for
  [result mode instrument-id]
  (some #(when (= instrument-id (:instrument-id %)) (:label %))
        (get-in result [:frontier-overlays mode])))

(deftest engine-results-label-vault-instruments-and-overlays-by-vault-name-property-test
  (let [result (tc/quick-check
                60
                (prop/for-all [vault-address hex-address-gen
                               vault-name vault-name-gen
                               coin-form (gen/elements [:address :instrument-id])]
                  (let [vault-id (str "vault:" vault-address)
                        expected (str/trim vault-name)
                        run (engine/run-optimization
                             (vault-engine-request vault-address vault-name coin-form)
                             {:solve-problem (fn [_problem]
                                               {:status :solved
                                                :solver :fixture-solver
                                                :weights [0.5 0.5]})})]
                    (and (= :solved (:status run))
                         (= expected (get-in run [:labels-by-instrument vault-id]))
                         (= "BTC" (get-in run [:labels-by-instrument "perp:BTC"]))
                         (= expected (overlay-label-for run :standalone vault-id))
                         (= expected (overlay-label-for run :contribution vault-id))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private marker-point-gen
  (gen/let [kind (gen/elements [:vault-by-market-type :vault-by-id :perp :spot])
            word lower-word-gen
            label (gen/one-of [(gen/return nil) vault-name-gen])
            symbol (gen/one-of [(gen/return nil)
                                (gen/fmap str/join
                                          (gen/vector (gen/elements (seq "abcdefXYZ0123")) 2 6))])]
    (cond-> (case kind
              :vault-by-market-type {:instrument-id (str "V" word) :market-type :vault}
              :vault-by-id {:instrument-id (str "vault:0x" word)}
              :perp {:instrument-id (str "perp:" (str/upper-case word)) :market-type :perp}
              :spot {:instrument-id (str "spot:" (str/upper-case word)) :market-type :spot})
      true (assoc ::kind kind
                  :expected-return 0.1
                  :volatility 0.2
                  :target-weight 0.3)
      label (assoc :label label)
      symbol (assoc :symbol symbol))))

(defn- render-marker
  [mode point]
  (overlay-markers/marker {:overlay-mode mode
                           :point point
                           :point-position (fn [_x-domain _y-domain _point] {:x 40 :y 60})
                           :x-domain [0 1]
                           :y-domain [0 1]
                           :bounds {:left 0 :right 400 :top 0 :bottom 300}
                           :render-callout? false}))

(defn- vault-role-nodes
  [node]
  (hiccup/find-all-nodes node #(str/starts-with? (str (get-in % [1 :data-role]))
                                                 "portfolio-optimizer-frontier-vault-")))

(deftest frontier-markers-render-vault-points-as-vault-badges-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [point marker-point-gen
                               mode (gen/elements [:standalone :contribution])]
                  (let [vault? (contains? #{:vault-by-market-type :vault-by-id} (::kind point))
                        node (render-marker mode point)
                        code-node (hiccup/find-by-data-role
                                   node
                                   (str "portfolio-optimizer-frontier-vault-code-"
                                        (name mode) "-" (:instrument-id point)))
                        shell-color (get-in node [1 :style :color])]
                    (if vault?
                      (and (some? code-node)
                           (= vault-markers/accent shell-color)
                           (or (nil? (:symbol point))
                               (= [(str/upper-case (:symbol point))]
                                  (hiccup/collect-strings code-node))))
                      (and (nil? code-node)
                           (empty? (vault-role-nodes node))
                           (not= vault-markers/accent shell-color))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private vowel-heavy-word-gen
  (gen/fmap str/join
            (gen/vector (gen/elements (seq "aeiouAEIOUbcdkzBCDKZ7")) 1 8)))

(def ^:private token-separator-gen
  (gen/elements [" " "  " "-" " - " "_"]))

(defn- padded-to-three
  [code]
  (subs (str code "VLT") 0 3))

(defn- consonant-skeleton-code
  [word]
  (let [upper (str/upper-case word)
        skeleton (str (subs upper 0 1)
                      (str/replace (subs upper 1) #"[AEIOU]" ""))]
    (padded-to-three (if (<= 3 (count skeleton)) skeleton upper))))

(defn- initials-code
  [words]
  (let [leading-ticker? (and (< 3 (count words))
                             (<= 2 (count (first words)) 6))]
    (->> (if leading-ticker? (rest words) words)
         (take 3)
         (map #(subs % 0 1))
         str/join
         str/upper-case)))

(def ^:private named-vault-case-gen
  (gen/one-of
   [(gen/fmap (fn [[words separator]]
                {:label (str/join separator words)
                 :expected-code (initials-code words)})
              (gen/tuple (gen/vector vowel-heavy-word-gen 3 5) token-separator-gen))
    (gen/fmap (fn [[word generic separator]]
                {:label (str word separator generic)
                 :expected-code (consonant-skeleton-code word)})
              (gen/tuple vowel-heavy-word-gen
                         (gen/elements ["Vault" "POOL" "fund" "Strategy"])
                         token-separator-gen))
    (gen/fmap (fn [[first-word second-word separator]]
                {:label (str first-word separator second-word)
                 :expected-code (str (str/upper-case (subs first-word 0 1))
                                     (subs (consonant-skeleton-code second-word) 0 2))})
              (gen/tuple vowel-heavy-word-gen vowel-heavy-word-gen token-separator-gen))
    (gen/fmap (fn [word]
                {:label word
                 :expected-code (consonant-skeleton-code word)})
              vowel-heavy-word-gen)
    (gen/fmap (fn [label] {:label label :expected-code "VAU"})
              (gen/elements ["--" "- -" "__"]))]))

(def ^:private explicit-code-keys
  [:abbreviation :short-name :ticker :symbol])

(def ^:private explicit-code-gen
  (gen/one-of
   [(gen/return {:value nil :valid? false})
    (gen/fmap (fn [value] {:value value :valid? false})
              (gen/elements ["" "  " "x" "toolong7" "a-b" "ab cd"]))
    (gen/fmap (fn [chars] {:value (str/join chars) :valid? true})
              (gen/vector (gen/elements (seq "abqXYZ019")) 2 6))]))

(defn- vault-point-with-codes
  [label explicit-codes]
  (reduce (fn [point [code-key {:keys [value]}]]
            (cond-> point
              (some? value) (assoc code-key value)))
          {:instrument-id "vault:0xfeed"
           :market-type :vault
           :label label
           :expected-return 0.1
           :volatility 0.2
           :target-weight 0.3}
          (map vector explicit-code-keys explicit-codes)))

(defn- rendered-vault-code
  [mode point]
  (hiccup/collect-strings
   (hiccup/find-by-data-role
    (render-marker mode point)
    (str "portfolio-optimizer-frontier-vault-code-" (name mode) "-" (:instrument-id point)))))

(deftest vault-badge-code-is-derived-from-the-vault-name-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [label expected-code]} named-vault-case-gen
                               mode (gen/elements [:standalone :contribution])]
                  (let [point (vault-point-with-codes label [])]
                    (and (= expected-code (vault-markers/short-code point))
                         (= [expected-code] (rendered-vault-code mode point))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest vault-badge-code-prefers-the-first-valid-explicit-code-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [label expected-code]} named-vault-case-gen
                               explicit-codes (gen/vector explicit-code-gen
                                                          (count explicit-code-keys))
                               mode (gen/elements [:standalone :contribution])]
                  (let [point (vault-point-with-codes label explicit-codes)
                        expected (or (some->> explicit-codes
                                              (filter :valid?)
                                              first
                                              :value
                                              str/upper-case)
                                     expected-code)]
                    (and (= expected (vault-markers/short-code point))
                         (= [expected] (rendered-vault-code mode point))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest perp-instruments-label-with-trimmed-coin-or-id-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [specs (gen/vector (gen/hash-map :coin maybe-text-gen
                                                               :name maybe-text-gen
                                                               :symbol maybe-text-gen)
                                                 1 5)
                               missing-count (gen/choose 0 2)]
                  (let [universe (vec (map-indexed
                                       (fn [idx spec]
                                         (assoc spec
                                                :instrument-id (str "PERP" idx)
                                                :market-type :perp))
                                       specs))
                        ids (into (mapv :instrument-id universe)
                                  (map #(str "MISSING" %) (range missing-count)))
                        label-map (labels/labels-by-instrument universe ids)]
                    (and (= (set ids) (set (keys label-map)))
                         (every? (fn [id]
                                   (let [instrument (first (filter #(= id (:instrument-id %))
                                                                   universe))]
                                     (= (first-text [(:coin instrument)] id)
                                        (get label-map id))))
                                 ids)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private spot-symbol-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap (fn [[base quote-text]] {:base-part base :text (str base "/" quote-text)})
                         (gen/tuple lower-word-gen lower-word-gen))
               (gen/fmap (fn [[base quote-text]] {:base-part base :text (str base "-" quote-text)})
                         (gen/tuple lower-word-gen lower-word-gen))
               (gen/fmap (fn [word] {:base-part nil :text word}) lower-word-gen)]))

(def ^:private spot-case-gen
  (gen/hash-map :id-form (gen/elements [:prefixed-typed :prefixed-untyped
                                        :at-coin-typed :plain-typed])
                :id-word lower-word-gen
                :coin-index (gen/choose 0 9999)
                :market-type-value (gen/elements [:spot "spot" " Spot "])
                :base maybe-text-gen
                :symbol spot-symbol-gen
                :display-symbol maybe-text-gen))

(defn- spot-instrument-for
  [{:keys [id-form id-word coin-index market-type-value base symbol display-symbol]}]
  (let [coin (str "@" coin-index)
        instrument-id (case id-form
                        (:prefixed-typed :prefixed-untyped) (str "spot:" id-word)
                        :at-coin-typed coin
                        :plain-typed (str "S" id-word))]
    (cond-> {:instrument-id instrument-id
             :coin coin}
      (not= :prefixed-untyped id-form) (assoc :market-type market-type-value)
      (some? base) (assoc :base base)
      (some? symbol) (assoc :symbol (:text symbol))
      (some? display-symbol) (assoc :optimizer-history/display-symbol display-symbol))))

(defn- spot-base-sources
  [{:keys [base symbol display-symbol]}]
  [base (:base-part symbol) display-symbol])

(defn- spot-label-of
  [instrument]
  (let [instrument-id (:instrument-id instrument)]
    (get (labels/labels-by-instrument [instrument] [instrument-id]) instrument-id)))

(deftest spot-instruments-label-with-base-asset-never-raw-coin-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [spot-case spot-case-gen]
                  (let [instrument (spot-instrument-for spot-case)
                        label (spot-label-of instrument)
                        sources (spot-base-sources spot-case)
                        expected (first-text (conj sources (:coin instrument))
                                             (:instrument-id instrument))]
                    (and (= expected label)
                         (or (not-any? trimmed-or-nil sources)
                             (and (not= (:coin instrument) label)
                                  (not (str/includes? label "/"))
                                  (not (str/includes? label "-"))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest spot-display-symbol-alone-labels-spot-instruments-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [display-symbol padded-word-gen
                               coin-index (gen/choose 0 9999)
                               id-form (gen/elements [:at-coin-typed :plain-typed
                                                      :prefixed-untyped :prefixed-typed])]
                  (let [instrument (spot-instrument-for {:id-form id-form
                                                         :id-word "zz"
                                                         :coin-index coin-index
                                                         :market-type-value :spot
                                                         :display-symbol display-symbol})
                        label (spot-label-of instrument)]
                    (and (= (str/trim display-symbol) label)
                         (not= (:coin instrument) label)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest spot-instruments-without-base-data-fall-back-to-coin-then-id-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [coin maybe-text-gen]
                  (let [instrument {:instrument-id "spot:ZZZ"
                                    :market-type :spot
                                    :coin coin}
                        label (get (labels/labels-by-instrument [instrument] ["spot:ZZZ"])
                                   "spot:ZZZ")]
                    (= (first-text [coin] "spot:ZZZ") label))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
