# Related work and adoption decisions

Reviewed on 2026-12-14. This review changes the plan and future trial-record
requirements. It does not import framework code, change the working injector, or
claim additional experiments were run.

## Source assessment

**NAIL is the most relevant methodological reference.** It adds configurable
state-dependent triggers and generated C++ configuration support. Its demonstrated
Rocket register-file example modifies write data when a target-address/write-enable
condition matches; its evaluation used Chisel 3.6.1. That example does not by itself
establish arbitrary-time mutation of an already stored SRAM bit. See Sections III
and IV of the [NAIL paper, v1](https://arxiv.org/pdf/2508.06344v1).

The paper links the [NAIL repository](https://gitlab.iti.uni-luebeck.de/pubs/nail).
The public project page was accessible during this review, but its source/build
and license were not verified. The paper's evaluation version is evidence about
that evaluation, not proof of the repository's present compatibility.

**Chiffre is useful architecture and implementation prior work.** It combines
Chisel annotations, FIRRTL instrumentation passes, and runtime configuration.
It supports standalone controllers as well as a Rocket RoCC controller; using
Chiffre does not inherently require replacing Wildcat with Rocket. Its scan-chain
configuration and selection of injector types suggest separating configuration,
control, and mutation in our implementation. See the
[Chiffre README](https://github.com/IBM/chiffre#readme).

However, its inspected build defaults to Chisel 3.5.6 and chisel-iotesters 2.5.6,
while our builds use Chisel 6.7.0 and ChiselTest 6.0.0. A dependency addition alone
is not a demonstrated integration path. See
[Chiffre's build](https://github.com/IBM/chiffre/blob/master/build.sbt) and our
[cache build](../../cache-generator/build.sbt).

**The linked FIRRTL repository is compiler infrastructure, not an injection
framework.** It is archived and points to CIRCT as its successor. FIRRTL as an IR
remains relevant; the archived Scala compiler and modern CIRCT compiler are
distinct implementations. See the
[repository's archive notice](https://github.com/chipsalliance/firrtl#readme).

Chisel's documentation explains that production generation moved to CIRCT, while
ChiselTest retains compatibility through a fork of the Scala FIRRTL compiler.
Consequently, seeing `.lo.fir` test artifacts does not prove that legacy
instrumentation passes work in our production generation path. Keep the validated
test flow; an additional compiler/framework migration is a separate task. See the
[official migration background](https://www.chisel-lang.org/docs/appendix/migrating-from-chiseltest).

## Adoption decision

Keep the explicit optional cache port and storage read/modify/write mechanism.
Our four known target structures have cache-specific port arbitration and
initialization requirements. Automatic circuit instrumentation would still need
to prove those semantics and preserve memory inference. Porting a general compiler
framework has limited payoff for the present case study.

Use the sources as related work and adopt their useful architectural ideas in
small pieces. A future study targeting many unrelated registers, controller
signals, or generated modules could justify evaluating automatic instrumentation.
That expansion is outside the present fault model.

No external source code has been copied. Chiffre identifies its license as
[Apache 2.0](https://github.com/IBM/chiffre/blob/master/LICENSE). Any future direct
reuse should pin the source revision, check its license/notices, and first prove
a minimal compatible injector and memory test before changing the main build.
No NAIL or Chiffre integration build was attempted in this review.

## Improvements adopted in the plan

The following are our design recommendations for this cache, not reported results
from the cited frameworks.

### Trigger selection belongs above the mutation interface

Start with a testbench condition such as the completion of a selected store or
program marker. Arm it once, gate subsequent CPU requests, drain earlier work,
verify the initialized target's physical placement, and send one ordinary fault
command. Disarm after acceptance so a condition remaining true cannot retrigger.

The hardware continues to accept only at an idle boundary. Event observation,
command request, acceptance, actual application, and response consumption are
different moments and must be recorded separately. A queued command must not
silently become a fault in another line after intervening replacement.

This gives us a practical form of state-dependent scheduling without adding scan
chains, a RoCC coprocessor, or a general hardware trigger engine to Wildcat.

### Preserve a precise storage-upset model

| Mechanism | Consequence | Scope |
| --- | --- | --- |
| Toggle one stored bit once | Corrupted state persists until overwritten | Current study |
| Corrupt data on a selected normal write | Bad data enters storage at that write event | Separate fault model |
| Mask a memory read output | A read can be wrong while the stored array stays unchanged | Separate fault model |
| Continuously force a bit | Later writes may be prevented from repairing it | Separate fault model |

The event that introduces an upset can be transient even though its effect on
stored state persists. Do not mix these models in one denominator or claim an
equivalent cache vulnerability measurement without validating equivalence.

### Generate target descriptions from the configuration

Use one description for implemented structures, command encodings, field widths,
legal indices, and bit numbering. Emit a manifest for the campaign runner and
record its identifier with every trial. Validate that the selected manifest and
cache configuration match before simulation. Keep this simpler than a generated
C++ control library: the current testbench already has Scala access to CacheConfig.

Record `faultModel`, sampling distribution, trigger definition/occurrence,
`trigger.observedCycle`, target manifest ID, and related control-run IDs alongside
the existing seeds and handshake cycles. These are additions to the proposed
first-runner schema, not changes to the hardware command.

### Establish controls before scaling the campaign

| Run | Purpose |
| --- | --- |
| Injection disabled | Original fault-free reference |
| Injection enabled, no command | Check that unused instrumentation preserves normal behavior and timing |
| Injection enabled, equal CPU pause, no mutation | Check whether the injection window itself changes outputs or normal access order |
| Injection enabled, one acknowledged upset | Measure the consequence of the changed stored bit |

The equal-pause run reproduces the CPU gating interval measured for the faulted
run. It uses no mutation command; injecting twice is not a suitable control.
Compare final outputs and relevant memory accesses as well as termination.
Keep instrumentation delay separate from program slowdown caused by corruption.

Replay a small saved set of trials from fresh initialization at least twice before
launching a larger campaign. Repeated records test reproducibility; they are not
additional independent fault samples. Preserve the existing separation between
physical-bit sampling and occupied-line conditional sampling.

## Consequences for later stages and reporting

- Stage 2 defines the target description while adding tag/metadata mutation.
- Stage 3 adds one event scheduler and the disabled/unused/equal-pause controls.
- Stage 4 emits manifests and explicit trial records, checks replay, then expands
  workloads and sample counts.
- Stage 5 measures this cache's overhead, reports sampling and idle-boundary
  restrictions, and matches optional parity trials at equivalent program events.

Resource figures from another processor and injector are not estimates of our
cache overhead. Likewise, idle-boundary injections describe vulnerability under
that scheduling restriction, rather than uniform susceptibility at every clock
edge. The report's contribution is the validated cache case study and its
limitations; it does not depend on claiming a new general injection framework.
