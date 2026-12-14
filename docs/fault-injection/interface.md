# Fault-injection contract

This is the implemented Stage 3 contract. Data, tags, valid bits, and dirty bits
share the same command/completion protocol and commit timing. The Wildcat adapter
forwards this interface; the general campaign runner remains Stage 4 work.

The [related-work review](related-work.md) adds planned scheduler, manifest, and
experimental-control requirements. The target description, manifest, and one
controlled program experiment are implemented; broader trials remain planned. The
Stage 1 command/completion fields and timing are preserved.

## Configuration and public API

`CacheConfig.enableFaultInjection` defaults to `false`. The additional port,
command registers, status register, and injection FSM are elaborated only when
enabled. Existing cache consumers retain the disabled default. Standalone tests
drive the shared cache directly; `CacheAdapter.fault` forwards the same optional
bundle. `CachedProgramTop.io.fault` and `FaultProgramTop.io.fault` expose it to
integration tests. Normal system instantiations retain the disabled default.

The fixed development configuration is:

```scala
CacheConfig(
  capacityBytes = 64,
  addrWidth = 32,
  lineBytes = 16,
  wordBytes = 4,
  memBeatBytes = 4,
  numWays = 2,
  writePolicy = WriteBack,
  replacementPolicy = RoundRobin,
  lfsrSeed = 1,
  enableFaultInjection = true
)
```

`CacheIO.fault: Option[FaultInjectionIO]` contains:

- `io.fault.get.cmd`: an input `Decoupled[FaultCommand]`.
- `io.fault.get.resp`: an output `Decoupled[FaultCompletion]`.

The command fields are unsigned:

| Field | Width | Interpretation |
| --- | --- | --- |
| `structure` | 3 | `FaultStructure.data = 0`, `tag = 1`, `valid = 2`, `dirty = 3`; 4–7 reserved |
| `set` | `max(1, log2Ceil(numSets + 1))` | Physical set; valid range `[0, numSets)` |
| `way` | `max(1, log2Ceil(numWays + 1))` | Physical way; valid range `[0, numWays)` |
| `bit` | `max(1, log2Ceil(max(lineBits, tagBits) + 1))` | Bit within the selected structure |

Widths include out-of-range values so malformed commands can be tested even with
power-of-two geometries. A singleton set or way still has a nonzero field width.
Data requires `bit < cfg.lineBits`; tags require `bit < cfg.tagBits`; valid and
dirty accept only bit zero. Bit zero is the least
significant bit of the lowest-addressed byte of a line. For word reads, bit `b`
affects word `b / wordBits`, at position `b % wordBits` within that word.

`FaultCompletion.status` uses `FaultStatus` with the following encodings:

| Value | Name | Meaning |
| --- | --- | --- |
| 0 | `applied` | The selected stored bit was toggled |
| 1 | `unsupportedStructure` | Reserved structure encoding, 4–7 |
| 2 | `invalidSet` | Set is outside the physical geometry |
| 3 | `invalidWay` | Way is outside the physical geometry |
| 4 | `invalidBit` | Bit is outside the selected structure |

Validation uses the order in this table after `applied`: unsupported structure,
set, way, then bit. Rejected commands issue no storage read or write. The hardware
uses `cfg.faultTargets` for structure support and per-structure bit limits.

## Handshakes and timing

1. Command acceptance occurs only at `cmd.valid && cmd.ready`; every field is
   latched. There is one outstanding command, including an unconsumed completion.
2. The normal cache must be idle before command acceptance. A simultaneous offered
   CPU request waits while an offered injection takes priority. An active normal
   transaction, including a stalled CPU response, finishes first.
3. CPU requests stay blocked until injection completion is consumed. The caller
   must bound acceptance/completion waits; a stalled normal transaction or stalled
   completion can otherwise wait indefinitely.
4. An accepted data/tag command reads the selected synchronous memory, then writes
   `oldValue XOR oneHot(bit)` using its existing write port with the latched set
   and way. Valid/dirty commands toggle the selected register at the same commit
   edge and issue no RAM operation. No read/write collision or independent
   injection memory port is used.
5. `resp.valid` appears only after the write commits. Its status and valid remain
   stable until `resp.ready`. Rejection responses appear immediately after the
   acceptance edge. A held input valid may represent another command once the
   previous response has been consumed, as with ordinary Decoupled channels.
6. Reset cancels commands not yet applied and discards any pending completion.
   Injection reads, writes, acceptance, and completion-valid are suppressed while
   reset is asserted. An already committed upset is not undone by reset; normal
   reset clears valid/dirty bits without clearing or restoring data/tag RAM.
   Uninitialized RAM entries still require explicit initialization. Reset can
   therefore cancel the acknowledgement of an
   already applied command; a campaign must discard such a trial.
7. Only the selected bit of the selected structure changes. Other data, tags,
   valid/dirty bits, and replacement metadata remain unchanged. Injection emits
   no hit/miss, write-back, write-through, or eviction events. Normal `CacheState`
   stays `sIdle` during injection; its eleven telemetry encodings are unchanged.

For any accepted supported command at edge **N**:

| Edge | Action | Completion visible after edge |
| --- | --- | --- |
| N | Latch and validate command | No |
| N + 1 | Read selected data/tag RAM, or wait for metadata | No |
| N + 2 | Write data/tag RAM or toggle the valid/dirty register | Yes |
| N + 3 or later | Consume completion if ready | Cleared after consumption |

The earliest next CPU request or injection is accepted at N + 4. Response
backpressure increases this delay without repeating the mutation. The initial
tests verify this ordering and use ordinary cache reads as well as a test-only
storage observer for exact tag/metadata mutation evidence. See [Stage 2](stage2.md).

Only initialize physical targets through normal accesses before injecting. The cache
does not check occupancy or initialization in hardware; a successful completion
on uninitialized RAM does not establish a meaningful before/after value.

## Cycle origin and future result records

Use the first rising edge with reset deasserted as **cycle 0**. Sample handshakes
immediately before an edge and label the resulting transfer with that edge's
number. A requested cycle is the first edge at which command valid is offered;
the accepted cycle is its transfer edge. The applied cycle is the actual mutation
edge, N + 2 for every supported target. Completion visibility after that
edge is distinct from completion consumption at a later edge. A new reset begins
a new run and cycle origin.

The agreed campaign interchange format is UTF-8 JSON Lines, one complete record
per trial, with `schemaVersion: 1`. This is a format contract for Stage 4. Stage 3
emits a dedicated `stage3-program-experiment` evidence schema described in
[stage3.md](stage3.md); it does not implement the general campaign runner.

| Field | Required contents |
| --- | --- |
| `schemaVersion`, `trialId` | Integer 1 and unique string identifier |
| `revision`, `dirtyWorktree` | Git commit and Boolean, with the tested patch archived for dirty runs |
| `environment`, `simulationCommand` | Tool/runtime versions and exact command |
| `cache`, `memory`, `protection` | All `CacheConfig` fields, memory size/latency/initialization and protection settings |
| `workload` | Identifier/version, inputs, initialization, independent expected outputs and normal termination convention |
| `seed`, `replacementSeed` | Trial-generation and replacement seeds |
| `faultModel`, `targetManifestId` | `single_stored_bit_upset` and identifier of the geometry/target manifest used for this run |
| `sampling` | Distribution identifier, eligible target population, exclusions and selection method |
| `trigger` | Mode (`event` or `cycle`), event name/occurrence or requested cycle, observable preconditions and `observedCycle` |
| `controlRunIds` | Related injection-disabled, enabled-unused and equal-pause control run identifiers |
| `target` | Numeric structure/set/way/bit; observed initialization/valid/dirty condition and flip direction, or null if unavailable |
| `injection` | `status`, `reason`, `requestedCycle`, `acceptedCycle`, `appliedCycle`, `completionCycle` |
| `execution` | `status`, `terminationCycle`, actual outputs and diagnostics |
| `outputComparison` | `matches`, `mismatches`, or `unavailable` |
| `detection` | `observed`, detector identifier and first detection cycle, or null when unavailable |
| `limits` | Explicit acceptance, application and execution cycle bounds |
| `classification` | Headline category for successfully applied faults; null otherwise |
| `artifacts` | Diagnostic/waveform paths, if any |

Injection status strings are `applied`, `rejected`, or `not_applied`; execution
status strings are `completed`, `timed_out`, or `harness_error`. A rejection reason
uses the `FaultStatus` name. Unknown cycles and unavailable observations are JSON
`null`, not invented values or zero. `completionCycle` records consumption;
`appliedCycle` must not be inferred from consumption. Classification strings are
`detected_error`, `failure_to_complete`, `incorrect_result`, and
`correct_execution`, following the
[README precedence](README.md#result-classification-and-reproducibility).
Rejected and unapplied faults stay outside the applied-fault denominator.

The scheduler arms a trial once and emits at most one command for its selected
trigger. `trigger.observedCycle` records the event observation, before any wait for
an idle acceptance boundary. Event triggers must identify completed operations;
fetch/decode of a marker instruction alone is insufficient. Verify the intended
line's placement before acceptance and keep CPU requests gated until completion
is consumed so the physical target remains stable. A trigger condition that stays
true must not issue additional commands.

The complete format above is planned for the first campaign runner, so the
proposed campaign format remains version 1. Stage 3's separately named evidence
schema records control modes, observed mutation cycles, and complete request/
response/write traces for its fixed workload.

## Target manifest

`cfg.faultTargets` describes each implemented target's name, wire code, and actual
bit width. `FaultManifest.json(cfg)` and `FaultManifest.write(cfg, path)` serialize
that description alongside every configuration parameter, legal geometry counts,
command field widths, physical bit populations, fault model, and commit delay.
`manifestId` is the SHA-256 of the exact UTF-8 generated document with the
identifier line omitted. The replacement seed is a decimal string to preserve
integer precision in JSON consumers.

From `cache-generator`, generate the fixed development geometry with:

```sh
sbt -batch "runMain cache.GenerateFaultManifest"
```

The output is `target/fault-injection/target-manifest.json`. The CLI accepts
`[output-file] [capacity-bytes] [line-bytes] [ways]`; other configuration parameters
can be selected through the Scala API. This is a target/configuration description,
not an emitted campaign trial or an observation of occupied cache lines.
