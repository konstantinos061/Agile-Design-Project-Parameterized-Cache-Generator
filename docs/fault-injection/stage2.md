# Stage 2: tag and metadata injection

This is the Stage 2 checkpoint. The subsequent controlled Wildcat experiment is
recorded in [stage3.md](stage3.md).

Implemented and validated on 2026-12-14 (Europe/Copenhagen), as an uncommitted
extension of the Stage 0/1 work on revision
`fe9e5f24550085897e06d90c0d2c20791b6f2be5`. The original baseline and local
toolchain are recorded in [baseline.md](baseline.md): SBT 1.10.7, Scala 2.13.16,
Chisel 6.7.0, ChiselTest 6.0.0, and SBT's Homebrew Java 27.0.1.0.3 runtime.

## Implemented behavior

- Commands support data, tags, valid bits, and dirty bits, with stable structure
  encodings 0–3. Encodings 4–7 are rejected. Tag bit limits use the actual tag width;
  valid and dirty targets accept only bit zero.
- Tag injection shares the tag RAM's existing read and write ports with normal
  lookup/refill. Data keeps its shared ports. Valid/dirty injection toggles the
  selected register. Every accepted supported command commits at N + 2 and blocks
  CPU requests until completion is consumed, preserving Stage 1 timing.
- Commands do not change unrelated storage or replacement metadata and do not
  emit normal hit/miss, write-back, write-through, or eviction events.
- `CacheConfig.faultTargets` supplies the common target description used for
  hardware validation and manifest generation. `FaultManifest` emits a versioned
  JSON manifest containing every configuration parameter, command widths,
  per-structure populations, and a reproducible SHA-256 identifier.

The public protocol and generation command are documented in
[interface.md](interface.md). No production debug port or external fault-injection
framework dependency was added.

## Exact mutation evidence

`ObservedFaultCache` exists only in `FaultMetadataSpec.scala`. It subclasses the
production cache and adds a synchronous observation read port to each data/tag
memory, plus aligned captures of valid/dirty registers. Sampling is permitted only
while the cache and injection interface are quiescent. It has no storage write
operation; all injections still use the public command interface.

Each physical line is initialized by ordinary CPU reads, with normal stores
dirtying alternating lines. The first snapshot is checked against independently
calculated data, tags, and metadata. For every set/way and target structure, the
first and last legal bit are injected (one case when those coincide). A full
before/after comparison requires exactly that one bit to differ across all four
structures. A second injection must restore the entire snapshot. Final normal
CPU reads verify the restored data and resident mappings.

| Geometry | Capacity | Line / word bytes | Ways / sets | Address / tag bits |
| --- | --- | --- | --- | --- |
| Development | 64 B | 16 / 4 | 2 / 2 | 32 / 27 |
| Direct-mapped | 64 B | 16 / 4 | 1 / 4 | 32 / 26 |
| One set | 64 B | 16 / 4 | 4 / 1 | 32 / 28 |
| One word per line | 16 B | 4 / 4 | 4 / 1 | 32 / 30 |
| One-bit tag | 64 B | 16 / 4 | 2 / 2 | 6 / 1 |
| Tag wider than data line | 4 B | 1 / 1 | 4 / 1 | 64 / 64 |

The extra observation ports are test instrumentation. Separate inspection of the
plain production cache's emitted low FIRRTL confirms one reader and one writer
per data/tag memory. Do not use the observer circuit to estimate hardware overhead.

## Behavioral and protocol evidence

The 20 new tests demonstrate:

- Clearing valid converts a resident hit to a refill; setting valid on a previously
  initialized, deliberately invalidated line restores access without refilling.
- Clearing dirty drops a modified value on eviction. Reload returns the unchanged
  backing-memory value, while the independent fault-free oracle still expects the
  stored value. Setting dirty on a clean line causes an unnecessary write-back.
- Changing the first or last tag bit creates a false hit at the changed address
  and a miss at the original address. A distinct stored pattern makes the false
  hit observable even where the backing-memory initializer repeats.
- A corrupted dirty tag redirects eviction writes to the wrong backing address.
- Invalid set/way/bit values and reserved structures leave all observed storage
  unchanged. Validation precedence is preserved when several fields are invalid.
- Latched command fields, held input valid, response backpressure, and a pending
  injection during a stalled dirty eviction/refill preserve the protocol.
- Reset before RAM commit cancels the update; reset after commit discards a pending
  completion while retaining changed RAM contents. Valid/dirty registers clear
  through normal cache reset behavior.
- Round-robin, tree PLRU, and seeded random replacement match the fault-free
  reference after paired injections restore each target without normal accesses
  between them.

An initial run passed 19/20 new tests: the highest-tag-bit false-hit test's two
addresses had equal values under the deterministic backing-memory initializer.
The test was strengthened by normally storing a distinct value before injection.
The corrected focused run passed all 31 data/tag/metadata tests. This was a test
setup issue; no hardware workaround or golden-model relaxation was introduced.

## Executed validation

| Working directory | Command | Result |
| --- | --- | --- |
| `cache-generator` | `sbt -batch "testOnly cache.FaultInjectionSpec cache.FaultMetadataSpec" "runMain cache.GenerateFaultManifest"` | 31 tests passed, 2 suites; test task 15 s; manifest generated |
| `cache-generator` | `sbt -batch test` | 103 passed, 6 suites; 229 s reported by SBT (83 previous + 20 new) |
| `integration/wildcat` | `sbt -batch "testOnly adapter.* memory.DelayedMemSpec device.* wildcat.RegisterFileTest wildcat.DataMemoryStallTest wildcat.CachedProgramSpec"` | 48 passed, 6 suites; 23 s reported by SBT |
| `integration/UART_TB` | `python3 -m unittest discover -v` | 1 passed |

The generated manifest was independently parsed with Python's JSON library and
its SHA-256 recomputed after removing the identifier line. The development
geometry has command widths 3/2/2/8, and physical data/tag/valid/dirty populations
512/108/4/4 bits, respectively. All checks passed. This describes available
physical targets, not a measured vulnerability rate or a cache occupancy trace.

The Wildcat regression retained the pre-existing `InstructionROM.scala:15` dynamic
index-width warning. All selected integration tests completed successfully.

All selected regressions passed. Test reports remain in the corresponding
`target/test-reports/` directories; test circuits are in
`test_run_dir/`. The generated manifest is
`cache-generator/target/fault-injection/target-manifest.json`.

## Next milestone at the Stage 2 checkpoint

Stage 3 forwards the interface through the Wildcat adapter and adds a bounded,
one-shot event scheduler, CPU gating, and the fault-free/equal-pause controls.
There is not yet a faulted Wildcat program run or a campaign result. Parity and
measured synthesis overhead remain later work.
