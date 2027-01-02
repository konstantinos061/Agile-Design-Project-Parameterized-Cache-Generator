package wildcat.pipeline

import cache._
import cache.fault.{Fault, FaultRegion}
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec

/** The same single flip in a full system, without and with data parity. */
class FaultDriverSpec extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "FaultDriver"

  for (parity <- Seq(false, true)) {
    it should s"turn one data flip into ${if (parity) "an alarm" else "a wrong signature"} (data parity $parity)" in {
      val cfg = CacheConfig(numWays = 2, faultInjection = true, enableDataParity = parity)
      test(new FaultSystem(Benchmarks.file("prefix"), cfg)).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
        dut.clock.setTimeout(0)
        val driver = new FaultDriver(dut)
        val golden = driver.run(Nil, 1000000)
        assert(golden.signature == Benchmarks.expected("prefix"))

        // Find a cached word that is still needed: try all sets halfway through the program.
        val plan = (0 until cfg.numSets).map(s => Fault(golden.cycles / 2, FaultRegion.Data, s, 0, 2))
        val bad = driver.run(plan, 3 * golden.cycles)
        println(s"parity=$parity injected=${bad.injected.size} done=${bad.done} detected=${bad.detected} " +
          s"sig=0x${bad.signature.toString(16)}")
        assert(bad.injected.nonEmpty)
        if (parity) assert(bad.detected && !bad.done)
        else assert(bad.done && bad.signature != golden.signature)

        // A reset must remove every trace of the previous faults.
        val again = driver.run(Nil, 1000000)
        assert(again.signature == golden.signature && again.cycles == golden.cycles)
      }
    }
  }
}
