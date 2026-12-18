(ns co.multiply.rattrapante
  "Explicit Automerge documents, changes and synchronization for JVM Clojure."
  (:refer-clojure :exclude [bytes get get-in keys load])
  (:require [clojure.edn :as edn]
    [co.multiply.rattrapante.ffi :as ffi]
    [co.multiply.rattrapante.input :as input]
    [co.multiply.rattrapante.value :as v])
  (:import
    [co.multiply.rattrapante Binary SavedDocument]
    [co.multiply.rattrapante.value Counter UInt MapValue ListValue TextValue Span UnknownScalar]
    [co.multiply.rattrapante.internal Bindings FFM]
    [java.lang.foreign Arena MemorySegment SegmentAllocator ValueLayout]
    [java.time Instant]
    [java.util.concurrent.atomic AtomicLong]))


(set! *warn-on-reflection* true)

(def ^:private ^AtomicLong sequence-number (AtomicLong/new))
(def ^:dynamic ^:private *changing* nil)
(def ^:dynamic ^:private *change-thread* nil)
(def ^:private missing (Object/new))

(deftype Document [^MemorySegment pointer ^long order active])
(deftype Change [^Document document ^Thread thread status])
(deftype SyncState [^Document document ^MemorySegment pointer])


(defprotocol ^:private Reference
  (^:private owner [object])
  (^:private address [object])
  (^:private birth-status [object])
  (object-type [object] "Return :map, :list or :text for a live reference.")
  (object-id [object] "Return the stable Automerge ID of a live reference."))


(defmacro ^:private defref
  [name [doc ptr id birth] kind]
  `(deftype ~name [^Document ~doc ^MemorySegment ~ptr ~id ~birth]
     Reference
     (owner [_#] ~doc)
     (address [_#] ~ptr)
     (birth-status [_#] ~birth)
     (object-type [_#] ~kind)
     (object-id [_#] ~id)))


(defref MapRef [document pointer id birth] :map)
(defref ListRef [document pointer id birth] :list)
(defref TextRef [document pointer id birth] :text)


(doseq [constructor [#'->Document #'->Change #'->MapRef #'->ListRef #'->TextRef #'->SyncState]]
  (alter-meta! constructor assoc :private true :no-doc true))


(defn document?
  "True for a live Automerge document handle."
  [x]
  (instance? Document x))


(defn saved-document?
  "True for an immutable saved Automerge document."
  [x]
  (instance? SavedDocument x))


(defn map-ref?
  [x]
  (instance? MapRef x))


(defn list-ref?
  [x]
  (instance? ListRef x))


(defn text-ref?
  [x]
  (instance? TextRef x))


(defn object?
  "True for a live, replica-bound object reference, including its root."
  [x]
  (or (map-ref? x) (list-ref? x) (text-ref? x)))


(defn counter
  "Construct a counter scalar. Use increment! for collaborative increments."
  [n]
  (v/->Counter (v/int64 n)))


(defn uint
  "Construct an unsigned 64-bit scalar."
  [n]
  (when-not (and (integer? n) (<= 0 n 18446744073709551615N))
    (v/invalid "Unsigned integer is outside uint64 range" {:value n}))
  (v/->UInt (bigint n)))


(defn binary
  "Copy a byte array into an immutable Automerge scalar. Export with bytes."
  [data]
  (when-not (bytes? data) (v/invalid "Expected a byte array" {}))
  (Binary/new data))


(defn value-type
  "Return the Automerge kind of a detached value, including ordinary scalars."
  [x]
  (or (v/composite-kind x)
    (cond
      (object? x) (v/invalid "Live reference. Use object-type for its kind or hydrate for detached content." {})
      (or (document? x) (instance? Change x)) (v/invalid "Use hydrate to detach the document root first." {})
      (instance? UnknownScalar x) :unknown
      (instance? Span x) :span
      (instance? Binary x) :bytes
      :else (first (v/scalar x)))))


(defn number-value
  "Extract the integer from a counter or uint."
  [x]
  (when-not (or (instance? Counter x) (instance? UInt x))
    (v/invalid "Expected a counter or uint" {}))
  (v/payload x))


(defn map-value
  "Construct an immutable map from string keys and already typed children."
  ([] (map-value {}))
  ([m] (v/->MapValue (v/fields m v/normalize))))


(defn list-value
  "Construct an immutable list from a vector of already typed children."
  ([] (list-value []))
  ([xs]
   (when-not (vector? xs) (v/invalid "Expected a vector" {:value xs}))
   (v/->ListValue (mapv v/normalize xs))))


(defn text-value
  "Construct collaborative text from a string or typed spans. Merge adjacent
  runs with identical marks and discard empty unmarked runs."
  ([] (text-value ""))
  ([x] (v/text-value x)))


(defn text-span
  "Construct a run of text with optional active scalar marks by name."
  ([s] (text-span s {}))
  ([s marks] (v/text-span s marks)))


(defn block-span
  "Construct a block marker from a detached MapValue."
  [block]
  (v/block-span block))


(defn span-data
  "Return a span's :type, :value and (for text) :marks. Block values stay typed."
  [span]
  (when-not (instance? Span span) (v/invalid "Expected a span" {}))
  (v/payload span))


(defn unknown-data
  "Inspect a read-only future scalar in a patch."
  [x]
  (when-not (instance? UnknownScalar x) (v/invalid "Expected an unknown scalar" {}))
  (v/payload x))


(defn- fail
  [message data]
  (throw (ex-info message (assoc data :type :rattrapante/invalid-operation))))


(defn- context-doc
  ^Document [context]
  (cond
    (document? context) context
    (object? context) (owner context)
    (instance? Change context)
    (let [^Change tx context]
      (when-not (and (identical? (Thread/currentThread) (.-thread tx))
                  (= :active @(.-status tx)))
        (fail "Change handle is inactive or belongs to another thread" {}))
      (.-document tx))
    :else (fail "Expected a document, reference or active change" {})))


(defn- on-doc
  [context f]
  (let [doc (context-doc context)]
    (when (and *changing* (not (identical? (Thread/currentThread) *change-thread*)))
      (fail "A change callback cannot access its document from another thread" {}))
    (when (and *changing* (not (identical? doc *changing*)))
      (fail "A change callback may only access its own document" {}))
    (locking doc (f doc))))


(defn- outside-change!
  []
  (when *changing* (fail "This operation cannot run inside a change" {})))


(defn- document-op
  [doc f]
  (outside-change!)
  (when-not (document? doc) (fail "Expected a document" {}))
  (on-doc doc f))


(defn root
  "Return the document's root map reference. The root survives rollback."
  [context]
  (when (object? context) (fail "root requires a document or active change" {}))
  (on-doc context
    (fn [^Document doc]
      (MapRef/new doc ffi/null "_root" nil))))


(defn- pointer
  ^MemorySegment [^Document doc object]
  (when-not (identical? doc (context-doc object))
    (fail "Object belongs to another document; resolve it in this document" {}))
  (if (object? object)
    (let [birth (birth-status object)]
      (when (and birth (= :rolled-back @birth))
        (fail "Object handle was obtained in a rolled-back change" {}))
      (address object))
    ffi/null))


(defn- kind-of
  [doc object]
  (pointer doc object)
  (if (object? object) (object-type object) :map))


(defn- new-doc
  [raw]
  (Document/new (ffi/owning-pointer raw 256) (AtomicLong/.incrementAndGet sequence-number) (atom nil)))


(declare initialize!)


(defn- author-option
  [opts allowed]
  (when-not (and (map? opts) (every? allowed (clojure.core/keys opts)))
    (fail "Invalid document options" {:options opts}))
  (let [author (:author opts)]
    (when-not (or (nil? author) (bytes? author))
      (fail "Author must be bytes or nil" {}))
    author))


(defn create
  "Create a fresh replica. Pass {:author bytes} for fixed local attribution,
  or a MapValue and optional options including :author, :default-expand
  (default :after) and :per-mark-expand. Attribution includes the initial change."
  ([] (new-doc (Bindings/AMcreate ffi/null)))
  ([value-or-opts]
   (if (and (map? value-or-opts) (contains? value-or-opts :author))
     (let [author (author-option value-or-opts #{:author})]
       (with-open [arena (Arena/ofConfined)]
         (new-doc (Bindings/AMrCreate (ffi/span arena author)))))
     (create value-or-opts {})))
  ([value opts]
   (let [author (author-option opts #{:author :default-expand :per-mark-expand})]
     (initialize! (create {:author author}) value (dissoc opts :author)))))


(defn saved-document
  "Copy full-save bytes into an immutable SavedDocument. Checks the Automerge
  signature, initial snapshot chunk and all chunk lengths/boundaries. Does not
  check checksums, decompress or validate document contents; use load for that."
  ^SavedDocument [data]
  (when-not (bytes? data) (fail "Expected saved document bytes" {}))
  (try
    (SavedDocument/fromBytes data)
    (catch IllegalArgumentException e
      (throw (ex-info (Throwable/.getMessage e)
               {:type :rattrapante/invalid-saved-document} e)))))


(defn- document-data!
  [data]
  (when-not (or (bytes? data) (saved-document? data))
    (fail "Expected Automerge bytes or a SavedDocument" {})))


(defn load
  "Load Automerge bytes or a SavedDocument into an independent live document
  with a fresh actor ID. Options select a fixed local :author (bytes) and
  :write-frontier (as in view-point). Defaults to anonymous and unmasked."
  ([data] (load data {}))
  ([data opts]
   (document-data! data)
   (let [author (author-option opts #{:author :write-frontier})
         frontier (when (contains? opts :write-frontier) (input/frontier (:write-frontier opts)))]
     (with-open [arena (Arena/ofConfined)]
       (new-doc (Bindings/AMrLoad (ffi/buffer arena data) (ffi/byte-size data)
                  (ffi/span arena author) (ffi/span arena frontier)))))))


(defn save
  "Capture a complete immutable SavedDocument, retaining history and queued
  changes. Advances the native incremental-save cursor."
  ^SavedDocument [doc]
  (document-op doc #(ffi/result-saved-document (Bindings/AMsave (.-pointer ^Document %)))))


(defn bytes
  "Export a Binary scalar, SavedDocument or live document. For a SavedDocument,
  copy its encoding; for a live Document, save directly without a wrapper and
  advance its native incremental-save cursor."
  ^bytes [value]
  (cond
    (instance? Binary value) (Binary/.toByteArray value)
    (saved-document? value) (SavedDocument/.toByteArray value)
    :else (document-op value #(ffi/result-bytes (Bindings/AMsave (.-pointer ^Document %))))))


(defn save-incremental!
  "Serialize changes since the previous save, bytes or save-incremental! on this
  live document. Reading bytes from a SavedDocument does not advance any cursor.
  Advances its save cursor; use one persistence writer per document."
  [doc]
  (document-op doc #(ffi/result-bytes (Bindings/AMsaveIncremental (.-pointer ^Document %)))))


(defn load-incremental!
  "Apply a SavedDocument, full-save bytes, incremental save, or concatenated
  change bytes. Returns doc.
  Follows upstream's permissive partial-load behavior; use apply-changes! for
  strict ingestion of individual encoded changes."
  [doc data]
  (document-data! data)
  (document-op doc
    (fn [^Document doc]
      (with-open [arena (Arena/ofConfined)]
        (ffi/discard! (Bindings/AMloadIncremental (.-pointer doc) (ffi/buffer arena data) (ffi/byte-size data))))))
  doc)


(defn actor-id
  "Return this replica's actor ID as hexadecimal."
  [doc]
  (on-doc doc
    (fn [^Document doc]
      (ffi/result (Bindings/AMgetActorId (.-pointer doc))
        (fn [arena result _]
          (ffi/string-value
            (Bindings/AMactorIdStr (ffi/alloc arena)
              (ffi/item-pointer arena (Bindings/AMresultItem result) Bindings/AMitemToActorId))))))))


(defn heads
  "Return the current change hashes as a vector of hexadecimal strings."
  [doc]
  (document-op doc
    (fn [^Document doc]
      (ffi/result (Bindings/AMgetHeads (.-pointer doc))
        (fn [arena result _]
          (ffi/items arena result
            #(ffi/hex-string (ffi/item-bytes arena % Bindings/AMitemToChangeHash))))))))


(defn- fork-with
  [doc at opts]
  (let [author (author-option opts #{:author})]
    (document-op doc
      (fn [^Document doc]
        (with-open [arena (Arena/ofConfined)]
          (new-doc (Bindings/AMrFork (.-pointer doc) (ffi/span arena at) (ffi/span arena author))))))))


(defn fork
  "Make an independent writable replica with a fresh actor ID. A full fork
  inherits the local author. Pass {:author bytes} to switch or {:author nil}
  for an anonymous fork. A historical fork takes heads or a view point, and
  starts anonymous unless given a third argument {:author bytes}. [] selects
  empty history. Bare heads follow the source's current write frontier."
  ([doc]
   (document-op doc #(new-doc (Bindings/AMfork (.-pointer ^Document %) ffi/null))))
  ([doc at-or-opts]
   (if (and (map? at-or-opts) (contains? at-or-opts :author))
     (fork-with doc nil at-or-opts)
     (fork doc at-or-opts {})))
  ([doc at opts]
   (fork-with doc (input/view-point at) opts)))


(defn merge!
  "Merge source into destination in place. Returns destination."
  [^Document destination ^Document source]
  (outside-change!)
  (when-not (and (document? destination) (document? source))
    (fail "merge! requires two documents" {}))
  (when-not (identical? destination source)
    (let [[a b] (if (< (.-order destination) (.-order source))
                  [destination source] [source destination])]
      (locking a
        (locking b
          (ffi/discard! (Bindings/AMmerge (.-pointer destination) (.-pointer source)))))))
  destination)


(defn change!
  "Run f with an exclusive change handle. Commit once on success, roll back on
  exception, and return f's result. The handle is valid only in this callback,
  on its invoking thread. Options: :message string and :time epoch seconds.
  Nested changes and cross-document calls in callbacks are rejected."
  ([doc f] (change! doc {} f))
  ([doc {:keys [message time]} f]
   (outside-change!)
   (when (and message (not (string? message))) (fail "Change message must be a string" {}))
   (when (and (some? time) (not (integer? time))) (fail "Change time must be epoch seconds" {}))
   (document-op doc
     (fn [^Document doc]
       (let [status (atom :active)
             tx (Change/new doc (Thread/currentThread) status)]
         (reset! (.-active doc) status)
         (binding [*changing* doc *change-thread* (Thread/currentThread)]
           (try
             (let [value (f tx)]
               (with-open [arena (Arena/ofConfined)]
                 (ffi/discard!
                   (Bindings/AMcommit (.-pointer doc) (ffi/span arena message)
                     (if (some? time)
                       (doto (SegmentAllocator/.allocate arena ValueLayout/JAVA_LONG)
                         (MemorySegment/.set ValueLayout/JAVA_LONG 0 (long time)))
                       ffi/null))))
               (reset! status :committed)
               value)
             (catch Throwable t
               (Bindings/AMrollback (.-pointer doc))
               (reset! status :rolled-back)
               (throw t))
             (finally (reset! (.-active doc) nil)))))))))


(defmacro with-change
  "Evaluate body in a change. Binding is [tx doc] or [tx doc options]."
  [[tx doc options] & body]
  `(change! ~doc ~(or options {}) (fn [~tx] ~@body)))


(defn- mutate
  [tx f]
  (when-not (instance? Change tx) (fail "Writes require an active change handle" {}))
  (on-doc tx f))


(defn- read-value
  [^Document doc ^Arena arena pins ^MemorySegment item]
  (case (Bindings/AMitemValType item)
    1 missing
    4096 nil
    4 (let [out (SegmentAllocator/.allocate arena ValueLayout/JAVA_BOOLEAN)]
        (Bindings/AMitemToBool item out)
        (MemorySegment/.get out ValueLayout/JAVA_BOOLEAN 0))
    8 (binary (ffi/item-bytes arena item Bindings/AMitemToBytes))
    64 (counter (ffi/item-long arena item Bindings/AMitemToCounter))
    512 (let [out (SegmentAllocator/.allocate arena ValueLayout/JAVA_DOUBLE)]
          (Bindings/AMitemToF64 item out)
          (MemorySegment/.get out ValueLayout/JAVA_DOUBLE 0))
    1024 (ffi/item-long arena item Bindings/AMitemToInt)
    16384 (ffi/item-string arena item)
    262144 (Instant/ofEpochMilli (ffi/item-long arena item Bindings/AMitemToTimestamp))
    524288 (uint (bigint (Long/toUnsignedString (ffi/item-long arena item Bindings/AMitemToUint))))
    8192 (let [ptr (FFM/retainObject item)]
           (vswap! pins conj ptr)
           (let [id (ffi/object-id arena ptr)
                 birth @(.-active doc)]
             (case (Bindings/AMobjObjType (.-pointer doc) ptr)
               1 (ListRef/new doc ptr id birth)
               2 (MapRef/new doc ptr id birth)
               3 (TextRef/new doc ptr id birth))))
    (fail "Unsupported Automerge value type" {:native-type (Bindings/AMitemValType item)})))


(defn- map-key
  [key]
  (when-not (string? key) (fail "Automerge map keys must be strings" {:key key}))
  key)


(defn- index
  [i]
  (when-not (and (integer? i) (<= 0 i Long/MAX_VALUE))
    (fail "Index must be a non-negative signed 64-bit integer" {:index i}))
  (long i))


(defn- live-get
  [object key not-found]
  (on-doc object
    (fn [^Document doc]
      (with-open [arena (Arena/ofConfined)]
        (let [ptr (pointer doc object)
              raw (case (kind-of doc object)
                    :map (Bindings/AMmapGet (.-pointer doc) ptr (ffi/span arena (map-key key)) ffi/null)
                    :list (Bindings/AMlistGet (.-pointer doc) ptr (index key) ffi/null)
                    (fail "Use text to read a text object" {}))]
          (ffi/result raw
            (fn [arena result pins]
              (let [value (read-value doc arena pins (Bindings/AMresultItem result))]
                (if (identical? missing value) not-found value)))))))))


(defn get
  "Read a map key or list element. Live children are references and detached
  children stay detached. Missing keys return not-found (default nil).
  A stored null is always nil. Invalid list positions throw."
  ([object key] (get object key nil))
  ([object key not-found]
   (cond
     (instance? MapValue object) (clojure.core/get (v/payload object) (map-key key) not-found)
     (instance? ListValue object) (nth (v/payload object) (Math/toIntExact (index key)))
     :else (live-get object key not-found))))


(defn- walk-path
  [object path not-found]
  (loop [object object path (seq path)]
    (if-not path
      object
      (let [v (get object (first path) missing)]
        (cond
          (identical? v missing) not-found
          (nil? (next path)) v
          (or (object? v) (v/composite-kind v)) (recur v (next path))
          :else not-found)))))


(defn get-in
  "Follow a path from a document, change, live reference or detached value.
  Hold a single document lock for the entire live read."
  ([object path] (get-in object path nil))
  ([object path not-found]
   (if (v/composite-kind object)
     (walk-path object path not-found)
     (on-doc object
       (fn [doc]
         (pointer doc object)
         (walk-path (if (object? object) object (root object)) path not-found))))))


(defn size
  "Map property count, list length, or text length in UTF-16 units."
  [object]
  (case (v/composite-kind object)
    (:list :map) (count (v/payload object))
    :text (reduce (fn [n span]
                    (let [{:keys [type value]} (span-data span)]
                      (+ n (if (= type :block) 1 (count value)))))
            0 (v/payload object))
    (on-doc object #(Bindings/AMobjSize (.-pointer ^Document %) (pointer % object) ffi/null))))


(defn keys
  "Eager vector of a map's string keys."
  [object]
  (if (instance? MapValue object)
    (vec (clojure.core/keys (v/payload object)))
    (on-doc object
      (fn [^Document doc]
        (when-not (= :map (kind-of doc object)) (fail "keys requires a map" {}))
        (ffi/result (Bindings/AMkeys (.-pointer doc) (pointer doc object) ffi/null)
          (fn [arena result _] (ffi/items arena result #(ffi/item-string arena %))))))))


(defn- live-text
  "Copy a collaborative text object's current content into a JVM string."
  [object]
  (on-doc object
    (fn [^Document doc]
      (when-not (= :text (kind-of doc object)) (fail "text requires a text object" {}))
      (ffi/result (Bindings/AMtext (.-pointer doc) (pointer doc object) ffi/null)
        (fn [arena result _] (ffi/item-string arena (Bindings/AMresultItem result)))))))


(defn text
  "Copy the string content of a TextRef or TextValue. Blocks occupy U+FFFC."
  [object]
  (if (instance? TextValue object) (v/text-string object) (live-text object)))


(defn get-all
  "Return all concurrent values as [{:id operation-id :value value} ...].
  Includes the ordinary winning value. Missing entries return []."
  [object key]
  (on-doc object
    (fn [^Document doc]
      (with-open [arena (Arena/ofConfined)]
        (let [ptr (pointer doc object)
              raw (case (kind-of doc object)
                    :map (Bindings/AMmapGetAll (.-pointer doc) ptr (ffi/span arena (map-key key)) ffi/null)
                    :list (Bindings/AMlistGetAll (.-pointer doc) ptr (index key) ffi/null)
                    (fail "get-all requires a map or list" {}))]
          (ffi/result raw
            (fn [arena result pins]
              (into [] (remove nil?)
                (ffi/items arena result
                  (fn [item]
                    (let [v (read-value doc arena pins item)]
                      (when-not (identical? v missing)
                        {:id (ffi/object-id arena (Bindings/AMitemObjId item)) :value v}))))))))))))


(defn conflicts
  "Return concurrent values when more than one exists, otherwise []."
  [object key]
  (let [all (get-all object key)] (if (< 1 (count all)) all [])))


(defn- live-entries
  "Eager vector of [key value] pairs for a map or [index value] for a list.
  Uses one native range query. Nested objects remain handles."
  [object]
  (on-doc object
    (fn [^Document doc]
      (with-open [arena (Arena/ofConfined)]
        (let [ptr (pointer doc object)
              kind (kind-of doc object)
              raw (case kind
                    :map (Bindings/AMmapRange (.-pointer doc) ptr (ffi/span arena nil) (ffi/span arena nil) ffi/null)
                    :list (Bindings/AMlistRange (.-pointer doc) ptr 0 Long/MAX_VALUE ffi/null)
                    (fail "entries requires a map or list" {}))]
          (ffi/result raw
            (fn [arena result pins]
              (ffi/items arena result
                (fn [item]
                  [(if (= kind :map)
                     (String/new ^bytes (ffi/item-bytes arena item Bindings/AMitemKey) java.nio.charset.StandardCharsets/UTF_8)
                     (ffi/item-long arena item Bindings/AMitemPos))
                   (read-value doc arena pins item)])))))))))


(defn entries
  "Eager pairs for a live or detached map/list. Live children remain references."
  [object]
  (cond
    (instance? MapValue object) (vec (v/payload object))
    (instance? ListValue object) (mapv vector (range) (v/payload object))
    :else (live-entries object)))


(declare hydrate)


(defn- structured-result
  [raw]
  (ffi/result raw
    (fn [arena result _]
      (edn/read-string
        {:readers {'rattrapante/counter counter
                   'rattrapante/uint uint
                   'rattrapante/timestamp Instant/ofEpochMilli
                   'rattrapante/bytes (comp binary ffi/unhex)
                   'rattrapante/unknown (fn [[code data]] (v/->UnknownScalar {:type-code code :bytes (binary (ffi/unhex data))}))}}
        (ffi/item-string arena (Bindings/AMresultItem result))))))


(defn resolve-object
  "Resolve a serialized object ID in this replica. This preserves identity even
  after an object moves or becomes unreachable from root. Unknown IDs fail."
  [context id]
  (when (object? context) (fail "resolve-object requires a document or active change" {}))
  (on-doc context
    (fn [^Document doc]
      (if (= "_root" id)
        (root doc)
        (with-open [arena (Arena/ofConfined)]
          (ffi/result (Bindings/AMrResolveObject (.-pointer doc) (ffi/span arena (map-key id)))
            (fn [arena result pins] (read-value doc arena pins (Bindings/AMresultItem result)))))))))


(defn- text-boundary!
  [^Document doc object i]
  (ffi/discard! (Bindings/AMrTextBoundary (.-pointer doc) (pointer doc object) (long i))))


(defn- map-put
  [^MemorySegment doc ^MemorySegment obj ^MemorySegment key arena value]
  (let [[tag v] (v/scalar value)]
    (case tag
      :null (Bindings/AMmapPutNull doc obj key)
      :bool (Bindings/AMmapPutBool doc obj key (boolean v))
      :string (Bindings/AMmapPutStr doc obj key (ffi/span arena v))
      :bytes (Bindings/AMmapPutBytes doc obj key (ffi/span arena v))
      :int (Bindings/AMmapPutInt doc obj key (long v))
      :double (Bindings/AMmapPutF64 doc obj key (double v))
      :counter (Bindings/AMmapPutCounter doc obj key (long v))
      :uint (Bindings/AMmapPutUint doc obj key (long v))
      :timestamp (Bindings/AMmapPutTimestamp doc obj key (long v)))))


(defn- list-put
  [^MemorySegment doc ^MemorySegment obj pos insert? arena value]
  (let [[tag v] (v/scalar value)
        pos (long pos)
        insert? (boolean insert?)]
    (case tag
      :null (Bindings/AMlistPutNull doc obj pos insert?)
      :bool (Bindings/AMlistPutBool doc obj pos insert? (boolean v))
      :string (Bindings/AMlistPutStr doc obj pos insert? (ffi/span arena v))
      :bytes (Bindings/AMlistPutBytes doc obj pos insert? (ffi/span arena v))
      :int (Bindings/AMlistPutInt doc obj pos insert? (long v))
      :double (Bindings/AMlistPutF64 doc obj pos insert? (double v))
      :counter (Bindings/AMlistPutCounter doc obj pos insert? (long v))
      :uint (Bindings/AMlistPutUint doc obj pos insert? (long v))
      :timestamp (Bindings/AMlistPutTimestamp doc obj pos insert? (long v)))))


(defn- list-index
  [doc obj key insert?]
  (pointer doc obj)
  (let [i (index key)
        n (size obj)]
    (when-not (if insert? (<= i n) (< i n))
      (fail "List index is out of bounds" {:index i :size n :insert? insert?}))
    i))


(defn- apply-spans!
  [^Document doc object data]
  (with-open [arena (Arena/ofConfined)]
    (ffi/discard! (Bindings/AMrUpdateSpans (.-pointer doc) (pointer doc object) (ffi/span arena data)))))


(defn- fill-texts!
  [doc object texts]
  (doseq [[path data] texts]
    (apply-spans! doc (get-in object path) data)))


(defn- initialize!
  [^Document doc value opts]
  (when-not (instance? MapValue value) (fail "create requires a MapValue" {}))
  (let [[data texts] (input/tree value true opts)]
    (with-change [tx doc]
      (with-open [arena (Arena/ofConfined)]
        (ffi/discard! (Bindings/AMrInitRoot (.-pointer doc) (ffi/span arena data))))
      (fill-texts! doc tx texts)))
  doc)


(defn- write!
  [tx object key value insert? opts]
  (mutate tx
    (fn [^Document doc]
      (let [kind (kind-of doc object)
            ptr (pointer doc object)]
        (when (and insert? (not= kind :list))
          (fail "insert! requires a list" {}))
        (when (= kind :text) (fail "Use splice-text! to edit text" {}))
        (with-open [arena (Arena/ofConfined)]
          (let [map-key? (= :map kind)
                index (if map-key? 0 (list-index doc object key insert?))
                k (when map-key? (ffi/span arena (map-key key)))]
            (if (v/composite-kind value)
              (let [[data texts] (input/tree value true opts)
                    raw (Bindings/AMrPutValue (.-pointer doc) ptr (or k (ffi/span arena nil))
                          index insert? (ffi/span arena data))
                    created (ffi/result raw
                              (fn [arena result pins]
                                (read-value doc arena pins (Bindings/AMresultItem result))))]
                (fill-texts! doc created texts)
                created)
              (do
                (when-not (= {} opts) (fail "Expansion options require a composite value" {}))
                (ffi/discard!
                  (if map-key?
                    (map-put (.-pointer doc) ptr k arena value)
                    (list-put (.-pointer doc) ptr index insert? arena value)))))))))))


(defn put!
  "Assign a scalar or detached value to a key or existing list element.
  Omitting the target selects the root map. Composite writes create new
  identities and return the new reference. Supply :default-expand (default
  :after) and :per-mark-expand to control marks throughout the new subtree."
  ([tx key value] (put! tx tx key value {}))
  ([tx object-or-key key-or-value value-or-opts]
   (if (string? object-or-key)
     (do
       (when-not (map? value-or-opts)
         (fail "Expected (put! tx key value opts) with an options map or (put! tx object key value) with a live target." {}))
       (put! tx tx object-or-key key-or-value value-or-opts))
     (put! tx object-or-key key-or-value value-or-opts {})))
  ([tx object key value opts] (write! tx object key value false opts)))


(defn insert!
  "Insert a scalar or detached value at a list index. Returns a reference
  for a newly created composite value. The list size is its append index.
  Composite values take the same expansion options as put!."
  ([tx object i value] (insert! tx object i value {}))
  ([tx object i value opts] (write! tx object i value true opts)))


(defn delete!
  "Delete a map property or list element. Does not delete the root object."
  ([tx key] (delete! tx tx key))
  ([tx object key]
   (mutate tx
     (fn [^Document doc]
       (with-open [arena (Arena/ofConfined)]
         (let [ptr (pointer doc object)]
           (ffi/discard!
             (case (kind-of doc object)
               :map (Bindings/AMmapDelete (.-pointer doc) ptr (ffi/span arena (map-key key)))
               :list (Bindings/AMlistDelete (.-pointer doc) ptr (list-index doc object key false))
               (fail "Use splice-text! to delete text" {})))))))
   nil))


(defn increment!
  "Add a signed integer delta to a counter in a map or list."
  ([tx key delta] (increment! tx tx key delta))
  ([tx object key delta]
   (when-not (integer? delta) (fail "Counter delta must be an integer" {:delta delta}))
   (mutate tx
     (fn [^Document doc]
       (with-open [arena (Arena/ofConfined)]
         (let [ptr (pointer doc object)]
           (ffi/discard!
             (case (kind-of doc object)
               :map (Bindings/AMmapIncrement (.-pointer doc) ptr (ffi/span arena (map-key key)) (long delta))
               :list (Bindings/AMlistIncrement (.-pointer doc) ptr (list-index doc object key false) (long delta))
               (fail "increment! requires a map or list" {})))))))
   nil))


(defn splice-text!
  "Replace delete-count UTF-16 units at index with a string. Positions must fall
  on Unicode scalar boundaries; use cursors for positions that survive edits."
  [tx object index-value delete-count value]
  (when-not (string? value) (fail "Text insertion requires a string" {}))
  (mutate tx
    (fn [^Document doc]
      (when-not (= :text (kind-of doc object)) (fail "splice-text! requires text" {}))
      (let [pos (index index-value) del (index delete-count) n (size object)]
        (when-not (<= (+ (bigint pos) del) n)
          (fail "Text splice is out of bounds" {:index pos :delete-count del :size n}))
        (text-boundary! doc object pos)
        (text-boundary! doc object (+ pos del))
        (with-open [arena (Arena/ofConfined)]
          (ffi/discard!
            (Bindings/AMspliceText (.-pointer doc) (pointer doc object) pos del (ffi/span arena value)))))))
  nil)


(defn cursor
  "Return a serializable, stable position token for a list or text object.
  Position is :start, :end, or an existing element index (UTF-16 for text).
  Options: :move :before/:after (default :after) when that element is deleted."
  ([object position] (cursor object position {}))
  ([object position {:keys [move] :or {move :after}}]
   (on-doc object
     (fn [^Document doc]
       (let [kind (kind-of doc object)
             endpoint (case position :start -1 :end 1 0)
             i (if (zero? endpoint) (list-index doc object position false) 0)]
         (when-not (#{:list :text} kind) (fail "cursor requires a sequence" {}))
         (when-not (#{:before :after} move) (fail "Cursor movement must be :before or :after" {:move move}))
         (when (and (= :text kind) (zero? endpoint)) (text-boundary! doc object i))
         (ffi/result (Bindings/AMrCursor (.-pointer doc) (pointer doc object) i endpoint (= move :before))
           (fn [arena result _]
             (ffi/string-value
               (Bindings/AMcursorStr (ffi/alloc arena)
                 (ffi/item-pointer arena (Bindings/AMresultItem result) Bindings/AMitemToCursor))))))))))


(defn- scalar-item
  [arena value]
  (let [[tag v] (v/scalar value)]
    (case tag
      :null (Bindings/AMitemFromNull)
      :bool (Bindings/AMitemFromBool (boolean v))
      :string (Bindings/AMitemFromStr (ffi/span arena v))
      :bytes (Bindings/AMitemFromBytes (ffi/buffer arena v) (alength ^bytes v))
      :int (Bindings/AMitemFromInt (long v))
      :double (Bindings/AMitemFromF64 (double v))
      :counter (Bindings/AMitemFromCounter (long v))
      :uint (Bindings/AMitemFromUint (long v))
      :timestamp (Bindings/AMitemFromTimestamp (long v)))))


(defn- mark-range
  [doc object start end]
  (when-not (= :text (kind-of doc object)) (fail "Marks require a text object" {}))
  (let [start (index start) end (index end)]
    (when-not (<= start end (bigint (size object)))
      (fail "Mark range must satisfy 0 <= start <= end <= text size" {:start start :end end}))
    (text-boundary! doc object start)
    (text-boundary! doc object end)
    [start end]))


(defn mark!
  "Set a named scalar mark on [start,end) in a text object. Indices use UTF-16.
  Expansion controls adjacent insertions: :none (default), :before, :after, :both.
  Empty ranges are allowed, including empty text."
  ([tx object start end name value] (mark! tx object start end name value :none))
  ([tx object start end name value expand]
   (mutate tx
     (fn [^Document doc]
       (let [[start end] (mark-range doc object start end)]
         (with-open [arena (Arena/ofConfined)]
           (ffi/result (scalar-item arena value)
             (fn [_ result _]
               (ffi/discard!
                 (Bindings/AMmarkCreate (.-pointer doc) (pointer doc object) start end
                   (input/expansion expand) (ffi/span arena (map-key name)) (Bindings/AMresultItem result)))))))))
   nil))


(defn unmark!
  "Remove a named mark from [start,end). Expansion defaults to :none."
  ([tx object start end name] (unmark! tx object start end name :none))
  ([tx object start end name expand]
   (mutate tx
     (fn [^Document doc]
       (let [[start end] (mark-range doc object start end)]
         (with-open [arena (Arena/ofConfined)]
           (ffi/discard!
             (Bindings/AMmarkClear (.-pointer doc) (pointer doc object) start end
               (input/expansion expand) (ffi/span arena (map-key name))))))))
   nil))


(defn marks
  "Return a vector of maps with :start, :end, :name and :value. Ranges are
  half-open UTF-16 offsets. Each value retains its Automerge scalar type."
  [object]
  (on-doc object
    (fn [^Document doc]
      (when-not (= :text (kind-of doc object)) (fail "marks requires text" {}))
      (ffi/result (Bindings/AMmarks (.-pointer doc) (pointer doc object) ffi/null)
        (fn [arena result _]
          (ffi/items arena result
            (fn [item]
              (let [mark (ffi/item-pointer arena item Bindings/AMitemToMark)]
                {:start (Bindings/AMmarkStart mark)
                 :end (Bindings/AMmarkEnd mark)
                 :name (ffi/string-value (Bindings/AMmarkName (ffi/alloc arena) mark))
                 :value (ffi/result (Bindings/AMmarkValue mark)
                          (fn [arena result pins]
                            (read-value doc arena pins (Bindings/AMresultItem result))))}))))))))


(defn cursor-position
  "Resolve a cursor token against the current object state."
  [object token]
  (on-doc object
    (fn [^Document doc]
      (when-not (#{:list :text} (kind-of doc object)) (fail "cursor-position requires a sequence" {}))
      (with-open [arena (Arena/ofConfined)]
        (ffi/result (Bindings/AMcursorFromStr (ffi/span arena token))
          (fn [arena result _]
            (ffi/result
              (Bindings/AMgetCursorPosition (.-pointer doc) (pointer doc object)
                (ffi/item-pointer arena (Bindings/AMresultItem result) Bindings/AMitemToCursor) ffi/null)
              (fn [arena result _]
                (ffi/item-long arena (Bindings/AMresultItem result) Bindings/AMitemToUint)))))))))


(defn changes-since
  "Return encoded changes missing from a set of heads. [] requests all changes."
  [doc have-heads]
  (document-op doc
    (fn [^Document doc]
      (ffi/with-heads have-heads
        (fn [native-heads]
          (ffi/result (Bindings/AMgetChanges (.-pointer doc) native-heads)
            (fn [arena result _]
              (ffi/items arena result
                #(ffi/bytes
                   (Bindings/AMchangeRawBytes (ffi/alloc arena)
                     (ffi/item-pointer arena % Bindings/AMitemToChange)))))))))))


(defn change-input-error?
  "True for a known malformed change or conflicting actor history reported by
  change-info or apply-changes!. Inspect :phase and :reason in ex-data.
  Unknown native failures and caller errors return false."
  [error]
  (ffi/change-input-error? error))


(defn apply-changes!
  "Decode and validate the complete batch, then apply it in place. Duplicate
  delivery is harmless; missing dependencies remain queued until received.
  Decode errors leave doc unchanged. Native application errors may change its
  internal state. Discard and reload that working replica before retrying.
  change-input-error? recognizes bad changes, including actor conflicts.
  Does not clone the document or roll back imported changes. Returns doc."
  [doc changes]
  (document-op doc
    (fn [^Document doc]
      (when (seq changes)
        (ffi/apply-changes! (.-pointer doc) changes))))
  doc)


(defn sync-state
  "Create GC-managed sync state for one document/peer connection. Keep a separate
  state for each peer. Optionally restore bytes from encode-sync-state."
  ([doc]
   (document-op doc
     #(SyncState/new % (ffi/owning-pointer (Bindings/AMsyncStateInit) 131072))))
  ([doc ^bytes data]
   (document-op doc
     (fn [doc]
       (with-open [arena (Arena/ofConfined)]
         (SyncState/new doc
           (ffi/owning-pointer (Bindings/AMsyncStateDecode (ffi/buffer arena data) (alength data)) 131072)))))))


(defn encode-sync-state
  "Encode a peer's sync state for persistence."
  [^SyncState state]
  (document-op (.-document state)
    (fn [_] (ffi/result-bytes (Bindings/AMsyncStateEncode (.-pointer state))))))


(defn generate-sync-message!
  "Generate the next message and advance peer state. Returns bytes, or nil if
  there is nothing to send. Deliver messages reliably and in order per peer."
  [^SyncState state]
  (document-op (.-document state)
    (fn [^Document doc]
      (ffi/result (Bindings/AMgenerateSyncMessage (.-pointer doc) (.-pointer state))
        (fn [arena result _]
          (let [item (Bindings/AMresultItem result)]
            (when-not (= 1 (Bindings/AMitemValType item))
              (ffi/result-bytes
                (Bindings/AMsyncMessageEncode (ffi/item-pointer arena item Bindings/AMitemToSyncMessage))))))))))


(defn receive-sync-message!
  "Apply an incoming peer message and update its state. Returns the document."
  [^SyncState state ^bytes message]
  (let [doc (.-document state)]
    (document-op doc
      (fn [^Document doc]
        (with-open [arena (Arena/ofConfined)]
          (ffi/result (Bindings/AMsyncMessageDecode (ffi/buffer arena message) (alength message))
            (fn [arena result _]
              (ffi/discard!
                (Bindings/AMreceiveSyncMessage (.-pointer doc) (.-pointer state)
                  (ffi/item-pointer arena (Bindings/AMresultItem result) Bindings/AMitemToSyncMessage))))))))
    doc))


(defn- result-hashes
  [raw]
  (ffi/result raw
    (fn [arena result _]
      (ffi/items arena result
        #(ffi/hex-string (ffi/item-bytes arena % Bindings/AMitemToChangeHash))))))


(defn- optional-bytes
  [raw]
  (ffi/result raw
    (fn [arena result _]
      (let [item (Bindings/AMresultItem result)]
        (when-not (= 1 (Bindings/AMitemValType item))
          (ffi/item-bytes arena item Bindings/AMitemToBytes))))))


(defn author
  "Return this replica's author identifier as copied bytes, or nil. Author IDs
  provide application attribution; actor IDs identify sequential execution."
  [doc]
  (on-doc doc #(optional-bytes (Bindings/AMrAuthor (.-pointer ^Document %)))))


(defn author-for-actor
  "Look up a hexadecimal actor ID from actor-id or change-info in this document.
  Return copied author bytes, or nil for an unknown or anonymous actor.
  The assignment becomes available with the actor's first committed change.
  Masking an author does not hide their attribution."
  [doc actor-id]
  (when-not (string? actor-id) (fail "Expected a hexadecimal actor ID" {}))
  (let [actor (try
                (ffi/unhex actor-id)
                (catch IllegalArgumentException _
                  (fail "Expected a hexadecimal actor ID" {:actor actor-id})))]
    (on-doc doc
      (fn [^Document doc]
        (with-open [arena (Arena/ofConfined)]
          (optional-bytes (Bindings/AMrAuthorForActor (.-pointer doc) (ffi/span arena actor))))))))


(defn- with-author
  [doc author f]
  (when-not (bytes? author) (fail "Expected author bytes" {}))
  (document-op doc
    (fn [^Document doc]
      (with-open [arena (Arena/ofConfined)]
        (f (.-pointer doc) (ffi/span arena author))))))


(defn mask-author!
  "Hide this author's changes after the given heads locally. [] hides all.
  Boundary heads may arrive later. Hidden changes still save and sync. Returns doc."
  [doc author heads]
  (when-not (or (sequential? heads) (set? heads)) (fail "Expected boundary heads" {}))
  (with-author doc author
    (fn [ptr id]
      (ffi/with-heads heads #(ffi/discard! (Bindings/AMrMaskAuthor ptr id %)))))
  doc)


(defn reveal-author!
  "Remove the local visibility limit for this author. Returns doc."
  [doc author]
  (with-author doc author #(ffi/discard! (Bindings/AMrRevealAuthor %1 %2)))
  doc)


(defn author-masked?
  "True if the given author bytes have a local visibility limit."
  [doc author]
  (with-author doc author Bindings/AMrIsAuthorMasked))


(defn- read-point
  [doc at read-native]
  (document-op doc
    (fn [^Document doc]
      (with-open [arena (Arena/ofConfined)]
        (structured-result (read-native (.-pointer doc) (ffi/span arena at)))))))


(defn view-point
  "Atomically capture {:heads [...] :write-frontier {author-hex [heads ...]}}.
  A pending boundary can resolve later. Use capture-observation for citations."
  [doc]
  (read-point doc nil Bindings/AMrViewPoint))


(defn view-at
  "Resolve heads or a view point against this document. Omitted :write-frontier
  uses current masks. An explicit frontier, including {}, stays fixed. A
  boundary outside the selected history can be missing in a historical fork."
  [doc at]
  (read-point doc (input/view-point at) Bindings/AMrViewPoint))


(defn- observation
  [doc at]
  (let [point (read-point doc at Bindings/AMrCaptureObservation)]
    (when (:reason point)
      (throw (ex-info "Cannot replay a view with a mask boundary outside its history"
               (assoc point :type :rattrapante/unreplayable-observation))))
    point))


(defn capture-observation
  "Capture a replayable view point under the document lock. Pass heads or a
  view point to select history, or omit at for the current view. Every mask
  boundary must be reachable from the selected heads. Otherwise throws with
  :reason :pending-boundary or :boundary-outside-history, :boundary and :heads.
  Store the returned map and read (fork doc point) to reproduce the observation."
  ([doc] (observation doc nil))
  ([doc at] (observation doc (input/view-point at))))


(defn change-info
  "Decode an encoded change into copied metadata. :time is epoch seconds;
  :actor, :hash and :deps are hexadecimal. :author is the assignment carried
  by this change. Later changes by the same actor can omit it. Use
  author-for-actor with :actor to resolve attribution from document history."
  [data]
  (with-open [arena (Arena/ofConfined)]
    (ffi/result (ffi/change-result arena data)
      (fn [arena result _]
        (let [change (ffi/item-pointer arena (Bindings/AMresultItem result) Bindings/AMitemToChange)
              message (Bindings/AMchangeMessage (ffi/alloc arena) change)]
          {:hash (ffi/hex-string (ffi/bytes (Bindings/AMchangeHash (ffi/alloc arena) change)))
           :author (optional-bytes (Bindings/AMrChangeAuthor change))
           :actor (ffi/result (Bindings/AMchangeActorId change)
                    (fn [arena result _]
                      (ffi/string-value
                        (Bindings/AMactorIdStr (ffi/alloc arena)
                          (ffi/item-pointer arena (Bindings/AMresultItem result) Bindings/AMitemToActorId)))))
           :seq (bigint (Long/toUnsignedString (Bindings/AMchangeSeq change)))
           :start-op (bigint (Long/toUnsignedString (Bindings/AMchangeStartOp change)))
           :max-op (bigint (Long/toUnsignedString (Bindings/AMchangeMaxOp change)))
           :time (Bindings/AMchangeTime change)
           :message (when-not (zero? (MemorySegment/.address (MemorySegment/.get message ValueLayout/ADDRESS 0)))
                      (ffi/string-value message))
           :deps (result-hashes (Bindings/AMchangeDeps change))
           :extra-bytes (ffi/bytes (Bindings/AMchangeExtraBytes (ffi/alloc arena) change))})))))


(defn change-by-hash
  "Return a copied encoded change by hash, or nil when unknown."
  [doc hash]
  (document-op doc
    (fn [^Document doc]
      (with-open [arena (Arena/ofConfined)]
        (let [data (ffi/hash-bytes hash)]
          (ffi/result (Bindings/AMgetChangeByHash (.-pointer doc) (ffi/buffer arena data) (alength data))
            (fn [arena result _]
              (let [item (Bindings/AMresultItem result)]
                (when-not (= 1 (Bindings/AMitemValType item))
                  (ffi/bytes (Bindings/AMchangeRawBytes (ffi/alloc arena)
                               (ffi/item-pointer arena item Bindings/AMitemToChange))))))))))))


(defn missing-deps
  "Hashes needed by queued changes or by the optional advertised remote heads."
  ([doc] (missing-deps doc []))
  ([doc remote-heads]
   (document-op doc
     (fn [^Document doc]
       (ffi/with-heads remote-heads
         #(result-hashes (Bindings/AMgetMissingDeps (.-pointer doc) %)))))))


(defn capture-delta
  "Atomically capture {:from heads :heads heads :changes [bytes ...]} since
  acknowledged-heads. Does not advance a cursor. Retain this batch until delivery
  is acknowledged, then use its :heads as the next checkpoint. Unknown heads fail.
  Causally incomplete input fails with :missing-deps rather than silently omitting
  queued changes. Retain incoming bytes or a full save until dependencies arrive."
  [doc acknowledged-heads]
  (document-op doc
    (fn [_]
      (let [from (vec acknowledged-heads)]
        (let [missing (missing-deps doc)]
          (when (seq missing)
            (fail "Cannot checkpoint changes with missing dependencies" {:missing-deps missing})))
        (doseq [hash from]
          (when-not (change-by-hash doc hash)
            (fail "Unknown checkpoint head" {:hash hash})))
        {:from from :heads (heads doc) :changes (changes-since doc from)}))))


(defn- diff-points
  [doc before after]
  (document-op doc
    (fn [^Document doc]
      (with-open [arena (Arena/ofConfined)]
        (structured-result (Bindings/AMrDiff (.-pointer doc)
                             (ffi/span arena before) (ffi/span arena after)))))))


(defn diff
  "Copy native patches between heads or view points. Bare heads use current
  visibility, [] denotes empty history. Omit after to compare to the current
  view under the same lock. Object references in patches are ID maps.
  Patches describe visible edits. Use capture-delta to replicate history."
  ([doc before] (diff-points doc (input/view-point before) nil))
  ([doc before after] (diff-points doc (input/view-point before) (input/view-point after))))


(defn block-at
  "Return the block map at an exact text index, or nil for a text character.
  Use span-index to enumerate markers. The index must identify an existing element."
  [object i]
  (on-doc object
    (fn [^Document doc]
      (when-not (= :text (kind-of doc object)) (fail "block-at requires text" {}))
      (let [i (list-index doc object i false)]
        (text-boundary! doc object i)
        (ffi/result (Bindings/AMrBlock (.-pointer doc) (pointer doc object) i)
          (fn [arena result pins]
            (let [value (read-value doc arena pins (Bindings/AMresultItem result))]
              (when-not (identical? missing value) value))))))))


(defn span-index
  "Read a TextRef under one lock. Every entry has :type and a UTF-16 :index.
  Text has :value and :marks. Blocks have :object-id and, with
  {:include-block-values? true}, a detached MapValue under :value.
  Positions describe this read only. Use spans for writable content."
  ([object] (span-index object {}))
  ([object opts]
   (when-not (and (map? opts) (every? #{:include-block-values?} (clojure.core/keys opts))
               (boolean? (:include-block-values? opts false)))
     (fail "Expected an optional boolean :include-block-values?" {}))
   (on-doc object
     (fn [^Document doc]
       (when-not (= :text (kind-of doc object)) (fail "span-index requires text" {}))
       (let [entries (structured-result (Bindings/AMrSpans (.-pointer doc) (pointer doc object)))]
         (if (:include-block-values? opts)
           (mapv (fn [{:keys [type index] :as entry}]
                   (if (= :block type)
                     (assoc entry :value (hydrate (block-at object index)))
                     entry))
             entries)
           entries))))))


(defn- create-block!
  [tx object i replace? value opts]
  (mutate tx
    (fn [^Document doc]
      (when-not (= :text (kind-of doc object)) (fail "Block operations require text" {}))
      (when-not (or (identical? missing value) (instance? MapValue value))
        (fail "A block requires a MapValue" {}))
      (let [i (list-index doc object i (not replace?))
            [data texts] (when-not (identical? missing value) (input/tree value true opts))]
        (text-boundary! doc object i)
        (when (and replace? (not (block-at object i))) (fail "No block marker at index" {:index i}))
        (with-open [arena (Arena/ofConfined)]
          (let [raw (Bindings/AMrCreateBlock (.-pointer doc) (pointer doc object) i replace? (ffi/span arena data))
                marker (ffi/result raw
                         (fn [arena result pins] (read-value doc arena pins (Bindings/AMresultItem result))))]
            (fill-texts! doc marker texts)
            marker))))))


(defn split-block!
  "Insert a fresh marker at a text boundary and return its MapRef. It occupies
  one UTF-16 unit. Optionally supply a MapValue and expansion options as for put!.
  Existing markers keep their identities."
  ([tx object i] (create-block! tx object i false missing {}))
  ([tx object i value] (split-block! tx object i value {}))
  ([tx object i value opts] (create-block! tx object i false value opts)))


(defn join-block!
  "Remove the block marker at an exact text index, preserving surrounding text."
  [tx object i]
  (mutate tx
    (fn [^Document doc]
      (let [i (index i)]
        (when-not (block-at object i) (fail "No block marker at index" {:index i}))
        (ffi/discard! (Bindings/AMrJoinBlock (.-pointer doc) (pointer doc object) i)))))
  nil)


(defn update-text!
  "Diff the current plain text against value using Automerge's text diff and
  apply the edits. Cost depends on both texts. For rich text use block, mark and
  splice operations; this helper rejects text containing block markers."
  [tx object value]
  (when-not (string? value) (fail "Text update requires a string" {}))
  (mutate tx
    (fn [^Document doc]
      (when-not (= :text (kind-of doc object)) (fail "update-text! requires a text reference" {}))
      (with-open [arena (Arena/ofConfined)]
        (ffi/discard! (Bindings/AMrUpdateText (.-pointer doc) (pointer doc object) (ffi/span arena value))))))
  nil)


(defn replace-block!
  "Replace the marker at an exact text index with a new map and return its
  MapRef. Takes the same optional MapValue and expansion options as split-block!.
  To preserve identity, edit the map returned by block-at."
  ([tx object i] (create-block! tx object i true missing {}))
  ([tx object i value] (replace-block! tx object i value {}))
  ([tx object i value opts] (create-block! tx object i true value opts)))


(defn marks-at
  "Read the name/value map of marks covering a UTF-16 offset. The end of
  the text is allowed. Mark expansion separately governs insertions."
  [object i]
  (on-doc object
    (fn [^Document doc]
      (when-not (= :text (kind-of doc object)) (fail "marks-at requires text" {}))
      (let [i (list-index doc object i true)]
        (text-boundary! doc object i)
        (structured-result (Bindings/AMrMarksAt (.-pointer doc) (pointer doc object) i))))))


(defn spans
  "Copy a TextRef or TextValue into ordered, detached text and block spans.
  Use span-index for live positions and IDs."
  [object]
  (if (instance? TextValue object)
    (v/payload object)
    (mapv #(v/->Span (dissoc % :index :object-id))
      (span-index object {:include-block-values? true}))))


(defn hydrate
  "Copy a live subtree under one lock, retaining visible types, marks and blocks.
  The result contains no references, history or hidden conflict values."
  [object]
  (on-doc object
    (fn [doc]
      (let [copy (fn [x] (if (object? x) (hydrate x) x))]
        (case (kind-of doc object)
          :text (text-value (spans object))
          :map (v/->MapValue (into {} (map (fn [[k x]] [k (copy x)])) (entries object)))
          :list (v/->ListValue (mapv (comp copy second) (entries object))))))))


(defn update-spans!
  "Reconcile complete visible content from a vector of typed spans. The native
  diff matches block values and text, with no identity guarantee. Even unchanged
  block counts and attributes can leave a paragraph under a different marker.
  For stable IDs use split-block!, join-block!, splice-text! and edits to block-at.
  Omitted marks and attributes are removed. :default-expand (default :after)
  and :per-mark-expand control newly created marks."
  ([tx object desired] (update-spans! tx object desired {}))
  ([tx object desired opts]
   (mutate tx
     (fn [doc]
       (when-not (= :text (kind-of doc object)) (fail "update-spans! requires text" {}))
       (let [desired (v/normalize-spans desired)
             data (input/spans desired opts)
             current (v/normalize-spans (spans object))]
         (when-not (= current desired)
           (when (some #(v/rich? (:value (span-data %))) current)
             (fail "Cannot reconcile block attributes containing rich text" {}))
           (apply-spans! doc object data)))))
   nil))


(defn update-object!
  "Reconcile an entire detached value of the target's kind in place. Omitted
  map keys are deleted. Lists reconcile by position. Rich text on either side
  requires targeted edits or update-spans! on that text reference."
  [tx object value]
  (mutate tx
    (fn [^Document doc]
      (when-not (= (kind-of doc object) (v/composite-kind value))
        (fail "Reconciliation requires a detached value of the target's kind" {}))
      (let [[data] (input/tree value false)]
        (when (v/rich? (hydrate object))
          (fail "Cannot reconcile an object containing rich text" {}))
        (with-open [arena (Arena/ofConfined)]
          (ffi/discard! (Bindings/AMrUpdateObject (.-pointer doc) (pointer doc object) (ffi/span arena data)))))))
  nil)
