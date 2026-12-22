# RTL Fault Injection and Reliability Evaluation of a Parameterized Cache

## Purpose and status

This document records the proposed project, decisions from the planning discussion,
and a repository-specific implementation plan. It is intended for the three-person
project team and for an LLM continuing the implementation.

**Stages 0–3 are implemented.** The shared cache has an optional data/tag/
valid/dirty storage injection interface, disabled by default, with deterministic ChiselTest
coverage. See the [baseline and validation record](baseline.md) for executed
commands and the [interface contract](interface.md) for exact names, encodings,
timing, and the agreed future trial-record format. The [Stage 2 record](stage2.md)
describes exact storage observation and metadata behavior tests. The
[Stage 3 experiment](stage3.md) forwards injection through Wildcat and demonstrates
a predicted program error with fault-free and equal-pause controls. Campaign
execution remains planned. Optional word data parity now detects errors and
stalls the failing operation until reset; see the [parity theory and implementation](parity.md)
for configuration, checking rules, limitations, and the paired Wildcat experiment.

Optional tag/valid/dirty parity is also implemented. It checks metadata before
lookup effects, including valid bits that currently read zero, and provides a
physical-location error report. See [metadata parity](metadata-parity.md) for
the theory, independent configuration, fault targets, tests, and scope. General
campaigns and measured hardware overhead remain Stage 4–5 work.

The four-region hook from `feature/fault-injector` is integrated with parity and
retains its public `faultInjection` option and `io.fault` port. The earlier
command/response injector is retained as optional `io.legacyFault` for regression
and check-bit experiments. Parity definitions and storage mutation are separated
from both injector protocols. See the [injector integration guide](injector-integration.md) for the
common internal hook, the actual four-region adapter, and its validation.

The agreed starting direction is ChiselTest, launched through SBT. Cocotb and FPGA
testing are outside the initial scope. The interface contract above resolves the
original proposals below; later stages must extend it consistently.

The [related-work and adoption review](related-work.md) compares NAIL, Chiffre,
and the Scala FIRRTL compiler. Its target-description recommendation is implemented
in Stage 2; Stage 3 implements one bounded event scheduler and its controls.
Broader campaigns and evaluation remain in Stages 4–5. These improvements add no
external framework dependency.

## Project description

Extend the Chisel cache generator with an optional, runtime-controlled mechanism
that flips one stored bit. Run small programs on Wildcat in RTL simulation and
compare faults in data, tags, valid bits, and dirty bits. Classify execution results
and explain which structures are most vulnerable under the selected workloads and
sampling methodology. Parity-based detection is an optional extension.

The contribution is a validated cache reliability case study on Wildcat, with
precise storage-upset semantics, replayable experiments, and comparisons across
cache structures. General Chisel fault-injection frameworks already exist; the
report should explain how their ideas inform this narrower study.

### Objectives and deliverables

- Reproducible, runtime-controlled single-bit fault injection.
- A Chisel cache with an optional injection interface, disabled by default.
- Tests demonstrating that each injection changes exactly the intended bit.
- Small Wildcat programs with independently checked expected outputs.
- Automated experiments and machine-readable result records.
- A report covering methodology, findings, hardware overhead, and limitations.
- Optionally, a parity-protected variant and comparison with the unprotected cache.

The study models storage upsets. It does not measure real hardware fault rates,
radiation susceptibility, or resistance to a physical attack.

## Existing repository and simulation setup

| File | Current role |
| --- | --- |
| [`model.scala`](../../cache-generator/src/main/scala/model.scala) | `CacheConfig`, request/response bundles, `CacheIO`, statistics, controller state enum |
| [`CacheProtection.scala`](../../cache-generator/src/main/scala/CacheProtection.scala) | Injector-independent parity definitions and equations |
| [`CacheStorageMutation.scala`](../../cache-generator/src/main/scala/CacheStorageMutation.scala) | Cache-owned raw bit-mutation contract |
| [`fault/CacheFaultHook.scala`](../../cache-generator/src/main/scala/fault/CacheFaultHook.scala) | Four-region injector adapter from the base branch |
| [`FaultInjection.scala`](../../cache-generator/src/main/scala/FaultInjection.scala) | Existing optional injector protocol and controller adapter |
| [`cache.scala`](../../cache-generator/src/main/scala/cache.scala) | Shared `SetAssociativeCache`, legacy one-way wrapper, standalone generator |
| [`testCache.scala`](../../cache-generator/src/test/scala/testCache.scala) | Existing standalone cache test utilities; inspect `CacheHarness` before extending it |
| [`SetAssociativeCacheSpec.scala`](../../cache-generator/src/test/scala/SetAssociativeCacheSpec.scala) | Geometry, replacement, stores, eviction, and backpressure tests |
| [`cache_adapter.scala`](../../integration/wildcat/src/main/scala/adapter/cache_adapter.scala) | PipeCon bridge that instantiates the shared cache |
| [`CachedProgramSpec.scala`](../../integration/wildcat/src/test/scala/wildcat/CachedProgramSpec.scala) | `CachedProgramTop` and a self-contained ThreeCats/cache program test |
| [`FaultProgramTop.scala`](../../integration/wildcat/src/test/scala/wildcat/FaultProgramTop.scala) | Test-only completed-store gate and physical write-port observations |
| [`FaultProgramSpec.scala`](../../integration/wildcat/src/test/scala/wildcat/FaultProgramSpec.scala) | Controlled Wildcat data upset, controls, fresh-system replay, and evidence records |
| [`LittleCat.scala`](../../integration/wildcat/src/main/scala/wildcat/pipeline/LittleCat.scala) | System integration and hardware generation |
| [`asm/bench`](../../integration/wildcat/asm/bench) | Existing assembly benchmarks; assess their termination and output checks before reuse |

The cache is blocking: it handles one CPU request at a time. Tags and data use
per-way `SyncReadMem` storage; valid and dirty bits are register vectors indexed
by set and way. Store hits and refills share a data write port in each way.

Existing `CachedProgramTop` connects instruction ROM, a ThreeCats CPU, the cache
adapter, and delayed backing memory. It exposes CPU registers, a stop signal, and
a write-back count. CPU observation currently uses `BoringUtils` in the test top.
It is a suitable starting point for ChiselTest integration, not an already existing
fault campaign harness.

### Run the current baseline

Prerequisites documented by the repository: Java 17 and SBT 1.10.7. The builds use
Scala 2.13.16, Chisel 6.7.0, and ChiselTest 6.0.0.

From the repository root:

```sh
cd integration/wildcat
sbt -batch "testOnly wildcat.CachedProgramSpec"
```

The current suite tests both write policies, round-robin and tree PLRU replacement,
and added memory latencies of 0 and 3 cycles: eight cases. It uses a 64-byte,
two-way cache with the default 16-byte line size. Its embedded program stores
`0x123`, causes eviction, reloads the value, copies it to register x10, and executes
`ecall`. The test checks x10 and a 1,000-cycle completion bound.

This program is embedded as instruction words, so this test does not require a
RISC-V assembler. Assembly benchmark builds do require the toolchain documented
in the repository README.

To run standalone cache tests, from the repository root:

```sh
cd cache-generator
sbt -batch test
```

For broader integration regression, from `integration/wildcat`:

```sh
sbt -batch "testOnly adapter.* memory.DelayedMemSpec device.* wildcat.RegisterFileTest wildcat.DataMemoryStallTest wildcat.CachedProgramSpec wildcat.FaultProgramSpec wildcat.ParityProgramSpec wildcat.MetadataParityProgramSpec wildcat.HookParityProgramSpec"
```

`make run` invokes the RISC-V instruction-set simulator, not the cache RTL. It can
help independently check a program, but it cannot evaluate cache storage faults.
Generating SystemVerilog with a hardware-generation target also does not execute
a simulation. Use ChiselTest for this study.

For debugging, add `withAnnotations(Seq(WriteVcdAnnotation))` to a ChiselTest
invocation and inspect the resulting files under the project's `test_run_dir`.
Waveform generation should be optional during campaigns because it adds overhead.

## Meaning of configuration

An RTL configuration selects the generated hardware: capacity, line size,
associativity, write policy, replacement policy, and optional protection/features.
Experiment settings select a fault target, application time, workload, and seed.
Keep these concepts separate in code and result records.

Start with this explicit configuration:

```scala
CacheConfig(
  capacityBytes = 64,
  addrWidth = 32,
  lineBytes = 16,
  wordBytes = 4,
  memBeatBytes = 4,
  numWays = 2,
  writePolicy = WriteBack,
  replacementPolicy = RoundRobin
)
```

This has four physical lines, two sets, two ways, four words per line, and 128
data bits per line. Its tag width is 27 bits. Use configuration-derived widths
in code; do not hardcode these values into the reusable implementation.

## Fault model

- One injection command toggles exactly one selected stored bit using XOR.
- The changed value persists until normal cache activity overwrites it.
- A command does not continuously force the bit or repeatedly toggle it.
- The initial campaign injects one fault per independently reset run.
- Targets are data, tags, valid bits, and dirty bits.
- Instruction ROM, backing memory, replacement state, and controller logic are
  excluded from the initial fault model.
- Initial injection acceptance occurs only at a cache idle boundary. The injection
  may temporarily block CPU requests while it performs its update.
- Testbench delays caused by injection are part of the experimental mechanism and
  must be recorded and considered when comparing execution cycles.

For example, `42 XOR (1 << 3) = 34`. Bit zero is the least significant bit.
For data, bit index zero means the least significant bit of the stored line:
`lineBit = wordIndex * cfg.wordBits + wordBit`. Tags also use least significant
bit numbering. Valid and dirty targets each have only bit index zero.

Different flip directions have different consequences. Clearing a valid bit can
turn a hit into a miss. Setting an invalid bit can expose stale/uninitialized
storage. Clearing a dirty bit can lose a modified value on eviction. Setting a
clean line dirty can cause an unnecessary write-back. Data and tag faults may be
masked, propagate silently, or disrupt execution depending on later accesses.

Do not inject into uninitialized data/tag storage in the initial experiments.
For invalid-to-valid tests, first initialize the physical line, then deliberately
make it invalid through the test mechanism. Document that setup sequence.

## Proposed injection interface and implementation rules

### Public contract

Add an elaboration option such as `enableFaultInjection: Boolean = false` to
`CacheConfig`. When disabled, omit the injection port and injection-specific
state/logic through Scala elaboration where practical. Existing users should
continue to build without supplying new inputs.

Use a Decoupled command and a Decoupled completion response. Suggested command:

| Field | Meaning |
| --- | --- |
| `structure` | Data, tag, valid, or dirty |
| `set` | Physical set index |
| `way` | Physical way index |
| `bit` | Bit index within the selected structure |

Suggested completion response: a status indicating applied or rejected, with a
rejection reason. Exact bundle/class names are implementation choices. With one
outstanding command, a transaction ID is unnecessary in hardware; the test runner
can assign IDs to trial records.

### Required behavior

1. A command is accepted only on `valid && ready`. Latch every command field then.
2. Allow only one outstanding command, including an unconsumed completion.
3. Give a pending injection priority over a simultaneous CPU request at an idle
   boundary. Never acknowledge both in a way that permits conflicting accesses.
4. Finish the current cache transaction before accepting an injection. Injection
   can wait indefinitely if the environment prevents that transaction completing;
   the testbench must apply a bound and report the reason.
5. After acceptance, block normal cache requests until the storage update finishes.
6. Emit completion only after the actual storage write/toggle commits. Hold its
   valid and payload stable until the testbench accepts it. The implementation
   may keep CPU requests blocked until completion is consumed for a simple contract.
7. Reject unsupported structure encodings and out-of-range set/way/bit values
   without touching storage. If malformed commands are accepted at the input,
   they must receive a rejection completion, not silently vanish.
8. Reset cancels outstanding injection work and clears completion state. The cache's
   existing reset behavior remains the reference for normal storage initialization.
9. Injection must not update replacement metadata or count as a CPU hit/miss,
   write-through, or backing-memory write-back event.

Use minimum width one for index fields when the geometry has one set or one way.
Choose a bit-index width that can represent both the largest supported index and
invalid values for validation. Validate against the selected structure's actual
width, not only the common field width.

### Synchronous memory implementation

Valid/dirty flips can update the selected register bit. Data/tag flips require a
synchronous read followed by a write of `oldValue XOR oneHotMask`. A small separate
injection FSM is a reasonable approach. Keep the existing eleven normal cache
state encodings stable: telemetry and its decoder depend on them.

Arbitrate injection and normal reads/writes explicitly. Route the latched injection
set into the relevant memory address and the latched way into write selection.
The existing data write address uses the CPU request index; it cannot be reused
unchanged for an arbitrary injection target. Avoid casually adding another
independent memory write port. Preserve unaffected bits in the whole-line/tag write.
Prevent read-during-write collisions rather than relying on unspecified behavior.

Changing only the CPU response or a temporary lookup register is not a storage
injection. Direct simulator edits of internal signals are outside this first
implementation; the test must drive the public interface.

## Implementation stages and acceptance criteria

### Stage 0: establish the baseline (implemented)

- Run the existing cache and self-contained Wildcat suites.
- Record the revision, environment, commands, and any existing failures.
- Use one fixed write-back/round-robin geometry for initial development.
- Agree on command, completion, result format, and cycle numbering before dividing work.

**Done when:** baseline results are recorded and the shared interface contract is clear.

### Stage 1: one deterministic data-bit injection (implemented)

- Implement the optional interface and data read/modify/write path.
- Add a proposed `FaultInjectionSpec` under the cache test sources.
- Initialize the selected line with a known pattern through normal cache accesses.
- Use deterministic placement so the intended set and way are known.
- Verify the original value, request data/set 0/way 0/bit 3, and wait with a bound
  for successful completion.
- Read back and verify the exact expected XOR difference. Check every other word
  in the line and representative neighboring lines remain unchanged.
- Inject the same bit again and verify the original value returns.
- Include first/last data-bit boundaries, other sets/ways, and normal requests
  arriving while injection is in progress.

The fixed target belongs in the Scala test, not permanently in the cache hardware.
SBT launches the test; it does not itself implement the bit flip.

Run the implemented tests from `cache-generator`:

```sh
sbt -batch "testOnly cache.FaultInjectionSpec"
```

The tests also cover protocol safeguards needed by the first data implementation:
latched commands, response backpressure, CPU arbitration, rejection, and reset.
Stage 2 extends the same protocol to tags, valid bits, and dirty bits. Reserved
structure encodings 4–7 return `unsupportedStructure`. Stage 1 uses only the public
interface and ordinary cache reads/stores; it does not inspect or edit internal RAM.

**Done when:** a known stored bit changes exactly as requested and existing cache
behavior still passes with injection disabled.

### Stage 2: tags and metadata (implemented)

- Add tag, valid, and dirty targets using the same public protocol.
- Test first/last tag bits and both directions of valid/dirty flips.
- Verify metadata fault behavior through controlled hit, refill, and eviction
  sequences. For dirty clearing, verify the expected missing write-back and lost
  stored value after reload from initialized backing memory.
- Test command latching, held input valid, response backpressure, invalid commands,
  reset cancellation, idle arbitration, and exactly one update per accepted command.
- Cover direct-mapped and one-set fully associative geometries for index handling.
- Define a target description derived from `CacheConfig`: implemented structures,
  encodings, field widths, legal target ranges, bit numbering, and fault-model ID
  `single_stored_bit_upset`. Reuse it in tests and emit a machine-readable manifest
  before implementing the campaign runner; do not duplicate geometry constants.

`FaultMetadataSpec` uses a simulation-only `ObservedFaultCache` subclass with
additional read ports to snapshot initialized data/tag RAM and aligned valid/dirty
registers. Snapshots before and after each public injection command verify that
exactly the selected stored bit changes, every other structure stays intact, and
a second command restores the original storage. These observation ports exist
only in test sources. Production data/tag memories retain one read and one write
port per way; the normal eleven cache state encodings are preserved.

The tests also demonstrate valid-induced refills, dirty-bit data loss and
unnecessary write-back, tag-induced false hits/misses, and redirected dirty
write-back addresses. `cfg.faultTargets` and `FaultManifest` provide the shared
target description and machine-readable manifest for future campaign use.

From `cache-generator`:

```sh
sbt -batch "testOnly cache.FaultInjectionSpec cache.FaultMetadataSpec"
sbt -batch "runMain cache.GenerateFaultManifest"
```

**Done when:** all four structures have exact mutation evidence and meaningful
behavior tests, with no silent command loss or memory-port collision.

### Stage 3: one end-to-end Wildcat experiment (implemented)

- Extend a test top based on `CachedProgramTop` to expose injection commands and
  completion. Forward the optional port through `CacheAdapter` when enabled.
- Keep normal system instantiations with injection disabled working.
- Use a terminating program that stores a known value and later reloads it.
- Provide a deterministic injection window after the store completes and before
  the target load. Idle acceptance alone does not ensure this ordering: use a
  documented program marker and test-only pause/gating mechanism if needed.
- Define the marker's relationship to completed memory operations, not merely
  instruction fetch or decode, and verify no target load is already outstanding.
- Put event selection in a testbench scheduler: arm once, observe the selected
  completed store/marker, stop further CPU accesses, drain any earlier transaction,
  and issue exactly one command. Recheck that the intended initialized line still
  occupies the physical target before acceptance, using a validated allocation
  trace or test-only observation. If this cannot be established, diagnose and stop
  the trial rather than silently targeting a different line.
- Record trigger observation separately from command request, acceptance,
  application, and completion. A condition staying true must not inject repeatedly.
  Keep arbitrary-cycle triggers as an optional mode subject to the same idle-only
  acceptance restriction; a requested cycle is not a guaranteed mutation cycle.
- Check the expected result without injection, then the precisely predicted
  corrupted result with one acknowledged data-bit flip.
- Compare four controls for this program: injection disabled, enabled but unused,
  enabled with the same CPU pause but no mutation, and one applied fault. The first
  two should preserve outputs and normal transaction timing; the pause control
  should preserve outputs and normal access order while isolating delay effects.
  Reproduce the measured CPU gating interval in the pause control without adding
  a hardware no-op injection command or toggling the target twice.
- Bound all waits, including marker arrival, injection acceptance/completion, and
  program termination. An overall 1,000-cycle limit from the existing test is only
  a starting example, not a universal campaign limit.

**Done when:** fault-free controls and the faulted run are reproducible, the actual
injection point is recorded, and the changed result is explained by the selected
stored-bit change rather than by the testbench pause.

`FaultProgramSpec` runs a separate six-instruction store/reload/neighbor program
with the 64-byte write-back/round-robin cache and added memory latencies 0 and 3.
`FaultProgramTop` holds delivery of a completed cache store acknowledgement to the
CPU. The CPU remains stalled on that store while the cache is idle; no target load
has been issued. The one-shot scheduler checks the initialized set 0/way 0 line,
injects data bit 3, consumes completion, then releases the CPU acknowledgement.

The host oracle predicts `0x123 XOR 0x8 = 0x12b`. The three fault-free controls
return `0x123`, the applied-fault run and a fresh-system replay return `0x12b`, and
the neighboring word remains zero. The equal-pause control reproduces the eight
cycles of injected delay with no mutation. Actual storage-write pulses establish
the mutation edge independently of the deliberately stalled completion response.

From `integration/wildcat`:

```sh
sbt -batch "testOnly wildcat.FaultProgramSpec"
```

Evidence JSONL and per-run manifests are written to
`target/fault-injection/stage3/`. These are deterministic case-study records, not a
Stage 4 campaign runner or sampled vulnerability statistics. See [stage3.md](stage3.md)
for the marker semantics, measured cycles, controls, validation, and limitations.

### Stage 4: benchmarks and campaigns

Create three or four small, terminating workloads:

| Workload | Behavior to expose |
| --- | --- |
| Repeated array reads with checked outputs | Reuse and data corruption |
| Stores followed by conflicting accesses and reloads | Dirty-bit effects and propagation into backing memory |
| Controlled conflict sequence | Tag/valid changes, misses, and victim behavior |
| Optional small arithmetic/array kernel | Broader program behavior beyond targeted microbenchmarks |

For each workload, document inputs, address layout, completion convention, and
expected outputs. Derive expected outputs with a host reference calculation or
another independent method. A checksum alone can hide differences; for small
workloads, compare all relevant final values as well as a summary signature.

Run the fault-free baseline first. For each trial, reconstruct/reset the system
and initialize relevant backing memory deterministically; reset alone does not
guarantee memories are cleared. Inject once, log the completion, continue to the
bound, and classify the outcome. Use a seed to generate explicit target records
before execution so trials can be replayed individually.

Separate the campaign into target/configuration generation, trigger scheduling,
the existing command driver, and outcome checking. Save explicit target records
before execution. Each record must identify the target manifest, fault model,
sampling distribution, trigger event/occurrence and related control runs. Reject
manifest/configuration mismatches before simulation. Start with one event-based
trigger and retain cycle-based sampling as a separately reported extension.

Before a larger campaign, replay a small saved set of trials at least twice from
fresh initialization. Require identical target acceptance/application events and
checked outcomes under the same configuration. If repetitions differ, diagnose
the nondeterminism before adding more trials; do not count repetitions of the
same target record as independent samples.

**Done when:** campaigns resume/replay from recorded trials, produce consistent
records, and report unapplied faults separately from execution results.

### Stage 5: analysis, overhead, and report

- Compare outcomes by structure, workload, geometry, line condition, and flip direction.
- Report sample counts, denominators, and uncertainty for sampled rates.
- Separate targeted examples from randomly sampled trials in tables and conclusions.
- Generate hardware for the original baseline and injection-enabled design under
  identical settings. Compare synthesis area, memory implementation, and timing
  estimates where tools are available. No FPGA programming is required.
- If no synthesis tool is available, state that measured hardware overhead remains
  incomplete; source-level bit counts are not measured area or timing.
- Record injection service latency and its impact on simulation execution cycles.
- Report fault-free disabled/enabled and pause-control behavior separately from
  fault outcomes. Match optional parity comparisons at the same completed program
  event and equivalent logical target; validate the physical mapping in each run.
  An absolute cycle alone does not establish an equivalent experiment.
- Cite the related frameworks and state the implemented compiler/test versions.
  Keep the validated ChiselTest flow for this study; any future framework port or
  test-framework migration needs a separate compatibility experiment. Resource
  numbers from another processor or injector are not measurements of this cache.
- Explain sampling bias, workload limitations, timing restrictions, timeout choices,
  and the exclusion of physical fault-rate measurements.

**Done when:** report claims are traceable to saved configurations, trial records,
results, and tool versions.

## Result classification and reproducibility

Keep separate fields for injection status, execution status, output comparison,
and detection. Suggested values:

- Injection: applied, rejected, or not applied before its bound.
- Execution: completed, timed out, or simulation/harness error.
- Output: matches, mismatches, or unavailable.
- Detection: observed or not observed, plus detector and first detection cycle.

For the four headline categories, use this precedence for successfully applied faults:

1. **Detected error:** an implemented hardware error detector signaled the fault,
   regardless of whether execution later completed; retain timeout/output fields.
2. **Failure to complete:** no detection and no normal completion within the bound.
3. **Incorrect result:** completed without detection and at least one checked output differs.
4. **Correct execution:** completed without detection and every checked output matches.

The unprotected baseline has no parity detector. A testbench noticing a wrong
answer is an incorrect result, not hardware detection. Simulator assertions and
harness exceptions require diagnosis; do not automatically count them as detection
or let them disappear from the report. Record rejected and unapplied injections
outside the successfully applied-fault denominator.

Each trial record should include:

- Schema version, trial ID, repository revision, and dirty-worktree indicator.
- Build/test tool versions and the exact simulation command.
- Every cache configuration parameter, memory size/latency, and protection settings.
- Workload identifier/version, inputs, initialization procedure, expected outputs,
  and normal termination convention.
- Trial seed and replacement seed, if applicable.
- Fault-model identifier, target-manifest identifier, sampling distribution,
  trigger definition/occurrence, trigger-observed cycle, and related control IDs.
- Target structure, set, way, and bit; initialized/valid/dirty condition at injection
  when observable; intended flip direction when known.
- Requested cycle, accepted cycle, and applied cycle, using a defined origin such
  as the first rising edge after reset deassertion. Capture the mutation edge in
  the harness; do not equate delayed completion consumption with application time.
- Injection status, termination cycle, limits, actual outputs, detection evidence,
  headline classification, and diagnostic/waveform paths for exceptional trials.

Record before/after values only if the harness can observe them reliably. Do not
invent internal-state evidence. Exact mutation unit tests and program-level
campaign observations serve different purposes.

## Configuration and sampling plan

Complete the 64-byte development case first. Then use a manageable study matrix:

| Variant | Capacity | Line bytes | Ways | Write policy | Replacement |
| --- | --- | --- | --- | --- | --- |
| Study baseline | 1 KiB | 16 | 2 | Write-back | Round-robin |
| Direct-mapped | 1 KiB | 16 | 1 | Write-back | Irrelevant |
| Four-way | 1 KiB | 16 | 4 | Write-back | Round-robin |
| Smaller capacity | 256 B | 16 | 2 | Write-back | Round-robin |
| Larger line | 1 KiB | 32 | 2 | Write-back | Round-robin |
| Write-through comparison | 1 KiB | 16 | 2 | Write-through | Round-robin |
| Optional parity | Same as baseline | 16 | 2 | Write-back | Round-robin |

The current cache uses write allocation for write-back stores and no allocation
for write-through store misses. Interpret that comparison as a combined policy
change. Dirty-bit campaigns should focus on write-back.

Do not take the Cartesian product of every parameter. Start with one-variable
comparisons, then expand only to answer a specific question. Update benchmark
addresses and memory capacity as geometry changes: addresses spaced by
`cfg.numSets * cfg.lineBytes` map to the same set. A conflict sequence designed for
the 64-byte cache will not necessarily conflict in a 1 KiB cache.

Use two explicitly separated sampling approaches if resources allow:

- Uniform sampling over physical bits at selected times, representing the chosen
  physical-bit exposure distribution. This can hit inactive storage; initialize it
  or state exclusions and account for them.
- Conditional sampling over initialized, occupied lines, representing vulnerability
  when meaningful cache state is present.

Equal sample counts per structure measure conditional outcome rates, not overall
system fault probability. Data, tags, and metadata have different bit counts.
Report which distribution was used and avoid extrapolating beyond it.

## Three-person work split

| Person | Primary ownership | Initial parallel task |
| --- | --- | --- |
| 1: cache hardware | Interface, memory arbitration, all four injection targets, synthesis support | Implement optional data injection against the agreed contract |
| 2: Wildcat integration | Adapter forwarding, test top, deterministic injection windows, workloads and independent expected outputs | Establish fault-free programs and termination/observation signals |
| 3: verification and evaluation | Exact-mutation tests, end-to-end acceptance, campaign records/runner, analysis | Prepare tests against the agreed interface and result schema |

Agree on interface signatures before independent edits. Person 1 and person 3
should review each other's implementation/tests. Person 2 and person 3 should
cross-check expected outputs and classifications. Each person writes their own
report section and reviews another section. Avoid simultaneous uncoordinated
edits to `model.scala`, `cache.scala`, or the shared program test.

### Suggested schedule

| Phase | Person 1 | Person 2 | Person 3 |
| --- | --- | --- | --- |
| Week 1 | Interface and deterministic data flip | Baseline programs and injection window | Mutation tests and result schema |
| Week 2 | Tags/metadata and arbitration fixes | End-to-end injection integration | Small validated campaign and replay |
| Week 3 | Regression fixes and synthesis comparison | Additional workload coverage | Full campaigns and analysis |
| Week 4 | Shared debugging, report, optional extension if core is complete | Shared debugging and report | Shared analysis and report |

This is a planning estimate, not a guaranteed schedule. Earlier discussion estimated
roughly 3–4 full-time weeks for the core effort for someone familiar with the cache,
and 4–7 additional working days for optional parity. Three people can overlap work,
but protocol design, hardware readiness, and integration remain dependencies. Do
not divide elapsed time mechanically by three. Part-time availability requires a
longer calendar schedule.

## Optional parity extension

The first detection-only milestone is implemented independently of the general
campaign runner. It uses per-word data parity and a sticky fail-stop report,
controlled by `enableDataParity = false` by default. See [parity.md](parity.md)
for the theory, exact checking policy, tests, and paired Wildcat results.

Loads check the requested word, partial stores check the old touched word, and
dirty eviction checks every outgoing word before any write-back request. Normal
writes update touched parity and preserve untouched parity. Data injection leaves
parity unchanged. The optional error output stalls the failing CPU operation until
reset. Tag/valid/dirty parity is now an independent extension controlled by
`enableMetadataParity`; see [metadata-parity.md](metadata-parity.md). Automatic
recovery and synthesis overhead measurements remain future work.

Compare identical target records and workload events between protected and
unprotected runs where possible. Added latency can change cycle-relative targets,
so explain matching rules. Measure undetected incorrect outcomes, detected errors,
timeouts, and synthesis overhead. State the single-bit coverage assumptions.

## Guidance for an LLM continuing implementation

1. Read this document and relevant repository instructions before editing. Inspect
   current files and git status; this plan may lag subsequent implementation.
2. Preserve unrelated work. Do not replace the cache implementation or rewrite
   existing interfaces unnecessarily.
3. Stages 0–3 are complete; continue with Stage 4's workload and campaign runner.
   Preserve the controlled single-trial path and independent oracle when expanding.
   Preserve the optional parity milestone and its paired controls when expanding
   campaigns. Keep recovery, FPGA deployment, and verification-framework migration
   outside that milestone.
4. Follow the implemented public contract in `interface.md`. Record justified
   extensions in this document and update every producer/consumer consistently.
5. Reuse existing memory-driving test utilities where suitable, but keep the golden
   expected output independent of corrupted DUT results. Do not change the reference
   model to accept corruption automatically.
6. Implement an actual stored-bit update, not a modified returned value. Check
   arbitration, reset, invalid commands, and completion behavior explicitly.
7. Keep disabled configurations compatible with all existing cache consumers,
   including Wildcat and the visualizer. Do not add required dangling inputs.
8. Run focused tests after implementation, then appropriate cache and self-contained
   integration regression. Report exact commands and failures honestly. New test
   names mentioned in this plan do not exist until implemented.
9. Separate planned, implemented, tested, and measured features in reports. Never
   present sample campaign rows or predicted fault outcomes as measured findings.
10. Finish with a concrete description of changed files, validation, and remaining
    stages. The first implementation milestone is one reproducible acknowledged
    data-bit storage flip, followed by its Wildcat demonstration.
