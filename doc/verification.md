# Initial verification — 2026-09-28

Host: macOS ARM64. Native source: commit
`4d2a8f6bfecfb7f1e4fca126e6d2122ac526f903` (JS 3.5.0, Rust 0.12.0), built with
Rust 1.90.0, `--release --locked --features automerge/utf16-indexing --crate-type cdylib`.

- `bb test` with Corretto 25.0.2: 16 tests, 83 assertions, zero failures/errors.
- The final packaged JAR, with source/resource/class output directories removed
  from the classpath, passed the same 16 tests and 83 assertions on Corretto 27.
  Resource and class code-source URLs were checked to confirm JAR loading.
- The isolated GC subprocess reclaimed all tracked results after abandoned
  documents, kept an owner alive through a child reference, and completed 3,000
  object reads while another thread requested GC. It ended with zero live results.
- Official `@automerge/automerge` 3.5.0 read and edited a JVM-generated document.
  The JVM then read and merged it, preserving text, counters, lists and scalar
  string distinctions. Independent JVM and JS replicas also converged through
  the binary peer sync protocol and ended with identical history heads.
- `clj-kondo --lint src test script build.clj`: zero errors/warnings.
- `cljstyle check src test script build.clj resources/clj-kondo.exports`: passed.
- `bb version:check`: passed.
- Native ABI static assertions and JDK 25 Java compilation passed. The JAR
  contains the platform native library, Java stubs, Clojure source, clj-kondo
  exports and the Automerge license notice.

Cargo emitted upstream workspace-profile/unused bench-key warnings; the release
build succeeded. Babashka subprocess cleanup required an unsandboxed run in the
agent environment because macOS process enumeration was restricted in the sandbox.
The ordinary build and test commands passed outside that restriction.

No performance benchmark, Linux/Windows run or artifact publication was performed.
This record describes the tested initial implementation, not a general guarantee
of native-memory or cross-platform correctness under all workloads.

## Library extensions — 2026-10-19

Host: macOS ARM64. The upstream pin and Rust toolchain are unchanged. The native
build now includes `native/bridge.rs`; Java bindings are generated from the
upstream declarations and this extension together.

- `bb test` on Corretto 27: 30 tests, 231 assertions, zero failures/errors.
- The packaged JAR passed the same suite on both Corretto 25.0.2 and Corretto 27.
  Source, resources and compiled-class directories were excluded from the
  classpath; resource URLs confirmed that library source and bindings came from
  the JAR. Each suite included the isolated native-GC subprocess.
- Strict ingestion rejected truncated bytes, trailing garbage and checksum
  corruption. A separately decoded, valid change with an actor/sequence collision
  failed during application without retaining an earlier change in that batch.
- Checkpoint capture was exercised alongside concurrent writers and through
  duplicate delivery. Queued dependencies survived a full save/reload; incomplete
  delta capture failed explicitly rather than dropping queued changes.
- Rich-text block handles, serialized object IDs, rollback invalidation, cursor
  endpoints/affinity, Unicode boundaries, author metadata and native patches passed.
- The existing JS 3.5.0 interoperability script passed file and peer synchronization
  checks, plus bidirectional block/attribute editing, mark preservation and endpoint
  cursors. JavaScript-created collaborative text inside block attributes remained
  explicit object handles in Clojure.
- Java compilation for release 25, native ABI checks, clj-kondo, cljstyle, Rust
  formatting, the reflection check and version consistency passed. Regenerating
  all 184 Java downcalls was byte-for-byte stable.

That implementation cloned native document state to provide failure atomicity;
the subsequent in-place application change is recorded below. The spans/patches bridge
copies its structured results through a private EDN encoding. No Linux/Windows
verification, deployment or publication was performed.

## In-place delta application — 2026-10-19

`apply-changes!` now calls upstream `AMapplyChanges` after complete batch decoding
and checksum validation. The clone wrapper and its generated downcall were
removed. Decode failures still precede mutation; native application failures
require the caller to discard and reload the working replica.

- `bb test` on Corretto 27: 30 tests, 236 assertions, zero failures/errors,
  including the isolated GC subprocess.
- The rebuilt packaged JAR passed the same suite on Corretto 25.0.2, with library
  source, resources and compiled-class directories excluded from the classpath.
- A replay test uses unchanged encoded deltas from two ordinary replicas. It
  abandons a working document after application and before persistence, reloads
  the prior persisted state, and replays the batch. Values and history converge;
  duplicate delivery does not repeat counter increments.
- JS 3.5.0 document, rich-text and peer-sync interoperability, reflection checks,
  clj-kondo, cljstyle, Rust formatting, native compilation and ABI checks passed.
  The generated binding surface now contains 183 downcalls.

This removes the bridge's whole-document copy on every import. End-to-end
load/apply/save latency has not been benchmarked. Native platform verification
remains macOS ARM64.

## Collaboration spike and local timing probes — 2026-10-19

`bb test` on Corretto 27 passed 31 tests and 254 assertions. The additional
collaboration scenario has two human replicas, one simulated model participant,
two server replicas and persisted state. Participants edit their own versions;
the servers exchange updates only through the persisted document. Text, marks,
counters and history converge. A replacement server reloads committed state,
reconnects with fresh sync state and persists further edits without counting
duplicate deliveries twice. A concurrent prefix/mark boundary result was also
reproduced using the official Automerge JS 3.5.0 package.

The local timing probe is `script/bench.clj`, available as `bb bench`. Runs used
Corretto 25.0.2 on macOS ARM64, `-Xms128m -Xmx512m`, the existing release native
build, 10 warmups and 30 measured samples per fresh JVM. Scenarios ran sequentially.
Each sample loads the same saved baseline, applies one mechanically extracted
batch, and saves the resulting document to bytes. History heads are checked after
timing. Incoming changes come from three peers in `hello` and four in other cases.

All times are milliseconds. Quantiles use nearest ranks; these short synthetic
runs are observations, not latency guarantees.

| Scenario | Text characters | Prior edits | Incoming changes | Load p50 | Apply p50 | Save p50 | Cycle p50 | Cycle p95 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| hello | 11 | 0 | 6 | 0.053 | 0.162 | 0.027 | 0.271 | 0.878 |
| note | 20,000 | 1,000 | 20 | 5.968 | 3.356 | 0.352 | 9.747 | 11.463 |
| history | 20,000 | 10,000 | 20 | 17.392 | 4.311 | 0.519 | 22.269 | 23.717 |
| large | 100,000 | 10,000 | 50 | 36.486 | 16.092 | 2.243 | 54.572 | 56.943 |

The text is generated from a seeded word vocabulary with a block marker every
1,000 characters (one marker in `hello`). Prior edits repeatedly replace the last
character; incoming changes append ASCII and emoji. Metadata and this history
compress well, so saved sizes are small and do not represent typical user files.
Explicit GC is requested before warmup and before measurement; no GC is forced
inside samples. No additional JVM collections were reported during the measured
samples. Raw local outputs are under ignored `target/bench/`.

These timings exclude PState access, disk writes, replication, network transport,
commit coordination, editor rendering and model inference. They also exclude
sustained native-memory churn and contention between active documents. Since
these are per-document costs, several affected documents on one topology task
consume the same batch's time budget. Loading retained history dominates these
examples; visible text length alone is insufficient for capacity planning.

The primitive API and observed small-document cost support starting a local
collaboration spike. Actual Tropical/Rama lifecycle integration, Linux native
verification, and sustained memory/capacity testing remain subsequent checks.

### Native-call attribution

A follow-up diagnostic instrumented the existing wrapper boundaries in the
`large` scenario, using the same JDK/heap settings, 10 warmups and 30 samples.
It timed the intervals around `AMload`, `AMapplyChanges` and `AMsave` without
changing their implementation. This is coarse call-boundary timing, not a native
CPU profile; the intervals include small dispatch and instrumentation costs.

| Stage | Native call p50 (ms) | Other stage work p50 (ms) |
| --- | ---: | ---: |
| Load | 35.753 | 0.068 |
| Apply | 16.100 | 0.277 |
| Save | 2.224 | 0.052 |

Other apply work includes native change decoding, checksum checking, temporary
result assembly/release and JVM/native copying, so it is not purely Clojure
overhead. In this case the three bulk native calls account for almost all elapsed
time. Avoiding repeated reconstruction through an appropriately invalidated
working-document cache could therefore matter much more than reducing wrapper
allocations. Such a cache would need to follow committed state and be discarded
on retry/recovery. No cached topology implementation was measured here.

The diagnostic and raw output remain in ignored `target/bench/boundary.clj` and
`target/bench/boundary-large.edn`.

## SavedDocument conversions — 2026-10-21

`save` now returns an immutable Java `SavedDocument`; `bytes` exports either a
live or saved document, and `load` accepts saved documents or raw bytes. External
wrapping checks only the binary framing. The native-save path transfers its
fresh JVM byte array into the value, and loading copies directly from the value
to the native arena. No native ABI changes were needed.

- The complete suite passed on Corretto 27: 41 tests, 363 assertions, zero
  failures/errors. The rebuilt packaged JAR passed the same suite on Corretto
  25.0.2, with library source/resources/classes excluded from the classpath.
- Conversion tests cover empty and rich-text documents, fresh replica actor IDs,
  byte ownership, encoded equality/hash behavior, concurrent capture, large
  payloads, appended snapshots/changes, queued dependencies and save cursors.
- Framing checks reject PNG input, standalone changes/sync messages, truncation,
  trailing garbage, unknown chunk types and invalid/overflowing lengths. A
  checksum-only corruption passes framing and fails native loading, establishing
  the intended validation boundary.
- An isolated JVM without native access enabled and with an unavailable native
  library successfully imports and exports a saved value. GC checks confirm a
  retained saved value does not retain its original document or native results;
  save/load also runs during concurrent collection.
- JVM ↔ official Automerge JS 3.5.0 document, rich-text and sync interoperability
  passed, including checked wrapping of saves received from JavaScript.
- Java compilation, reflection lint, clj-kondo, cljstyle, version consistency,
  native build and ABI checks passed. Platform verification remains macOS ARM64.

The benchmark uses saved values and reads their encoded size without exporting
an extra byte array. A `hello` smoke run (one warmup, three samples) completed;
this checks the updated script, not performance equivalence. Historical timings
above predate this API change; they are not measurements of the new wrapper.

## First release preparation — 2026-10-30

Prepared version `0.1.0` on macOS ARM64 with the existing Automerge pin and
Rust 1.90.0 toolchain. This release claims macOS ARM64 support only.

- `bb test` passed on Corretto 27: 41 tests, 363 assertions, zero failures/errors.
- `bb build` produced `target/rattrapante-0.1.0.jar`. Its POM contains version
  `0.1.0` and SCM tag `v0.1.0`; Java support targets JDK 25. The native library,
  Clojure source, Java classes, native pin, both license notices and clj-kondo
  exports are present.
- The packaged JAR passed all 41 tests and 363 assertions on Corretto 25.0.2,
  including the native-GC subprocess. Library source, resources and compiled-class
  directories were excluded from the classpath. Resource URLs confirmed JAR loading.
- The usage skill's Clojure examples ran against that JAR on Corretto 25.0.2,
  with checks for text/counter results, delta delivery, history convergence and
  saved-document round-tripping.
- Official Automerge JS 3.5.0 document, rich-text and sync interoperability passed.
  The `bb interop` npm refresh was blocked by sandbox DNS restrictions; the
  installed package's version was verified as `3.5.0`, then the same check ran
  directly with `clojure -J--enable-native-access=ALL-UNNAMED -M script/interop.clj`.
- Formatting, clj-kondo and reflection lint passed. `bb version:check` passed;
  temporary fixtures confirmed rejection of stale README, changelog, plugin and
  skill versions, including a stale `-SNAPSHOT` suffix.
- The skill validator and Claude Code marketplace/plugin validators passed.
  The latter reported only an optional directory-listing icon warning.

Babashka emitted sandbox process-enumeration errors during shutdown of some
successful commands; native build/ABI checks and the JVM checks completed.
No new benchmarks, other-platform verification, tagging or publication were run.

## 0.2.0 typed values and reconciliation — 2026-12-14

The upstream archive pin is unchanged from 0.1.1.
The 0.2.0 build applied the [mark index backport](https://github.com/multiplyco/rattrapante/blob/v0.2.0/native/mark-index.patch)
and [three local corrections](https://github.com/multiplyco/rattrapante/blob/v0.2.0/native/reconciliation.patch) to that archive.
The four files under `rust/automerge` changed by the backport match
[upstream commit `ddbff5354`](https://github.com/automerge/automerge/commit/ddbff535407e4d28cd2a82eaf6c6add08caa3bdd)
byte for byte.

| Run | Result |
| --- | --- |
| Source tree, macOS ARM64, Corretto 27, `bb test` | 68 tests, 812 assertions, zero failures or errors |
| Packaged JAR, macOS ARM64, Corretto 25.0.2 | 68 tests, 812 assertions, zero failures or errors |
| Same JAR, Linux ARM64, Temurin 25 in Docker | 68 tests, 812 assertions, zero failures or errors |
| Same JAR, Linux x86-64, Temurin 25 under Docker emulation on ARM64 | 68 tests, 812 assertions, zero failures or errors |
| Patched Rust core, `cargo +1.90.0 test --locked -p automerge --features utf16-indexing --lib --tests` | 478 passed, one ignored, zero failures |
| Rust mark lookup, `cargo +1.90.0 test --locked -p automerge --features utf16-indexing,slow_path_assertions --test text -- get_marks` | 4 passed, zero failures |

The packaged runs used only test sources, dependency JARs and the assembled
JAR on the classpath. The README and usage skill examples passed on JDK 25.
`bb bindings` reproduced the checked-in stubs. `bb build`, `bb format:check`,
`bb lint`, `bb lint:reflection` and `bb version:check` passed. A local
`bb bench hello 1 3` run checked the migrated fixture only.

The initial emulated x86-64 ownership subprocess exceeded its 30-second limit.
GC logging showed thousands of timer-driven full collections during the same
3,000 reads. The test now schedules one concurrent collection per 50 reads
and still checks that native results are reclaimed. All final runs used the
original timeout. These are functional checks under emulation.

`bb interop` passed against stock Automerge JS 3.5.0. The JS harness reproduces
the wrong list suffix and checks that replaying overlapping spans creates
eight operations and changes subsequent typing. The JVM shortens the
JS-created parent list while retaining the marker ID, edits a separate run
of text, and saves the document. Reopening in JS and inserting at the internal
boundary preserves bold. Separate JVM tests cover deletion and replacement
of CRLF, emoji sequences and combining marks, rollback after nested writes,
conflict resolution, typed copies after GC, malformed buffers and merging
a historical content rewrite with a human edit. Insertion on both sides of
a JVM-created link in JS extends the surrounding strong mark only.

The packaged JAR also passed the document, rich-text, reconciliation and
sync checks against JS 3.6.0-alpha.0 in a separate directory. The only
assertion changed for that run was the JS `marksAt` expectation below,
since that prerelease includes the fix. The regular interop test stays
pinned to 3.5.0.

The new `marks-at` regression failed on the original native library both
before and after save/load. Stock JS 3.5.0 also returned no mark on the
`b` in `a😀bc` with a mark over UTF-16 offsets [1,4). The upstream backport
agrees with the ranges reported by `marks` and the formatted runs from
`span-index`. A separate JDK 25 check of the packaged JAR compared 2,028
lookups with expected values across 78 ranges, 13 valid boundaries and
two document states (live and reloaded). It covered overlapping marks,
surrogate pairs, a flag, a combining accent and a joined emoji sequence.
With `slow_path_assertions`, the Rust tests also compare indexed results
against the operation walk. They cover overlapping and removed marks,
historical reads, all four text encodings and lookups in a long document.

For a local timing check, each JAR ran in a fresh Corretto 25.0.2 JVM on
macOS ARM64 with a 128–512 MiB heap. The document held 100,000 ASCII
characters with the final four marked bold. After 2,000 lookups in a short
document and 50 at the target position, the median of 101 calls to
`(r/marks-at text 99999)` was 11.91 ms with the operation walk in
`a067f78` and 12.25 µs with the indexed backport. Each call checked the
returned map. These measurements cover a single lookup near the end of
that document.

A full save produced by the 0.1.1 JAR retains its history and marker ID
when edited in 0.2.0. Applying the captured delta to another copy preserves
the link boundary. The suite also checks 144 combinations of map and list
value replacements, rollback of an initialized marker replacement, and
rejection of malformed spans before mutation.

The marker tests distinguish the pinned value diff from the contract of
targeted edits. Rewriting `Red fox` / `jumps` to `Red` / `fox jumps` replaces
the second marker. Targeted insertion and deletion keep concurrent annotations
on the surviving paragraphs. A concurrent reader checked the ID against a
field written into each replacement marker. The combined index stayed usable
after the document was collected. The README example also retained its
original marker ID after a targeted change on a fork and merge.

Invalid change fixtures cover checksum, parse, trailing bytes and wrong chunk
type. Two distinct JS changes from actor `abcd` at sequence one exercise an
actual conflicting history. Unknown native errors remain unclassified.

Hydration copies visible content. Agent code still needs the originating
version to preserve concurrent edits. An initialized marker may hold rich
text in an attribute. Subsequent edits to that text require its own reference.
The corrections apply only to the local native build. No JS package,
external checkout or release was changed.

## Automerge 3.6.0 snapshot — 2026-12-18

The `js/automerge-3.6.0` tag resolves to
`bc2d09ef52672fc7b1453d249c2995e9345ea381` (Rust 0.13.0, C API 0.2.2).
The original block-parents reproduction failed on stock JS 3.5.0 and passed
on 3.6.0. The tagged Rust regression from #1810 passed with UTF-16 indexing.
Stock JS 3.6.0 still lost formatting on a later insertion after replaying
overlapping marks and left part of a combining sequence, flag, joined emoji
or CRLF on deletion. The native patch retains these two corrections.

The source suite on macOS ARM64 (Corretto 27) and the snapshot JAR on
macOS ARM64 (Corretto 25.0.2), Linux ARM64 and Linux x86-64 (Temurin 25)
each passed 73 tests and 907 assertions. Packaged runs used test sources,
the JAR and dependency JARs only. Both Linux libraries require glibc 2.34.
Under x86-64 emulation the GC subprocess initially exceeded its 30-second
timeout during concurrent Rust compilation. The same seed passed with
`-XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2` and the original timeout.

`bb interop` passed against official JS 3.6.0. A JVM-created view point
selected 12 instead of 14 at the same heads in JS. The JVM reopened the
JS-edited document, recovered both views and hid the JS author's edit.
Separate JVM tests cover delayed mask boundaries, local masks across sync,
concurrent view capture, changes rejected during a transaction, and reusing
a detached point after the source document is collected.

`bb bindings` generated 193 exact downcalls. `bb build`, `bb format:check`,
`bb lint`, `bb lint:reflection` and `bb version:check` passed.

### Replayable observations — 2026-12-18

The same live point at change one with a mask boundary at change two yielded
an empty diff on a lagging replica and a put after delivery. A historical
fork still omitted the field. `capture-observation` rejected that point as
`:pending-boundary` before delivery and `:boundary-outside-history` after.
Tests also cover a queued boundary, concurrent branches, explicit unmasked
reads and a mask with no visible changes.

The updated source and packaged JAR passed 82 tests and 1,117 assertions on
macOS ARM64. The JAR passed the same suite on Linux ARM64 and emulated
Linux x86-64 with the JVM settings above. The seven observation tests also
passed ten consecutive runs with fresh actor IDs. A seeded schedule of
30 edits across three authors compares the live content and conflict IDs
with forks after later masks, merges and a save/load round trip.

`bb interop` checked a JVM observation against the JS view, its clone and
the clone's materialized content. The new bridge brings the generated
downcall count to 194. Build, lint, formatting, reflection and version
checks passed.

### Actor attribution — 2026-12-18

`author-for-actor` resolves the same author across successive changes even
when `change-info` only reports an assignment on the first. Tests cover
anonymous actors, empty author bytes, invalid hex, rollback, delayed
dependencies, forks, merges, masking, save/load, sync and defensive copies
after GC. JS 3.6.0 resolved an actor from a JVM document and the JVM resolved
a two-byte JS actor using uppercase hex. Separate round trips also passed
with zero-byte and 33-byte actor IDs.

The source suite and packaged JAR passed 85 tests and 1,162 assertions on
macOS ARM64. The JAR passed the same suite on Linux ARM64 and emulated
Linux x86-64 with the JVM settings above. `bb bindings` generated 195 exact
downcalls. Build, JS interop, lint, formatting, reflection and version
checks passed.

## Rust 1.101.0 toolchain — 2026-12-25

Moved the native build from Rust 1.90.0 to 1.101.0. The Automerge source,
patches, Cargo lockfile and bridge are unchanged. No 1.101 Docker image had
been published, so the Linux build keeps its `rust:1.90.0-slim-bookworm`
digests and installs the pinned toolchain in the container.

| Run | Result |
| --- | --- |
| Source tree, macOS ARM64, Corretto 27 | 85 tests, 1,162 assertions, zero failures |
| Source tree, Linux ARM64, Temurin 25 in Docker | 85 tests, 1,162 assertions, zero failures |
| Source tree, Linux x86-64, Temurin 25 under Docker emulation on ARM64 | 85 tests, 1,162 assertions, zero failures |

Both Linux libraries still need glibc 2.34. On macOS, the generated C header
and the 195 exported symbols are identical between the two toolchains, and the
binding generator reproduced the checked-in stubs. JS 3.6.0 interop, lint,
formatting, reflection and version checks passed. The compiler reports 26 new
lint warnings in upstream crates and none in the bridge.

Local `script/bench.clj` medians for load, apply and save, from three alternating
runs per toolchain on a busy macOS ARM64 machine with a 128–512 MiB heap:
`note` took 11.7 ms on 1.90.0 and 10.3 ms on 1.101.0, and `history` took
24.6 ms and 22.9 ms. No release JAR was built or published.
