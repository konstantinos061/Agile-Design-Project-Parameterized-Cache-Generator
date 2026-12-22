package cache

import chisel3._
import chisel3.util._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec

/** All extra RAM ports and state observations belong only to this test subclass. */
class ObservedMetadataCache(cfg: CacheConfig) extends SetAssociativeCache(cfg) {
  require(cfg.enableMetadataParity)
  val inspect = IO(new Bundle {
    val sample = Input(Bool())
    val set = Input(UInt(math.max(1, cfg.indexBits).W))
    val data = Output(Vec(cfg.numWays, UInt(cfg.storedLineBits.W)))
    val tags = Output(Vec(cfg.numWays, UInt(cfg.storedTagBits.W)))
    val valid = Output(Vec(cfg.numWays, Bool()))
    val dirty = Output(Vec(cfg.numWays, Bool()))
    val validCheck = Output(Vec(cfg.numWays, Bool()))
    val dirtyCheck = Output(Vec(cfg.numWays, Bool()))
    val dataWrite = Output(Bool())
    val tagWrite = Output(Bool())
    val replacement = Output(UInt(math.max(1, cfg.numSets * math.max(cfg.wayBits, cfg.numWays - 1)).W))
  })
  val selectedSet = if (cfg.numSets == 1) 0.U else inspect.set
  inspect.data := VecInit(dataMem.map(_.read(selectedSet, inspect.sample)))
  inspect.tags := VecInit(tagMem.map(_.read(selectedSet, inspect.sample)))
  inspect.valid := (if (cfg.numSets == 1) validBits(0) else validBits(selectedSet))
  inspect.dirty := (if (cfg.numSets == 1) dirtyBits(0) else dirtyBits(selectedSet))
  inspect.validCheck := (if (cfg.numSets == 1) validParity.get(0) else validParity.get(selectedSet))
  inspect.dirtyCheck := (if (cfg.numSets == 1) dirtyParity.get(0) else dirtyParity.get(selectedSet))
  inspect.dataWrite := dataWriteEnable
  inspect.tagWrite := tagWriteEnable
  inspect.replacement := nextVictim.map(_.asUInt).orElse(plruState.map(_.asUInt)).getOrElse(replacement)
}

class MetadataParitySpec extends AnyFlatSpec with ChiselScalatestTester with FaultInjectionTestSupport {
  behavior of "Tag, valid and dirty parity"
  private val base = CacheConfig(capacityBytes = 64, numWays = 2,
    enableDataParity = true, enableMetadataParity = true, enableFaultInjection = true)
  private case class Stored(data: BigInt, tag: BigInt, valid: Boolean, dirty: Boolean,
      validCheck: Boolean, dirtyCheck: Boolean)

  private def harness(dut: ObservedMetadataCache, cfg: CacheConfig): CacheHarness = {
    dut.clock.setTimeout(0)
    dut.inspect.sample.poke(false.B)
    dut.inspect.set.poke(0.U)
    new CacheHarness(dut, cfg, memLatency = 2, readReqStall = 1,
      readBeatStall = 1, writeReqStall = 2, writeBeatStall = 1, writeAckLatency = 2)
  }

  private def snapshot(dut: ObservedMetadataCache, cfg: CacheConfig): Vector[Vector[Stored]] = {
    val rows = (0 until cfg.numSets).map { set =>
      dut.inspect.set.poke(set.U)
      dut.inspect.sample.poke(true.B)
      dut.clock.step()
      (0 until cfg.numWays).map { way => Stored(dut.inspect.data(way).peekInt(),
        dut.inspect.tags(way).peekInt(), dut.inspect.valid(way).peekBoolean(),
        dut.inspect.dirty(way).peekBoolean(), dut.inspect.validCheck(way).peekBoolean(),
        dut.inspect.dirtyCheck(way).peekBoolean()) }.toVector
    }.toVector
    dut.inspect.sample.poke(false.B)
    rows
  }

  private def blocked(dut: ObservedMetadataCache): Unit = {
    dut.io.req.ready.expect(false.B)
    dut.io.resp.valid.expect(false.B)
    dut.io.memReq.valid.expect(false.B)
    dut.io.memWriteReq.valid.expect(false.B)
    dut.io.memWriteData.valid.expect(false.B)
    dut.inspect.dataWrite.expect(false.B)
    dut.inspect.tagWrite.expect(false.B)
    dut.io.legacyFault.foreach(_.cmd.ready.expect(false.B))
  }

  private def expectStop(dut: ObservedMetadataCache, h: CacheHarness, addr: Long,
      structure: Int, way: Int = 0, write: Boolean = false, mask: Int = 0): Unit = {
    val before = snapshot(dut, h.cfg)
    val events = h.memoryEvents.toVector
    dut.io.req.bits.addr.poke(addr.U)
    dut.io.req.bits.isWrite.poke(write.B)
    dut.io.req.bits.writeData.poke(0x55.U)
    dut.io.req.bits.writeMask.poke(mask.U)
    dut.io.req.valid.poke(true.B)
    dut.io.req.ready.expect(true.B)
    h.step()
    dut.io.req.valid.poke(false.B)
    val replacementBefore = dut.inspect.replacement.peekInt()
    dut.io.parityError.get.valid.expect(false.B)
    blocked(dut) // The response and writes must already be suppressed before the error edge.
    h.step()
    dut.io.req.valid.poke(true.B)
    dut.io.req.bits.addr.poke((addr ^ h.cfg.lineBytes).U)
    dut.io.legacyFault.foreach(_.cmd.valid.poke(true.B))
    for (_ <- 0 until 16) {
      val error = dut.io.parityError.get
      error.valid.expect(true.B)
      error.bits.structure.expect(structure.U)
      error.bits.requestAddr.expect(addr.U)
      error.bits.set.expect(((BigInt(addr) >> h.cfg.offsetBits) & BigInt(h.cfg.numSets - 1)).U)
      error.bits.way.expect(way.U)
      error.bits.word.expect(0.U)
      error.bits.lineAddrValid.expect(false.B)
      error.bits.lineAddr.expect(0.U)
      error.bits.context.expect(ParityErrorContext.metadataLookup)
      blocked(dut)
      dut.inspect.replacement.expect(replacementBefore.U)
      h.step()
    }
    dut.io.req.valid.poke(false.B)
    dut.io.legacyFault.foreach(_.cmd.valid.poke(false.B))
    assert(snapshot(dut, h.cfg) == before, "a detected operation must not alter storage")
    assert(h.memoryEvents.toVector == events, "a detected operation must not issue memory traffic")
  }

  private val geometries = Seq(base, base.copy(numWays = 1),
    base.copy(capacityBytes = 16, lineBytes = 4, numWays = 4),
    base.copy(capacityBytes = 4, addrWidth = 64, lineBytes = 1, wordBytes = 1,
      memBeatBytes = 1, numWays = 4))
  for ((cfg, index) <- geometries.zipWithIndex) {
    it should s"change exactly one stored bit across every target, set and way for geometry $index" in {
      test(new ObservedMetadataCache(cfg)) { dut =>
        val h = harness(dut, cfg)
        val words = initialize(h)
        val original = snapshot(dut, cfg)
        for (set <- 0 until cfg.numSets; way <- 0 until cfg.numWays) {
          val tag = BigInt(lineAddress(cfg, set, way)) >> (cfg.offsetBits + cfg.indexBits)
          assert(original(set)(way).tag == (tag | (BigInt(tag.bitCount & 1) << cfg.tagBits)))
          assert(original(set)(way).validCheck && original(set)(way).dirtyCheck)
        }
        for (target <- cfg.faultTargets; set <- 0 until cfg.numSets; way <- 0 until cfg.numWays;
             bit <- Seq(0, target.bitWidth - 1).distinct) {
          inject(dut, set, way, bit, structure = target.code.U, responseStall = 2)
          val line = original(set)(way)
          val changed = target.code match {
            case 0 => line.copy(data = line.data ^ (BigInt(1) << bit))
            case 1 => line.copy(tag = line.tag ^ (BigInt(1) << bit))
            case 2 => line.copy(valid = !line.valid)
            case 3 => line.copy(dirty = !line.dirty)
            case 4 => line.copy(data = line.data ^ (BigInt(1) << (cfg.lineBits + bit)))
            case 5 => line.copy(tag = line.tag ^ (BigInt(1) << cfg.tagBits))
            case 6 => line.copy(validCheck = !line.validCheck)
            case 7 => line.copy(dirtyCheck = !line.dirtyCheck)
          }
          assert(snapshot(dut, cfg) == original.updated(set, original(set).updated(way, changed)))
          inject(dut, set, way, bit, structure = target.code.U)
          assert(snapshot(dut, cfg) == original)
        }
        checkWords(h, words)
      }
    }
  }

  for (dataParity <- Seq(false, true); code <- Seq(1, 2, 3, 5, 6, 7)) {
    it should s"stop target $code before a response with data parity $dataParity" in {
      val cfg = base.copy(enableDataParity = dataParity)
      test(new ObservedMetadataCache(cfg)) { dut =>
        val h = harness(dut, cfg)
        h.write(0, 0x123)
        inject(dut, 0, 0, 0, structure = code.U)
        val group = if (code >= 5) code - 4 else code
        // A tag-bit-0 upset would create a false hit at this different address.
        val address = if (code == 1) cfg.numSets.toLong * cfg.lineBytes else 0L
        expectStop(dut, h, address, group)
      }
    }
  }

  for (policy <- Seq(WriteBack, WriteThrough); dataParity <- Seq(false, true)) {
    it should s"maintain metadata through masked traffic and eviction under $policy with data parity $dataParity" in {
      val cfg = base.copy(writePolicy = policy, enableDataParity = dataParity, enableFaultInjection = false)
      test(new ObservedMetadataCache(cfg)) { dut =>
        val h = harness(dut, cfg)
        h.write(0, 0x123, mask = 1, respStall = 3)
        h.read(0)
        h.write(0, 0x44, mask = 1)
        h.write(0, 0, mask = 0)
        for (tag <- 1 to 3) h.read(tag.toLong * cfg.numSets * cfg.lineBytes, respStall = 2)
        assert(h.read(0).data == h.expectedWord(0))
        val rows = snapshot(dut, cfg)
        for (row <- rows; line <- row) {
          assert(line.valid == line.validCheck && line.dirty == line.dirtyCheck)
          if (line.valid) {
            val tag = line.tag & ((BigInt(1) << cfg.tagBits) - 1)
            assert((line.tag >> cfg.tagBits) == (tag.bitCount & 1))
          }
        }
        dut.io.parityError.get.valid.expect(false.B)
      }
    }
  }

  it should "detect an invalid-to-valid flip before using uninitialized tag RAM" in {
    test(new ObservedMetadataCache(base.copy(enableDataParity = false))) { dut =>
      val h = harness(dut, base.copy(enableDataParity = false))
      inject(dut, 1, 1, 0, structure = FaultStructure.valid)
      expectStop(dut, h, base.lineBytes, FaultStructure.validCode, way = 1)
    }
  }

  for (policy <- Seq(RoundRobin, TreePLRU, RandomReplacement); code <- Seq(1, 2, 3)) {
    it should s"prevent a dirty eviction from using target $code with $policy" in {
      val cfg = base.copy(replacementPolicy = policy)
      test(new ObservedMetadataCache(cfg)) { dut =>
        val h = harness(dut, cfg)
        h.write(0, 0x123)
        h.write(cfg.numSets * cfg.lineBytes, 0x456)
        inject(dut, 0, 0, 0, structure = code.U)
        expectStop(dut, h, 2L * cfg.capacityBytes, code)
        assert(h.writebacks.isEmpty)
      }
    }
  }

  it should "detect clean-to-dirty corruption and block even a full-word overwrite" in {
    test(new ObservedMetadataCache(base)) { dut =>
      val h = harness(dut, base)
      h.read(0)
      inject(dut, 0, 0, 0, structure = FaultStructure.dirty)
      expectStop(dut, h, 0, FaultStructure.dirtyCode, write = true, mask = 15)
    }
  }

  it should "check an erroneous non-hit way in the requested set" in {
    test(new ObservedMetadataCache(base)) { dut =>
      val h = harness(dut, base)
      initialize(h)
      inject(dut, 0, 1, 0, structure = FaultStructure.tagParity)
      expectStop(dut, h, 0, FaultStructure.tagCode, way = 1)
    }
  }

  it should "prioritize valid, dirty, tag and data errors deterministically" in {
    test(new ObservedMetadataCache(base)) { dut =>
      for (highest <- Seq(2, 3, 1)) {
        dut.reset.poke(true.B); dut.clock.step(2); dut.reset.poke(false.B)
        val h = harness(dut, base)
        initialize(h)
        inject(dut, 0, 0, 0, structure = FaultStructure.data)
        inject(dut, 0, 1, 0, structure = FaultStructure.tagParity)
        if (highest != 1) inject(dut, 0, 0, 0, structure = FaultStructure.dirtyParity)
        if (highest == 2) inject(dut, 0, 1, 0, structure = FaultStructure.validParity)
        expectStop(dut, h, 0, highest, way = if (highest == 3) 0 else 1)
      }
    }
  }

  it should "ignore invalid tags and their check bits and restart after a detected stop" in {
    test(new ObservedMetadataCache(base)) { dut =>
      var h = harness(dut, base)
      h.write(0, 0x123)
      dut.reset.poke(true.B); dut.clock.step(2); dut.reset.poke(false.B)
      h = harness(dut, base)
      inject(dut, 0, 0, 0, structure = FaultStructure.tagParity)
      assert(h.read(0).data == h.expectedWord(0))
      inject(dut, 0, 0, 0, structure = FaultStructure.validParity)
      expectStop(dut, h, 0, FaultStructure.validCode)
      dut.reset.poke(true.B); dut.clock.step(2); dut.reset.poke(false.B)
      h = harness(dut, base)
      assert(h.read(0).data == h.expectedWord(0))
      dut.io.parityError.get.valid.expect(false.B)
    }
  }

  it should "preserve the even-bit blind spot in a tag" in {
    test(new ObservedMetadataCache(base)) { dut =>
      val h = harness(dut, base)
      val original = h.read(0).data
      inject(dut, 0, 0, 0, structure = FaultStructure.tag)
      inject(dut, 0, 0, 1, structure = FaultStructure.tag)
      val falseHitAddress = 3L * base.numSets * base.lineBytes
      assert(h.read(falseHitAddress).data == original)
      assert(original != h.expectedWord(falseHitAddress))
      dut.io.parityError.get.valid.expect(false.B)
    }
  }

  it should "leave data unprotected in metadata-only mode" in {
    val cfg = base.copy(enableDataParity = false)
    test(new ObservedMetadataCache(cfg)) { dut =>
      val h = harness(dut, cfg)
      h.write(0, 0x123)
      inject(dut, 0, 0, 3)
      assert(h.read(0).data == 0x12b)
      dut.io.parityError.get.valid.expect(false.B)
    }
  }

  it should "report a tag error with singleton indices, wide tags and a nonzero way" in {
    val cfg = geometries.last.copy(enableDataParity = false)
    test(new ObservedMetadataCache(cfg)) { dut =>
      val h = harness(dut, cfg)
      initialize(h)
      inject(dut, 0, 3, 0, structure = FaultStructure.tagParity)
      expectStop(dut, h, 3, FaultStructure.tagCode, way = 3)
    }
  }

  it should "choose the lowest failing way within each metadata category" in {
    test(new ObservedMetadataCache(base)) { dut =>
      for (code <- 5 to 7) {
        dut.reset.poke(true.B)
        dut.clock.step(2)
        dut.reset.poke(false.B)
        val h = harness(dut, base)
        initialize(h)
        for (way <- Seq(1, 0)) inject(dut, 0, way, 0, structure = code.U)
        expectStop(dut, h, base.numSets.toLong * base.lineBytes, code - 4, way = 0)
      }
    }
  }

  it should "reject invalid parity target fields without modifying stored state" in {
    test(new ObservedMetadataCache(base)) { dut =>
      val h = harness(dut, base)
      initialize(h)
      val before = snapshot(dut, base)
      for (code <- 5 to 7) {
        inject(dut, 0, 0, 1, FaultStatus.invalidBit, code.U)
        inject(dut, base.numSets, 0, 0, FaultStatus.invalidSet, code.U)
        inject(dut, 0, base.numWays, 0, FaultStatus.invalidWay, code.U)
      }
      assert(snapshot(dut, base) == before)
      assert(base.faultTargets.map(_.code) == (0 to 7))
      assert(FaultManifest.json(base).contains("\"enableMetadataParity\": true"))
    }
  }
}
