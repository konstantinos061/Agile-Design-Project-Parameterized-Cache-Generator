package wildcat.pipeline

import cache.fault.{Fault, FaultRegion}
import chisel3._
import chiseltest._

/** Everything we observed in one run. Raw facts only: the verdict is SignatureAnalyzer's job. */
case class RunRecord(
    done: Boolean,          // the benchmark reported its signature
    detected: Boolean,      // parity stopped the cache
    signature: BigInt,      // only meaningful when done
    cycles: Long,
    injected: Seq[Fault]    // faults that really happened, with the cycle at which they happened
)

/** Runs one benchmark on a FaultSystem and carries out a fault plan from FaultPlanner. */
class FaultDriver(dut: FaultSystem) {
  private var now = 0L      // cycles since reset

  private def step(n: Int): Unit = { dut.clock.step(n); now += n }
  private def finished: Boolean = dut.io.done.peekBoolean() || dut.io.detected.peekBoolean()

  /** Move to `cycle`, in blocks, because looking at the outputs every cycle is slow. */
  private def advanceTo(cycle: Long): Unit =
    while (now < cycle && !finished) step(math.min(100L, cycle - now).toInt)

  /** Offer one flip and wait until the cache takes it (only when idle). None = it never did. */
  private def inject(f: Fault, limit: Long): Option[Fault] = {
    val port = dut.fault.get
    port.bits.region.poke(FaultRegion.code(f.region).U)
    port.bits.set.poke(f.set.U)
    port.bits.way.poke(f.way.U)
    port.bits.bit.poke(f.bit.U)
    port.valid.poke(true.B)
    while (!port.ready.peekBoolean() && !finished && now < limit) step(1)
    val taken = port.ready.peekBoolean() && !finished
    val at = now
    if (taken) step(1)      // the flip is accepted on this clock edge
    port.valid.poke(false.B)
    if (taken) Some(f.copy(cycle = at)) else None
  }

  /** One complete run from reset. An empty plan is a golden run. `maxCycles` is the hang limit. */
  def run(plan: Seq[Fault], maxCycles: Long): RunRecord = {
    dut.fault.foreach(_.valid.poke(false.B))
    dut.reset.poke(true.B)
    dut.clock.step(2)
    dut.reset.poke(false.B)
    now = 0L

    val injected = plan.flatMap { f =>
      advanceTo(f.cycle)
      if (finished) None else inject(f, maxCycles)
    }
    advanceTo(maxCycles)

    RunRecord(dut.io.done.peekBoolean(), dut.io.detected.peekBoolean(),
      dut.io.signature.peekInt(), dut.io.cycles.peekInt().toLong, injected)
  }
}
