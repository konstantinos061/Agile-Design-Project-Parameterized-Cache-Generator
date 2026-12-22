# Parity integrated with feature/fault-injector

## Configuration and public interfaces

This version integrates parity with the real four-region hook from
`feature/fault-injector` (`cf90e4e`). Its Scala random/targeted planner and original
hook tests are retained. The public configuration and port remain:

```scala
CacheConfig(
  capacityBytes = 64,
  numWays = 2,
  faultInjection = true,
  enableDataParity = true,
  enableMetadataParity = true
)
// cache.io.fault.get: Decoupled[FaultReq]
```

All flags default to false. Parity works with both injector flags off. Enabling
`faultInjection` and `enableFaultInjection` together is rejected: exactly one
adapter may own storage mutation.

| Configuration | Cache/adapter port | Targets and timing |
| --- | --- | --- |
| `faultInjection = true` | `fault` | Regions 0–3; flags at acceptance, RAM one edge later |
| `enableFaultInjection = true` | `legacyFault` | Payload/state and enabled check-bit targets 0–7; all commit two edges after acceptance |
| Both false | Neither external injector port | Parity checking remains available |

The legacy command/response protocol is retained for existing exact-bit,
completion/backpressure, and check-bit tests. `FaultProgramTop.io.fault` is a
legacy test-fixture port; its new `io.hook` forwards the canonical four-region
hook. Both adapter ports forward their corresponding shared-cache interface.

The four-region hook has no completion or rejection response. Invalid physical
locations or bit indices are not accepted (`ready = false`); callers must bound
waits and withdraw invalid commands. Dirty commands in write-through retain the
base branch's accepted no-op behavior; its planner already excludes dirty there.
Reset cancels a RAM change which has not committed. After a parity failure,
request-ready remains low for the CPU and selected injector until reset.

## Shared storage boundary

| Source | Responsibility |
| --- | --- |
| `CacheProtection.scala` | Protection groups, parity equations, error context/report |
| `CacheStorageMutation.scala` | Neutral physical targets and hook bundles |
| `cache.scala` | Encoded writes, checking, failure suppression, raw mutation and RAM packing |
| `fault/CacheFaultHook.scala` | Actual four-region protocol adapter |
| `fault/FaultPlanner.scala` | Existing random/targeted scheduling, unchanged |
| `FaultInjection.scala` | Optional legacy command/response controller |
| `FaultManifest.scala` | Host-side experiment metadata |

`storageMutation` is an internal wire bundle, not an extra production port. The
cache drives `canStart` when idle, outside reset, and free of a latched failure.
The selected adapter drives `busy` to reserve the cache ahead of CPU acceptance.
For RAM targets, it pulses `read` and then pulses `flip` at the immediately
following edge, using the same physical target/set/way. Register targets need only
`flip`. The owner validates before narrowing physical coordinates.

Raw mutation flips only the selected bit. Data/tag/state changes preserve check
bits; check-bit changes preserve payload/state. Normal cache writes update both
consistently. The parity checker receives no injection event and checks stored
information during later normal operations. Unused or overwritten faults may
never be detected. Current error handling is a sticky report and stop until reset;
correction/recovery remains a separate extension.

The existing two-bit region field cannot address added check-bit targets. The
legacy adapter supplies those tests without changing the colleague's interface.

## Manifest version 4

Version 4 records both injector flags, `injectorInterface`, and
`injectableTargetCodes`, alongside the physical storage population. Enabled parity
adds physical check-bit targets even if the selected hook cannot inject them.
Use `injectableTargetCodes` when selecting commands for that interface.

Command field widths describe the selected interface. Mutation timing is an
object, `commitEdgesAfterAcceptance = {ram, register}`: 1/0 for the four-region
hook and 2/2 for the legacy adapter. With neither enabled, field widths and timing
retain legacy defaults and the injectable list is empty. Regenerating a manifest
changes its identifier. The separately named program-evidence schemas keep their
version numbers.

## Verification

From `cache-generator`:

```sh
sbt -batch "testOnly cache.FaultHookSpec cache.fault.FaultPlannerSpec cache.InjectorCompatibilitySpec cache.FaultHookIntegrationSpec cache.DataParitySpec cache.MetadataParitySpec"
sbt -batch test
python3 synthesis/check_metadata_preservation.py
```

`InjectorCompatibilitySpec` now exercises the actual integrated public hook,
with the legacy adapter disabled. Twenty cases cover all four data/metadata
protection combinations plus singleton-set geometry. Raw observations establish
exact payload mutations and preservation of check bits across nonzero ways.
Protected cases check immediate suppression, trustworthy error location, and
persistent stopped execution. Unprotected cases check the expected visible or
latent effect. `FaultHookIntegrationSpec` also checks ownership, invalid commands,
reset cancellation, write-through behavior, and manifest selection.

From `integration/wildcat`:

```sh
sbt -batch "testOnly wildcat.HookParityProgramSpec"
```

Eight additional program cases use the actual four-region hook through
`CacheAdapter`, targeting data/tag/valid/dirty at latencies 0 and 3. They observe
the actual mutation, release the held completed-store acknowledgment, and verify
that the following failing load never commits. Destination sentinels, lack of
later acknowledgments/memory writes, and the sticky error are checked for 16 more
cycles. Existing legacy paired experiments and original injector tests remain
separate regressions.

The Yosys recipe preserves independent valid/dirty flag copies in its representative
check; full mapped-cache verification and measured overhead remain Stage 5 work.

## Validation on 2026-12-22

| Check | Result | Location |
| --- | --- | --- |
| Full cache regression | 205 passed, 12 suites | Isolated copy of the resolved working tree |
| Final data-parity and hook/manifest integration suites | 31 passed | ChipDesign, after finalizing schema 4 timing serialization |
| Self-contained Wildcat regression | 67 passed, 10 suites | ChipDesign, including 8 actual-hook program cases |
| Telemetry decoder | 1 passed | Isolated copy |
| Yosys preservation recipe | 1 passed | Isolated copy, Yosys installed |

The full cache regression covers the controller and both injector adapters. The
final focused rerun covers the subsequent manifest timing-object serialization.
The 70 retained legacy experiment records and their manifests were regenerated in
ChipDesign, parsed, and checked against schema 4; all manifest identifiers were
recomputed from their documented UTF-8 representation. The new actual-hook
program suite separately observes flag mutation at acceptance and RAM mutation
one edge later. Metadata and data detections precede the target load commit.

The integration is based on `feature/fault-injector` at `cf90e4e`. The random and
targeted planner and original hook tests are unchanged. Protection overhead,
full mapped-cache preservation, and broader sampled campaigns remain unmeasured.
