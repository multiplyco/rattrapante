(ns ^:no-doc co.multiply.rattrapante.value
  "Immutable values. No native handles, lazy collections or mutable arrays."
  (:import [co.multiply.rattrapante Binary]
    [java.nio.charset Charset CharsetEncoder StandardCharsets]
    [java.time Instant]))


(defprotocol Contents
  (payload [x]))


;; A defrecord would make even a scalar look like a map to a tree walker.
(defmacro ^:private defvalue
  [type-name [data] tag]
  `(do
     (deftype ~type-name [~data]
       Contents
       (payload [_#] ~data)
       Object
       (equals [_# other#]
         (and (instance? ~type-name other#) (= ~data (payload other#))))
       (hashCode [_#] (hash [~tag ~data]))
       (toString [_#] (str "#rattrapante/" ~tag " " (pr-str ~data))))
     (defmethod print-method ~type-name [x# w#]
       (java.io.Writer/.write ^java.io.Writer w# ^String (str x#)))))


(defvalue Counter [value] "counter")
(defvalue UInt [value] "uint")
(defvalue UnknownScalar [value] "unknown")
(defvalue MapValue [value] "map")
(defvalue ListValue [value] "list")
(defvalue TextValue [value] "text")
(defvalue Span [value] "span")


(defn invalid
  [message data]
  (throw (ex-info message (assoc data :type :rattrapante/invalid-value))))


(defn checked-string
  [s]
  (when-not (and (string? s)
              (CharsetEncoder/.canEncode (Charset/.newEncoder StandardCharsets/UTF_8) ^CharSequence s))
    (invalid "Expected a well-formed Unicode string" {:value s}))
  s)


(defn int64
  [x]
  (when-not (and (integer? x) (<= Long/MIN_VALUE x Long/MAX_VALUE))
    (invalid "Expected a signed 64-bit integer" {:value x}))
  (long x))


(defn composite-kind
  [x]
  (cond
    (instance? MapValue x) :map
    (instance? ListValue x) :list
    (instance? TextValue x) :text))


(defn scalar
  "Classify once for both the scalar downcalls and the recursive encoder."
  [x]
  (cond
    (nil? x) [:null nil]
    (boolean? x) [:bool x]
    (string? x) [:string x]
    (integer? x) [:int (int64 x)]
    (or (instance? Double x) (instance? Float x)) [:double (double x)]
    (instance? Counter x) [:counter (payload x)]
    (instance? UInt x) [:uint (Number/.longValue ^Number (payload x))]
    (instance? Instant x) [:timestamp (Instant/.toEpochMilli x)]
    (instance? Binary x) [:bytes (Binary/.toByteArray x)]
    (bytes? x) [:bytes x]
    :else (invalid "Expected an Automerge scalar" {:value x})))


(defn normalize
  "Detach mutable input and use the exact scalar widths stored by Automerge."
  [x]
  (cond
    (or (composite-kind x) (instance? Binary x)) x
    (bytes? x) (Binary/new x)
    (string? x) (checked-string x)
    :else (let [[kind value] (scalar x)]
            (case kind
              (:int :double) value
              :timestamp (Instant/ofEpochMilli value)
              x))))


(defn fields
  [m normalize-value]
  (when-not (and (map? m) (not (record? m)))
    (invalid "Expected a string-keyed map" {:value m}))
  (reduce-kv (fn [out key value]
               (assoc out (checked-string key) (normalize-value value)))
    {} m))


(defn text-span
  [s marks]
  (->Span {:type :text :value (checked-string s)
           :marks (fields marks
                    (fn [x]
                      (when (or (nil? x) (composite-kind x))
                        (invalid "Active marks require non-null scalar values" {:value x}))
                      (normalize x)))}))


(defn block-span
  [block]
  (when-not (instance? MapValue block)
    (invalid "A block requires a MapValue" {:value block}))
  (->Span {:type :block :value block}))


(defn checked-spans
  [xs]
  (when-not (and (vector? xs) (every? #(instance? Span %) xs))
    (invalid "Expected a vector of typed spans" {:value xs}))
  xs)


(defn- run-marks
  "Only nonempty text can join its neighbours. Keep explicit zero-width
  annotations and block markers as boundaries."
  [span]
  (let [{:keys [type value marks]} (payload span)]
    (when (and (= :text type) (seq value)) marks)))


(defn normalize-spans
  [xs]
  (let [empty-run? (fn [span]
                     (let [{:keys [type value marks]} (payload span)]
                       (and (= :text type) (empty? value) (empty? marks))))]
    ;; Rebuild even an already canonical vector. Subvectors and metadata can
    ;; retain unrelated live references from the caller.
    (into []
      (mapcat (fn [[first-span & more :as group]]
                (if-let [marks (and more (run-marks first-span))]
                  [(->Span {:type :text :marks marks
                            :value (apply str (map (comp :value payload) group))})]
                  group)))
      (partition-by run-marks (remove empty-run? (checked-spans xs))))))


(defn text-value
  [x]
  (->TextValue
    (if (string? x)
      (if (empty? x) [] [(text-span x {})])
      (normalize-spans x))))


(defn text-string
  [text]
  (apply str (map (fn [span]
                    (let [{:keys [type value]} (payload span)]
                      (if (= :block type) "\uFFFC" value)))
               (payload text))))


(defn rich?
  [x]
  (case (composite-kind x)
    :map (some rich? (vals (payload x)))
    :list (some rich? (payload x))
    :text (some (fn [span]
                  (let [{:keys [type marks]} (payload span)]
                    (or (= :block type) (seq marks))))
            (payload x))
    false))
