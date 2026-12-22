package cache

import chisel3._
import chisel3.util._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec

/** Raw observations and check-bit corruption exist only in this test fixture. */
private class ParityProbeCache(cfg: CacheConfig) extends SetAssociativeCache(cfg) {
  val inspect = IO(new Bundle {
    val sample = Input(Bool())
    val set = Input(UInt(cfg.setBits.W))
    val flipCheck = Input(Bool())
    val group = Input(UInt(2.W))
    val way = Input(UInt(cfg.wayBits.W))
    val data = Output(Vec(cfg.numWays, UInt(cfg.storedLineBits.W)))
    val tags = Output(Vec(cfg.numWays, UInt(cfg.storedTagBits.W)))
    val valid = Output(Vec(cfg.numWays, Bool()))
    val dirty = Output(Vec(cfg.numWays, Bool()))
    val validCheck = Output(Vec(cfg.numWays, Bool()))
    val dirtyCheck = Output(Vec(cfg.numWays, Bool()))
    val dataWrite = Output(Bool())
    val tagWrite = Output(Bool())
  })
  val selectedSet = if (cfg.numSets == 1) 0.U else inspect.set
  inspect.data := VecInit(dataMem.map(_.read(selectedSet, inspect.sample)))
  inspect.tags := VecInit(tagMem.map(_.read(selectedSet, inspect.sample)))
  inspect.valid := (if (cfg.numSets == 1) validBits(0) else validBits(selectedSet))
  inspect.dirty := (if (cfg.numSets == 1) dirtyBits(0) else dirtyBits(selectedSet))
  inspect.validCheck := validParity.map(p => if (cfg.numSets == 1) p(0) else p(selectedSet))
    .getOrElse(VecInit(Seq.fill(cfg.numWays)(false.B)))
  inspect.dirtyCheck := dirtyParity.map(p => if (cfg.numSets == 1) p(0) else p(selectedSet))
    .getOrElse(VecInit(Seq.fill(cfg.numWays)(false.B)))
  inspect.dataWrite := dataWriteEnable
  inspect.tagWrite := tagWriteEnable

  // The host samples first, then pulses flipCheck on the following cycle.
  for (way <- 0 until cfg.numWays) {
    when(inspect.flipCheck && inspect.way === way.U) {
      if (cfg.enableDataParity) {
        when(inspect.group === 0.U) {
          dataMem(way).write(selectedSet, inspect.data(way) ^ (BigInt(1) << cfg.lineBits).U)
        }
      }
      if (cfg.enableMetadataParity) {
        when(inspect.group === 1.U) {
          tagMem(way).write(selectedSet, inspect.tags(way) ^ (BigInt(1) << cfg.tagBits).U)
        }
        when(inspect.group === 2.U) {
          validParity.get(selectedSet)(way) := !validParity.get(selectedSet)(way)
        }
        when(inspect.group === 3.U) {
          dirtyParity.get(selectedSet)(way) := !dirtyParity.get(selectedSet)(way)
        }
      }
    }
  }
}

class CacheParitySpec extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Cache parity with the four-region injector"
  private val base = CacheConfig(capacityBytes = 64, numWays = 2, faultInjection = true,
    enableDataParity = true, enableMetadataParity = true)
  private case class Entry(data: BigInt, tag: BigInt, valid: Boolean, dirty: Boolean,
      validCheck: Boolean, dirtyCheck: Boolean)

  private def bench(dut: ParityProbeCache, cfg: CacheConfig): CacheHarness = {
    dut.clock.setTimeout(0)
    dut.inspect.sample.poke(false.B)
    dut.inspect.set.poke(0.U)
    dut.inspect.flipCheck.poke(false.B)
    dut.inspect.group.poke(0.U)
    dut.inspect.way.poke(0.U)
    new CacheHarness(dut, cfg, memLatency = 1, writeReqStall = 1, writeAckLatency = 2)
  }

  private def initialize(h: CacheHarness): Unit =
    for (set <- 0 until h.cfg.numSets; way <- 0 until h.cfg.numWays)
      h.write((way.toLong * h.cfg.numSets + set) * h.cfg.lineBytes, BigInt(0x123 + way))

  private def snapshot(dut: ParityProbeCache, cfg: CacheConfig): Vector[Vector[Entry]] = {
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

  private def inject(dut: ParityProbeCache, h: CacheHarness, group: Int,
      set: Int = 0, way: Int = 0, bit: Int = 0): Unit = {
    val fault = dut.io.fault.get
    fault.bits.region.poke(group.U)
    fault.bits.set.poke(set.U)
    fault.bits.way.poke(way.U)
    fault.bits.bit.poke(bit.U)
    fault.valid.poke(true.B)
    fault.ready.expect(true.B)
    dut.io.req.ready.expect(false.B)
    h.step()
    fault.valid.poke(false.B)
    if (group <= 1) { dut.io.req.ready.expect(false.B); h.step() }
    dut.io.req.ready.expect(true.B)
  }

  private def expectStop(dut: ParityProbeCache, h: CacheHarness, address: Long, group: Int,
      way: Int = 0, word: Int = 0, partialStore: Boolean = false,
      writeback: Boolean = false, inspectStorage: Boolean = true): Unit = {
    val before = if (inspectStorage) Some(snapshot(dut, h.cfg)) else None
    val events = h.memoryEvents.toVector
    dut.io.req.bits.addr.poke(address.U)
    dut.io.req.bits.isWrite.poke(partialStore.B)
    dut.io.req.bits.writeData.poke(0x55.U)
    dut.io.req.bits.writeMask.poke((if (partialStore) 1 else 0).U)
    dut.io.req.valid.poke(true.B)
    dut.io.req.ready.expect(true.B)
    h.step()
    dut.io.req.valid.poke(false.B)
    def blocked(): Unit = {
      dut.io.resp.valid.expect(false.B)
      dut.io.memReq.valid.expect(false.B)
      dut.io.memWriteReq.valid.expect(false.B)
      dut.io.memWriteData.valid.expect(false.B)
      dut.inspect.dataWrite.expect(false.B)
      dut.inspect.tagWrite.expect(false.B)
    }
    blocked() // Effects must be suppressed before the sticky report is latched.
    h.step()
    for (_ <- 0 until 16) {
      val error = dut.io.parityError.get
      error.valid.expect(true.B)
      error.bits.structure.expect(group.U)
      error.bits.requestAddr.expect(address.U)
      error.bits.set.expect(((address / h.cfg.lineBytes) % h.cfg.numSets).U)
      error.bits.way.expect(way.U)
      error.bits.word.expect(word.U)
      error.bits.lineAddrValid.expect((group == 0).B)
      if (group != 0) error.bits.lineAddr.expect(0.U)
      if (group != 0) error.bits.context.expect(ParityErrorContext.metadataLookup)
      else if (writeback) {
        error.bits.context.expect(ParityErrorContext.writeback)
        error.bits.lineAddr.expect(0.U)
      } else error.bits.context.expect(if (partialStore) ParityErrorContext.partialStore else ParityErrorContext.load)
      dut.io.req.ready.expect(false.B)
      dut.io.fault.foreach(_.ready.expect(false.B))
      blocked()
      h.step()
    }
    assert(h.memoryEvents.toVector == events)
    before.foreach(rows => assert(snapshot(dut, h.cfg) == rows))
  }

  for (protectedCache <- Seq(false, true); group <- 0 to 3) {
    it should s"change only the selected bit and handle region $group with parity $protectedCache" in {
      val cfg = base.copy(enableDataParity = protectedCache, enableMetadataParity = protectedCache)
      test(new ParityProbeCache(cfg)) { dut =>
        val h = bench(dut, cfg)
        initialize(h)
        val set = cfg.numSets - 1
        val way = cfg.numWays - 1
        val address = (way.toLong * cfg.numSets + set) * cfg.lineBytes
        val bit = if (group == 0) cfg.wordBits - 1 else if (group == 1) cfg.tagBits - 1 else 0
        val before = snapshot(dut, cfg)
        val old = before(set)(way)
        val changed = group match {
          case 0 => old.copy(data = old.data ^ (BigInt(1) << bit))
          case 1 => old.copy(tag = old.tag ^ (BigInt(1) << bit))
          case 2 => old.copy(valid = !old.valid)
          case 3 => old.copy(dirty = !old.dirty)
        }
        val backing = h.backingWord(address)
        inject(dut, h, group, set, way, bit)
        assert(snapshot(dut, cfg) == before.updated(set, before(set).updated(way, changed)))
        if (protectedCache) expectStop(dut, h, address, group, way)
        else {
          val expected = if (group == 0) BigInt(0x123 + way) ^ (BigInt(1) << bit)
            else if (group == 1 || group == 2) backing else BigInt(0x123 + way)
          assert(h.read(address).data == expected)
        }
      }
    }
  }

  for (dataOnly <- Seq(false, true)) {
    it should s"leave the other group unprotected with data-only protection $dataOnly" in {
      val cfg = base.copy(enableDataParity = dataOnly, enableMetadataParity = !dataOnly)
      test(new ParityProbeCache(cfg)) { dut =>
        val h = bench(dut, cfg)
        h.write(0, 0x123)
        val backing = h.backingWord(0)
        inject(dut, h, if (dataOnly) 2 else 0)
        assert(h.read(0).data == (if (dataOnly) backing else BigInt(0x122)))
        dut.io.parityError.get.valid.expect(false.B)
      }
    }
  }

  for (group <- 0 to 3) {
    it should s"detect a flipped check bit in group $group without changing the payload" in {
      val cfg = base.copy(capacityBytes = 16, lineBytes = 4, numWays = 4)
      test(new ParityProbeCache(cfg)) { dut =>
        val h = bench(dut, cfg)
        initialize(h)
        val before = snapshot(dut, cfg)
        val way = cfg.numWays - 1
        val old = before(0)(way)
        dut.inspect.set.poke(0.U)
        dut.inspect.way.poke(way.U)
        dut.inspect.group.poke(group.U)
        dut.inspect.sample.poke(true.B)
        h.step()
        dut.inspect.sample.poke(false.B)
        dut.inspect.flipCheck.poke(true.B)
        h.step()
        dut.inspect.flipCheck.poke(false.B)
        val changed = group match {
          case 0 => old.copy(data = old.data ^ (BigInt(1) << cfg.lineBits))
          case 1 => old.copy(tag = old.tag ^ (BigInt(1) << cfg.tagBits))
          case 2 => old.copy(validCheck = !old.validCheck)
          case 3 => old.copy(dirtyCheck = !old.dirtyCheck)
        }
        assert(snapshot(dut, cfg) == before.updated(0, before(0).updated(way, changed)))
        expectStop(dut, h, way.toLong * cfg.lineBytes, group, way)
      }
    }
  }

  for (policy <- Seq(WriteBack, WriteThrough)) {
    it should s"maintain parity through masked writes and eviction without an injector under $policy" in {
      val cfg = base.copy(capacityBytes = 16, lineBytes = 4, numWays = 4,
        writePolicy = policy, faultInjection = false)
      test(new ParityProbeCache(cfg)) { dut =>
        val h = bench(dut, cfg)
        assert(dut.io.fault.isEmpty)
        for (line <- 0 until 4) h.read(line.toLong * cfg.lineBytes)
        h.write(0, 0x12345678)
        h.write(0, 0x5500, mask = 2)
        h.write(0, 0, mask = 0)
        for (line <- 4 until 8) h.read(line.toLong * cfg.lineBytes)
        assert(h.read(0).data == h.expectedWord(0))
        for (row <- snapshot(dut, cfg); entry <- row) {
          assert(entry.valid == entry.validCheck && entry.dirty == entry.dirtyCheck)
          if (entry.valid) {
            val payload = entry.data & ((BigInt(1) << cfg.lineBits) - 1)
            val tag = entry.tag & ((BigInt(1) << cfg.tagBits) - 1)
            assert((entry.data >> cfg.lineBits) == (payload.bitCount & 1))
            assert((entry.tag >> cfg.tagBits) == (tag.bitCount & 1))
          }
        }
        dut.io.parityError.get.valid.expect(false.B)
      }
    }
  }

  it should "check every dirty-victim word before write-back" in {
    test(new ParityProbeCache(base)) { dut =>
      val h = bench(dut, base)
      h.write(0, 0x123)
      h.write(32, 0x456)
      inject(dut, h, 0, bit = base.wordBits + 3)
      expectStop(dut, h, 64, 0, word = 1, writeback = true)
    }
  }

  it should "detect dirty clearing before it can suppress an eviction write-back" in {
    test(new ParityProbeCache(base)) { dut =>
      val h = bench(dut, base)
      h.write(0, 0x123)
      h.write(32, 0x456)
      inject(dut, h, 3)
      expectStop(dut, h, 64, 3)
    }
  }

  it should "block a partial store from encoding corrupted old data" in {
    test(new ParityProbeCache(base)) { dut =>
      val h = bench(dut, base)
      h.write(0, 0x123)
      inject(dut, h, 0, bit = 31)
      expectStop(dut, h, 0, 0, partialStore = true)
    }
  }

  it should "allow a full-word overwrite to replace faulty data and its parity" in {
    test(new ParityProbeCache(base)) { dut =>
      val h = bench(dut, base)
      h.write(0, 0x123)
      inject(dut, h, 0)
      h.write(0, 0x456)
      assert(h.read(0).data == 0x456)
      dut.io.parityError.get.valid.expect(false.B)
    }
  }

  it should "preserve an untouched word's mismatch when another word is stored" in {
    test(new ParityProbeCache(base)) { dut =>
      val h = bench(dut, base)
      h.write(0, 0x123)
      inject(dut, h, 0, bit = base.wordBits + 3)
      h.write(0, 0x456)
      expectStop(dut, h, 4, 0, word = 1)
    }
  }

  it should "detect invalid-to-valid corruption before using uninitialized tags" in {
    test(new ParityProbeCache(base)) { dut =>
      val h = bench(dut, base)
      inject(dut, h, 2, set = 1, way = 1)
      expectStop(dut, h, 16, 2, way = 1, inspectStorage = false)
    }
  }

  it should "clear a detected failure only when reset restarts the cache" in {
    test(new ParityProbeCache(base)) { dut =>
      val h = bench(dut, base)
      h.write(0, 0x123)
      inject(dut, h, 0)
      expectStop(dut, h, 0, 0)
      dut.reset.poke(true.B)
      h.step()
      dut.reset.poke(false.B)
      dut.io.parityError.get.valid.expect(false.B)
      assert(h.read(0).data == h.backingWord(0))
    }
  }
}
