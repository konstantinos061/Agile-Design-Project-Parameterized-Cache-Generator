package wildcat.pipeline

import cache._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec

/** Fault-free runs: every configuration must give the signature that plain Scala predicts. */
class GoldenRunSpec extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Fault-free benchmark"

  for (app <- Seq("prefix", "list"); policy <- Seq(WriteBack, WriteThrough); ways <- Seq(1, 2, 4)) {
    it should s"give the expected signature for $app with $policy, $ways way(s)" in {
      val cfg = CacheConfig(writePolicy = policy, numWays = ways)
      test(new FaultSystem(Benchmarks.file(app), cfg)).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
        dut.clock.setTimeout(0)
        val start = System.nanoTime()
        val r = new FaultDriver(dut).run(Nil, maxCycles = 1000000)
        val ms = (System.nanoTime() - start) / 1000000
        println(f"GOLDEN $app%-6s $policy%-12s ways=$ways sig=0x${r.signature.toString(16)} cycles=${r.cycles} " +
          s"hits=${dut.io.hits.peekInt()} misses=${dut.io.misses.peekInt()} time=${ms}ms")
        assert(r.done, "benchmark did not finish")
        assert(r.signature == Benchmarks.expected(app))
      }
    }
  }
}
