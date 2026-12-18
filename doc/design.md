# Design decisions

## Contract

Rattrapante targets JVM Clojure on JDK 25+. The core operates on Automerge
objects, detached values, changes and history. Live references (`MapRef`,
`ListRef` and `TextRef`) have identity and retain their replica. They supply
the document lock for reads, including a complete `get-in` or `hydrate`.
A write requires a thread-bound `Change` for that replica. The root is a
document-bound `MapRef`. The document or active change can stand in for it.

Detached values have structural equality and no native owner. Typed wrappers
implement neither collection interfaces nor implicit lookup or dereferencing.
The core has explicit accessors. The separate `co.multiply.rattrapante.interop`
namespace converts detached values to and from Clojure data without loading
the native library. `to-clj` keeps typed leaves. `plain-data` deliberately
discards distinctions for display. See the [migration table](../README.md#migration-from-011).

Use a dedicated type when it preserves Automerge semantics, enforces an
operation's contract or keeps document content distinct from application
data. Use ordinary Clojure data for query results that carry their full
meaning that way. A `Span` is an input to `update-spans!`. A range returned
by `marks` describes an observation, so it is a plain map with UTF-16
`:start` and `:end`, a `:name` and a typed scalar `:value`.

## Native boundary

Use upstream's C API over the Rust core. The selected published release is JS
3.6.0, whose source contains Rust 0.13.0 and C API 0.2.2. `native.edn` pins the
archive hash, exact commit, toolchain and text-indexing feature. The first source
build required dependency resolution; the resulting lockfile lives
in `native/Cargo.lock` and subsequent builds use `--locked`.

Java FFM is stable in this JDK range. Java stubs invoke typed `MethodHandle`s
with `invokeExact`, avoiding a generic boxed argument-array dispatch layer.
The generator reads upstream's exported Rust C-ABI declarations and rejects
unknown types. Struct layouts and enum representations are checked against the
header produced by that source build. The native library is loaded lazily when
bindings are first used, and a JAR resource is extracted to a platform-specific
temporary file. The override property `rattrapante.native.path` is for development
against an ABI-compatible library with the same UTF-16 indexing feature and
Rattrapante extension exports.

The build applies patches to the verified archive in the order listed in
[`native.edn`](../native.edn) before adding `native/bridge.rs` and `native/input.rs`
to the C crate. The source cache key includes the archive digest and each
patch digest in order. The JAR carries the manifest in `META-INF`. The generator
discovers the extension exports alongside upstream's. They share the
`AMresult` ownership model. No Rust layout crosses the boundary.

Upstream includes the indexed mark lookup from
[Automerge #1571](https://github.com/automerge/automerge/pull/1571).
For current text, `get_marks` uses the text and mark indexes. For a historical
query, it walks the operations using their encoded widths. Both paths respect
UTF-16 positions after a surrogate pair. Upstream also preserves the updated
prefix of shortened lists in both `update_object` and `update_spans`
([Automerge #1810](https://github.com/automerge/automerge/pull/1810)).

The [local reconciliation patch](../native/reconciliation.patch) makes two
independent corrections. Retest each against pristine upstream at the next pin.

- Coalesce adjacent runs by mark name and value using Automerge's existing
  `MarkAccumulator`. Without that step, replaying overlapping formatting can
  split a continuous mark and change the next insertion. This is the narrow
  correctness change also addressed by [Automerge #1664](https://github.com/automerge/automerge/pull/1664).
- Remove the full encoded width of a deleted or replaced grapheme. A single
  grapheme can contain multiple scalar operations, as in CRLF and joined emoji.

Spans and patches are explicit copied reads. The extension encodes these variable
structures as private EDN in an owned string result, parsed with a fixed set of
readers in Clojure. Strings are escaped; integers, floats, bytes, counters and
timestamps preserve their types. This representation is an internal wire format,
not a persistence format. Unknown scalar values in patches use a read-only
`UnknownScalar` record. Ordinary edits retain their typed downcalls.

## Ownership

An Automerge C `AMresult` owns its items, including document and object pointers.
Every result is registered once for release. Long-lived results use
`MemorySegment.reinterpret` with an automatic arena and a cleanup action invoking
`AMresultFree`. The cleanup action is static and cannot retain its own arena.
The exposed internal pointer is rebound to the same arena. FFM keeps its scope
alive for native calls. Object handles additionally retain their document.

Read results are normally temporary, with deterministic confined-arena cleanup.
When returning a nested object, `AMitemResult` retains that particular item and
its result gets an automatic arena. Upstream uses non-atomic reference counts for
items. All newly retained items are therefore pinned until their original result
has been freed, even when decoding fails. A `reachabilityFence` after closing the
temporary arena prevents cleanup from racing that release. Object-ID access is
serialized with the document because upstream may lazily cache actor metadata.

There is no user-facing close requirement. Automatic cleanup is eventual and
does not establish a bound on native memory pressure. This first implementation
does not expose eager disposal. The diagnostic property
`rattrapante.track-native=true` enables native-result accounting for GC tests;
the normal path does not perform per-result accounting.

Reference: [JDK 25 MemorySegment documentation](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/lang/foreign/MemorySegment.html).

## Changes and locking

The C API wraps AutoCommit; the wrapper controls its pending operations. A change
holds the document monitor across the callback and explicit commit. An exception
rolls pending operations back. Functions which might implicitly commit (save,
heads, fork, merge, synchronization, applying changes) are unavailable inside a
callback. All document access is serialized; unrelated documents can run in parallel.

The change handle validates its active status and invoking thread. Root references
always designate the existing root and survive rollback. Each non-root object
handle obtained in a change remembers that change's status. Rollback invalidates
these handles, including handles to previously existing objects read in that
failed callback. This conservative rule prevents rolled-back IDs being reused
as if they still designated the old object. Successful callbacks leave handles usable.

Nested changes and cross-document access in callbacks are rejected. Merge locks
two documents in a deterministic order. Sync state belongs to one document, so
the document monitor protects both. Transport reliability and peer identity are
application concerns.

## Conversion and costs

`SavedDocument` is a final Java value class containing an owned full-save byte
array, with byte-content equality and hashing. It retains no native handles.
External construction copies before checking the signature, snapshot prefix,
known chunk types and canonical unsigned-LEB128 chunk lengths/boundaries. The
framing parser follows `storage/chunk.rs` and `storage/parse/leb128.rs` in the
pinned upstream source. It skips chunk bodies and does not checksum, decompress
or reconstruct them; successful construction is not a full validity guarantee.
Loading delegates content validation to Automerge.

`save` copies the owned native result into a fresh array and transfers that array
to `SavedDocument` without copying or checking it again. The package-local
constructor and array are accessed only through the internal Java
`SavedDocumentSupport` bridge. Public byte access always copies. `load` copies
the saved value directly into a confined native arena, avoiding an intermediate
JVM array. `bytes` on a live document saves directly to an array without creating
a wrapper. Both full-save operations retain upstream's incremental-cursor side
effect. Bytes from a saved value are a pure copy. Storage/transport codecs remain
external; the library emits standard Automerge bytes with upstream compression.

Strings used as scalars and collaborative text are deliberately separate. Keys
are strings, with no lossy keyword coercion. Counters and unsigned integers retain
explicit wrappers; timestamps use Instant. Null and absence remain distinct.
Object references are local to a replica. Their printable IDs identify upstream
objects, but references from one replica cannot be passed directly to another.

Text indices use UTF-16 units in the native build, consistently with JVM and JS
string indices. Text edits, mark endpoints and indexed cursors validate scalar
boundaries with native cursor queries, avoiding a whole-text copy. `update-text!`
explicitly invokes the native text diff; it rejects block markers. Direct splices
remain available for operation-level edits.

Each live path step crosses the FFI boundary. Reusing an object reference
avoids repeated resolution. `entries` performs one range query plus decoding
calls per item. `hydrate` walks the entire visible subtree, representing
collaborative text with detached spans. `span-index` defaults to an addressing
view with UTF-16 offsets and marker IDs. With `:include-block-values?` it
hydrates each marker under the same lock, at the cost of additional native
lookups. `spans` uses that snapshot and drops IDs and positions.
Text values coalesce adjacent equally marked runs, ignoring empty unmarked
runs. Block markers and explicit empty marked runs separate runs.
Typed content preserves visible formatting, while a fork retains hidden
conflicts, operation identities, historical context and mark expansion behavior.

### Writing complete values

Scalar writes keep the individual C calls. For composite writes,
`co.multiply.rattrapante.input` emits a private, tagged argument buffer.
The Rust decoder reads big-endian integers, length-prefixed UTF-8 and bytes,
maps, lists, plain text, mark sets and spans. It checks lengths, tags, depth
(up to 128 nested path components), UTF-8 and trailing input before applying
the argument. The buffer belongs to a confined arena for the call.

`create` initializes a fresh root with `init_root_from_hydrate`. `put!` and
`insert!` use `batch_create_object` and return the new reference. Automerge's
hydrated text is a string. For a new tree, encode all rich spans first,
allocate their text objects empty in the batch, then populate those paths
with `update_spans` inside the same change. Expansion policy travels with
the operation, including nested rich text. Initialized `split-block!` and
`replace-block!` decode a detached map before changing any marker, populate
the new map with `update_object` and fill rich leaves the same way. Let
errors escape for rollback.

`update-object!` reconciles the complete value with `update_object`. It checks
both trees for rich text first, since that operation cannot represent marks
or blocks. `update-spans!` reads the current spans to avoid rewriting identical
content and to guard against loss of formatting in nested block attributes.
Newly created marks expand after by default. Per-mark settings override that
default. A changed target may lose omitted marks, keys and block properties.
For rich text nested inside a block, address the attribute itself. Use
operation-level edits when their intent is known.

The native span diff compares a sequence of graphemes and hydrated block
maps. It cannot infer paragraph identity from these values. In particular,
shifting text across an existing paragraph boundary can delete and recreate
the marker. A concurrent comment on the old marker may disappear from view.
Keep IDs out of detached values and check membership with `span-index` on
the version being edited. Use targeted block, splice and mark operations
for identity-sensitive work. A private replica or historical fork isolates
agent planning from changes that arrive during inference.

### History and delivery

The local author is chosen at creation, load or fork. A view point is detached
data. Its heads identify causal history and its write frontier maps hex author
IDs to inclusive visibility bounds. Both are captured inside one document lock.
The map uses hex keys for value equality, EDN round trips and JS interoperability.
In the private input encoding, a counted array of 32-byte hashes is followed by
an optional frontier. Absence follows the document, while a zero entry count
specifies unmasked visibility. Upstream normalizes head sets. Unknown history
heads fail, but a mask boundary can be pending until the change arrives.

`capture-observation` resolves and checks a point under the document lock.
For current heads every applied change is reachable, so it only has to check
that all distinct boundary hashes have applied metadata. A queued change is
still pending. For historical heads the bridge follows dependencies from the
selected heads, visiting each change at most once until it has found every
boundary or exhausted the history. It reads metadata without decoding change
operations or constructing a fork. Unmasked and fully hidden authors require
no boundary lookups.

This condition makes visibility reproducible on a fork with the selected
history, including after reload and later merges. A boundary reached from
any selected head suffices. A known boundary on a concurrent branch does
not. Rejection keeps the requested masks intact. Live `view-point`, `view-at`,
`diff` and `fork` retain the upstream semantics for unresolved boundaries.

Historical forks use Automerge's `fork_at` and contain only the selected
history. Changing the author of such a fork requires a second, full fork.
Use a full fork to carry the current author forward. Visibility affects
reads and diffs. The save format, peer sync and replication checkpoints
continue to cover the complete history, including masked writes.

The C API's head sets and encoded change batches use balanced `AMresultCat` concatenations, with O(n log n) item
copying across temporary results. Strict batch application decodes everything
and verifies each header checksum against its decoded hash before mutating,
then calls Rust's in-place `apply_changes` through `AMrApplyChanges`. The bridge allocates
for the incoming batch but does not clone document state. Existing object handles
and peer states remain valid after successful application. These are cost
descriptions, not benchmark claims.

The bridge maps known parse, checksum and actor-history errors to a private
status byte before rendering diagnostics. The JVM includes `:phase` and
`:reason` on these exceptions. `change-input-error?` recognizes only those
combinations. Unclassified native errors remain failures for the caller to
investigate. Error wording never determines whether to discard an event.

Deltas are mechanically extracted and transported as encoded Automerge changes.
Expected delivery conditions include duplicate batches, delayed dependencies,
reconnection and retries. Their original change identities are preserved.
Decode errors happen before document mutation. Native application errors have no
rollback guarantee; callers discard and reload the working replica. A topology's
load/apply/persist cycle supplies the recovery boundary without an extra snapshot
of every loaded document. Local `with-change` rollback is unaffected.

## Acknowledged deltas

`capture-delta` obtains the changes and ending heads under a single document lock.
It has no mutable save cursor. A caller retains the bytes until its destination
acknowledges them, advances its own checkpoint, and retries identical bytes on
failure. Checkpoint ownership and acknowledgement ordering are external concerns.

Automerge's history queries omit causally blocked changes. Capture therefore
rejects a document with missing dependencies instead of silently losing those
changes at a delivery boundary. Full saves retain the native queue; callers may
also retain or forward incoming encoded batches themselves. The permissive
incremental loader remains separate from strict batch application.

Resource teardown belongs to the application: a shared live replica may submit
its final outstanding batch before releasing its references. The bridge carries
no networking or task-system dependency. Historical forks let background editors
work against the version they read while other replicas continue editing.

## Remaining scope

Historical reads use explicit forks. Applications can poll patches between
heads. Callback subscriptions, configurable actor IDs, eager disposal, editor
schemas, networking and repository management remain outside this API.

The release targets are macOS ARM64 and Linux x86-64 and ARM64. See the
[verification notes](verification.md) for tested configurations. Local
synthetic probes are available through `bb bench`. Production capacity
and sustained native memory pressure require application measurements.
