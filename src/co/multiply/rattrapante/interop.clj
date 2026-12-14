(ns co.multiply.rattrapante.interop
  "Explicit, eager conversion of detached Automerge values and rich-text spans.
  Call r/hydrate to detach a live subtree first."
  (:require [co.multiply.rattrapante :as r]
    [co.multiply.rattrapante.value :as v]))


(defn- at-path
  [path f]
  (try
    (f)
    (catch Exception e
      (if (:path (ex-data e))
        (throw e)
        (throw (ex-info (Throwable/.getMessage e)
                 (assoc (ex-data e) :type :rattrapante/invalid-value :path path) e))))))


(defn- convert-map
  [m path convert]
  (when-not (and (map? m) (not (record? m)))
    (v/invalid "Expected a string-keyed map" {:path path}))
  (reduce-kv (fn [out key value]
               (let [p (conj path key)]
                 (at-path p #(assoc out (v/checked-string key) (convert value p)))))
    {} m))


(defn- convert
  [x path]
  (at-path path
    #(cond
       (map? x) (v/->MapValue (convert-map x path convert))
       (vector? x) (v/->ListValue (mapv (fn [i item] (convert item (conj path i))) (range) x))
       :else (v/normalize x))))


(defn from-clj
  "Turn string-keyed maps and vectors into detached values. Strings are scalar.
  Use r/text-value for collaborative text. Errors identify the offending :path."
  [x]
  (convert x []))


(defn- project
  [x plain?]
  (let [child #(project % plain?)]
    (case (r/value-type x)
      :map (into {} (map (fn [[k value]] [k (child value)])) (r/entries x))
      :list (mapv (comp child second) (r/entries x))
      :text (if plain? (r/text x) x)
      (:counter :uint) (if plain? (r/number-value x) x)
      :bytes (if plain? (r/bytes x) x)
      :span (v/invalid "Use spans->clj for spans" {})
      x)))


(defn to-clj
  "Convert detached maps and lists to persistent collections. TextValue,
  Binary, Counter and UInt stay typed so from-clj can recover the same value."
  [value]
  (project value false))


(defn plain-data
  "Lossy view of detached content. Text becomes a string (U+FFFC for blocks),
  marks and block data disappear, counters and uints become integers, and
  binary scalars become fresh byte arrays. Timestamps remain Instants."
  [value]
  (project value true))


(defn spans->clj
  "Project typed spans into editable maps. Document keys and mark names stay strings."
  [spans]
  (mapv (fn [span]
          (let [data (r/span-data span)]
            (if (= :block (:type data)) (update data :value to-clj) data)))
    (v/checked-spans spans)))


(defn- convert-span
  [i {:keys [type value marks] :as data}]
  (at-path [i]
    (fn []
      (when-not (and (map? data) (contains? data :value)
                  (every? (if (= type :text) #{:type :value :marks} #{:type :value}) (keys data)))
        (v/invalid "Expected a span with only :type, :value and optional text :marks" {}))
      (case type
        :text (r/text-span
                (at-path [i :value] #(v/checked-string value))
                (if (contains? data :marks)
                  (convert-map marks [i :marks]
                    (fn [x path]
                      (when (or (nil? x) (v/composite-kind x))
                        (v/invalid "Expected an active scalar mark" {:path path}))
                      (v/normalize x)))
                  {}))
        :block (at-path [i :value] #(r/block-span (convert value [i :value])))
        (v/invalid "Unknown span type" {:path [i :type] :value type})))))


(defn clj->spans
  "Convert a vector of {:type :text :value string :marks {name scalar}} and
  {:type :block :value map} entries to typed spans. No positions or IDs."
  [xs]
  (when-not (vector? xs) (v/invalid "Expected a vector of spans" {:path []}))
  (mapv convert-span (range) xs))
