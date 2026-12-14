# Stage 0 baseline and Stage 1 validation

Recorded on **2026-12-14** (Europe/Copenhagen).

This is the historical Stage 0/1 checkpoint. See [stage2.md](stage2.md) for the
subsequent tag/metadata implementation and its validation.

## Baseline provenance

- Repository revision: `fe9e5f24550085897e06d90c0d2c20791b6f2be5` (`main`).
- Before implementation, tracked files were clean; the supplied `docs/` directory
  was untracked. Baseline commands ran against the original cache implementation.
- Host: macOS 15.8.3, build 24H241; Darwin 24.6.0, arm64.
- SBT: 1.10.7; Scala: 2.13.16; Chisel: 6.7.0; ChiselTest: 6.0.0.
- Actual SBT runtime reported by its startup banner: **Homebrew Java 27.0.1.0.3**.
  The shell's `java -version` instead reports Oracle 1.8.0_513. Neither is the
  Java 17 configuration documented for CI; these results establish the local
  baseline, not a claim that Java 17 was tested during this implementation.

Commands below ran from the specified working directory.

| Working directory | Command | Result before source changes |
| --- | --- | --- |
| `cache-generator` | `sbt -batch test` | **72 passed**, 4 suites; 209 s reported by SBT |
| `integration/wildcat` | `sbt -batch "testOnly wildcat.CachedProgramSpec"` | **8 passed**, 1 suite; 12 s reported by SBT |

No baseline test failures occurred. Each Wildcat program elaboration emitted an
existing `InstructionROM.scala:15` warning: a 30-bit dynamic index addresses a
seven-entry instruction vector (expected width 3). The tests still completed and
checked x10 = `0x123`. That ROM warning is unrelated to injection and is retained.

The fixed initial development geometry and exact command/completion, cycle,
and future JSONL result contracts are recorded in [interface.md](interface.md).

## Implemented Stage 1 verification

Implementation is an uncommitted patch on the baseline revision above. The
standalone cache's `FaultInjectionSpec` uses normal accesses to place known words
in every physical line of the 64-byte, two-way, write-back/round-robin cache.
Lowest-invalid-way allocation fixes placement without internal pokes.

The unit tests check:

- Set 0 / way 0 / bit 3 changes exactly by XOR `0x8`, remains changed across
  repeated reads, and returns to the original value after the same injection.
- Every other word in the line and every neighboring resident line remains
  unchanged, with all readbacks hitting the initialized cache storage.
- First/last line bits, every set/way, direct-mapped and one-set caches, one-word
  lines, and 64-bit words. Fault-free expected values are never modified to match
  the DUT's corrupted output.
- Command latching, priority over a simultaneous CPU request, requests waiting
  during injection, one update despite held command valid, stable/stalled
  completion, and acceptance only after an active refill/CPU response finishes.
- Unsupported targets and invalid set/way/bit values are rejected without
  storage changes; fresh valid commands still work after rejection.
- Clean lines stay clean, dirty lines stay dirty and write corrupted stored data
  back on eviction, and round-robin victim order is unaffected.
- Reset clears pending work/completion and permits fresh commands. Readbacks
  after reset use a fresh refill; they are not evidence that reset restored RAM.

| Working directory | Command | Result after implementation |
| --- | --- | --- |
| `cache-generator` | `sbt -batch "testOnly cache.FaultInjectionSpec"` | **11 passed**, 1 suite; 9 s reported by SBT |
| `cache-generator` | `sbt -batch test` | **83 passed**, 5 suites; 267 s reported by SBT (72 existing + 11 new) |
| `integration/wildcat` | `sbt -batch "testOnly adapter.* memory.DelayedMemSpec device.* wildcat.RegisterFileTest wildcat.DataMemoryStallTest wildcat.CachedProgramSpec"` | **48 passed**, 6 suites; 30 s reported by SBT |
| `integration/UART_TB` | `python3 -m unittest discover -v` | **1 passed** |

The integration regression retained the existing ROM index warning (including a
three-instruction ROM in `DataMemoryStallTest`) and reported two existing Chisel
deprecations during test recompilation. No integration test failed.

Inspection of the emitted low FIRRTL for the enabled fixed-target test showed
exactly one reader and one writer for each `dataMem` way, with no added memory
write port. The disabled direct-mapped test's emitted circuit contained no fault
port or injection state. These are elaboration observations, not synthesis area
or timing measurements. Local reports are written under each build's
`target/test-reports/`; emitted test circuits are under `test_run_dir/`.

## Remaining work at the Stage 1 checkpoint

Stage 2 adds tag/valid/dirty mutation paths and exact mutation evidence. Stage 3
forwards the interface through Wildcat and establishes a deterministic program
window. Campaign recording, workload outcome statistics, measured hardware
overhead, and parity have not been implemented or measured here.
