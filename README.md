# Rattrapante

An explicit Clojure interface to Automerge. JVM first, JDK 25+.

A live document is a mutable replica. Its map, list and text references have
identity and an owning document. Use `hydrate` for detached Automerge values
and `co.multiply.rattrapante.interop` for explicit Clojure conversions.

**Development snapshot.** This checkout upgrades to Automerge 3.6.0.
See [Authors and view points](#authors-and-view-points) for the replacement
for `set-author!` and [Migration from 0.1.1](#migration-from-011) for older code.

```clojure
;; Local snapshot coordinate for bb install
co.multiply/rattrapante {:mvn/version "0.3.0-SNAPSHOT"}
```

## Build and use locally

Prerequisites: JDK 25+, Clojure CLI, Babashka, Rustup, a C compiler (`cc`), Git, curl
and tar. `bb bindings` regenerates the checked-in Java bindings using Babashka;
Node/npm are needed only for the optional JavaScript interoperability check.

```sh
rustup toolchain install 1.90.0 --profile minimal
bb native
bb java
bb test
bb build
```

`JAVA_HOME` must select JDK 25 or newer. Downstream JVMs must enable native access:

```sh
clojure -J--enable-native-access=ALL-UNNAMED -M
```

The `:dev` and `:test` aliases already set this flag. There are no preview flags.
For a consuming project, use `{:local/root "/path/to/rattrapante"}` after
`bb native` and `bb java`, or point `:local/root` directly at the JAR
produced by `bb build`.

For a Git dependency, pin the checkout with `:git/url` and `:git/sha`, then
run `clojure -X:deps prep` in the consuming project. This builds the host
library and Java support using the same prerequisites as a source checkout.
It requires no Docker image.

The native source is **Automerge JS 3.6.0 / Rust core 0.13.0**, commit
`bc2d09ef52672fc7b1453d249c2995e9345ea381`. See [native.edn](native.edn).
`bb native` verifies the source archive checksum, uses our pinned Cargo lockfile,
builds the official C API as a shared library and checks its ABI layouts.
Upstream now includes indexed UTF-16 mark lookup and the list shortening fix.
The build applies [two local reconciliation fixes](native/reconciliation.patch)
for overlapping marks and multi-scalar grapheme deletion and adds
our Rust bridge to the C API. Regenerate the exact Java bindings with
`bb bindings` after changing its exports. Rebuild any native path override
before using this checkout.
Source and compiler outputs stay under `target/`; generated native resources
are ignored by Git. Meld is not a dependency.

The release JAR supports **macOS ARM64** and **Linux x86-64/ARM64** (glibc 2.34
or newer), and extracts its native binary when loaded. `bb native` builds this
machine's binary; `bb native:linux` builds both Linux binaries in Docker, in
pinned `rust:1.90.0-slim-bookworm` images, with Cargo's registry and target
directories kept in Docker volumes. `bb build` builds all three and refuses to
produce a JAR missing any of them, so releases are built on an Apple silicon Mac
with Docker. The build recipe also recognizes Windows x86-64/ARM64, untested.

## Coding-agent skill

The repository includes a [Rattrapante skill](plugins/rattrapante/skills/rattrapante/SKILL.md)
for agents writing, reviewing or testing code that uses the library. It covers
transaction scope, document-owned handles, collaborative text, persistence,
acknowledged deltas and peer sync.

For Codex, copy `plugins/rattrapante/skills/rattrapante` into your consuming
project's `.agents/skills/` directory; see the [skill documentation](https://developers.openai.com/codex/skills/).
The same `SKILL.md` can be used by other agents that support Agent Skills.

For Claude Code, the repository also provides a
[plugin marketplace](https://code.claude.com/docs/en/plugin-marketplaces):

```text
/plugin marketplace add multiplyco/rattrapante
/plugin install rattrapante@rattrapante
```

## Documents and changes

```clojure
(require '[co.multiply.rattrapante :as r]
         '[co.multiply.rattrapante.interop :as i])

(def doc
  (r/create
    (i/from-clj {"note" {"title" "First note"
                         "body" (r/text-value "Hello 😀")
                         "views" (r/counter 0)}})))

(def note (r/get doc "note"))
(def body (r/get note "body"))

(r/with-change [tx doc {:message "Edit note"}]
  (r/increment! tx note "views" 1)
  (r/splice-text! tx body 5 0 ", world"))

(r/text body)
;=> "Hello, world 😀"

(i/plain-data (r/hydrate doc))
;=> {"note" {"title" "First note" "views" 1 "body" "Hello, world 😀"}}
```

`(r/create)` creates an empty replica. Supplying a detached map initializes the
root in a single change. Pass a document or active change for root operations,
or obtain a bound map reference with `(r/root doc)`. A nested reference carries
its owner. All mutations of local content require an active change.

`change!` takes a document, optional options, and a callback. `with-change` is its
macro form. A successful callback commits one change and returns the callback's
result. An escaping exception rolls back its pending operations. A no-op callback
does not force an empty history entry. Options are `:message` and `:time` (epoch
seconds; timestamps stored as values instead use epoch milliseconds via `Instant`).

The change handle works only synchronously on the invoking thread. Escaped change
handles are rejected. The root always exists and its reference survives rollback.
Other object handles obtained during a failed change are invalidated, so a
rolled-back object ID cannot accidentally address a later object.
An exception caught *inside* the callback does not roll back earlier successful
operations: the callback can continue and commit them.

Access is serialized per document, including reads; different documents can be
used concurrently. Changes cannot nest or access another document. Use `fork`
outside the callback for independent work, then `merge!`. Two-document merges
acquire locks in a fixed order. Calling a future and waiting for it to access the
same locked document is not a supported way to parallelize a change.

## Values and operations

Live references (`map-ref?`, `list-ref?`, `text-ref?`) follow an object as it
moves. `object-id` returns the stable ID. `resolve-object` looks that ID up in
another replica, even after the object becomes unreachable from the root.
Unknown IDs fail. Resolve a fresh reference after a fork or load.

| Operation | Meaning |
| --- | --- |
| `(r/get note "title" :missing)` | Read a property. A stored null stays nil. Invalid list indices throw. |
| `(r/get-in doc ["note" "body"])` | Resolve a path under one lock, with one native lookup per live step. |
| `size`, `keys`, `entries`, `text` | Read just the requested data. Live children remain references. |
| `(r/put! tx "key" value)` | Assign at the root. |
| `(r/put! tx note "key" value)` | Set a property or replace an existing list element. |
| `(r/insert! tx items index value)` | Insert and shift later elements. The list size is its append index. |
| `delete!`, `increment!` | Remove a property or element, or increment a counter. Omit the target for root properties. |
| `(r/update-object! tx note value)` | Reconcile an existing object with complete content of the same kind. |

A composite `put!` or `insert!` creates a **new identity** and returns its live
reference. Scalar writes return nil. For example, `(r/put! tx "tags" (r/list-value))`
creates an empty list. To update an existing list, use operations at specific
indices or reconcile by position. A complete map update deletes omitted keys.
A write can resolve observed conflicts. Use `increment!` for concurrent counters.

### Detached values and Clojure interop

`hydrate` copies visible content under one document lock. Detached values have
structural equality and retain no native handles. Use the same explicit readers
on detached maps, lists and text. To keep history, hidden conflicts and native
mark boundaries, retain a fork or a full save.

| Conversion | Contract |
| --- | --- |
| `(i/from-clj data)` | Recursively convert string-keyed maps and vectors. Invalid inputs report a `:path`. |
| `(i/to-clj value)` | Return persistent collections. Keep collaborative text and typed scalars intact for a round trip. |
| `(i/plain-data value)` | Flatten text to strings, counters and uints to integers, and binary scalars to fresh byte arrays. Discard marks and block contents. Each block contributes U+FFFC. |
| `(i/spans->clj spans)`, `(i/clj->spans data)` | Convert between a vector of typed spans and editable span maps. |

Use `r/map-value` and `r/list-value` for already typed children. Plain JVM strings
are immutable scalar strings (JS `ImmutableString`). `r/text-value` accepts a
string or a vector of typed spans. It merges adjacent runs with equal marks
and removes empty unmarked runs. Explicit empty marked runs and block
boundaries remain distinct. The string distinction also matters for
attributes inside blocks created by JS. Keep application keys and mark names
as strings. Only the span envelope uses keyword keys.

Other scalars are nil, booleans, signed 64-bit integers, doubles, millisecond
`Instant` values, `r/counter`, `r/uint` and `r/binary`. Byte array inputs are
copied. Binary scalars have content equality and `r/bytes` exports a fresh array.
Use `r/value-type` to inspect detached kinds, `r/number-value` for wrapped
integers and `r/unknown-data` for read-only future scalar types in patches.

## Rich text and agent edits

`splice-text!` edits text directly. `mark!` and `unmark!` change annotations.
`(r/marks body)` returns a vector of plain maps such as
`[{:start 0 :end 5 :name "bold" :value true}]`. Destructure the maps directly.
Each `:value` retains its Automerge scalar type. `marks-at` returns the marks
on the character at the supplied offset. Expansion determines which marks
an insertion there will inherit. Offsets and lengths use UTF-16 code units. An emoji
such as 😀 occupies two. Endpoints must fall on Unicode scalar boundaries.
`cursor` and `cursor-position` track stable positions across edits. A cursor can
address an element, `:start` or `:end`. Set `{:move :before}` to move backwards
on deletion. The default is `:after`.

### Agent edits that preserve marker identity

A block marker occupies one UTF-16 unit and holds a map. `split-block!`
inserts a fresh marker and returns its live map reference. `join-block!`
removes just that marker. `replace-block!` creates a **new ID**. Both creation
operations accept an optional `MapValue`. Use `block-at` and edit its map in
place to keep the ID and preserve attributes the application doesn't manage.

```clojure
(def paragraph (i/from-clj {"type" "paragraph" "parents" [] "attrs" {}}))
(def marker (r/with-change [tx doc] (r/split-block! tx body 0 paragraph)))
(def marker-id (r/object-id marker))
```

`span-index` returns positions and block IDs. Pass `{:include-block-values? true}`
to copy every block's detached map under the same lock. Text entries have
`:type`, `:index`, `:value` and `:marks`. Block entries have `:type`, `:index`,
`:object-id` and, when requested, `:value`. Positions refer to the version read.
An ID may still resolve after its marker has been removed. Check membership in
the text before using a handle supplied by an editor or agent.

Use a private session replica or fork at the version the agent saw. Run
inference outside the change. Here the agent promotes the identified paragraph
to a heading and adds an introduction before it. The original paragraph keeps
its marker even if the two paragraphs have identical attributes.

```clojure
(let [agent (r/fork doc)
      target (r/resolve-object agent (r/object-id body))
      entries (r/span-index target {:include-block-values? true})
      {:keys [index value]} (some #(when (= marker-id (:object-id %)) %) entries)]
  (when (and index (= "paragraph" (r/get value "type")))
    (r/with-change [tx agent]
      (let [block (r/block-at target index)]
        (r/put! tx block "type" "heading")
        (r/put! tx (r/get block "attrs") "level" 2))
      (r/split-block! tx target index paragraph)
      (r/splice-text! tx target (inc index) 0 "Introduction"))
    (r/merge! doc agent)))
```

For delayed work use `(r/fork doc observed-point)` with a checked
`(r/capture-observation doc)`. Keep the fork private while
planning and applying the edits. If others can write to the target, recheck
positions and IDs inside the change. Send the actual changes to peers.

### Reconciling visible content

**`update-spans!` gives no guarantee that a paragraph will retain its marker.**
Automerge matches block values and text. Prepending an identical paragraph can
give the new paragraph the first marker. Even moving a word between two
paragraphs can replace the second marker while their count, order and
attributes stay the same. Concurrent edits to a marker can then appear on a
different paragraph. Use targeted operations whenever those IDs matter.

For a complete content rewrite, `spans` copies detached block values, text
and marks without positions or IDs. Convert the vector with `i/spans->clj`
and `i/clj->spans`, or use `r/text-span`, `r/block-span` and `r/span-data`.

```clojure
(def expansion {:default-expand :both :per-mark-expand {"link" :none}})
(r/with-change [tx doc]
  (let [summary (r/put! tx "summary" (r/text-value))]
    (r/update-spans! tx summary
      [(r/text-span "Hello" {"strong" true})
       (r/text-span ", world 😀")]
      expansion)))
```

`update-spans!` takes the **entire desired sequence**. Omitted annotations
and attributes can disappear. Expansion applies to newly created marks and
accepts `:none`, `:before`, `:after` (the native default) and `:both`. Direct
`mark!` defaults to `:none`. Existing visible spans cannot tell you how a mark
will grow. Replaying unchanged spans with other options leaves it alone.

The same final options map works recursively on `create`, composite `put!`
and `insert!`, and initialized `split-block!` and `replace-block!`. For example,
`(r/put! tx "body" rich-text expansion)` sets the policy on the new text.

`update-text!` diffs a string and rejects block markers. `update-object!`
rejects rich text in either the current or desired subtree. For rich text inside
a block attribute, use an initialized marker or address the attribute directly.
The native span update format cannot represent nested formatting.

## Migration from 0.1.1

| 0.1.1 | 0.2.0 |
| --- | --- |
| `r/root`, `(r/get doc r/root k)` | `(r/root doc)`, `(r/get doc k)` |
| `(r/get doc obj k)`, `(r/text doc body)` | `(r/get obj k)`, `(r/text body)`. Drop the context on other object reads too. |
| `(r/materialize doc)` | `(i/to-clj (r/hydrate doc))` for typed leaves. Choose `i/plain-data` for the lossy projection. |
| `put-object!`, `insert-object!` with a kind | `put!`, `insert!` with `(r/map-value)`, `(r/list-value)` or `(r/text-value)` |
| `(r/spans doc body)` | `(r/span-index body)`. Text moved from `:text` to `:value`. Add `{:include-block-values? true}` for block maps. |
| Empty marker followed by field writes | `(r/split-block! tx body index (i/from-clj fields))` |
| `(r/marks doc body)` | `(r/marks body)` returns the same range maps. `marks-at` still returns a name/value map. |
| Numeric record field lookup, byte array reads | `r/number-value`, `r/bytes` |
| Checking native change errors by message | `(r/change-input-error? e)` and `(select-keys (ex-data e) [:phase :reason])` |

Existing Automerge saves and sync messages retain their encodings.

## Fork, merge and conflicts

```clojure
(def remote (r/fork doc))
(r/with-change [tx remote]
  (r/put! tx (r/get tx "note") "title" "Remote title"))
(r/with-change [tx doc]
  (r/put! tx note "title" "Local title"))
(r/merge! doc remote)
(r/conflicts note "title")
;=> [{:id "..." :value "Remote title"}
;    {:id "..." :value "Local title"}] ; order is not promised
```

`get` returns Automerge's deterministic winning value. `get-all` returns all values
with operation IDs; `conflicts` returns them only when there is more than one.
Writing that property in a new change resolves the observed conflict.

`heads` returns history hashes. `(fork doc heads)` makes a historical fork with a
new actor ID; `[]` selects the empty history. `changes-since` returns encoded
changes, and `apply-changes!` imports them. These are explicit synchronization
primitives for applications that do not want the peer sync protocol.

`apply-changes!` validates the complete encoded batch and then applies it directly
to the document, without cloning its state. Decode errors leave the document
unchanged. A native application error may alter internal state: discard that
working replica and reload it before retrying. Duplicate delivery is harmless;
changes with missing dependencies remain queued. `missing-deps` reports the
missing hashes, and full saves preserve queued changes across reloads.

Use `(r/change-input-error? e)` to recognize rejected input from
`apply-changes!` or `change-info`. These exceptions retain
`:type :rattrapante/native-error`. The bridge supplies two additional fields
from the native error variant. Treat unrecognized failures separately.

| `:phase` | `:reason` | Replica state |
| --- | --- | --- |
| `:decode` | `:checksum-mismatch`, `:parse-error`, `:trailing-data`, `:wrong-chunk-type` | Unchanged |
| `:apply` | `:duplicate-sequence`, `:duplicate-author`, `:duplicate-actor` | Possibly changed. Reload and replay only accepted changes. |

For a persisted-document pipeline, load one working replica per affected document,
apply its batch, and persist the result after success. If an attempt fails before
persistence, rebuild from the previous persisted state and replay the same encoded
changes. Normal imports preserve the changes' original identities; they do not
re-execute editing callbacks or create replacement history.
`change-info` reads copied metadata from encoded bytes, including hash, actor,
author, sequence, dependencies, message and time; `change-by-hash` retrieves encoded
history or returns nil for an unknown hash.

### Authors and view points

The local author is fixed for the lifetime of a replica. Replace `set-author!`
with `(r/create {:author id})`, `(r/create initial-value {:author id})` or
`(r/load saved {:author id})`. An ID is an opaque byte array. `(r/author doc)`
returns a copy or nil. A full `(r/fork doc)` inherits the author.
Use `(r/fork doc {:author other-id})` to change identity or `{:author nil}`
to write anonymously. Historical forks start anonymous unless you supply
`(r/fork doc point {:author id})`. Each fork gets a fresh actor.

For edit history, use `(r/author-for-actor doc (:actor (r/change-info change)))`.
The `:author` field in `change-info` only reports an assignment encoded in that
change. Later changes by the same actor can omit it. The lookup takes a
hexadecimal actor ID and returns a fresh byte array, or nil if that actor
is anonymous or unknown to this replica. It works even when the author is
masked. A fresh actor has no assignment in history until its first change
is committed or received.

History heads identify changes. A **view point** also records the author
masks used to read them. For a citation, use `capture-observation` to check
that the selected history contains every mask boundary. Store the returned
map with the document ID. Read the citation from a fork at that point,
including on the first read if other writers can edit the source.

```clojure
(let [id (byte-array [42])
      report (r/create (r/map-value {"rate" "12%"}) {:author id})
      boundary (r/heads report)]
  (r/with-change [tx report] (r/put! tx "rate" "14%"))
  (let [full (r/capture-observation report)]
    (r/mask-author! report id boundary)
    (let [review (r/capture-observation report)]
      (assert (= (:heads full) (:heads review)))
      (assert (= {"2a" boundary} (:write-frontier review)))
      (assert (= "14%" (r/get (r/fork report full) "rate")))
      (r/reveal-author! report id)
      (assert (= "12%" (r/get (r/fork report review) "rate")))
      (assert (= ["14%"] (mapv :value (r/diff report review full)))))))
```

| Read | Current | Selected heads or view point |
| --- | --- | --- |
| Live visibility, including pending masks | `(r/view-point doc)` | `(r/view-at doc at)` |
| Checked for replay from the selected history | `(r/capture-observation doc)` | `(r/capture-observation doc at)` |

Both return ordinary EDN maps. The write frontier maps lowercase hexadecimal
author IDs to inclusive boundary heads. Bare heads or a map with only `:heads`
use the document's current masks. An explicit `:write-frontier {}` fixes an
unmasked view. A frontier of `{"2a" []}` hides all changes by author `2a`.
For JS interop, translate `:write-frontier` to `writeFrontier` and preserve
empty maps and vectors.

`capture-observation` resolves the point and checks it under one lock.
On failure, `ex-data` with `:type :rattrapante/unreplayable-observation`
includes the offending `:boundary` hash, selected `:heads` and a `:reason`.

| Reason | Meaning |
| --- | --- |
| `:pending-boundary` | The replica has yet to apply a boundary change. Wait for delivery and capture a fresh observation. |
| `:boundary-outside-history` | The boundary exists on the replica but a fork at the selected heads would omit it. Select history containing the boundary or decline the citation. |

Keep the document history available for replay. A checked point contains
neither content nor changes. If either check fails, dropping the frontier
could expose hidden content.

`mask-author!` hides changes by that author after the boundary. Pass `[]`
to hide all their changes. Check with `author-masked?` and undo with
`reveal-author!`. A missing boundary can arrive later. Until then only known
boundary heads grant visibility. A live point can therefore show different
content after a merge. A historical fork contains only the history reachable
from its heads. A later boundary may be present for `diff` on the source
and missing in that fork.
Masks are local display state. Hidden changes still save and sync. To restore
masks on load, pass `{:write-frontier (:write-frontier point)}`. Keep using
bare heads for replication checkpoints.

`diff` accepts heads or view points on either side. Its two-argument form
`(r/diff doc previous-point)` compares to the current view under the document
lock. Patches have `:object-id`, a `:path` of
`[parent-object-id property]` pairs, and an `:action`. Actions include `:put-map`,
`:put-seq`, `:insert`, `:splice-text`, `:increment`, `:conflict`, `:delete-map`,
`:delete-seq` and `:mark`. Object values carry `:object-id` and `:object-type`;
scalar values retain their Clojure types. Patches describe visible state, while
encoded changes replicate history. Diffing does not advance an implicit cursor.

## Persistence and sync

`save` returns an immutable `co.multiply.rattrapante.SavedDocument`, suitable as
the at-rest type in a persistence schema. It contains the complete Automerge
save, including history and queued changes with missing dependencies. The live
`co.multiply.rattrapante.Document` remains a separate, mutable native handle.

| Conversion | API |
| --- | --- |
| bytes → `SavedDocument` | `(r/saved-document data)` |
| bytes → `Document` | `(r/load data)` |
| `SavedDocument` → bytes | `(r/bytes saved)` |
| `Document` → bytes | `(r/bytes doc)` |
| `Document` → `SavedDocument` | `(r/save doc)` |
| `SavedDocument` → `Document` | `(r/load saved)` |

`saved-document?` identifies the at-rest type. It owns its bytes: importing and
exporting arrays makes defensive copies, and later edits to the live document do
not change an earlier save. Equality and hashing compare encoded bytes, not
semantic document equivalence. `(SavedDocument/.byteSize saved)` reports the
encoded size without copying; import `co.multiply.rattrapante.SavedDocument` to
use that Java method. Persistence adapters can encode with `r/bytes` and decode
with `r/saved-document`, without creating a native document.

The `saved-document` constructor checks the format signature, an initial document
snapshot chunk, known chunk types and complete chunk lengths/boundaries. It accepts
snapshots with appended changes and rejects PNGs, individual changes, sync messages,
truncated chunks and trailing garbage. It does not checksum, decompress or validate
the encoded contents. Malformed framing throws `ExceptionInfo` with
`:type :rattrapante/invalid-saved-document`; `load` performs Automerge's content
validation. Raw `load` retains upstream's accepted inputs, including change streams
and an empty byte array; those are not full snapshots accepted by `saved-document`.

`load` creates an independent document with a fresh actor ID from either form.
`create` and `fork` also use fresh actor IDs. Both `save` and `bytes` on a live
document advance the native incremental-save cursor; `bytes` on a saved value
only copies its encoding. `save-incremental!` returns subsequent changes as bytes;
append those to `(r/bytes saved)` for persistence. `load-incremental!` applies
either bytes or a `SavedDocument` to an existing document. Maintain one incremental
persistence writer per document; advancing the cursor is independent of whether
your storage write succeeds.

The bytes remain standard Automerge encoding, including its existing column
compression. No additional compression envelope or serialization dependency is
introduced. Use `(r/bytes doc)` when a byte array is needed directly.

For an acknowledged delivery workflow, use `capture-delta` instead:

```clojure
(def acknowledged-heads (atom []))
(def batch (r/capture-delta doc @acknowledged-heads))
;=> {:from [...] :heads [...] :changes [byte-array ...]}

;; Submit (:changes batch), retaining batch for retries.
;; Only after successful delivery acknowledgement:
(reset! acknowledged-heads (:heads batch))
```

The capture holds one document lock across the bytes and their corresponding
heads. It does not advance a persistence cursor. A later edit is included in the
next capture, even when it happened while this batch was being delivered. Use
one ordered checkpoint owner per delivery destination; the bridge does not
interpret network or storage acknowledgements.

A checkpoint must refer to known history. Capture also rejects documents with
missing dependencies, with `:missing-deps` in the exception data, because history
queries would omit their queued changes. Retain incoming batches or a full save
until dependencies arrive. `load-incremental!` follows upstream's permissive
partial-load behavior and is intended for incremental save streams; use
`apply-changes!` for strict ingestion of individual encoded changes.

An application's resource manager can own loading, periodic submissions and a
final flush on teardown. It must retain an unacknowledged batch through retries.
The same mechanism works for browser and background model participants. Transport,
resource sharing and topology integration remain application responsibilities.

```clojure
(def alice (r/sync-state doc))
(def bob   (r/sync-state remote))

(when-let [message (r/generate-sync-message! alice)]
  (r/receive-sync-message! bob message))
```

Continue exchanging in both directions until neither generates a message. Keep
one state per document/peer connection and deliver messages reliably in order.
State is bound to its document and GC-managed. `encode-sync-state` and the second
arity of `sync-state` allow persistence. Networking, reconnection policy and
durable storage belong to the application.

## Native ownership

Long-lived documents, object references and sync states use automatic FFM arenas
with native cleanup actions. Borrowed pointers share their owner's lifetime.
Temporary results use confined arenas and are released on both success and failure.
No finalizer commits a change. Reclamation is eventual, not deterministic, and the
JVM does not account for all of Rust's memory as Java heap pressure. Applications
that retain many large live documents must still manage their working set.

The native boundary uses generated, exact Java method-handle calls. The library
does not implement Clojure persistent collection protocols, fork on ordinary
reads/writes, or convert full documents implicitly. See [design notes](doc/design.md)
for costs and remaining scope.

`bb bench hello` runs a local synthetic load/apply/save probe. Other scenarios are
`note`, `history` and `large`; optional trailing arguments set warmups and samples
(defaults: 10 and 30). Each invocation runs in a fresh JVM with a 128 MiB initial
heap and 512 MiB maximum heap. It reports nearest-rank p50/p95 and maximum times
for each stage and the combined cycle, verifies resulting history, and records
GC counts. Text, blocks and incoming Unicode edits are generated mechanically;
the history scenarios repeatedly replace one character. Explicit GC is requested
before warmup and before measurement, never inside a measured sample.

These probes exclude disk, networking, Rama and sustained native-memory pressure.
They are illustrative measurements, not a production capacity guarantee. The
local observations and exact settings are recorded in [verification](doc/verification.md).

## Development and release

Clojure and Java sources share the `src/` tree. The Java FFM support lives in
`src/co/multiply/rattrapante/internal/`; compiled classes go into `target/classes/`.

`bb test` checks scalar codecs, object ownership, rollback, concurrency, merges,
conflicts, rich text, marks, cursors, history, strict delta ingestion, checkpoint
capture, authorship, persistence and peer synchronization.
Its GC check runs in a fresh JVM and exercises native reads while GC runs.
`bb interop` additionally downloads the official JS 3.6.0 package and tests
file, view point, rich-text, reconciliation and sync interoperability. `bb format:check` checks formatting.
`bb lint` runs clj-kondo; a `with-change` analysis hook is included in the JAR for
consumers' editor tooling.
`bb lint:reflection` compiles Java support and loads all library namespaces in a
fresh JVM with reflection warnings enabled. Warnings are written to stderr;
compilation errors fail the command.

Keep the version in `build.clj`, this README, `CHANGELOG.md`, the plugin manifest
and the usage skill aligned. Before release, run:

```sh
bb version:check
bb format:check
bb lint
bb lint:reflection
bb test
bb interop
bb build
```

Verify the resulting JAR on every claimed native target. `bb install` installs
locally. After committing the release changes, Henrik runs `bb deploy`: it checks
version consistency, creates and pushes `v<version>` to
`git@github.com:multiplyco/rattrapante.git`, then builds and uploads to Clojars
using `CLOJARS_DEPLOY_MAVEN_USERNAME` and `CLOJARS_DEPLOY_MAVEN_PASSWORD`.
`bb tag` remains available for tagging separately; it is not a prerequisite for
`bb deploy`. Preparation and verification do not publish anything.

EPL-2.0 for Rattrapante. Automerge is MIT-licensed; its notice is included in the JAR.
