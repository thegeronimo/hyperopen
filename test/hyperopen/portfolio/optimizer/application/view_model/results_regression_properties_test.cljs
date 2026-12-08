(ns hyperopen.portfolio.optimizer.application.view-model.results-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.instrument-labels :as instrument-labels]
            [hyperopen.portfolio.optimizer.application.view-model.results :as results]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.portfolio.optimizer.instrument-keyed-codec :as codec]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.results-panel :as results-panel]))

(defn- address-from-int
  [n]
  (str "0x" (.padStart (.toString n 16) 40 "0")))

(def ^:private label-kind-gen
  (gen/elements [:nil :blank :address :prefixed :upper-address :upper-prefixed :existing]))

(def ^:private key-form-gen
  (gen/elements [:string :keyword :absent]))

(def ^:private name-gen
  (gen/fmap (fn [[first-word second-word]] (str first-word " " second-word))
            (gen/tuple (gen/elements ["Alpha" "Beta" "Gamma" "Hyperliquidity"])
                       (gen/elements ["Vault" "Provider (HLP)" "Fund" "Yield"]))))

(def ^:private overlay-modes
  [:standalone :contribution])

(defn- label-for-kind
  [kind address idx]
  (case kind
    :nil nil
    :blank "  "
    :address address
    :prefixed (str "vault:" address)
    :upper-address (str/upper-case address)
    :upper-prefixed (str "VAULT:" (str/upper-case address))
    :existing (str "Existing " idx)))

(defn- raw-kind?
  [kind]
  (not= :existing kind))

(def ^:private vault-spec-gen
  (gen/tuple name-gen label-kind-gen key-form-gen
             (gen/vector label-kind-gen 0 2)
             (gen/vector label-kind-gen 0 2)))

(def ^:private enrich-case-gen
  (gen/bind
   (gen/vector-distinct (gen/choose 1 5000) {:min-elements 1 :max-elements 3})
   (fn [address-numbers]
     (gen/fmap (fn [[specs controls-count]]
                 {:address-numbers address-numbers
                  :specs specs
                  :controls-count controls-count})
               (gen/tuple (gen/vector vault-spec-gen (count address-numbers))
                          (gen/choose 0 2))))))

(def ^:private control-ids
  ["perp:BTC" "spot:PURR"])

(defn- keyed
  [key-form id]
  (if (= :keyword key-form) (keyword id) id))

(defn- build-case
  [{:keys [address-numbers specs controls-count]}]
  (let [controls (vec (take controls-count control-ids))
        vaults (vec (map-indexed
                     (fn [idx [address-number [vault-name label-kind key-form point-kinds-a point-kinds-b]]]
                       (let [address (address-from-int address-number)]
                         {:id (str "vault:" address)
                          :address address
                          :name vault-name
                          :label-kind label-kind
                          :key-form key-form
                          :label (label-for-kind label-kind address idx)
                          :point-labels (mapv #(label-for-kind % address idx)
                                              (concat point-kinds-a point-kinds-b))}))
                     (map vector address-numbers specs)))
        instrument-ids (into (mapv :id vaults) controls)
        labels (into {}
                     (concat
                      (keep (fn [{:keys [id label key-form]}]
                              (when (not= :absent key-form)
                                [(keyed key-form id) label]))
                            vaults)
                      (map (fn [id] [(keyed :keyword id) (str "Control " id)]) controls)))
        points-for (fn [{:keys [id point-labels]}]
                     (mapv (fn [label] {:instrument-id id :label label :x 1}) point-labels))
        overlays (into {}
                       (map (fn [mode]
                              [mode (vec (concat (mapcat points-for vaults)
                                                 (map (fn [id] {:instrument-id id
                                                                :label "Control point"
                                                                :x 2})
                                                      controls)))]))
                       overlay-modes)]
    {:vaults vaults
     :controls controls
     :result {:status :solved
              :instrument-ids instrument-ids
              :labels-by-instrument labels
              :frontier-overlays overlays}
     :draft {:universe (into (mapv (fn [{:keys [id name]}]
                                     {:instrument-id id :market-type :vault :name name})
                                   vaults)
                             (map (fn [id] {:instrument-id id
                                            :market-type (if (str/starts-with? id "spot:") :spot :perp)
                                            :coin (last (str/split id #":"))})
                                  controls))}}))

(defn- expected-vault-label
  [{:keys [label-kind key-form name label]}]
  (if (or (= :absent key-form) (raw-kind? label-kind))
    name
    label))

(defn- property-result
  [property]
  (let [result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest raw-vault-labels-are-replaced-by-draft-name-and-real-labels-survive-property-test
  (property-result
   (prop/for-all [case-spec enrich-case-gen]
     (let [{:keys [vaults result draft]} (build-case case-spec)
           enriched (results/enrich-result-labels result draft)
           labels (:labels-by-instrument enriched)]
       (every? (fn [vault]
                 (= (expected-vault-label vault) (get labels (:id vault))))
               vaults)))))

(deftest enriched-label-map-is-string-keyed-and-keeps-non-vault-labels-property-test
  (property-result
   (prop/for-all [case-spec enrich-case-gen]
     (let [{:keys [vaults controls result draft]} (build-case case-spec)
           enriched (results/enrich-result-labels result draft)
           labels (:labels-by-instrument enriched)]
       (and (every? string? (keys labels))
            (= (into {}
                     (concat (map (fn [vault] [(:id vault) (expected-vault-label vault)]) vaults)
                             (map (fn [id] [id (str "Control " id)]) controls)))
               labels))))))

(deftest frontier-overlay-points-for-vaults-carry-the-friendly-label-property-test
  (property-result
   (prop/for-all [case-spec enrich-case-gen]
     (let [{:keys [vaults controls result draft]} (build-case case-spec)
           enriched (results/enrich-result-labels result draft)
           expected-by-id (into {} (map (fn [vault] [(:id vault) (expected-vault-label vault)]))
                                vaults)]
       (every? (fn [mode]
                 (let [points (get-in enriched [:frontier-overlays mode])]
                   (and (= (count points)
                           (count (get-in result [:frontier-overlays mode])))
                        (every? (fn [{:keys [instrument-id label]}]
                                  (if (contains? expected-by-id instrument-id)
                                    (= (get expected-by-id instrument-id) label)
                                    (and (contains? (set controls) instrument-id)
                                         (= "Control point" label))))
                                points))))
               overlay-modes)))))

(deftest instrument-label-reads-keyword-and-string-keyed-labels-alike-property-test
  (property-result
   (prop/for-all [case-spec enrich-case-gen]
     (let [{:keys [vaults]} (build-case case-spec)]
       (every? (fn [{:keys [id label-kind label]}]
                 (let [expected (if (raw-kind? label-kind) id label)]
                   (and (= expected (results/instrument-label {id label} id))
                        (= expected (results/instrument-label {(keyword id) label} id)))))
               vaults)))))

(deftest non-map-results-are-returned-unchanged-property-test
  (property-result
   (prop/for-all [value (gen/one-of [(gen/return nil)
                                     gen/small-integer
                                     gen/string-alphanumeric
                                     (gen/vector gen/small-integer)])
                  case-spec enrich-case-gen]
     (let [{:keys [draft]} (build-case case-spec)]
       (= value (results/enrich-result-labels value draft))))))

(deftest worker-codec-stringifies-keyword-keyed-label-maps-at-any-depth-property-test
  (property-result
   (prop/for-all [case-spec enrich-case-gen
                  depth (gen/choose 0 3)]
     (let [{:keys [vaults result]} (build-case case-spec)
           labels (into {}
                        (map (fn [{:keys [id]}] [(keyword id) (str "Label " id)]))
                        vaults)
           wrap (fn [value] (reduce (fn [acc _] {:payload {:nested [acc]}}) {:labels-by-instrument value}
                                    (range depth)))
           normalized (codec/normalize-instrument-keyed-maps
                       (assoc (wrap labels) :unrelated (:instrument-ids result)))
           found (loop [node normalized]
                   (cond
                     (contains? node :labels-by-instrument) (:labels-by-instrument node)
                     :else (recur (first (get-in node [:payload :nested])))))]
       (= (into {} (map (fn [{:keys [id]}] [id (str "Label " id)])) vaults)
          found)))))

(def ^:private rendered-label-kind-gen
  (gen/elements [:absent :nil :blank :address :prefixed :upper-address :upper-prefixed :existing]))

(def ^:private rendered-case-gen
  (gen/tuple (gen/choose 1 5000) name-gen rendered-label-kind-gen))

(defn- rendered-last-successful-run
  [vault-id labels-by-instrument]
  (fixtures/sample-last-successful-run
   {:computed-at-ms 1714137600000
    :request-signature {:seed 2}
    :result {:as-of-ms 1714137600000
             :instrument-ids [vault-id]
             :current-weights [0.0]
             :target-weights [0.5]
             :labels-by-instrument labels-by-instrument
             :target-weights-by-instrument {vault-id 0.5}
             :current-weights-by-instrument {vault-id 0.0}
             :expected-return 0.14
             :volatility 0.32
             :performance {:shrunk-sharpe 0.44}
             :history-summary {:return-observations 12}
             :return-model :historical-mean
             :risk-model :diagonal-shrink
             :frontier []
             :return-decomposition-by-instrument {}
             :diagnostics {:gross-exposure 0.5
                           :net-exposure 0.5
                           :effective-n 1
                           :turnover 0.5}
             :rebalance-preview {:status :ready
                                 :capital-usd 100000
                                 :summary {:ready-count 1}
                                 :rows []}}}))

(defn- rendered-vault-draft
  [vault-id address vault-name]
  {:name "New Scenario"
   :universe [{:instrument-id vault-id
               :market-type :vault
               :coin vault-id
               :vault-address address
               :name vault-name
               :symbol vault-name}]
   :objective {:kind :minimum-variance}
   :return-model {:kind :historical-mean}
   :risk-model {:kind :diagonal-shrink}
   :constraints {:max-asset-weight 0.5
                 :gross-max 1.5}})

(defn- raw-vault-text?
  [address text]
  (contains? #{address (str "vault:" address)} (str/lower-case (str/trim text))))

(deftest results-panel-renders-the-draft-vault-name-instead-of-a-raw-result-label-property-test
  (property-result
   (prop/for-all [[address-number vault-name label-kind] rendered-case-gen]
     (let [address (address-from-int address-number)
           vault-id (str "vault:" address)
           existing? (= :existing label-kind)
           labels (when-not (= :absent label-kind)
                    {vault-id (label-for-kind label-kind address 0)})
           strings (hiccup/collect-strings
                    (results-panel/results-panel
                     (rendered-last-successful-run vault-id labels)
                     (rendered-vault-draft vault-id address vault-name)))]
       (and (some #{(if existing? "Existing 0" vault-name)} strings)
            (not-any? #(raw-vault-text? address %) strings))))))

(def ^:private non-vault-ids
  ["perp:BTC" "perp:ETH" "spot:PURR"])

(def ^:private non-vault-label-kind-gen
  (gen/elements [:absent :nil :blank :existing]))

(defn- non-vault-instrument
  [id]
  {:instrument-id id
   :market-type (if (str/starts-with? id "spot:") :spot :perp)
   :coin (last (str/split id #":"))})

(deftest non-vault-instruments-without-a-result-label-take-the-draft-label-property-test
  (property-result
   (prop/for-all [label-kinds (gen/vector non-vault-label-kind-gen (count non-vault-ids))]
     (let [universe (mapv non-vault-instrument non-vault-ids)
           labels (into {}
                        (keep (fn [[id kind]]
                                (case kind
                                  :absent nil
                                  :nil [id nil]
                                  :blank [id "  "]
                                  :existing [id (str "Result " id)])))
                        (map vector non-vault-ids label-kinds))
           draft-labels (instrument-labels/labels-by-instrument universe non-vault-ids)
           enriched (results/enrich-result-labels
                     {:status :solved
                      :instrument-ids non-vault-ids
                      :labels-by-instrument labels}
                     {:universe universe})]
       (every? (fn [[id kind]]
                 (= (if (= :existing kind) (str "Result " id) (get draft-labels id))
                    (get-in enriched [:labels-by-instrument id])))
               (map vector non-vault-ids label-kinds))))))
