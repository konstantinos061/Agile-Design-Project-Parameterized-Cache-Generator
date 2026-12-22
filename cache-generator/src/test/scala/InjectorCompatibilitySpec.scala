package cache

import chisel3._
import chisel3.util._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec

/** Raw observations of the actual feature/fault-injector implementation. */
class HookParityCache(cfg: CacheConfig) extends SetAssociativeCache(cfg) {
  require(cfg.faultInjection && !cfg.enableFaultInjection)
  val hook = io.fault.get

  // Extra RAM read ports belong only to this fixture, for independent mutation evidence.
  val inspect = IO(new Bundle {
    val sample = Input(Bool())
    val set = Input(UInt(cfg.storageSetBits.W))
    val data = Output(Vec(cfg.numWays, UInt(cfg.storedLineBits.W)))
    val tags = Output(Vec(cfg.numWays, UInt(cfg.storedTagBits.W)))
    val valid = Output(Vec(cfg.numWays, Bool()))
    val dirty = Output(Vec(cfg.numWays, Bool()))
    val validCheck = Output(Vec(cfg.numWays, Bool()))
    val dirtyCheck = Output(Vec(cfg.numWays, Bool()))
    val dataWrite = Output(Bool())
    val tagWrite = Output(Bool())
  })
  val sampleSet = if (cfg.numSets == 1) 0.U else inspect.set
  inspect.data := VecInit(dataMem.map(_.read(sampleSet, inspect.sample)))
  inspect.tags := VecInit(tagMem.map(_.read(sampleSet, inspect.sample)))
  inspect.valid := (if (cfg.numSets == 1) validBits(0) else validBits(sampleSet))
  inspect.dirty := (if (cfg.numSets == 1) dirtyBits(0) else dirtyBits(sampleSet))
  inspect.validCheck := validParity.map(p => if (cfg.numSets == 1) p(0) else p(sampleSet))
    .getOrElse(VecInit(Seq.fill(cfg.numWays)(false.B)))
  inspect.dirtyCheck := dirtyParity.map(p => if (cfg.numSets == 1) p(0) else p(sampleSet))
    .getOrElse(VecInit(Seq.fill(cfg.numWays)(false.B)))
  inspect.dataWrite := dataWriteEnable
  inspect.tagWrite := tagWriteEnable
}

class InjectorCompatibilitySpec extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Injector-independent cache protection"
  private val base = CacheConfig(capacityBytes = 64, numWays = 2, faultInjection = true, enableFaultInjection = false)
  private val configurations = (for (data <- Seq(false, true); metadata <- Seq(false, true))
    yield base.copy(enableDataParity = data, enableMetadataParity = metadata)) :+
    base.copy(capacityBytes = 16, lineBytes = 4, numWays = 4,
      enableDataParity = true, enableMetadataParity = true)
  private case class Entry(data: BigInt, tag: BigInt, valid: Boolean, dirty: Boolean,
      validCheck: Boolean, dirtyCheck: Boolean)

  private def snapshot(dut: HookParityCache, cfg: CacheConfig): Vector[Vector[Entry]] = {
    val result = (0 until cfg.numSets).map { set =>
      dut.inspect.set.poke(set.U)
      dut.inspect.sample.poke(true.B)
      dut.clock.step()
      (0 until cfg.numWays).map { way => Entry(dut.inspect.data(way).peekInt(),
        dut.inspect.tags(way).peekInt(), dut.inspect.valid(way).peekBoolean(),
        dut.inspect.dirty(way).peekBoolean(), dut.inspect.validCheck(way).peekBoolean(),
        dut.inspect.dirtyCheck(way).peekBoolean()) }.toVector
    }.toVector
    dut.inspect.sample.poke(false.B)
    result
  }

  for ((cfg, geometry) <- configurations.zipWithIndex; region <- 0 to 3) {
    it should s"preserve storage and protection through actual hook region $region in configuration $geometry" in {
      test(new HookParityCache(cfg)) { dut =>
        dut.clock.setTimeout(0)
        assert(dut.io.legacyFault.isEmpty)
        dut.hook.valid.poke(false.B)
        dut.hook.bits.region.poke(0.U)
        dut.hook.bits.set.poke(0.U)
        dut.hook.bits.way.poke(0.U)
        dut.hook.bits.bit.poke(0.U)
        dut.inspect.sample.poke(false.B)
        dut.inspect.set.poke(0.U)
        val h = new CacheHarness(dut, cfg, memLatency = 2, writeAckLatency = 2)
        // Initialize every RAM location before independently comparing all stored bits.
        for (set <- 0 until cfg.numSets; way <- 0 until cfg.numWays)
          h.write((way.toLong * cfg.numSets + set) * cfg.lineBytes, BigInt(0x120 + way))
        val set = cfg.numSets - 1
        val way = cfg.numWays - 1
        val address = (way.toLong * cfg.numSets + set) * cfg.lineBytes
        val bit = if (region == 0) cfg.wordBits - 1 else if (region == 1) cfg.tagBits - 1 else 0
        val before = snapshot(dut, cfg)
        val original = before(set)(way)
        val changed = region match {
          case 0 => original.copy(data = original.data ^ (BigInt(1) << bit))
          case 1 => original.copy(tag = original.tag ^ (BigInt(1) << bit))
          case 2 => original.copy(valid = !original.valid)
          case 3 => original.copy(dirty = !original.dirty)
        }
        val expected = before.updated(set, before(set).updated(way, changed))
        val backing = h.backingWord(address)
        dut.hook.bits.region.poke(region.U)
        dut.hook.bits.set.poke(set.U)
        dut.hook.bits.way.poke(way.U)
        dut.hook.bits.bit.poke(bit.U)
        dut.hook.valid.poke(true.B)
        dut.hook.ready.expect(true.B)
        dut.io.req.ready.expect(false.B)
        h.step()
        dut.hook.valid.poke(false.B)
        if (region <= 1) {
          // RAM mutation uses the previous edge's read, and holds off the CPU.
          dut.io.req.ready.expect(false.B)
          if (region == 0) dut.inspect.dataWrite.expect(true.B) else dut.inspect.tagWrite.expect(true.B)
          h.step()
        }
        dut.io.req.ready.expect(true.B)
        assert(snapshot(dut, cfg) == expected, "only the selected payload bit may change")
        dut.io.parityError.foreach(_.valid.expect(false.B))

        val detected = if (region == 0) cfg.enableDataParity else cfg.enableMetadataParity
        if (detected) {
          val events = h.memoryEvents.toVector
          dut.io.req.bits.addr.poke(address.U)
          dut.io.req.bits.isWrite.poke(false.B)
          dut.io.req.bits.writeMask.poke(0.U)
          dut.io.req.valid.poke(true.B)
          h.step()
          dut.io.req.valid.poke(false.B)
          // Suppression must precede the edge which latches the error report.
          dut.io.resp.valid.expect(false.B)
          dut.inspect.dataWrite.expect(false.B)
          dut.inspect.tagWrite.expect(false.B)
          h.step()
          for (_ <- 0 until 16) {
            val error = dut.io.parityError.get
            error.valid.expect(true.B)
            error.bits.structure.expect(region.U)
            error.bits.requestAddr.expect(address.U)
            error.bits.set.expect(set.U)
            error.bits.way.expect(way.U)
            error.bits.lineAddrValid.expect((region == 0).B)
            dut.io.req.ready.expect(false.B)
            dut.hook.ready.expect(false.B)
            dut.io.resp.valid.expect(false.B)
            dut.io.memReq.valid.expect(false.B)
            dut.io.memWriteReq.valid.expect(false.B)
            dut.io.memWriteData.valid.expect(false.B)
            dut.inspect.dataWrite.expect(false.B)
            dut.inspect.tagWrite.expect(false.B)
            h.step()
          }
          assert(h.memoryEvents.toVector == events)
          assert(snapshot(dut, cfg) == expected)
        } else {
          val result = h.read(address).data
          val expectedWord = if (region == 0) BigInt(0x120 + way) ^ (BigInt(1) << bit)
            else if (region == 1 || region == 2) backing else BigInt(0x120 + way)
          assert(result == expectedWord)
          dut.io.parityError.foreach(_.valid.expect(false.B))
        }
      }
    }
  }
}
