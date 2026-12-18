# Plan for an Automerge core and explicit Clojure interop

**Status** — Implemented for 0.2.0. See the [API and
migration guide](../README.md#migration-from-011), [design decisions](design.md)
and [verification results](verification.md). The upstream pin is unchanged.
Publication is separate.

The [0.2.0 backport](https://github.com/multiplyco/rattrapante/blob/v0.2.0/native/mark-index.patch) supplied indexed
mark lookup. The [0.2.0 patch](https://github.com/multiplyco/rattrapante/blob/v0.2.0/native/reconciliation.patch) corrected
overlapping marks, list truncation and partial grapheme deletion.
Automerge 3.6.0 includes the mark lookup and list fixes.

## Goal

Preserve Automerge's contracts wherever Clojure conventions would change their
meaning. Make conversion explicit so an application can choose when to pay for
a copy, when to transform ordinary data and when to edit a replica.

The motivating case is a JS editor with a server-side agent. The agent should
be able to read a version, transform part of its rich text as Clojure data and
submit a change against the version it saw. A human can keep typing meanwhile.
Editor schemas, model prompts, transport and approval policy belong to the
application.

## Public boundary

Keep `co.multiply.rattrapante` (`r`) as the core. Add
`co.multiply.rattrapante.interop` (`i`) for conversion. The dependency goes
from interop to core. Neither namespace exposes native pointers.

| Representation | What it means | Operations |
| --- | --- | --- |
| Live `Document`, `MapRef`, `ListRef`, `TextRef` | Identity and access to one mutable replica | `get`, `entries`, `object-id`, explicit edits in `with-change` |
| Detached `MapValue`, `ListValue`, `TextValue`, spans and scalars | Immutable typed content with value equality, independent of the replica | `hydrate`, `spans`, typed constructors and accessors |
| Descriptive reads | Clojure maps with typed values where needed | `marks`, `marks-at`, `span-index`, `get-all`, `diff` |
| Clojure data | Persistent maps and vectors for local transformations, with typed leaves where needed | `i/to-clj`, `i/from-clj` and explicit span conversion |
| `SavedDocument` | Owned full-save bytes, including history and queued changes | `save`, `bytes`, `load` |

Keep object identity, value equality and encoded-byte equality distinct.
A detached value describes visible content. The live replica retains operation
IDs, hidden conflicts, mark boundary behavior and history. Use `get-all` or
`conflicts` for contenders and a fork or full save for an independent replica.

Do not implement persistent collection interfaces, implicit lookup, sequencing
or dereferencing on live references or typed value wrappers. In particular,
a scalar should never look like an application map to a generic tree walk.
Use ordinary JVM types where they already carry the full meaning. Ordinary
collections remain appropriate for function arguments such as paths and options.

## Changes from 0.1.1

| 0.1.1 | 0.2.0 |
| --- | --- |
| Generic `ObjectRef` and the global `r/root` sentinel | Document-bound references by kind and `(r/root doc)`. Accept a document or active change as shorthand for its root. |
| `(r/get doc note "title")`, `(r/text doc body)` | `(r/get note "title")`, `(r/text body)`. Derive the owner for reads. Keep `(r/get-in doc ["note" "body"])` atomic under one lock. |
| `(r/materialize doc)` recursively flattens text to strings | `(r/hydrate doc)` returns typed content. Use `i/to-clj` for a reversible view and `i/plain-data` for an intentionally lossy projection. Retire the ambiguous name. |
| `(r/spans doc body)` returns positions and block IDs | Use `(r/span-index body)` for addressing. Text uses `:value`. Add `{:include-block-values? true}` for detached block maps. Use `(r/spans body)` for typed spans without positions or IDs. |
| `put-object!` and `insert-object!` take a kind and create empty containers | Let `put!` and `insert!` accept typed composite values and return the new reference. Retire the kind-only variants after verifying handle and rollback behavior. |
| `update-text!` handles block-free text | Keep it. Add distinct `update-spans!` and `update-object!` where the native contracts can be met. |

Keep `Change` thread-bound and require it for every local write. A reference
carries its owner, never permission to mutate. Preserve rollback invalidation,
cross-replica checks, stable IDs, UTF-16 indices, scalar-boundary validation and
the distinction between missing keys and stored null. Preserve fork, merge,
history, persistence, delta and sync semantics.

### Conversion contract

- Convert string-keyed maps and vectors recursively to `MapValue` and
  `ListValue`. Reject ambiguous keys and unsupported inputs with a path to the
  offending value. A live handle cannot be inserted as detached content.
- A JVM string denotes an immutable scalar. Use `(r/text-value "Hello")` for
  collaborative text. Keep that distinction inside lists and block attributes,
  including JS-created collaborative strings. Preserve `Counter`, `UInt`,
  millisecond timestamps and binary content. Give byte values defensive
  copies and content-based equality. Keep unknown scalar values read-only.
- Make `(= v (i/from-clj (i/to-clj v)))` a tested law for supported writable
  values. Keep typed leaves when ordinary data would lose information.
  Document exactly what `i/plain-data` discards. Never infer collaborative text
  from a string's location or recreate it from a flattened export.
- Convert a sequence of typed spans with `i/spans->clj` and `i/clj->spans`.
  Dedicated functions distinguish a span sequence from a document list,
  including when empty. Use `{:type :text :value "Hello" :marks {"bold" true}}`
  and `{:type :block :value {"type" "paragraph" "parents" []}}`. Mark names
  are strings and values are scalars. Block keys and schema belong to the editor.
  Keep positions and object IDs out of the desired content.
- Test the rich-text representation when changing `TextValue`. Rust's
  [hydrated text](https://github.com/automerge/automerge/blob/4d2a8f6bfecfb7f1e4fca126e6d2122ac526f903/rust/automerge/src/hydrate.rs#L278-L285)
  contains a string. For a typed content read, obtain marks and block values
  through spans, including for text nested in maps. If a conversion cannot
  preserve that content, fail explicitly and direct the caller to the supported
  read. Never treat a block placeholder as a serialized block.

### Editing contract

`put!` sets a property or replaces a list element. `insert!` shifts a sequence.
Writing a composite this way creates a new identity. `update-object!` takes an
existing reference and a complete value of the same kind. Map omissions delete
keys and lists reconcile by position. Keep `increment!` for counter deltas.

`(r/update-spans! tx body spans opts)` takes the complete desired span sequence.
Optional settings are `:default-expand` and `:per-mark-expand`. Support `:none`,
`:before`, `:after` and `:both`. Check the effective default against the pin
and specify it in editor fixtures. Omitted marks and block properties may be
removed. Keep `splice-text!`, `mark!`, `unmark!` and the block operations for
precise changes. Editing a block map preserves its identity. Replacing it
creates a fresh map.

Use whole-span reconciliation only when paragraph identity is immaterial.
The diff can replace a marker even if the sequence of block values stays the
same. For agents addressing blocks by ID, read a consistent snapshot with
positions, IDs and values. Keep inference outside the transaction and apply
validated edits on the same private replica. For example, the application
supplies `plan-edits`, `validate!` and `apply-targeted-edits!` here.

```clojure
(let [agent  (r/fork doc observed-heads)
      body   (r/resolve-object agent body-id)
      index  (r/span-index body {:include-block-values? true})
      edits  (plan-edits index)]
  (validate! index edits)
  (r/with-change [tx agent {:message "Revise selection"}]
    (apply-targeted-edits! tx body edits))
  (r/merge! doc agent))
```

See the [executable example](../README.md#agent-edits-that-preserve-marker-identity).
Initialize new markers with a detached map passed to `split-block!`. Use
the same expansion options for all creation operations, including nested
rich text. For encoded changes, `change-input-error?` classifies malformed
input and conflicting actor history independently of native error text.

Capture `observed-heads` and `body-id` from the same version the agent reads.
A service using acknowledged deltas can submit the fork's `capture-delta` from
those heads. A long-running agent must never reconcile stale content directly
against the latest human edits.

## Implementation order

### 1. Pin down the failure cases

Start in [the JS harness](../script/interop.cjs) and its
[JVM driver](../script/interop.clj). Record the following observations against
[the 0.2.0 pin](https://github.com/multiplyco/rattrapante/blob/v0.2.0/native.edn), JS 3.5.0 and Rust 0.12.0. Keep upstream
reproductions separate from the assertions for Rattrapante's public behavior.

- [x] **Overlapping marks.** Mark `abcdef` bold over `[0,6)` and italic over
  `[2,4)` with expansion `none`. Fork a control. On the other branch replay
  `spans` unchanged with `defaultExpand` set to `none`. Both visible reads
  agree, yet the replay adds eight operations. Insert `X` at 2 in each.
  Only the control keeps `X` bold. The [mark comparison](https://github.com/automerge/automerge/blob/4d2a8f6bfecfb7f1e4fca126e6d2122ac526f903/rust/automerge/src/text_diff.rs#L165-L245)
  compares a continuous bold range with three per-span ranges. Test a real edit
  outside the overlap too. Skipping identical input alone cannot cover it.
- [x] **Shrinking lists.** Change a block's `"parents"` from `["quote" "list"]`
  to `["quote"]`. The pinned implementation produces `["list"]`. Exercise
  [list reconciliation](https://github.com/automerge/automerge/blob/4d2a8f6bfecfb7f1e4fca126e6d2122ac526f903/rust/automerge/src/transaction/inner.rs#L1148-L1201)
  through direct object updates and nested block values. Include empty,
  growing and same-length controls.
- [x] **Expansion defaults.** The installed JS build expands at the end when
  configuration is omitted. Test insertion at both boundaries, explicit modes
  and per-mark overrides. Check omitted marks and block attributes separately.

Prefer a verified upstream fix. Evaluate any pin change independently with the
same fixtures. Where a case remains unsafe, reject it before mutation or defer
the affected operation. Continue with the value and read APIs independently.
Keep precise operations available throughout.

### 2. Establish core values and pure conversion

- [x] Define immutable values, constructors, accessors, printing, equality
  and hashing. Decide which types need named JVM classes by testing whether
  their meaning survives a generic Clojure transformation.
- [x] Implement interop without loading the native runtime. Test round trips
  for nested content, empty spans and lists, scalar versus collaborative
  strings, binary ownership, numeric bounds, timestamps, null and invalid input.
- [x] Test the pure part of the agent example with a deterministic edit.
  Check that converting and editing a block attribute leaves unrelated typed
  values intact, and that unchanged spans survive both conversions exactly.

### 3. Move reads to the owning reference

- [x] Adapt [handle creation and validation](../src/co/multiply/rattrapante.clj)
  together. Test root and nested reads inside and outside changes, references
  from rolled-back changes, moved and detached objects, fork resolution,
  escaped transactions and simultaneous access. Preserve one lock for a
  consistent recursive read.
- [x] Implement `hydrate`, `spans` and `span-index`. Keep narrow reads cheap.
  Test that copied values survive later edits and collection of the replica.
  Avoid expanding every block map just to check the `update-text!` guard.
- [x] Migrate callers in the same step as each signature change. Old and new
  `get` arities overlap, so avoid guessing a call's meaning at runtime.

### 4. Bridge typed writes and reconciliation

- [x] Design one private, type-preserving way to pass nested values and spans
  across [the Rust bridge](../native/bridge.rs). Validate complete inputs
  before editing. Keep the existing scalar fast paths. Test malformed data,
  range errors and unpaired surrogates. No Rust layout crosses the ABI.
- [x] Evaluate `batch_create_object` for typed composite writes and
  `init_root_from_hydrate` for a new document. Check returned IDs, insertion
  versus replacement, counters and rollback. Verify composition with the
  existing explicit change boundary before offering `(r/create value)`.
- [x] Bind `Transactable::update_spans` and `update_object` independently.
  For `(r/update-object! tx target value)`, test that the target retains its
  ID, missing keys are removed, and a mismatched root kind fails before editing.
  Reject any path that would silently flatten rich text, including nested
  text on either side of an object update. Keep the native algorithms
  authoritative. Revisit a general `reconcile!` only after these contracts
  are proven.
- [x] Retain `AMresult` ownership and exact typed downcalls. Extend the
  [generator](../script/generate_bindings.clj) if necessary, run `bb bindings`
  and verify repeatable output. Never hand-edit `Bindings.java`. Exercise
  native failure, rollback, escaped handles and GC reachability.

### 5. Verify the migration

- [x] On a conflict-free fixture, reconciling unchanged content as the only
  edit must leave heads unchanged. Test conflict resolution separately.
  Compare text, spans, marks, retained block IDs and subsequent insertions
  across JS and JVM. Exercise a concurrent human splice and an agent edit
  from historical heads through merge and encoded changes. Check convergence
  after save, load and peer sync.
- [x] Update tests, GC checks, interop and benchmark scripts, README examples,
  [design notes](design.md), changelog and [usage skill](../plugins/rattrapante/skills/rattrapante/SKILL.md).
  Include a migration table and show which conversions are lossy. Check the
  exported clj-kondo hook against `with-change`.
- [x] Run `bb test`, `bb interop`, `bb lint`, `bb lint:reflection` and
  `bb format:check`. Keep reflection warnings at zero. Verify packaged
  behavior and test changed binaries on macOS ARM64 and Linux x86-64 and
  ARM64. Record results and remaining limitations in
  [verification notes](verification.md).
- [x] Align the 0.2.0 version in the build, README,
  changelog, plugin manifest and usage skill. Run `bb version:check` and
  `bb build`. Publication stays with Henrik.
