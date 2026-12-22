package cache

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec

class FaultHookIntegrationSpec extends AnyFlatSpec with ChiselScalatestTester {
  private val base = CacheConfig(capacityBytes = 64, numWays = 2,
    faultInjection = true, enableDataParity = true, enableMetadataParity = true)

  private def bench(dut: HookParityCache, cfg: CacheConfig): CacheHarness = {
    dut.clock.setTimeout(0)
    dut.inspect.sample.poke(false.B)
    dut.inspect.set.poke(0.U)
    new CacheHarness(dut, cfg, memLatency = 1)
  }

  behavior of "Integrated fault-hook ownership and boundaries"

  it should "reject configurations with two mutation owners" in {
    intercept[IllegalArgumentException] {
      base.copy(enableFaultInjection = true)
    }
  }

  for ((cfg, field) <- Seq(base.copy(numWays = 4) -> "set", base.copy(numWays = 1) -> "way")) {
    it should s"leave invalid $field and flag-bit commands unaccepted without changing storage" in {
      // Use a singleton set for the set-boundary case; its one-bit wire can encode 1.
      val geometry = if (field == "set") cfg.copy(capacityBytes = 64) else cfg
      test(new HookParityCache(geometry)) { dut =>
        val h = bench(dut, geometry)
        h.write(0, 0x123)
        val before = h.memoryEvents.toVector
        dut.hook.bits.region.poke(FaultRegionCode.valid.U)
        dut.hook.bits.set.poke((if (field == "set") 1 else 0).U)
        dut.hook.bits.way.poke((if (field == "way") 1 else 0).U)
        dut.hook.bits.bit.poke(0.U)
        dut.hook.valid.poke(true.B)
        for (_ <- 0 until 3) {
          dut.hook.ready.expect(false.B)
          dut.io.req.ready.expect(false.B)
          dut.inspect.dataWrite.expect(false.B)
          dut.inspect.tagWrite.expect(false.B)
          h.step()
        }
        dut.hook.bits.set.poke(0.U)
        dut.hook.bits.way.poke(0.U)
        dut.hook.bits.bit.poke(1.U)
        dut.hook.ready.expect(false.B)
        h.step()
        dut.hook.valid.poke(false.B)
        assert(h.memoryEvents.toVector == before)
        assert(h.read(0).data == 0x123)
        dut.io.parityError.get.valid.expect(false.B)
      }
    }
  }

  it should "cancel a pending RAM mutation at reset" in {
    test(new HookParityCache(base)) { dut =>
      val h = bench(dut, base)
      h.write(0, 0x123)
      dut.hook.bits.region.poke(FaultRegionCode.data.U)
      dut.hook.bits.set.poke(0.U)
      dut.hook.bits.way.poke(0.U)
      dut.hook.bits.bit.poke(0.U)
      dut.hook.valid.poke(true.B)
      dut.hook.ready.expect(true.B)
      h.step() // Accept and read; the write has not committed.
      dut.hook.valid.poke(false.B)
      dut.inspect.dataWrite.expect(true.B)
      dut.reset.poke(true.B)
      dut.inspect.sample.poke(true.B)
      dut.hook.ready.expect(false.B)
      dut.inspect.dataWrite.expect(false.B)
      h.step()
      assert((dut.inspect.data(0).peekInt() & ((BigInt(1) << base.wordBits) - 1)) == 0x123)
      dut.inspect.sample.poke(false.B)
      dut.reset.poke(false.B)
      dut.io.parityError.get.valid.expect(false.B)
      assert(h.read(0).data == h.backingWord(0))
    }
  }

  it should "retain the write-through hook's ignored dirty command" in {
    val cfg = base.copy(writePolicy = WriteThrough)
    test(new HookParityCache(cfg)) { dut =>
      val h = bench(dut, cfg)
      h.read(0)
      h.write(0, 0x123)
      dut.hook.bits.region.poke(FaultRegionCode.dirty.U)
      dut.hook.bits.set.poke(0.U)
      dut.hook.bits.way.poke(0.U)
      dut.hook.bits.bit.poke(0.U)
      dut.hook.valid.poke(true.B)
      dut.hook.ready.expect(true.B)
      h.step()
      dut.hook.valid.poke(false.B)
      dut.inspect.dirty(0).expect(false.B)
      dut.inspect.dirtyCheck(0).expect(false.B)
      assert(h.read(0).data == 0x123)
      dut.io.parityError.get.valid.expect(false.B)
    }
  }

  it should "identify the selected injector and its available targets in manifest version four" in {
    val hook = FaultManifest.json(base)
    val legacy = FaultManifest.json(base.copy(faultInjection = false, enableFaultInjection = true))
    val disabled = FaultManifest.json(base.copy(faultInjection = false))
    assert(hook.contains("\"schemaVersion\": 4"))
    assert(hook.contains("\"injectorInterface\": \"four_region_hook\""))
    assert(hook.contains("\"injectableTargetCodes\": [0,1,2,3]"))
    assert(hook.contains("\"structure\": 2"))
    assert(hook.contains("\"commitEdgesAfterAcceptance\": {\"ram\": 1, \"register\": 0}"))
    assert(legacy.contains("\"injectorInterface\": \"command_response\""))
    assert(legacy.contains("\"injectableTargetCodes\": [0,1,2,3,4,5,6,7]"))
    assert(disabled.contains("\"injectorInterface\": \"none\""))
    assert(disabled.contains("\"injectableTargetCodes\": []"))
  }
}
