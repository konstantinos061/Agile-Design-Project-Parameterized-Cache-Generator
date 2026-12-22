# Tag, valid, and dirty parity with fail-stop detection

## Configuration and scope

Metadata protection extends the [data-parity milestone](parity.md). It is
independent of data parity and fault injection:

```scala
CacheConfig(
  capacityBytes = 64,
  numWays = 2,
  enableFaultInjection = true,
  enableDataParity = true,
  enableMetadataParity = true
)
```

Both parity flags default to false. All four combinations are supported:
unprotected, data-only, metadata-only, and combined. `cfg.hasParity` determines
whether the optional error-report interface and fatal registers exist. The
normal hardware generators retain their disabled defaults; configurations can
be selected through the Scala API, including when generating RTL.

This detects single stored-bit upsets in the enabled protection groups. It
does not add correction, background scrubbing, or protection to buses, backing
memory, replacement logic, controller logic, or the detector's own registers.

The [injector integration guide](injector-integration.md) explains the independent
protection types, common mutation hook, and adapter boundary. The checker does
not depend on an injection event or completion signal.

## Why metadata needs separate checks

An intact data word can have matching data parity but belong to the wrong
address after a tag error. Clearing valid can hide a line; clearing dirty can
discard modified data without ever exercising the data write-back check.
Consequently, data parity alone cannot establish metadata integrity.

For each physical line the extension stores:

```text
tagParity   = XOR(all tag bits)
validParity = valid
dirtyParity = dirty
```

The tag RAM entry is `Cat(tagParity, tag)`. Valid and dirty remain independent
register vectors with check-register vectors beside them. A Boolean's one-bit
even-parity code is a duplicate value. Comparing both copies detects a flip
in either, but cannot identify which copy is correct.

Three extra metadata bits are required per physical line. The four-line demo
therefore adds 12 metadata bits; word data parity adds 16 more when enabled.
These are raw storage counts, excluding reporting/control and RAM allocation
effects. They are not synthesized area or power measurements.

The duplicate flag registers are marked with Chisel `dontTouch` so compilation
retains separate RTL storage and checks even when injection is disabled.
Downstream synthesis also needs preservation constraints: otherwise identical
registers can be merged and the checker folded away. For Yosys, run `proc`, then
`script synthesis/preserve-metadata.ys`, before `opt` or `synth`. The recipe keeps
both wire groups and their driving flops. Other synthesis/physical tools need
equivalent no-merge/keep constraints and a final netlist check. Merely retaining
RTL signal names is insufficient.

`python3 synthesis/check_metadata_preservation.py` (from `cache-generator`)
verifies that the Yosys recipe preserves independent copies and a live checker
in a representative duplicate-state circuit. It skips if Yosys is unavailable.
This verifies the recipe, not an entire mapped cache or physical layout; full
synthesis and implementation verification remain Stage 5 work.

## Initialization, ordering, and normal updates

Valid, dirty, and their check registers reset to zero. Tag RAM remains
uninitialized until an ordinary refill writes its tag and tag parity.

In `sCompare`, before normal controller effects:

1. Compare valid and dirty with their check bits for every way in the requested
   set. This includes entries whose valid flag is zero.
2. Check tag parity only for entries that are valid and whose valid-bit check
   succeeds. An unknown invalid tag does not create an error.
3. If any metadata check fails, suppress the response, data/tag writes,
   allocation, replacement updates, and memory requests in that same cycle.
4. Otherwise, apply the existing data-parity and normal cache behavior.

A valid bit changing from one to zero cannot disable its own check. Checking
all ways in the accessed set is deliberately conservative: corruption in another
way can stop an otherwise healthy hit. There is no continuous scan of other sets
and no detection during the idle injection sequence itself.

Legitimate tag writes calculate new parity. `writeValid` and `writeDirty` update
the flag and check bit together on normal operations. These helpers cover refill,
store hits, and completed write-back; reset initializes both copies. Injection
deliberately bypasses the helpers so it creates an actual inconsistency.

## Error handling and observation

The existing immediate `parityTrip` gate blocks effects before the next edge;
the sticky failure flag and first-error record then remain until reset. CPU and
injection request-ready stay low. ThreeCats waits for its pending acknowledgment,
so the failing load does not commit and later instructions cannot advance.

The optional `parityError` output is present whenever either parity flag is on,
and is forwarded through the adapter and program fixture. There is no new CPU
instruction, exception handler, or software-clear mechanism.

Metadata errors report `structure` (tag 1, valid 2, dirty 3), physical `set` and
`way`, the triggering CPU address, and context `metadataLookup = 3`. The
controller cannot claim the original resident address from corrupted metadata:
`lineAddrValid` is false and `lineAddr` is zero. Consumers must ignore that field.
The word index is also zero and meaningful only for data errors.

Data errors retain their prior address/context semantics, with structure 0,
the physical set, and `lineAddrValid = true`. In either case the syndrome
identifies an inconsistent protection group, not the exact faulty bit.

Simultaneous failures prioritize valid, dirty, tag, then data. Metadata chooses
the lowest failing way within its category. Data write-back still chooses the
lowest inconsistent word. The eleven normal controller-state encodings stay
unchanged. Reset is a restart boundary and can discard dirty data.

## Fault targets and records

| Code | Target | Bit interpretation |
| --- | --- | --- |
| 0–3 | Data, tag, valid, dirty | Existing payload/state interpretation |
| 4 | Data parity | Word index; requires data parity |
| 5 | Tag parity | Zero only; requires metadata parity |
| 6 | Valid parity | Zero only; requires metadata parity |
| 7 | Dirty parity | Zero only; requires metadata parity |

Tag injection preserves tag parity; state injection preserves state check bits.
Check-bit injections preserve payload/state. Tag and tag-parity mutations share
the existing tag RAM ports. State/check mutations toggle only their targeted
register. The retained legacy interface accepts only while idle and commits
mutations two edges after acceptance. The canonical four-region hook commits
flags at acceptance and RAM one edge later; both preserve check bits. Completion consumption can occur later without repeating
the mutation. Reset cancellation and existing status encodings are preserved.

The three-bit structure field is unchanged. With both protections enabled all
eight codes are supported; disabled features provide unsupported-target cases.
Manifest schema 3 added the metadata flag and conditional targets. Current schema
4 also identifies the selected injector, its available targets, and timing. The manifest
remains optional host-side experiment metadata, independent of hardware checking.

## Verification and paired Wildcat experiments

From `cache-generator`:

```sh
sbt -batch "testOnly cache.MetadataParitySpec cache.DataParitySpec"
sbt -batch test
```

The metadata suite observes raw data/tag RAM and flag/check registers through
test-only ports. It verifies exact mutations across all structures, sets, ways,
and boundary bits; false-hit and dirty-eviction prevention; both flag directions;
uninitialized invalid entries; check-bit errors; priority; reset; masked writes;
both write policies; replacement policies; singleton geometry and wide tags;
malformed commands; and the expected even-bit tag-parity blind spot. The
metadata-only test also demonstrates that data errors remain unprotected.

From `integration/wildcat`:

```sh
sbt -batch "testOnly wildcat.MetadataParityProgramSpec wildcat.ParityProgramSpec"
```

For each tag/valid/dirty target at memory latencies 0 and 3, eight fresh systems
run the control, protected control, unprotected fault, data-only fault,
equal-pause control, metadata-only fault, combined fault, and combined replay.
This is 48 metadata-program executions in six test cases.

The workload initializes destination registers, stores `0x123`, then reloads it.
Tag bit zero and valid-bit faults cause the unprotected/data-only program to
return zero from backing memory. Metadata-only and combined variants detect the
fault before the target load acknowledgment; destination sentinels remain stable
for 16 more cycles. The protected control has the same fault-free cycle count,
and paired faults have identical marker, acceptance, mutation, completion, and
CPU store-ack cycles. Fresh replay reproduces the observed events.

Dirty-bit clearing is latent in this short program: unprotected execution still
returns `0x123` because no eviction follows. Metadata parity detects its mismatch
on the next lookup. Separate standalone tests force dirty eviction and verify
that corruption cannot suppress a required write-back or redirect its address.
This is a checking-policy demonstration, not a workload-wide vulnerability rate.

The actual tag write port proves tag mutation before its edge; valid/dirty
changes are observed after their edge and labeled with counter minus one.
Injection completion is checked independently. Artifacts under
`target/fault-injection/metadata-parity/` use the separately named
`metadata-parity-program-experiment` schema version 1 with per-run manifests.
Unknown resident line addresses are JSON null. Detected stops are distinct from
normal completion, incorrect results, timeouts, and harness failures.

## Pre-integration validation on 2026-12-22

| Check | Result | Source/location |
| --- | --- | --- |
| Full cache regression | 167 tests passed, 8 suites | Isolated copy of the ChipDesign working tree before adding preservation annotations |
| Final data + metadata suites | 64 tests passed (25 data, 39 metadata) | Rerun after preservation annotations, including in ChipDesign |
| Self-contained Wildcat regression | 59 tests passed, 9 suites | Final ChipDesign working tree |
| Telemetry decoder | 1 test passed | Final ChipDesign working tree |
| Yosys preservation recipe | 1 test passed | Final ChipDesign sources, Yosys installed |

The full cache regression covered all functional metadata changes. The final
focused rerun verified the subsequent preservation annotations; they did not
change the controller behavior. Test-report XML is in each project's
`target/test-reports/` directory.

The Wildcat run regenerated 70 records and 70 matching manifests: 10 original
Stage 3 runs, 12 data-parity runs, and 48 metadata-parity runs. Every JSON record
was parsed, its manifest identifier was recomputed from the documented UTF-8
representation, and conditional targets/configuration flags were checked.
Metadata detected-stop records had no failing-load response and no claimed
resident address. Records identify the actual user-checkout revision and dirty
working tree; these changes have not been committed automatically.

Current integrated-hook validation is recorded in
[injector-integration.md](injector-integration.md).

## Remaining work

Stage 4 general workloads/campaigns and Stage 5 synthesis/analysis remain next.
The experiments here demonstrate controlled single-bit detection. Two faults in
a parity group can cancel, including a flag and its check bit both changing.
Protection of the check bits does not make parity a correcting code. Recovery,
bus integrity, and physical fault-rate estimates remain separate extensions.
