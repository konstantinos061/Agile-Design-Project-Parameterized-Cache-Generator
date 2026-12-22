package wildcat

import cache._
import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec

/** Execute ThreeCats with the actual public four-region hook and both protections. */
class HookParityProgramSpec extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Wildcat parity through feature/fault-injector"

  for (latency <- Seq(0, 3); region <- 0 to 3) {
    it should s"stop target $region before its load commits with latency $latency" in {
      val cfg = CacheConfig(capacityBytes = 64, numWays = 2, faultInjection = true,
        enableDataParity = true, enableMetadataParity = true)
      test(new FaultProgramTop(cfg, latency, initializeSentinels = true)) { dut =>
        dut.clock.setTimeout(0)
        assert(dut.io.fault.isEmpty)
        val hook = dut.io.hook.get
        hook.valid.poke(false.B)
        hook.bits.region.poke(region.U)
        hook.bits.set.poke(0.U)
        hook.bits.way.poke(0.U)
        hook.bits.bit.poke(0.U)
        dut.io.holdStoreCompletion.poke(true.B)
        dut.io.releaseStore.poke(false.B)
        var waited = 0
        while (!(dut.io.windowHeld.peekBoolean() && dut.io.quiescent.peekBoolean()) && waited < 500) {
          dut.io.stop.expect(false.B)
          dut.clock.step()
          waited += 1
        }
        assert(waited < 500, "completed-store injection window did not arrive")
        dut.io.targetValid.expect(true.B)
        dut.io.targetDirty.expect(true.B)
        hook.valid.poke(true.B)
        hook.ready.expect(true.B)
        val accepted = dut.io.cycle.peekInt()
        dut.clock.step()
        hook.valid.poke(false.B)
        val applied = if (region <= 1) {
          if (region == 0) {
            dut.io.dataWrite.expect(true.B)
            dut.io.dataWriteSet.expect(0.U)
            dut.io.dataWriteWay.expect(0.U)
            assert((dut.io.dataWriteLine.peekInt() & 0xffffffffL) == 0x122)
          } else {
            dut.io.tagWrite.expect(true.B)
            dut.io.tagWriteSet.expect(0.U)
            dut.io.tagWriteWay.expect(0.U)
            dut.io.tagWriteTag.expect(1.U)
          }
          val edge = dut.io.cycle.peekInt()
          dut.clock.step()
          assert(edge == accepted + 1)
          edge
        } else {
          if (region == 2) dut.io.targetValid.expect(false.B) else dut.io.targetDirty.expect(false.B)
          accepted
        }
        dut.io.parityError.get.valid.expect(false.B)
        dut.io.releaseStore.poke(true.B)
        dut.io.cpuAck.expect(true.B) // Deliver only the held, completed store acknowledgment.
        dut.clock.step()
        dut.io.releaseStore.poke(false.B)
        dut.io.holdStoreCompletion.poke(false.B)
        waited = 0
        while (!dut.io.parityError.get.valid.peekBoolean() && waited < 200) {
          dut.io.cpuAck.expect(false.B)
          dut.io.stop.expect(false.B)
          dut.clock.step()
          waited += 1
        }
        assert(waited < 200, "hook upset was not detected at the next load")
        val detected = dut.io.cycle.peekInt()
        for (_ <- 0 until 16) {
          val error = dut.io.parityError.get
          error.valid.expect(true.B)
          error.bits.structure.expect(region.U)
          error.bits.requestAddr.expect(0.U)
          error.bits.set.expect(0.U)
          error.bits.way.expect(0.U)
          error.bits.lineAddrValid.expect((region == 0).B)
          dut.io.registers(3).expect(0x55.U)
          dut.io.registers(4).expect(0x66.U)
          dut.io.registers(10).expect(0x77.U)
          dut.io.cpuAck.expect(false.B)
          dut.io.memoryAck.expect(false.B)
          dut.io.memoryWrite.expect(false.B)
          dut.io.stop.expect(false.B)
          hook.ready.expect(false.B)
          dut.clock.step()
        }
        println(s"[hook-parity] latency=$latency region=$region accepted=$accepted applied=$applied detected=$detected")
      }
    }
  }
}
