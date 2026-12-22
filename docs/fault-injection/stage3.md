# Stage 3: controlled Wildcat program experiment

Implemented and measured on 2026-12-14 (Europe/Copenhagen), in the uncommitted
worktree based on `fe9e5f24550085897e06d90c0d2c20791b6f2be5`. This is a
deterministic data-bit case study, with explicit controls and a fresh-system
replay. It is not a sampled vulnerability campaign.

## Program and independent expectations

The test uses ThreeCats, `CacheAdapter`, a 64-byte/two-way/16-byte-line
write-back/round-robin cache, and 64 bytes of backing memory. Separate runs use
added per-beat memory latencies 0 and 3. Each run elaborates a fresh system;
`DelayedMem` preloads all sixteen backing words with zero for this memory size.
Reset alone is not being used to clear arbitrary RAM contents.

The six instruction words are embedded in `FaultProgramTop.scala`, requiring no
assembler:

```asm
addi x1, x0, 0x123
sw   x1, 0(x0)
lw   x3, 0(x0)
lw   x4, 4(x0)
addi x10, x3, 0
ecall
```

The fault-free oracle is independently specified as x1 = x3 = x10 = `0x123`,
with x4 = 0. The fault target is data/set 0/way 0/bit 3. Host integer arithmetic
predicts `0x123 XOR (1 << 3) = 0x12b`; the faulted program must retain x1 =
`0x123`, return x3 = x10 = `0x12b`, and retain neighboring word x4 = 0. The
fault-free oracle remains unchanged. Classification compares the actual outputs
against that oracle, independently of the predicted corrupted result.

The full normal data-request order is checked: one full-word store to address 0,
one load from address 0, and one load from address 4. Every run performs exactly
four zero-valued backing read beats at addresses 0/4/8/12, has no backing writes,
and produces one cache miss followed by two hits in way 0.

## Marker, pause, and physical placement

The marker is the first completed **cache-side** store response for address 0,
not an instruction-fetch/decode event. `FaultProgramTop` consumes the adapter's
completed response while optionally delaying its acknowledgement to the CPU.
Consequently:

1. The stored data has committed and the cache/adapter can return to idle.
2. ThreeCats is still waiting for its store acknowledgement and remains stalled.
3. No target load has been issued, even if its instruction was prefetched.
4. The testbench can submit exactly one injection, consume its completion, and
   then release the CPU acknowledgement so normal execution resumes.

This respects ThreeCats' one-cycle request pulses; no request pulse is masked or
lost. The acknowledgement gate and all observation logic exist only in the test
top. `CacheAdapter.fault` and the optional test-top ports forward the production
cache protocol without adding a required port to disabled configurations.

At the marker, the test requires exactly one prior CPU data request and observes
the completed physical data write to set 0/way 0 with the entire line equal to
`0x123`. The cold lookup selects way 0. While the acknowledgement is held, the
cache and both adapter state machines must be idle, the target valid/dirty bits
must be true, and no new CPU data request is permitted. These observations and
the absence of intervening accesses establish stable target placement before
acceptance. `BoringUtils` exposes existing write-port signals and metadata only
inside the test top; it does not add a RAM port or edit storage.

The actual mutation cycle is sampled from the cache's data write enable/set/way/
line at the rising edge while injection is pending. The line written must be
exactly `0x12b`. This observation is independent of the completion response:
completion is deliberately backpressured for three additional sampling cycles.

## Controls and measured outcomes

Each latency case runs five fresh systems:

| Mode | Mutation | CPU ack delay | x10 | Stop cycle, latency 0 / 3 |
| --- | --- | --- | --- | --- |
| Injection disabled | None | 0 | `0x123` | 27 / 39 |
| Enabled, unused | None | 0 | `0x123` | 27 / 39 |
| Enabled, equal pause | None | 8 | `0x123` | 35 / 47 |
| Enabled, one fault | Bit 3 once | 8 | `0x12b` | 35 / 47 |
| Enabled, fault replay | Bit 3 once | 8 | `0x12b` | 35 / 47 |

Disabled and enabled-unused runs must have identical request, response, backing
traffic, data-write and cache-event timing, and termination. The equal-pause run
uses the measured acknowledgement delay of its faulted counterpart without
issuing a command. Its request/cache-event timing and response/termination cycles
match the faulted run, while its answer remains correct. The eight-cycle increase
therefore belongs to the instrumentation window for this program, rather than a
slowdown caused by data corruption.

Replay checks the entire recorded run, including mutation and completion edges,
against a fresh system. Replays are reproducibility checks, not independent
samples for estimating a fault rate.

Cycle 0 is the first rising edge after reset deassertion. Handshakes and the
write-enable pulse are sampled immediately before their edge.

| Added memory latency | Store marker | Requested / accepted | Applied | First completion observed | Completion consumed | CPU store ack | Target load requested |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 0 | 18 | 19 / 19 | 21 | 22 | 25 | 26 | 27 |
| 3 | 30 | 31 / 31 | 33 | 34 | 37 | 38 | 39 |

The completion becomes valid after the application edge; the table's first
observation is the next pre-edge sample. It is not a second application event.
The tested bounds are 200 cycles to the marker, 20 to acceptance, 20 to
application, 40 from acceptance to completion, and 1,000 overall. Missing events,
unstable placement, extra commands, or unexpected traffic fail the test with a
diagnostic rather than silently continuing a trial.

Both faulted runs and their replays complete without a hardware detector and
mismatch the fault-free outputs, so their classification is `incorrect_result`.
An applied injection acknowledgement is not an error-detection signal.

## Evidence artifacts and replay

From `integration/wildcat`:

```sh
sbt -batch "testOnly wildcat.FaultProgramSpec"
```

The test writes:

- `target/fault-injection/stage3/latency-0.jsonl` and `latency-3.jsonl`, five
  records each, with schema name `stage3-program-experiment`, version 1.
- A target manifest for every run, referenced by its SHA-256 identifier.
- Distinct test circuits under `test_run_dir/stage3-latency-<latency>-<mode>/`.

Records include revision/dirty flag, runtime/build versions, every cache
configuration parameter, workload inputs/oracle, trigger and handshake cycles,
actual outputs, control IDs, classification, and all CPU/cache/write/backing
events. Payloads use hexadecimal strings; cycles and addresses are JSON numbers.
`replayCommand` is the canonical command above, not a claim that the parent SBT
invocation was captured. Exact executed validation commands are recorded below.

Control records use injection status `not_applied` with reason
`control_no_command` and null injection cycles/classification. They stay outside
the applied-fault denominator. The JSON files contain completed, checked runs;
harness failures appear in ScalaTest/JUnit diagnostics. They do not yet implement
the complete Stage 4 campaign schema, failure recorder, resumption, or saved-trial
input path. A dirty source revision also requires preserving the accompanying
worktree patch; these records do not archive that patch automatically.

CI now selects the new suite and uploads the evidence directory alongside JUnit
reports. No remote CI run is claimed here.

## Validation

The local runtime is SBT 1.10.7, Scala 2.13.16, Chisel 6.7.0, ChiselTest 6.0.0,
and Homebrew Java 27.0.1.0.3 on macOS/arm64. This is not a Java 17 validation claim.

| Working directory | Command | Result |
| --- | --- | --- |
| `integration/wildcat` | `sbt -batch "testOnly wildcat.FaultProgramSpec adapter.CacheAdapterSpec"` | 34 passed, 2 suites; 16 s reported by SBT |
| `integration/wildcat` | `sbt -batch "testOnly adapter.* memory.DelayedMemSpec device.* wildcat.RegisterFileTest wildcat.DataMemoryStallTest wildcat.CachedProgramSpec wildcat.FaultProgramSpec"` | 51 passed, 7 suites; 35 s reported by SBT |
| `cache-generator` | `sbt -batch test` | 103 passed, 6 suites; 242 s reported by SBT |
| `integration/UART_TB` | `python3 -m unittest discover -v` | 1 passed |

The focused suite includes two program cases (ten fresh-system executions) and
32 adapter cases, including applied/rejected completion forwarding under
backpressure. The existing instruction-ROM dynamic-index warning remains. Test
observation also uses Chisel 6's deprecated `BoringUtils`, matching the existing
CPU observation approach; a future test-framework migration is separate work.

An independent Python JSON/SHA-256 check validated all ten experiment records and
their manifests, cache configurations, XOR changes, mutation/completion ordering,
output classifications, control relationships, and replay traces. All checks
passed. Local JUnit reports remain under each build's `target/test-reports/`.

## Scope of the finding

This establishes a causal, reproducible path from one precisely placed stored
cache data-bit upset to an incorrect Wildcat program result. It covers one
workload, one geometry/policy, and two backing-memory latencies. It does not
estimate which structures are most vulnerable, physical fault rates, parity
coverage, or synthesis overhead. Stage 4 adds independently checked workloads,
explicit target generation, replay/resumption, and campaign result handling.
