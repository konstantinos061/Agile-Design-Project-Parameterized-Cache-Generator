# Next steps: metadata parity and reliability evaluation

Updated: 2026-12-22.

This plan applies to the ChipDesign checkout of this repository. It extends the
[project roadmap](docs/fault-injection/README.md), the
[interface contract](docs/fault-injection/interface.md), and the
[data-parity implementation](docs/fault-injection/parity.md).
Metadata parity and its targeted verification are now implemented. Stage 4 campaigns
and Stage 5 measurements remain the next milestones.

## Goal and current position

The completed RTL milestone adds optional protection for tags, valid bits, and
dirty bits. The injector boundary is now separated and has an independent adapter
example. The actual `feature/fault-injector` hook is now connected and tested.
Stage 4 campaign-runner and targeted-pilot work can proceed with the current
adapter while that branch develops. Stage 5 measurements and recovery remain
later milestones.

Present in the working tree:

- [x] Stages 0–3: optional, deterministic injection into data/tag/valid/dirty storage.
- [x] Optional word data parity, including a parity-bit injection target.
- [x] A sticky error report and stop-until-reset behavior.
- [x] Storage-level tests and paired Wildcat data-fault experiments.
- [x] Optional metadata parity, exact-mutation checks, and paired Wildcat experiments.
- [x] Independent parity definitions and a common cache-owned mutation hook.
- [x] A separately timed four-region adapter example with the current injector disabled.
- [x] Integrate the actual `feature/fault-injector` hook, preserving its public API
      and random/targeted planner. Retain the legacy injector on a separate port.
- [ ] General campaigns and measured hardware overhead.

The data-only baseline was revalidated on 2026-12-22 in an isolated source
snapshot before extending it. Metadata validation is recorded in
[metadata-parity.md](docs/fault-injection/metadata-parity.md). Working-tree changes
remain uncommitted; no commit of the user checkout was made automatically.

Protection concerns stored-bit upsets. Bus transfers, backing memory, CPU logic,
replacement/control logic, and the detector's own state remain trusted for the
initial detection guarantee. Data parity does not cover metadata automatically.

## 1. Checkpoint the data-parity baseline

- [x] Run the focused data-parity and Wildcat parity tests from the current source snapshot.
- [ ] Checkpoint the reviewed implementation in a user-owned commit before
      starting campaigns. The isolated baseline snapshot was committed only in
      the temporary validation repository; the user checkout remains uncommitted.
- [x] Preserve the existing controlled fault example, equal-pause controls,
      replay checks, and independently calculated expected outputs.

Focused commands, run in their respective directories:

```sh
# cache-generator
sbt -batch "testOnly cache.DataParitySpec"

# integration/wildcat
sbt -batch "testOnly wildcat.ParityProgramSpec"
```

Acceptance: a known revision reproduces correct fault-free execution,
the unprotected incorrect result, and the protected detected stop.

## 2. Implement optional metadata parity

### Configuration and storage

- [x] Add `enableMetadataParity: Boolean = false`, independent of data parity and
      injection. Support all four data/metadata protection flag combinations.
- [x] Store one parity bit alongside each tag, keeping the tag payload's current
      bit numbering and address interpretation.
- [x] Add one check bit for each valid bit and one for each dirty bit. For a
      single Boolean, even parity is a duplicate value; their XOR detects a
      single-bit change in either copy.
- [x] Reset valid/dirty bits and their check bits to zero. Tag RAM and tag parity
      need no reset because they are checked only after independently validating
      that the line is valid.
- [x] Generate tag parity on legitimate tag writes. Update valid/dirty check bits
      on every legitimate update, including reset, refill, store, and completed
      write-back. Keep injected mutations separate from these updates.
- [x] Preserve independent flag/check registers through Chisel compilation and
      supply a tested Yosys preservation recipe. Full mapped-cache and physical
      preservation checks remain part of Stage 5.

The initial metadata overhead is three check bits per physical line, excluding
reporting/control logic. Retain the existing per-line dirty organization; this
milestone does not introduce per-word dirty tracking.

### Check before using metadata

- [x] During a normal lookup, check valid/dirty integrity for every way in the
      accessed set, including entries whose valid flag is zero.
- [x] Check the tags of valid entries only after the valid-bit integrity check
      succeeds. Never use a potentially corrupted valid bit to bypass its own
      check, or compare uninitialized tags as valid entries.
- [x] Resolve integrity checks before allowing a hit, victim selection effects,
      acknowledgment, allocation, or memory request.
- [x] On mismatch, suppress effects in the same cycle and latch a failure until
      reset. Retain the existing controller-state encodings and injection timing.
- [x] For simultaneous failures, report valid-bit errors first, then dirty-bit
      errors, tag errors, and data errors; choose the lowest failing way within
      a metadata category. Preserve the existing lowest-word rule for data
      write-back errors.

Checking all ways of the accessed set is a conservative detection policy.
Document it in experiment records. There is no background scan of other sets.

### Error interface and fault injection

- [x] Expose the optional `parityError` output whenever either parity feature is
      enabled, including metadata-only configurations. Forward it through the
      adapter and test tops.
- [x] Extend the first-error record with the affected structure and physical set.
      Use structure codes 0–3 for data, tag, valid, and dirty protection groups.
      A mismatch identifies the group, not whether its payload or check bit failed.
- [x] Retain the triggering CPU address. Add a `lineAddrValid` indication: keep it
      true for existing data-error records and false for metadata errors, where
      an original resident address must not be inferred from a bad tag/state.
      The word index is meaningful only for data errors.
- [x] Retain existing context codes and add a metadata-lookup context. Continue
      using the existing CPU acknowledgment stall rather than adding an ISA
      exception or automatic recovery.
- [x] Keep target codes 0–4 unchanged. Add `tagParity = 5`,
      `validParity = 6`, and `dirtyParity = 7`; each accepts bit zero and requires
      metadata parity. All eight codes fit the existing three-bit structure field.
- [x] Payload/state injection must preserve check bits. Check-bit injection must
      preserve payload/state. Use the existing shared ports, acceptance rules,
      validation precedence, and acceptance-plus-two-edge mutation timing.
- [x] Publish target-manifest version 4 with injector selection, timing, metadata flags, and conditional
      targets. Update tests, documentation, and evidence consumers. Unsupported
      target tests must use configurations where the selected feature is disabled;
      with both protections enabled all eight structure codes are supported.

Acceptance: with metadata parity enabled, an injected single-bit metadata error
is reported before a normal operation uses the affected set's inconsistent
metadata. No acknowledgment, cache update, or memory request escapes detection.

## 3. Verify metadata protection and preserve existing behavior

- [x] Observe exact mutations in test-only fixtures: tag boundaries, valid/dirty
      transitions in both directions, and all added check bits across sets/ways.
- [x] Exercise corrupted tags that would cause false hits or redirect write-back.
- [x] Exercise valid 1-to-0 and 0-to-1 faults, including an otherwise uninitialized
      entry. Exercise dirty clearing before required eviction and dirty setting
      on a clean line.
- [x] Verify ordinary stores, masked stores, refills, write-back completion,
      reset, malformed commands, and backpressure maintain correct check bits.
- [x] Verify first-error stability, physical location reporting, blocked CPU and
      injection requests, and restart after reset. Include singleton geometries,
      both write policies, and existing replacement policies.
- [x] Demonstrate the expected even-bit blind spot rather than claiming arbitrary
      multi-bit detection.
- [x] Add paired Wildcat cases for tag, valid, and dirty faults, with explicit
      placement evidence and register/output expectations. Preserve the data
      experiment's unprotected, unused-interface, equal-pause, and replay controls.
- [x] Run the full cache regression, self-contained Wildcat regression, and
      telemetry decoder check. Extend CI and artifact collection for new suites.
      Validation: 167 full cache tests in an isolated copy; 64 final focused cache
      tests, 59 Wildcat tests, telemetry, and Yosys preservation passed in ChipDesign.
      See the linked metadata documentation for source-stage details and artifacts.

Explain the equations, check ordering, initialization policy, and limitations in
the documentation alongside implementation. Retain the data-only variant.

Acceptance: metadata tests prove exact stored-bit changes and suppression of the
bad operation; program tests demonstrate the corresponding detected stops;
existing functionality and disabled configurations pass regression.

## 3a. Prepare parity for either injector

- [x] Separate protection groups, parity equations, and error types from injector
      commands, completion codes, and scheduling.
- [x] Give the cache ownership of raw mutation, packed RAM layout, and check-bit
      preservation through `storageMutation`.
- [x] Move the current injector controller into a protocol adapter, preserving
      existing configuration, wire encodings, manifest schema, and timing.
- [x] Test another adapter with the inspected four-region hook's command shape
      and timing, including all protection combinations and nonzero ways.
- [x] Document the hook contract and integration steps in
      [injector-integration.md](docs/fault-injection/injector-integration.md).
- [x] Validate the refactor: 187 full cache tests in the isolated copy; 59 Wildcat
      tests and 20 independent-adapter tests directly in ChipDesign. Telemetry
      and the Yosys preservation recipe also passed.
- [x] Replace the example adapter with the real colleague hook and retain its
      original tests. Run shared parity/Wildcat regression before publishing.

The protection work need not wait for the other injector. Random and targeted
campaign modes should share the chosen mutation adapter and remain separate from
cache parity and its error-handling policy.

## 4. Complete Stage 4: benchmarks and replayable campaigns

### Generalize the experiment

- [ ] Extract reusable trial scheduling, injection, and observation from the
      fixed-example fixtures. Replace the hardcoded target with saved trial
      inputs: workload, protection variant, target, trigger/occurrence, seeds,
      manifests, and explicit bounds.
- [ ] Use a completed-operation event first. Preserve the safe CPU pause and
      verify physical placement before applying a fault.
- [ ] Give every trial a fresh system and deterministic initialization of its
      entire relevant memory range. The current delayed memory preloads only
      sixteen words; increasing capacity alone is insufficient.
- [ ] Adopt the planned campaign record format and explicitly support a detected
      stop as a terminal execution status. Keep detection, output comparison,
      execution status, and injection status separate.
- [ ] Classify applied faults as correct execution, incorrect result, detected
      error, or failure to complete, using the documented precedence.
      Record harness errors and rejected/unapplied faults separately.
- [ ] Record the actual mutation edge independently of completion consumption.
      Save targets before execution, bind each variant to its own manifest,
      reject configuration mismatches, and support replay/resume by trial ID.

Campaigns must classify unexpected program outcomes instead of retaining the
fixed demonstration's assertions that every trial has one particular result.

### Workloads and pilot

- [ ] Repeated array reads with independently checked outputs.
- [ ] Stores followed by conflicting accesses and reloads, exposing dirty-state
      behavior and changes to backing memory.
- [ ] Controlled conflicts, exposing tag/valid faults and victim behavior.

Document inputs, address layout, termination, and host-derived expected outputs.
For small workloads, check relevant final values as well as a summary signature.
Derive conflict addresses from the geometry.

- [ ] Begin with the 64-byte, 16-byte-line, two-way write-back/round-robin geometry
      and zero added memory latency.
- [ ] Save a small targeted pilot spanning all four original structures; run it
      with protection off, data parity only, and data plus metadata parity.
- [ ] Replay the pilot from fresh initialization and require identical event
      cycles and checked outcomes. Validate added memory latency 3 separately.
- [ ] Test faults in added check bits separately; they have no unprotected
      counterpart. Preserve equivalent logical targets across paired variants.
- [ ] Once the runner is stable, expand to the roadmap's 1 KiB study baseline
      and one-variable geometry comparisons. Add seeded sampling with explicit
      eligible populations, exclusions, sample counts, and uncertainty estimates.

Acceptance: saved trials replay/resume deterministically and produce machine-
readable records plus outcome tables by structure, workload, and protection.
A targeted pilot validates the runner; vulnerability rankings require a suitable
sampling campaign.

## 5. Complete Stage 5: overhead, analysis, and report

- [ ] Compare protection off, data-only parity, and data-plus-metadata parity
      under identical geometry and workload settings.
- [ ] Isolate injection overhead by comparing injection-disabled and
      injection-enabled versions under the same protection setting.
- [ ] Report raw check-bit counts separately from synthesized logic/register/RAM
      costs. Preserve reporting outputs when measuring the generated hardware.
- [ ] Measure fault-free cycle counts, injection pause, and detection latency.
      Compare synthesized timing when suitable tools are available. Generic
      logic depth is not a measured maximum clock frequency.
- [ ] Report rates using applied-fault denominators. Keep rejected trials,
      harness failures, targeted examples, and sampled statistics identifiable.
      Equal samples per structure are not overall system fault probabilities.
- [ ] Archive configurations, source revisions/patches, tool versions, trial
      lists, evidence, and analysis commands so report claims can be reproduced.
- [ ] State the protection boundary and remaining unprotected structures.
      Optionally demonstrate that corruption before parity generation can pass
      cache parity; do not broaden the storage-upset guarantee into bus protection.

Acceptance: conclusions about coverage and cost are traceable to saved
experiments and actual measurements. Unmeasured area, timing, power, and physical
fault rates are explicitly identified.

## 6. Optional recovery milestone after detection evaluation

- [ ] Start with invalidation/refetch for a verified clean line; keep dirty-data
      failures fatal. Preserve dirty neighbors if recovery is later word-granular.
- [ ] Evaluate one correction approach, such as a validated SECDED implementation
      or basic L1 CPPC, as a separate protection variant.
- [ ] A CPPC extension needs per-word dirty tracking, correction registers, a
      cache scan, and tests of the XOR invariant through stores and evictions.
      Validate old dirty data before using it to update recovery information.
- [ ] Explicitly define correctable fault patterns, trusted recovery state,
      failure handling, and any target/manifest changes. Record detected-and-
      recovered execution separately from detected stops.

Recovery, bus protection, physical fault injection, FPGA deployment, and
verification-framework migration are separate extensions. The
metadata milestone is complete with exact-mutation and fail-stop tests. The next
deliverable is a replayable targeted campaign pilot.
