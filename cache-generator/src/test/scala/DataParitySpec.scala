package cache

import chisel3._
import chisel3.util._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec

/** Additional read ports and write observations exist only in this test fixture. */
class ObservedParityCache(cfg: CacheConfig) extends SetAssociativeCache(cfg) {
  require(cfg.enableDataParity)
  val inspect = IO(new Bundle {
    val sample = Input(Bool())
    val set = Input(UInt(math.max(1, cfg.indexBits).W))
    val raw = Output(Vec(cfg.numWays, UInt(cfg.storedLineBits.W)))
    val dataWrite = Output(Bool())
    val tagWrite = Output(Bool())
    val valid = Output(Vec(cfg.numWays, Bool()))
    val dirty = Output(Vec(cfg.numWays, Bool()))
    val replacement = Output(UInt(math.max(1, cfg.numWays - 1).W))
    val victim = Output(UInt(cfg.wayBits.W))
  })
  val set = if (cfg.numSets == 1) 0.U else inspect.set
  inspect.raw := VecInit(dataMem.map(_.read(set, inspect.sample)))
  inspect.dataWrite := dataWriteEnable
  inspect.tagWrite := tagWriteEnable
  inspect.valid := (if (cfg.numSets == 1) validBits(0) else validBits(set))
  inspect.dirty := (if (cfg.numSets == 1) dirtyBits(0) else dirtyBits(set))
  inspect.replacement := nextVictim.map(v => if (cfg.numSets == 1) v(0) else v(set))
    .orElse(plruState.map(v => if (cfg.numSets == 1) v(0) else v(set))).getOrElse(0.U)
  inspect.victim := selectedVictim
}

class DataParitySpec extends AnyFlatSpec with ChiselScalatestTester with FaultInjectionTestSupport {
  behavior of "Word data parity and fail-stop detection"
  private val base = CacheConfig(capacityBytes = 64, numWays = 2,
    enableDataParity = true, enableFaultInjection = true)

  private def harness(dut: ObservedParityCache, cfg: CacheConfig): CacheHarness = {
    dut.clock.setTimeout(0) // All drivers have explicit bounds, including the exhaustive bit sweep.
    dut.inspect.sample.poke(false.B)
    dut.inspect.set.poke(0.U)
    new CacheHarness(dut, cfg, memLatency = 2, writeReqStall = 2,
      writeBeatStall = 1, writeAckLatency = 2, readBeatStall = 1)
  }

  private def raw(dut: ObservedParityCache, cfg: CacheConfig, set: Int = 0): Vector[BigInt] = {
    dut.inspect.set.poke(set.U)
    dut.inspect.sample.poke(true.B)
    dut.clock.step()
    val values = (0 until cfg.numWays).map(dut.inspect.raw(_).peekInt()).toVector
    dut.inspect.sample.poke(false.B)
    values
  }

  // Host-side population count is independent of the RTL XOR implementation.
  private def encoded(line: BigInt, cfg: CacheConfig): BigInt = {
    val mask = (BigInt(1) << cfg.wordBits) - 1
    val parity = (0 until cfg.wordsPerLine).foldLeft(BigInt(0)) { (bits, word) =>
      bits | (BigInt(((line >> (word * cfg.wordBits)) & mask).bitCount & 1) << word)
    }
    line | (parity << cfg.lineBits)
  }

  private def checkBlocked(dut: ObservedParityCache): Unit = {
    dut.io.req.ready.expect(false.B)
    dut.io.resp.valid.expect(false.B)
    dut.io.memReq.valid.expect(false.B)
    dut.io.memWriteReq.valid.expect(false.B)
    dut.io.memWriteData.valid.expect(false.B)
    dut.inspect.dataWrite.expect(false.B)
    dut.inspect.tagWrite.expect(false.B)
    dut.io.legacyFault.foreach(_.cmd.ready.expect(false.B))
  }

  /** Check before the detection edge as well as after it: an ack must never escape. */
  private def expectError(dut: ObservedParityCache, h: CacheHarness, addr: Long,
      context: ParityErrorContext.Type = ParityErrorContext.load, word: Int = 0,
      way: Int = 0, lineAddr: Long = 0, write: Boolean = false, mask: Int = 0): Unit = {
    val before = raw(dut, h.cfg)
    val replacement = dut.inspect.replacement.peekInt()
    val victim = dut.inspect.victim.peekInt()
    val valid = dut.inspect.valid.map(_.peekBoolean()).toVector
    val dirty = dut.inspect.dirty.map(_.peekBoolean()).toVector
    val memoryEvents = h.memoryEvents.toVector
    dut.io.req.valid.poke(true.B)
    dut.io.req.bits.addr.poke(addr.U)
    dut.io.req.bits.isWrite.poke(write.B)
    dut.io.req.bits.writeData.poke(0x55.U)
    dut.io.req.bits.writeMask.poke(mask.U)
    dut.io.req.ready.expect(true.B)
    h.step()
    dut.io.req.valid.poke(false.B)
    dut.io.parityError.get.valid.expect(false.B)
    checkBlocked(dut)
    h.step()
    val error = dut.io.parityError.get
    // Offer both kinds of new request while halted; neither may be accepted.
    dut.io.req.valid.poke(true.B)
    dut.io.legacyFault.foreach(_.cmd.valid.poke(true.B))
    for (_ <- 0 until 16) {
      error.valid.expect(true.B)
      error.bits.requestAddr.expect(addr.U)
      error.bits.lineAddr.expect(lineAddr.U)
      error.bits.lineAddrValid.expect(true.B)
      error.bits.structure.expect(FaultStructure.data)
      error.bits.set.expect(((BigInt(addr) >> h.cfg.offsetBits) & BigInt(h.cfg.numSets - 1)).U)
      error.bits.way.expect(way.U)
      error.bits.word.expect(word.U)
      error.bits.context.expect(context)
      checkBlocked(dut)
      dut.inspect.replacement.expect(replacement.U)
      dut.inspect.victim.expect(victim.U)
      for (w <- 0 until h.cfg.numWays) {
        dut.inspect.valid(w).expect(valid(w).B)
        dut.inspect.dirty(w).expect(dirty(w).B)
      }
      h.step()
    }
    dut.io.req.valid.poke(false.B)
    dut.io.legacyFault.foreach(_.cmd.valid.poke(false.B))
    assert(raw(dut, h.cfg) == before, "detection must preserve data and check bits")
    assert(h.memoryEvents.toVector == memoryEvents, "detection must precede memory side effects")
  }

  private val geometries = Seq(
    base.copy(enableFaultInjection = false),
    base.copy(writePolicy = WriteThrough),
    base.copy(capacityBytes = 16, lineBytes = 4, numWays = 4),
    base.copy(numWays = 1, memBeatBytes = 8),
    base.copy(capacityBytes = 4, lineBytes = 1, wordBytes = 1, memBeatBytes = 1, numWays = 4),
    base.copy(numWays = 4, replacementPolicy = TreePLRU),
    base.copy(numWays = 4, replacementPolicy = RandomReplacement)
  )
  for ((cfg, index) <- geometries.zipWithIndex) {
    it should s"maintain correct parity through fault-free traffic for geometry $index" in {
      test(new ObservedParityCache(cfg)) { dut =>
        val h = harness(dut, cfg)
        val value = BigInt(0x123) & ((BigInt(1) << cfg.wordBits) - 1)
        // A masked allocating miss must encode the installed, merged word.
        h.write(0, value, mask = 1, respStall = 3)
        assert(h.read(0, respStall = 3).data == h.expectedWord(0))
        h.write(0, value)
        h.write(0, 0, mask = 0)
        for (word <- 0 until cfg.wordsPerLine) {
          val addr = word.toLong * cfg.wordBytes
          assert(h.read(addr).data == h.expectedWord(addr))
        }
        val line = (0 until cfg.wordsPerLine).foldLeft(BigInt(0)) { (bits, word) =>
          bits | (h.expectedWord(word.toLong * cfg.wordBytes) << (word * cfg.wordBits))
        }
        assert(raw(dut, cfg).head == encoded(line, cfg))
        // Force conflicts, including dirty eviction and reloading the saved value.
        for (tag <- 1 to cfg.numWays + 1) h.read(tag.toLong * cfg.numSets * cfg.lineBytes)
        assert(h.read(0).data == h.expectedWord(0))
        dut.io.parityError.get.valid.expect(false.B)
      }
    }
  }

  it should "detect every single payload bit and resume after reset and refill" in {
    test(new ObservedParityCache(base)) { dut =>
      for (bit <- 0 until base.lineBits) {
        dut.reset.poke(true.B)
        dut.clock.step(2)
        dut.reset.poke(false.B)
        val h = harness(dut, base)
        h.write(0, 0x123)
        val original = raw(dut, base)
        inject(dut, 0, 0, bit, responseStall = if (bit == 0) 3 else 0)
        val changed = raw(dut, base)
        assert(changed == original.updated(0, original.head ^ (BigInt(1) << bit)))
        val word = bit / base.wordBits
        expectError(dut, h, word.toLong * base.wordBytes, word = word)
      }
      dut.reset.poke(true.B)
      dut.clock.step(2)
      dut.reset.poke(false.B)
      val h = harness(dut, base)
      assert(h.read(0).data == h.expectedWord(0))
      dut.io.parityError.get.valid.expect(false.B)
    }
  }

  it should "flip only the selected check bit and detect each parity-bit upset" in {
    test(new ObservedParityCache(base)) { dut =>
      for (word <- 0 until base.wordsPerLine) {
        dut.reset.poke(true.B)
        dut.clock.step(2)
        dut.reset.poke(false.B)
        val h = harness(dut, base)
        h.read(0)
        val original = raw(dut, base)
        inject(dut, 0, 0, word, structure = FaultStructure.dataParity, responseStall = 2)
        assert(raw(dut, base) == original.updated(0, original.head ^ (BigInt(1) << (base.lineBits + word))))
        expectError(dut, h, word.toLong * base.wordBytes, word = word)
      }
    }
  }

  private val injectionGeometries = Seq(base, base.copy(numWays = 1),
    base.copy(capacityBytes = 4, addrWidth = 64, lineBytes = 1,
      wordBytes = 1, memBeatBytes = 1, numWays = 4))
  for ((cfg, geometry) <- injectionGeometries.zipWithIndex) {
    it should s"preserve all other stored bits across target/set/way boundaries for geometry $geometry" in {
      test(new ObservedParityCache(cfg)) { dut =>
        val h = harness(dut, cfg)
        val words = initialize(h)
        def snapshot: Vector[Vector[BigInt]] =
          (0 until cfg.numSets).map(set => raw(dut, cfg, set)).toVector
        val original = snapshot
        for (target <- cfg.faultTargets.filter(t => t.code == 0 || t.code == 4);
             set <- 0 until cfg.numSets; way <- 0 until cfg.numWays;
             bit <- Seq(0, target.bitWidth - 1).distinct) {
          inject(dut, set, way, bit, structure = target.code.U)
          val offset = if (target.code == 4) cfg.lineBits else 0
          val changed = original(set).updated(way, original(set)(way) ^ (BigInt(1) << (offset + bit)))
          assert(snapshot == original.updated(set, changed))
          inject(dut, set, way, bit, structure = target.code.U)
          assert(snapshot == original)
        }
        checkWords(h, words)
      }
    }
  }

  it should "report a parity error with singleton set and word indices and a nonzero way" in {
    val cfg = injectionGeometries.last
    test(new ObservedParityCache(cfg)) { dut =>
      val h = harness(dut, cfg)
      initialize(h)
      inject(dut, 0, 3, 0, structure = FaultStructure.dataParity)
      expectError(dut, h, 3, way = 3, lineAddr = 3)
    }
  }

  for (policy <- Seq(WriteBack, WriteThrough)) {
    for (bit <- Seq(0, 16)) {
      it should s"stop a partial store with faulty bit $bit before changing data or memory under $policy" in {
        val cfg = base.copy(writePolicy = policy)
        test(new ObservedParityCache(cfg)) { dut =>
          val h = harness(dut, cfg)
          h.read(0)
          inject(dut, 0, 0, bit)
          expectError(dut, h, 0, context = ParityErrorContext.partialStore, write = true, mask = 1)
        }
      }
    }

    it should s"mask a touched full-word error and preserve untouched corruption under $policy" in {
      val cfg = base.copy(writePolicy = policy)
      test(new ObservedParityCache(cfg)) { dut =>
        val h = harness(dut, cfg)
        h.read(0)
        inject(dut, 0, 0, 0)
        h.write(0, 0x123)
        assert(h.read(0).data == 0x123)
        inject(dut, 0, 0, cfg.wordBits + 3)
        val before = raw(dut, cfg).head
        h.write(0, 0x44, mask = 1)
        h.write(cfg.wordBytes, 0, mask = 0)
        val after = raw(dut, cfg).head
        val untouchedMask = ((BigInt(1) << cfg.wordBits) - 1) << cfg.wordBits
        assert((before & untouchedMask) == (after & untouchedMask))
        assert(((before ^ after) >> (cfg.lineBits + 1)) == 0,
          "other words' check bits must survive a physical whole-line write")
        assert(h.read(0).data == h.expectedWord(0))
        expectError(dut, h, cfg.wordBytes, word = 1)
      }
    }
  }

  for (policy <- Seq(RoundRobin, TreePLRU, RandomReplacement)) {
    it should s"check a dirty victim before memory traffic with $policy replacement" in {
      val cfg = base.copy(replacementPolicy = policy)
      test(new ObservedParityCache(cfg)) { dut =>
        val h = harness(dut, cfg)
        h.write(0, 0x123)
        h.write(cfg.numSets * cfg.lineBytes, 0x456)
        val victim = if (policy == RandomReplacement) 1 else 0
        inject(dut, 0, victim, 2 * cfg.wordBits)
        inject(dut, 0, victim, 3 * cfg.wordBits)
        expectError(dut, h, cfg.capacityBytes, context = ParityErrorContext.writeback,
          word = 2, way = victim, lineAddr = victim.toLong * cfg.numSets * cfg.lineBytes)
        assert(h.writebacks.isEmpty)
      }
    }
  }

  it should "ignore invalid RAM and discard corrupted clean victims without checking them" in {
    val cfg = base.copy(numWays = 1)
    test(new ObservedParityCache(cfg)) { dut =>
      val h = harness(dut, cfg)
      h.read(0) // Other entries remain uninitialized and invalid.
      inject(dut, 0, 0, 0)
      h.read(cfg.capacityBytes)
      assert(h.read(0).data == h.expectedWord(0))
      dut.io.parityError.get.valid.expect(false.B)
    }
  }

  it should "expose the expected even-bit blind spot within one word" in {
    test(new ObservedParityCache(base)) { dut =>
      val h = harness(dut, base)
      h.write(0, 0x123)
      inject(dut, 0, 0, 0)
      inject(dut, 0, 0, 1)
      assert(h.read(0).data == (BigInt(0x123) ^ 3))
      dut.io.parityError.get.valid.expect(false.B)
    }
  }

  it should "validate parity target bounds and describe protection in manifest version four" in {
    test(new ObservedParityCache(base)) { dut =>
      val h = harness(dut, base)
      h.read(0)
      val before = raw(dut, base)
      inject(dut, 0, 0, base.wordsPerLine, FaultStatus.invalidBit, FaultStructure.dataParity)
      inject(dut, base.numSets, 0, 0, FaultStatus.invalidSet, FaultStructure.dataParity)
      inject(dut, 0, base.numWays, 0, FaultStatus.invalidWay, FaultStructure.dataParity)
      for (code <- 5 to 7) inject(dut, 0, 0, 0, FaultStatus.unsupportedStructure, code.U)
      assert(raw(dut, base) == before)
      val manifest = FaultManifest.json(base)
      assert(manifest.contains("\"schemaVersion\": 4"))
      assert(manifest.contains("\"enableDataParity\": true"))
      assert(base.faultTargets.last == FaultTarget("dataParity", 4, base.wordsPerLine))
      assert(!base.copy(enableDataParity = false).faultTargets.exists(_.code == 4))
      assert(FaultManifest.json(base.copy(enableDataParity = false)) != manifest)
    }
  }
}
