# Changelog

## Unreleased

- The native libraries build with Rust 1.101.0 instead of 1.90.0. Run
  `rustup toolchain install 1.101.0 --profile minimal` before `bb native`
  or preparing a Git dependency. The C API and Java bindings are unchanged.

## 0.3.0 — 2026-12-18

- Upgraded to Automerge JS 3.6.0 / Rust core 0.13.0. Upstream now includes
  [indexed UTF-16 marks](https://github.com/automerge/automerge/pull/1571) and
  [list shortening](https://github.com/automerge/automerge/pull/1810). The native
  build retains local fixes for overlapping marks and multi-scalar grapheme deletion.
- **Breaking change.** Replace `set-author!` with the `:author` option on
  `create`, `load` or `fork`. Historical authors remain intact.
- Added `author-for-actor` to resolve attribution from document history
  when a change omits the original author assignment.
- Capture local visibility with `view-point` and `view-at`. Pass view points
  or heads to `fork` and `diff`. Added `mask-author!`, `reveal-author!`,
  `author-masked?` and the `:write-frontier` option on `load`.
- Use `capture-observation` for citations. It returns a view point only when
  the selected history contains every mask boundary. Pending boundaries and
  boundaries outside that history have distinct error reasons.
- Git dependency prep builds the host native library as well as Java support.
  Run `bb native` and `bb java` after updating a source checkout.

## 0.2.0 — 2026-12-14

- **Breaking API change.** Live map, list and text references own their
  document. Object reads take the reference directly. Root writes can omit
  the target. See the [migration table](README.md#migration-from-011).
- Added typed detached values, content-based binary scalars, `hydrate` and
  explicit Clojure interop. Removed `materialize`, `put-object!` and
  `insert-object!`. Composite writes and document creation accept typed trees.
- `spans` returns detached block and text spans. `span-index` gives offsets
  and IDs, with optional detached block values in the same read. Text entries
  use `:value`. `(marks body)` returns range maps with typed scalar values.
  Text values combine adjacent runs with identical formatting and omit
  empty unmarked runs.
- Initialize `split-block!` and `replace-block!` with a detached map.
  All composite creation operations accept mark expansion options.
  The root reference survives rollback.
- Use `change-input-error?` and structured error data for invalid changes
  and conflicting actor histories.
- Added native `update-object!` and `update-spans!`. Whole-span reconciliation
  can reassign markers. Use targeted edits to preserve IDs.
- Kept Automerge 3.5.0 and backported [#1571](https://github.com/automerge/automerge/pull/1571)
  for indexed `marks-at` lookups with correct UTF-16 offsets. Three local fixes
  cover overlapping marks, list truncation and multi-scalar grapheme deletion.
  Rebuild the native library when upgrading a source checkout.

## 0.1.1 — 2026-10-30

- The release JAR carries Linux x86-64 and ARM64 native libraries beside macOS
  ARM64. 0.1.0 shipped only the macOS library, so loading it on Linux failed.
  The Linux libraries are built from the same pinned source in
  `rust:1.90.0-slim-bookworm` (pinned by digest) and need glibc 2.34 or newer.
- `bb native:linux` builds both Linux libraries in Docker; `bb build` builds
  every platform's library and refuses to produce a JAR missing one.

## 0.1.0 — 2026-10-30

First release. Requires JDK 25+ and Clojure 1.12+. The release JAR supports
macOS ARM64; other native targets are not yet verified.

- Explicit mutable Automerge replicas with GC-managed native ownership,
  synchronous changes with rollback, and document-owned object handles.
- Maps, lists, collaborative text, counters and scalar codecs, with explicit
  materialization into persistent Clojure data.
- Fork/merge, conflicts, history heads, change metadata, author attribution,
  missing-dependency inspection and native history diffs.
- Rich-text blocks, spans, marks, stable cursors and UTF-16 text positions with
  Unicode boundary validation.
- Immutable `SavedDocument` values with encoded-byte equality, defensive byte
  exports, full persistence and incremental save/load streams.
- Strict encoded-change batch ingestion with duplicate and out-of-order delivery
  support, plus repeatable delta capture using caller-owned acknowledgement
  checkpoints. Failed native applications require reloading the working replica.
- Peer synchronization with persistent per-document/per-peer state.
- Pinned Automerge JS 3.5.0 / Rust core 0.12.0 source, a reproducible Rust C-API
  extension, generated typed Java FFM bindings and native ABI checks.
- Correctness, rollback, concurrency, Unicode, GC reachability, collaboration and
  JavaScript file/rich-text/sync interoperability checks; local timing probes.
- Build/install/deploy tasks, exported clj-kondo hooks and a versioned usage skill
  for coding agents, also packaged as a Claude Code plugin.
