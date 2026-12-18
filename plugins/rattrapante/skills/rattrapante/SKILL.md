---
name: rattrapante
description: >-
  Use when writing, reviewing or testing Clojure code that uses Rattrapante
  (co.multiply.rattrapante), the JVM interface to Automerge. Covers document
  edits, collaborative text, persistence and synchronization. Not for the
  JavaScript Automerge API alone.
---

# Rattrapante

**Repository** [multiplyco/rattrapante](https://github.com/multiplyco/rattrapante)

This skill targets the development checkout of
`co.multiply/rattrapante {:mvn/version "0.3.0-SNAPSHOT"}`.
For a Git dependency, pin the commit and run `clojure -X:deps prep` to build
the host native library and Java bindings. See the README for prerequisites.
Version 0.2.0 uses `set-author!` and only supports historical reads by heads.
Version 0.1.1 uses earlier read and write signatures.
Requires JDK 25+, Clojure 1.12+ and
`--enable-native-access=ALL-UNNAMED`. Native targets are macOS ARM64 and Linux
x86-64/ARM64. Native resources are GC-managed.

Use `[co.multiply.rattrapante :as r]`. Read public docstrings for exact arities and
options, for example `(clojure.repl/doc co.multiply.rattrapante/capture-delta)`.
The [README](https://github.com/multiplyco/rattrapante/blob/main/README.md) covers
the full API model; [design notes](https://github.com/multiplyco/rattrapante/blob/main/doc/design.md)
explain native ownership and costs. Check the consuming project's dependency
version before relying on an API from this skill.

## Documents, changes and handles

- A `Document` is a mutable replica. Reads take a document or active change
  for root access, or a `MapRef`, `ListRef` or `TextRef` bound to its owner.
  `(r/root doc)` returns a root map reference. `(r/get note "title")` and
  `(r/get-in doc ["note" "body"])` leave nested objects as live references.
- Use explicit readers and writes on Automerge objects. For `assoc`, `update-in`
  and other persistent transformations, detach with `r/hydrate` and convert
  with `i/to-clj`. Use `i/from-clj` for the reverse conversion. Preserving
  content types does not capture conflict alternatives, history or identity.
  Keep a fork or a full save if those matter.
- Perform edits synchronously in `with-change` or `change!`. A successful callback
  commits once and returns its result. An exception escaping the callback rolls
  back pending operations. Catching an exception inside it allows earlier
  successful operations to commit. A no-op need not produce a history entry.
- A change handle is valid only inside that callback on its invoking thread.
  Never retain it, use it in a future, nest changes, or access another document
  during the callback. Reads and writes serialize on the document lock. Do not
  hold that lock through network calls or model inference, or wait for work that
  needs the same document.
- Object handles belong to one document. The document root survives rollback.
  Other handles obtained during a failed change are invalidated.
  After `fork` or `load`, read the path again or use
  `(r/resolve-object replica (r/object-id original-handle))`; never pass the original
  handle into the other replica. Resolve by ID for objects that may move in lists.
- Documents, object handles and sync states retain their native owners. There is
  no user-facing close/free operation. Reclamation is eventual; keep the live
  document working set bounded when native memory matters.

```clojure
(require '[co.multiply.rattrapante :as r]
         '[co.multiply.rattrapante.interop :as i])

(def doc (r/create (i/from-clj {"views" (r/counter 0)
                                "body" (r/text-value "Hello 😀")})))
(def body (r/get doc "body"))

(r/with-change [tx doc {:message "Edit note"}]
  (r/increment! tx "views" 1)
  (r/splice-text! tx body 5 0 ", world"))

(assert (= "Hello, world 😀" (r/text body)))
```

## Values and text

- Document keys are strings. `i/from-clj` recursively converts string-keyed
  maps and vectors. `r/map-value` and `r/list-value` accept already typed
  children. `i/to-clj` keeps `TextValue`, `Binary`, `Counter` and `UInt` leaves.
  `i/plain-data` flattens text, discards formatting and block data, and
  unwraps numbers and bytes. Use that projection only for display or export.
- A JVM string is an immutable scalar (JS `ImmutableString`). Use `r/text-value`
  for collaborative strings, including JS-created text inside block attributes.
  Use `r/binary` and `r/bytes` for immutable binary scalars and defensive copies.
  `r/number-value` unwraps a counter or uint. Use `increment!` for counter edits.
- `put!` assigns or replaces. `insert!` inserts at a list position. Composite
  writes create fresh identities and return references. Pass a typed value,
  never a live reference. `(r/put! tx "items" (r/list-value))` creates a list.
- `update-object!` reconciles the complete target with a detached value of
  matching kind. Omitted keys are deleted. List updates are positional.
  Rich text on either side requires targeted edits at that text object.
- Positions are UTF-16 code units. An emoji such as 😀 takes two. Avoid
  surrogate splits. Use `cursor` and `cursor-position` for stable locations,
  including `:start` and `:end`. Default deletion affinity is `:after`.
- `span-index` gives UTF-16 offsets, text under `:value`, active `:marks` and
  block IDs. Use `(r/span-index body {:include-block-values? true})` to read
  each block's `:object-id` and detached `:value` under the same lock.
  `resolve-object` can still find removed markers. Check the index for membership.
- For an agent, work on a private session replica or fork at the observed
  view point. Run inference outside the transaction. Validate edits against the
  version read, then merge or deliver the encoded changes.
- Keep marker IDs stable with targeted edits. Edit the map from `block-at`
  in place. Insert a fresh marker with `(r/split-block! tx body index
  (i/from-clj fields))`, remove a marker with `join-block!`, and use
  `splice-text!` for text. `replace-block!` creates a new ID.
- `update-spans!` reconciles visible content without preserving paragraph
  identity. Even with identical marker counts and attributes, IDs can be
  replaced or end up attached to different paragraphs. Use it only where
  marker identity is immaterial. Supply the entire sequence, including all
  marks and block attributes to keep. Convert detached `spans` with
  `i/spans->clj` and `i/clj->spans`. `update-text!` rejects block markers.
- Set expansion on newly created marks to match the editor. For example,
  `{:default-expand :both :per-mark-expand {"link" :none}}` works as a final
  argument to `update-spans!`, `create` with a map, composite `put!` and
  `insert!`, and initialized `split-block!` and `replace-block!`. These
  default to `:after`. Direct `mark!` defaults to `:none`.
- `(r/marks body)` returns a vector of plain maps. Destructure `:start`,
  `:end`, `:name` and `:value` directly. Values retain their Automerge scalar
  types. `(r/marks-at body index)` returns the active name/value map.

## Forks, history and conflicts

- `fork`, `load` and `create` use fresh actor IDs. Choose a fixed local author
  with `(r/create {:author id})`, `(r/create tree {:author id})` or
  `(r/load saved {:author id})`. IDs are opaque byte arrays. `(r/author doc)`
  returns a copy or nil. A full fork inherits the local author. Switch with
  `(r/fork doc {:author other-id})`, or use `{:author nil}` to clear it.
- For citations, use `(r/capture-observation doc)` or pass heads or a view
  point as the second argument. Store the returned EDN map of `:heads` and
  `:write-frontier` (hex author ID → inclusive boundary heads) with the
  document ID. Read from `(r/fork doc point)` so a concurrent write cannot
  change what you cite. Keep the underlying history for replay.
- If `ex-data` has `:type :rattrapante/unreplayable-observation`, inspect
  `:reason`, `:boundary` and `:heads`. For `:pending-boundary`, wait for the
  change and capture again. For `:boundary-outside-history`, the selected
  history omits a known boundary. Do not silently drop masks or cite a
  different version.
- `(r/view-point doc)` and `(r/view-at doc at)` allow pending boundaries.
  Their results may read differently after a merge or on a historical fork.
  Bare heads follow current masks. An explicit empty frontier fixes an
  unmasked view. Preserve it when translating to JavaScript's `writeFrontier`.
  An empty vector for one author hides all that author's changes.
- Read historical content through `(r/fork doc point)`. It makes an independent
  writable replica. For model edits use `(r/fork doc point {:author id})`,
  resolve IDs there and submit the fork's changes. Historical forks default
  to anonymous. `[]` selects empty history.
- `(r/mask-author! doc id heads)` hides that author's later changes locally.
  `[]` hides all. Unknown boundaries can resolve when changes arrive. Use
  `author-masked?` to check and `reveal-author!` to restore. Masks provide no
  access control. Saves and sync include hidden changes. To restore masks
  on load, pass `{:write-frontier (:write-frontier point)}`.
- `merge!` imports another replica. `get` returns the deterministic winning value;
  `get-all` returns all contenders with operation IDs; `conflicts` returns them
  only when there is more than one. A new write resolves observed conflicts.
- `diff` returns visible-state patches between heads or view points. It does
  not advance a cursor. Use heads for replication checkpoints and encoded
  changes or the peer protocol to sync.
- For edit history, use `(r/author-for-actor doc (:actor (r/change-info change)))`.
  The hexadecimal actor ID resolves to copied author bytes, even for masked
  authors. Unknown and anonymous actors return nil. The assignment must have
  reached this replica. Later changes can omit `:author` in `change-info`.

## Persistence

| Need | API and constraint |
| --- | --- |
| Immutable at-rest value | `(r/save doc)` returns `SavedDocument`, including history and queued changes |
| Bytes for storage or transport | `(r/bytes saved)` or `(r/bytes doc)`; exports are defensive copies |
| Import an at-rest value | `(r/saved-document data)` checks framing, not checksums or content validity |
| Independent live replica | `(r/load saved-or-bytes)` performs native loading and content validation |
| Incremental save stream | `save-incremental!` produces bytes to append to a full save; `load-incremental!` ingests that stream |

`SavedDocument` equality and hashing compare encoded bytes, not semantic document
equivalence. It is distinct from a mutable `Document` and is not a map of contents.
`saved-document` requires full-snapshot framing; individual encoded changes and
sync messages are not saved documents.

Both `save` and `bytes` on a live document advance the incremental-save cursor.
`bytes` on a saved value only copies its encoding. Keep one incremental writer
per document, and retain emitted bytes through storage failures: advancing that
cursor does not mean storage acknowledged the write. Prefer `capture-delta` when
the application needs explicit acknowledgement checkpoints.

## Encoded changes and acknowledged delivery

`apply-changes!` strictly decodes the whole batch before applying it in place.
Use `r/change-input-error?` to identify known bad changes. Inspect `:phase` and
`:reason` in `ex-data`. Decode errors leave the document unchanged. On an
application error, discard that replica, reload the last persisted save and
replay accepted changes. Keep unknown failures distinct from rejected input.
Do not retry on a possibly damaged replica or recreate changes from callbacks.

Duplicates are harmless. Out-of-order changes can remain queued for dependencies;
`missing-deps` reports missing hashes and a full save preserves queued changes.
`load-incremental!` is permissive stream ingestion, not a substitute for strict
individual-change validation.

```clojure
(def acknowledged-heads (atom []))
(def batch (r/capture-delta doc @acknowledged-heads))
;; Send (:changes batch). Retain this exact batch for retries.
;; Only after the destination acknowledges successful delivery:
(reset! acknowledged-heads (:heads batch))
```

Capture returns `{:from ... :heads ... :changes ...}` under one document lock
without advancing a cursor. Keep one ordered checkpoint owner per destination;
never advance it merely because a send was attempted. Later local edits belong
in the next capture. Unknown heads and missing dependencies cause capture to
fail; retain incoming batches or a full save until dependencies arrive.

## Peer sync

Use one `sync-state` per document/peer connection. Exchange
`generate-sync-message!` and `receive-sync-message!` in both directions until
neither side generates a message; a single request/response is not convergence.
Deliver messages reliably in order. States are document-bound; do not reuse one
for a different peer or replica. `encode-sync-state` and the second arity of
`sync-state` support state persistence. Transport, reconnection policy and durable
storage remain application responsibilities.

For integration tests, use independent replicas and round-trip through real
saves or encoded changes. Exercise the workflow's failure boundary: rollback
for editing, duplicate/reordered changes and acknowledgement retries for delivery,
or repeated bidirectional exchanges for peer sync. Compare history heads as well
as visible values when checking convergence.
