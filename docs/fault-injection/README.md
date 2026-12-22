# Cache parity and the existing fault injector

The cache supports optional detection of stored-bit errors. The existing
four-region injector and random/targeted planner are retained. There is one
injector interface, with no manifest or additional Python tooling.

## Configuration

```scala
CacheConfig(
  capacityBytes = 64,
  numWays = 2,
  faultInjection = true,
  enableDataParity = true,
  enableMetadataParity = true
)
```

All three flags default to false. Either parity feature also works with injection
disabled. `CacheConfig` and the parity error definitions live in `model.scala`;
storage, checking, and the optional injector live in `cache.scala`.
`CacheAdapter` forwards the injector and optional error output to Wildcat.

## What the parity checks

Each data word has one even-parity bit: the XOR of its data bits. Each tag has
one XOR parity bit. Valid and dirty each have an independent duplicate check bit;
for a single Boolean, that is its even-parity code. Legitimate writes update
values and their check bits together. Injected flips preserve existing check bits.

Loads check the requested word. Partial stores check the old word before merging
bytes. A full-word store can replace faulty old data; it preserves check bits of
untouched words. A dirty victim's entire line is checked before write-back.

Metadata checks cover every way in the requested set, including valid/dirty bits
whose value is zero. Tags are checked only after valid-bit integrity succeeds,
so uninitialized invalid tags are ignored. Priority is valid, dirty, tag, then
data, with the lowest failing way/word chosen within each category.

On mismatch, the cache suppresses the response, writes, replacement updates, and
memory requests in that cycle, then keeps `parityError.valid` asserted until reset.
The report contains the triggering request, protection group, set, way, word,
and context. Metadata errors set `lineAddrValid = false`; their resident address
cannot be trusted. The pending CPU operation stalls. No correction is performed,
and reset is a restart boundary which can discard dirty data.

## Injector contract

The public API remains `faultInjection = true` and `cache.io.fault`, a
`Decoupled[FaultReq]` input. Regions are data=0, tag=1, valid=2, dirty=3. Hold
`valid` until `ready` and keep the fields stable. Validate coordinates and bit
indices before offering a request; invalid commands remain unaccepted.

The cache accepts only while idle, outside reset, and free of a latched parity
failure. Flags flip at acceptance; RAM targets are read at acceptance and flipped
one edge later. The injector reserves the cache ahead of CPU requests. Reset
cancels a pending RAM flip. The original write-through dirty command remains an
accepted no-op, and the planner excludes it. There is no completion response.

Check bits are exercised only through test-fixture ports; the production injector
retains its four-region format. A fault is detected when the affected information
is checked. Unused, invalid, or overwritten faults may not cause a report, and an
even number of flips within one parity group can cancel. Bus transfers, backing
memory, CPU/control logic, and the checker itself are outside this protection.

## Tests

From `cache-generator`:

```sh
sbt -batch "testOnly cache.CacheParitySpec"
sbt -batch test
```

`CacheParitySpec` checks the real injector with parity on/off, independent feature
flags, exact mutations, check-bit corruption, masked stores, dirty write-back,
reset, and singleton geometry. Check-bit writes and raw RAM observation ports
exist only in the test subclass. The original cache, hook, and planner tests remain.

From `integration/wildcat`:

```sh
sbt -batch "testOnly wildcat.HookParityProgramSpec"
```

Eight cases run the real injector through the adapter and ThreeCats CPU: four
regions at memory latencies 0 and 3. They observe mutation and verify that the
following corrupted load does not commit; registers, error reports, and stopped
execution are checked for 16 more cycles. The fixture is local to that test file.

Random/targeted campaign automation and measured hardware overhead remain future
work. These tests demonstrate controlled single-bit detection.

## Synthesis preservation

`dontTouch` retains separate valid/dirty flag and check registers through Chisel
compilation. Downstream synthesis must also preserve the copies; merging them
would remove their error detection. For Yosys, after `proc` and before `opt` or
`synth`, run the small constraint file from `cache-generator`:

```text
script preserve-metadata.ys
```

Other synthesis tools need equivalent keep/no-merge constraints. The former
`synthesis` folder and its Python self-test are removed. The four-line constraint
is retained for hardware correctness; it is not needed to run RTL simulation.
Full mapped-netlist and physical verification remain separate work.
