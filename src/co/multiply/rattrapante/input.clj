(ns ^:no-doc co.multiply.rattrapante.input
  "Encode detached values and view points for native/input.rs."
  (:require [co.multiply.rattrapante.ffi :as ffi]
    [co.multiply.rattrapante.value :as v])
  (:import [java.io ByteArrayOutputStream DataOutputStream]))


(defn expansion
  [mode]
  (case mode
    :none 1
    :before 2
    :after 3
    :both 4
    (v/invalid "Unknown mark expansion mode" {:expand mode})))


(defn- write-bytes
  [^DataOutputStream out ^bytes data]
  (DataOutputStream/.writeInt out (alength data))
  (DataOutputStream/.write out data 0 (alength data)))


(defn- write-heads
  [^DataOutputStream out heads]
  (when-not (or (sequential? heads) (set? heads))
    (v/invalid "Expected a collection of history heads" {:heads heads}))
  (DataOutputStream/.writeInt out (count heads))
  (doseq [hash heads]
    (when-not (string? hash) (v/invalid "Expected a hexadecimal change hash" {:hash hash}))
    (DataOutputStream/.write out ^bytes (ffi/hash-bytes hash))))


(defn- write-frontier
  [^DataOutputStream out frontier]
  (when-not (map? frontier)
    (v/invalid "Expected a map of hexadecimal author IDs to heads" {:write-frontier frontier}))
  (DataOutputStream/.writeInt out (count frontier))
  (doseq [[author heads] frontier]
    (when-not (string? author) (v/invalid "Expected a hexadecimal author ID" {:author author}))
    (write-bytes out (ffi/unhex author))
    (write-heads out heads)))


(defn frontier
  [frontier]
  (let [buf (ByteArrayOutputStream/new)]
    (write-frontier (DataOutputStream/new buf) frontier)
    (ByteArrayOutputStream/.toByteArray buf)))


(defn view-point
  "An omitted frontier follows the document. An explicit {} fixes an unmasked view."
  [at]
  (let [point (if (map? at) at {:heads at})
        buf (ByteArrayOutputStream/new)
        out (DataOutputStream/new buf)]
    (when-not (and (contains? point :heads) (every? #{:heads :write-frontier} (keys point)))
      (v/invalid "Expected heads or a view point" {:at at}))
    (write-heads out (:heads point))
    (when (contains? point :write-frontier)
      (write-frontier out (:write-frontier point)))
    (ByteArrayOutputStream/.toByteArray buf)))


(defn- write-string
  [out s]
  (write-bytes out (ffi/utf8 s)))


(defn- write-scalar
  [^DataOutputStream out x]
  (let [[kind data] (v/scalar x)]
    (DataOutputStream/.writeByte out
      (int (case kind
             :null \n
             :bool (if data \t \f)
             :string \s
             :bytes \b
             :int \i
             :uint \u
             :counter \c
             :timestamp \m
             :double \d)))
    (case kind
      (:null :bool) nil
      :string (write-string out data)
      :bytes (write-bytes out data)
      :double (DataOutputStream/.writeDouble out data)
      (DataOutputStream/.writeLong out data))))


(declare write-value)


(defn- check-options!
  [{:keys [default-expand per-mark-expand]
    :or {default-expand :after per-mark-expand {}} :as opts}]
  (when-not (and (map? opts) (every? #{:default-expand :per-mark-expand} (keys opts))
              (map? per-mark-expand))
    (v/invalid "Invalid span update options" {:options opts}))
  (expansion default-expand)
  (doseq [[k mode] per-mark-expand]
    (v/checked-string k)
    (expansion mode)))


(defn- write-spans
  [^DataOutputStream out spans {:keys [default-expand per-mark-expand]
                                :or {default-expand :after per-mark-expand {}}}]
  (DataOutputStream/.writeByte out (expansion default-expand))
  (DataOutputStream/.writeInt out (count per-mark-expand))
  (doseq [[k mode] per-mark-expand]
    (write-string out k)
    (DataOutputStream/.writeByte out (expansion mode)))
  (DataOutputStream/.writeInt out (count (v/checked-spans spans)))
  (doseq [span spans]
    (let [{:keys [type value marks]} (v/payload span)]
      (case type
        :block (write-value out value nil [])
        :text (do
                (DataOutputStream/.writeByte out (int \T))
                (write-string out value)
                (DataOutputStream/.writeInt out (count marks))
                (doseq [[k x] marks]
                  (write-string out k)
                  (write-scalar out x)))))))


(defn- encode-spans
  [xs opts]
  (let [buf (ByteArrayOutputStream/new)]
    (write-spans (DataOutputStream/new buf) xs opts)
    (ByteArrayOutputStream/.toByteArray buf)))


(defn spans
  [xs opts]
  (check-options! opts)
  (encode-spans xs opts))


(defn- write-value
  [^DataOutputStream out x rich path]
  (when (> (count path) 128)
    (v/invalid "Value exceeds nesting limit" {:path path}))
  (case (v/composite-kind x)
    :map (let [m (v/payload x)]
           (DataOutputStream/.writeByte out (int \M))
           (DataOutputStream/.writeInt out (count m))
           (doseq [[k child] m]
             (write-string out k)
             (write-value out child rich (conj path k))))
    :list (let [xs (v/payload x)]
            (DataOutputStream/.writeByte out (int \L))
            (DataOutputStream/.writeInt out (count xs))
            (doseq [[i child] (map-indexed vector xs)]
              (write-value out child rich (conj path i))))
    :text (do
            (DataOutputStream/.writeByte out (int \T))
            (if (v/rich? x)
              (do
                (when-not rich
                  (v/invalid "Rich text requires a separate update-spans! on its text object" {:path path}))
                ;; Batch creation can allocate empty text. Fill it by path in the
                ;; same transaction after all arguments have been validated.
                (vswap! (:texts rich) conj [path (encode-spans (v/payload x) (:opts rich))])
                (write-string out ""))
              (write-string out (v/text-string x))))
    (write-scalar out x)))


(defn tree
  ([value create?] (tree value create? {}))
  ([value create? opts]
   (check-options! opts)
   (let [buf (ByteArrayOutputStream/new)
         rich (when create? {:texts (volatile! []) :opts opts})]
     (write-value (DataOutputStream/new buf) value rich [])
     [(ByteArrayOutputStream/.toByteArray buf) (when rich @(:texts rich))])))
