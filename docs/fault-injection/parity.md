# Word data parity: theory, implementation, and fail-stop experiment

## Purpose and configuration

This milestone detects errors in stored cache data and stops the pending
operation. The original Stage 0–3 fault-injection interface and experiment remain
available. General campaigns and automatic recovery are future work.

This document describes the data-only variant. The independently selectable
[metadata-parity extension](metadata-parity.md) protects tags and valid/dirty bits.

```scala
CacheConfig(
  capacityBytes = 64,
  lineBytes = 16,
  wordBytes = 4,
  memBeatBytes = 4,
  numWays = 2,
  writePolicy = WriteBack,
  enableFaultInjection = true,
  enableDataParity = true
)
```

Both feature flags default to false and are independent: parity can protect a
cache without an injection port. Configurations without parity retain the payload
RAM width and have no parity-error port or fatal-error registers.

## Why XOR detects a bit error

For a word with bits `d[0] ... d[W-1]`, store one even-parity bit:

```text
p = d[0] XOR d[1] XOR ... XOR d[W-1]
syndrome = stored_p XOR XOR(current_word)
```

The XOR of the unchanged data and its saved parity is zero. Changing any one
data bit toggles that XOR to one. Changing the parity bit alone also toggles it.
More generally, an odd number of flips in one word and its parity is detected;
an even number can cancel. Parity identifies an inconsistent word, not which
data bit is wrong or what its original value was.

The existing experiment stores `0x123`, which has four set bits and parity zero.
Flipping payload bit 3 changes the word to `0x12b`, which has five set bits.
Its recomputed parity is one; stored parity remains zero, so the load fails.
Flipping bits 0 and 1 together preserves parity and demonstrates the expected
blind spot. Faults in different words do not cancel each other's parity checks.

## Storage layout and overhead

Each way still has one synchronous data memory, with packed entries:

```text
| parity[word N-1] ... parity[word 0] | payload lineBits-1 ... 0 |
```

Word zero contains the lowest-addressed bytes. `dataParityBits` is
`wordsPerLine` when enabled and zero otherwise; `storedLineBits` is
`lineBits + dataParityBits`. Four 32-bit words use 128 payload bits plus four
parity bits. CPU addresses, tags, CPU data, backing-memory transfers, and payload
injection indices do not grow.

The parity storage overhead is one bit per word: 3.125% of data capacity for
32-bit words, or 16 bits for the 64-byte experiment. This excludes the sticky
error record and control logic. FPGA RAM allocation and inferred circuit area
need synthesis measurements; a storage-bit ratio is not an area or power result.

## Checks and legitimate updates

| Operation                               | Check                                                       | Parity update                                    |
| --------------------------------------- | ----------------------------------------------------------- | ------------------------------------------------ |
| Load hit                                | Requested word, before response                             | None                                             |
| Full-word store hit                     | Old word need not be checked because all bytes are replaced | Recompute touched word only                      |
| Partial store hit                       | Old touched word before retaining and merging bytes         | Recompute merged word only                       |
| Zero-mask store hit                     | None                                                        | Preserve all parity                              |
| Refill, including allocating store miss | Backing memory is trusted by this fault model               | Encode all installed words after any store merge |
| Dirty eviction                          | Every word sent, before issuing a write request             | None                                             |
| Clean eviction or invalid victim        | None; old contents can be discarded                         | New refill is encoded                            |
| Data injection                          | No immediate check                                          | Preserve every stored parity bit                 |
| Parity injection                        | No immediate check                                          | Toggle only the targeted parity bit              |

The cache physically writes a whole line on a store hit. The implementation
therefore carries forward the saved parity of every untouched word. Regenerating
parity for all old data would hide corruption in words the store never changed.
Zero-mask stores must preserve parity for the same reason. Their existing
allocation/dirty behavior remains the normal cache's behavior.

A partial store checks the entire old word, including bytes about to be
overwritten. This conservative policy matches word-level protection; some such
errors could have been masked by the store. A full-word overwrite can mask an
earlier error without reporting it. Detection is checked when data is consumed,
not continuously when a bit changes.

Dirty tracking is still per line. Since write-back sends the entire line, it
checks every outgoing word, including words not individually modified. A bad
victim is detected before `memWriteReq`, so no part of that line reaches backing
memory and no replacement or incoming refill occurs.

## Why the CPU stops

The controller computes a mismatch during `sCompare`, using the synchronous RAM
outputs for the accepted request. In that same cycle it suppresses the response,
data/tag writes, replacement updates, and normal state transitions. After the
rising edge it holds a sticky error flag and the first error's request address,
affected line address, way, word index, and context. Checking only the registered
flag would be one cycle late and could allow a bad hit response to escape.

The optional `Valid[ParityErrorInfo]` output passes through `CacheAdapter`.
Its context identifies load, partial store, or write-back; a write-back reports
the victim line address and lowest failing word. The eleven normal cache state
encodings are unchanged. The cache blocks both CPU and injection requests until
reset, and the report cannot be cleared by consuming an injection completion.

ThreeCats already stalls its pipeline while waiting for a data acknowledgment.
The failing access never receives one, so its load destination does not update
and later instructions cannot advance. This is a fail-stop stall observed by
the experiment, not the CPU's normal `ecall` stop signal or a software exception.
An external system using this cache must observe the error output to distinguish
the intentional stop from a timeout.

Reset clears valid/dirty bits and the fatal flag, not data/tag/parity RAM. Error
fields are meaningful only while valid. Invalid RAM is ignored; the next refill
overwrites the stored payload and parity before making the line valid.

## Fault target and manifest compatibility

Target code `4`, `FaultStructure.dataParity`, is supported only with parity
enabled. Its `bit` field is a word index in `[0, wordsPerLine)`. Data target code
0 still selects only payload bits. Codes 0–3 and all command/status fields retain
their meanings; codes 5–7 remain reserved. Both payload and parity mutations use
the existing read/modify/write sequence and commit at acceptance plus two edges.

Manifest schema version 2 introduced `enableDataParity` and conditional data-parity
targets. Version 3 added `enableMetadataParity` and its
conditional check-bit targets. The identifier includes these settings. Existing
Stage 3 and data-parity evidence remain separately named and versioned;
regenerating their manifests now produces version 4 and new identifiers.

## Tests and program evidence

From `cache-generator`:

```sh
sbt -batch "testOnly cache.DataParitySpec"
sbt -batch test
```

The parity suite uses independent host population counts and test-only raw RAM
observations. It sweeps every payload bit in a representative 128-bit line,
checks every parity bit, verifies that untouched storage survives, and tests
fault-free traffic, stalls, partial stores, dirty/clean eviction, replacement
policies, reset, invalid entries, malformed commands, and parity's even-bit limit.
Extra observation ports are confined to the test subclass.

From `integration/wildcat`:

```sh
sbt -batch "testOnly wildcat.ParityProgramSpec"
```

This test reuses the completed-store acknowledgment gate from Stage 3, with
destination registers explicitly initialized to sentinels. A fresh system is
used for every run. Memory latencies 0 and 3 each run these six cases:

| Run                                      | Expected outcome                                                          |
| ---------------------------------------- | ------------------------------------------------------------------------- |
| Unprotected control                      | Completes with `x3 = x10 = 0x123`                                       |
| Protected, injection unused              | Same output and cycle count as unprotected control                        |
| Unprotected, payload bit 3 flipped       | Completes incorrectly with `x3 = x10 = 0x12b`                           |
| Protected, equal pause without injection | Completes correctly                                                       |
| Protected, identical payload fault       | Reports a load parity error; no load acknowledgment or destination update |
| Protected, fresh replay                  | Reproduces injection, detection, requests, and outputs                    |

The injected write port independently proves the physical upset. Faults in both
protection modes must have identical marker, acceptance, application, completion,
and CPU store-ack cycles. The protected trial checks stable sentinels and no
further data requests, writes, acknowledgment, or `ecall` for 16 cycles after
detection. Waits are bounded; absence of a report is a test failure, not evidence
of detection.

Observed on 2026-12-19 with ChiselTest 6.0.0's default Treadle2 simulator:

| Added memory latency | Fault-free completion, parity off/on | Injected completion, parity off | Fault applied | Protected detection        |
| -------------------- | ------------------------------------ | ------------------------------- | ------------- | -------------------------- |
| 0                    | 30 / 30                              | 38, incorrect result            | 24            | 32, no load acknowledgment |
| 3                    | 42 / 42                              | 50, incorrect result            | 36            | 44, no load acknowledgment |

Cycles are the test top's rising-edge counter, including the initialized-register
prefix. Both equal-pause controls completed correctly, and both protected replays
matched all recorded events. Equal fault-free cycle counts establish no added
cycles for this program; they do not establish an unchanged maximum clock rate.

Artifacts live in `integration/wildcat/target/fault-injection/parity/`:
`latency-0.jsonl`, `latency-3.jsonl`, and per-run target manifests. The distinct
`parity-program-experiment` schema version 1 records protection, revision,
environment, expected outputs, target, observed injection/detection cycles,
request/response traces, and control IDs. A detected trial has execution status
`detected_stop`, classification `detected_error`, and output comparison
`not_completed`. A stopped trial is not compared as a completed incorrect result
or counted as a timeout. CI runs both the standalone suite and paired program
test and uploads the evidence.

## What this establishes and its limits

Validation on 2026-12-19 used Homebrew Java 27.0.1.0.3, Scala 2.13.16,
SBT 1.10.7, Chisel 6.7.0, and ChiselTest 6.0.0 with Treadle2. Java 17 remains
the CI configuration; it was not the local runtime for these results.

| Directory               | Commands                                                                                                                                                                                             | Result                                                                    |
| ----------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------- |
| `cache-generator`     | `sbt -batch test`, then `sbt -batch "testOnly cache.DataParitySpec"`                                                                                                                             | 103 existing tests and all 25 final parity tests passed                   |
| `integration/wildcat` | `sbt -batch "testOnly adapter.* memory.DelayedMemSpec device.* wildcat.RegisterFileTest wildcat.DataMemoryStallTest wildcat.CachedProgramSpec wildcat.FaultProgramSpec wildcat.ParityProgramSpec"` | 53 tests passed, including 12 fresh parity-program runs in two test cases |
| `integration/UART_TB` | `python3 -m unittest discover -v`                                                                                                                                                                  | 1 test passed                                                             |

The cache total counts distinct cases across the full regression and final
focused run. The latest cache suite reports contain 128 cases and no failures.
The full regression reported 252 seconds, the final parity suite 23 seconds,
and the integration regression 28 seconds. Existing instruction-ROM dynamic
index-width warnings appeared in integration tests. JSON parsing, manifest
identifier verification, protection-to-target binding, detected-stop
classification, and `git diff --check` also passed.

These tests establish exact stored-bit mutation, correct parity maintenance,
suppression of a bad operation, and one reproducible program-level conversion
from an incorrect result to a detected stop. They do not measure workload-wide
vulnerability, physical fault rates, energy, timing, or synthesized area.

The data-only variant covers cache data and its check bits. Tags and valid/dirty
metadata are trusted unless the independent metadata protection is enabled.
Error registers, controller logic, CPU, and backing memory remain trusted in
both variants. Metadata injection does not become covered by enabling data
parity alone. Resetting after a fatal error can discard dirty data, so reset
is a restart boundary rather than a recovery procedure.

The design follows the detection/correction separation in Manoochehri et al.,
*Extremely Low Cost Error Protection with Correctable Parity Protected Cache*,
IEEE TC 2014, DOI 10.1109/TC.2013.117, Sections 3 and 5, and the checking/granularity
discussion in Ko et al., *Guidelines to Design Parity Protected Write-back L1 Data
Cache*, DAC 2015, DOI 10.1145/2744769.2744846. The partial-store rule is our explicit
adaptation for byte masks. CPPC correction registers, per-word dirty tracking, and
recovery scans are not part of this milestone. The papers' reported energy and
reliability improvements are not results measured on our cache.

The integrated four-region injector uses `faultInjection = true` and `io.fault`.
The retained command/response experiment uses `enableFaultInjection = true` and
`io.legacyFault`. Manifest version 4 distinguishes the two and their mutation
timings. See [the current interface contract](interface.md).
