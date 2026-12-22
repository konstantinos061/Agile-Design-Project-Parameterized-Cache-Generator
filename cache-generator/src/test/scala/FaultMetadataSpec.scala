package cache

import chisel3._
import chisel3.util._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec

/** Simulation-only observation ports. No storage writes or injection shortcuts.
  * Extra RAM read ports exist only in this test subclass, never in the generator.
  */
class ObservedFaultCache(cfg: CacheConfig) extends SetAssociativeCache(cfg) {
  require(cfg.enableFaultInjection)
  val inspect = IO(new Bundle {
    val sample = Input(Bool())
    val set = Input(UInt(math.max(1, cfg.indexBits).W))
    val ready = Output(Bool())
    val valid = Output(Bool())
    val data = Output(Vec(cfg.numWays, UInt(cfg.lineBits.W)))
    val tags = Output(Vec(cfg.numWays, UInt(cfg.tagBits.W)))
    val validBits = Output(Vec(cfg.numWays, Bool()))
    val dirtyBits = Output(Vec(cfg.numWays, Bool()))
  })
  inspect.ready := io.legacyFault.get.cmd.ready && !io.legacyFault.get.cmd.valid && !io.req.valid
  when(inspect.sample) { assert(inspect.ready, "storage observation requires a quiescent cache") }
  val sample = inspect.sample && inspect.ready
  val set = if (cfg.numSets == 1) 0.U else inspect.set
  inspect.valid := RegNext(sample, false.B)
  inspect.data := VecInit(dataMem.map(_.read(set, sample)))
  inspect.tags := VecInit(tagMem.map(_.read(set, sample)))
  inspect.validBits := RegEnable(if (cfg.numSets == 1) validBits(0) else validBits(set), sample)
  inspect.dirtyBits := RegEnable(if (cfg.numSets == 1) dirtyBits(0) else dirtyBits(set), sample)
}

class FaultMetadataSpec extends AnyFlatSpec with ChiselScalatestTester with FaultInjectionTestSupport {
  behavior of "Cache tag and metadata fault injection"

  private val cfg = CacheConfig(capacityBytes = 64, numWays = 2, enableFaultInjection = true)
  private case class StoredLine(data: BigInt, tag: BigInt, valid: Boolean, dirty: Boolean)
  private type Snapshot = Vector[Vector[StoredLine]]

  private def harness(dut: ObservedFaultCache, c: CacheConfig): CacheHarness = {
    dut.inspect.sample.poke(false.B)
    dut.inspect.set.poke(0.U)
    new CacheHarness(dut, c, memLatency = 2)
  }

  private def snapshot(dut: ObservedFaultCache, c: CacheConfig): Snapshot = {
    val result = (0 until c.numSets).map { set =>
      dut.inspect.ready.expect(true.B)
      dut.inspect.set.poke(set.U)
      dut.inspect.sample.poke(true.B)
      dut.clock.step()
      dut.inspect.valid.expect(true.B)
      (0 until c.numWays).map { way =>
        StoredLine(dut.inspect.data(way).peekInt(), dut.inspect.tags(way).peekInt(),
          dut.inspect.validBits(way).peekBoolean(), dut.inspect.dirtyBits(way).peekBoolean())
      }.toVector
    }.toVector
    dut.inspect.sample.poke(false.B)
    dut.clock.step()
    result
  }

  /** Initialize every tag/data entry through normal reads, then dirty alternating lines. */
  private def initializeMixed(h: CacheHarness): Unit = {
    for (way <- 0 until h.cfg.numWays; set <- 0 until h.cfg.numSets) {
      val addr = lineAddress(h.cfg, set, way)
      h.read(addr)
      if ((set + way) % 2 == 0) {
        val value = BigInt("123456789abcdef0", 16) & ((BigInt(1) << h.cfg.wordBits) - 1)
        h.write(addr, value)
      }
    }
  }

  private def expectedSnapshot(h: CacheHarness): Snapshot = {
    Vector.tabulate(h.cfg.numSets, h.cfg.numWays) { (set, way) =>
      val addr = lineAddress(h.cfg, set, way)
      val data = (0 until h.cfg.wordsPerLine).foldLeft(BigInt(0)) { (line, word) =>
        line | (h.expectedWord(addr + word.toLong * h.cfg.wordBytes) << (word * h.cfg.wordBits))
      }
      StoredLine(data, BigInt(addr) >> (h.cfg.offsetBits + h.cfg.indexBits),
        valid = true, dirty = (set + way) % 2 == 0)
    }
  }

  private def toggled(before: Snapshot, set: Int, way: Int, target: FaultTarget, bit: Int): Snapshot = {
    val line = before(set)(way)
    val changed = target.code match {
      case FaultStructure.dataCode => line.copy(data = line.data ^ (BigInt(1) << bit))
      case FaultStructure.tagCode => line.copy(tag = line.tag ^ (BigInt(1) << bit))
      case FaultStructure.validCode => line.copy(valid = !line.valid)
      case FaultStructure.dirtyCode => line.copy(dirty = !line.dirty)
    }
    before.updated(set, before(set).updated(way, changed))
  }

  private val geometries = Seq(
    cfg,
    cfg.copy(numWays = 1),
    cfg.copy(numWays = 4),
    cfg.copy(capacityBytes = 16, lineBytes = 4, numWays = 4),
    cfg.copy(addrWidth = 6), // A one-bit tag exercises its first/last boundary.
    cfg.copy(capacityBytes = 4, addrWidth = 64, lineBytes = 1, wordBytes = 1,
      memBeatBytes = 1, numWays = 4) // Tags wider than a data line.
  )
  for ((c, geometry) <- geometries.zipWithIndex) {
    it should s"change exactly one stored bit across every target/set/way for geometry $geometry" in {
      test(new ObservedFaultCache(c)) { dut =>
        val h = harness(dut, c)
        initializeMixed(h)
        val original = snapshot(dut, c)
        assert(original == expectedSnapshot(h), "observation must agree with independently initialized storage")
        for (target <- c.faultTargets; set <- 0 until c.numSets; way <- 0 until c.numWays;
             bit <- Seq(0, target.bitWidth - 1).distinct) {
          inject(dut, set, way, bit, structure = target.code.U, responseStall = 2)
          assert(snapshot(dut, c) == toggled(original, set, way, target, bit),
            s"incorrect ${target.name} mutation at set $set way $way bit $bit")
          inject(dut, set, way, bit, structure = target.code.U)
          assert(snapshot(dut, c) == original, s"second ${target.name} flip must restore all storage")
        }
        // All structures are restored; observe data once more through the public CPU port.
        val words = (for (way <- 0 until c.numWays; set <- 0 until c.numSets;
            word <- 0 until c.wordsPerLine) yield {
          val addr = lineAddress(c, set, way) + word.toLong * c.wordBytes
          addr -> h.expectedWord(addr)
        }).toMap
        checkWords(h, words)
      }
    }
  }

  it should "turn a hit into a refill when valid is cleared" in {
    test(new SetAssociativeCache(cfg)) { dut =>
      val h = new CacheHarness(dut, cfg, memLatency = 1)
      h.read(0)
      h.read(cfg.numSets * cfg.lineBytes)
      val fetches = h.fetches.size
      inject(dut, 0, 0, 0, structure = FaultStructure.valid)
      assert(h.read(0).data == h.expectedWord(0))
      assert(!h.hits.last && h.fetches.size == fetches + 1)
      h.read(cfg.numSets * cfg.lineBytes)
      assert(h.hits.last, "the neighboring way must retain its valid bit")
      assert(h.writebacks.isEmpty)
    }
  }

  it should "restore valid on an initialized physical line without a refill" in {
    test(new SetAssociativeCache(cfg)) { dut =>
      val h = new CacheHarness(dut, cfg, memLatency = 1)
      val value = BigInt("87654321", 16)
      h.write(0, value)
      val fetches = h.fetches.size
      inject(dut, 0, 0, 0, structure = FaultStructure.valid) // Initialized line becomes invalid.
      inject(dut, 0, 0, 0, structure = FaultStructure.valid) // Expose that same initialized storage.
      assert(h.read(0).data == value && h.hits.last)
      assert(h.fetches.size == fetches)
    }
  }

  it should "lose a modified word after eviction when dirty is cleared" in {
    test(new SetAssociativeCache(cfg)) { dut =>
      val h = new CacheHarness(dut, cfg, memLatency = 1)
      val oldBacking = h.backingWord(0)
      val value = BigInt("deadbeef", 16)
      h.write(0, value)
      h.read(cfg.numSets * cfg.lineBytes)
      inject(dut, 0, 0, 0, structure = FaultStructure.dirty)
      h.read(2L * cfg.numSets * cfg.lineBytes) // Evict the modified but now clean way 0.
      assert(h.writebacks.isEmpty && h.backingWord(0) == oldBacking)
      val reloaded = h.read(0)
      assert(!h.hits.last && reloaded.data == oldBacking && reloaded.data != value)
      assert(h.expectedWord(0) == value, "the independent fault-free oracle must still expect the store")
    }
  }

  it should "write back an unchanged clean line when dirty is set" in {
    test(new SetAssociativeCache(cfg)) { dut =>
      val h = new CacheHarness(dut, cfg, memLatency = 1, writeBeatStall = 1, writeAckLatency = 2)
      val addr = cfg.lineBytes.toLong
      h.read(addr)
      h.read(addr + cfg.numSets * cfg.lineBytes)
      inject(dut, 1, 0, 0, structure = FaultStructure.dirty)
      h.read(addr + 2L * cfg.numSets * cfg.lineBytes)
      assert(h.writebacks.toSeq == Seq(MemoryWrite(addr,
        (0 until cfg.beatsPerLine).map(beat => h.expectedBeat(addr + beat.toLong * cfg.memBeatBytes)))))
      assert(h.backingWord(addr) == h.expectedWord(addr))
      h.read(addr + cfg.numSets * cfg.lineBytes)
      assert(h.hits.last)
    }
  }

  for (bit <- Seq(0, cfg.tagBits - 1)) {
    it should s"cause a false hit at the changed tag address and a miss at the original address for tag bit $bit" in {
      test(new SetAssociativeCache(cfg)) { dut =>
        val h = new CacheHarness(dut, cfg, memLatency = 1)
        // The default backing pattern repeats at high-address aliases. Store a
        // distinct value so a false hit is distinguishable even at the last tag bit.
        val original = BigInt("13579bdf", 16)
        h.write(0, original)
        val alias = 1L << (cfg.offsetBits + cfg.indexBits + bit)
        assert(h.expectedWord(alias) != original)
        val fetches = h.fetches.size
        inject(dut, 0, 0, bit, structure = FaultStructure.tag)
        assert(h.read(alias).data == original && h.hits.last)
        assert(h.fetches.size == fetches, "the wrong value must come from resident cache storage")
        assert(h.read(0).data == h.backingWord(0) && !h.hits.last)
        assert(h.expectedWord(0) == original)
      }
    }
  }

  it should "redirect a dirty victim's write-back address when its tag is corrupted" in {
    test(new SetAssociativeCache(cfg)) { dut =>
      val h = new CacheHarness(dut, cfg, memLatency = 1)
      val original = initialize(h)
      val victim = lineAddress(cfg, 1, 1)
      val wrongAddress = victim ^ (1L << (cfg.indexBits + cfg.offsetBits + 1))
      inject(dut, 1, 1, 1, structure = FaultStructure.tag)
      h.read(lineAddress(cfg, 1, 2)) // Evict way 0.
      h.read(lineAddress(cfg, 1, 4)) // Evict the corrupted way 1.
      assert(h.writebacks.map(_.addr).toSeq == Seq(lineAddress(cfg, 1, 0), wrongAddress))
      for (word <- 0 until cfg.wordsPerLine) {
        assert(h.backingWord(wrongAddress + word.toLong * cfg.wordBytes) ==
          original(victim + word.toLong * cfg.wordBytes))
      }
      assert(h.backingWord(victim) != original(victim))
    }
  }

  it should "reject each structure's invalid bit and every invalid index without changing any storage" in {
    test(new ObservedFaultCache(cfg)) { dut =>
      val h = harness(dut, cfg)
      initializeMixed(h)
      val original = snapshot(dut, cfg)
      for (target <- cfg.faultTargets) {
        for (bit <- Seq(target.bitWidth, (1 << cfg.faultBitBits) - 1).distinct) {
          inject(dut, 1, 1, bit, FaultStatus.invalidBit, target.code.U, responseStall = 3)
        }
        inject(dut, cfg.numSets, 0, 0, FaultStatus.invalidSet, target.code.U)
        inject(dut, 0, cfg.numWays, 0, FaultStatus.invalidWay, target.code.U)
        assert(snapshot(dut, cfg) == original)
      }
      for (code <- 4 to 7) inject(dut, 0, 0, 0, FaultStatus.unsupportedStructure, code.U)
      // Validation order remains structure, set, way, bit when multiple fields are malformed.
      inject(dut, cfg.numSets, cfg.numWays, cfg.lineBits, FaultStatus.invalidSet, FaultStructure.tag)
      inject(dut, 0, cfg.numWays, cfg.lineBits, FaultStatus.invalidWay, FaultStructure.valid)
      assert(snapshot(dut, cfg) == original)
    }
  }

  it should "apply one command despite held valid and backpressured completion for each new target" in {
    test(new ObservedFaultCache(cfg)) { dut =>
      val h = harness(dut, cfg)
      initializeMixed(h)
      var original = snapshot(dut, cfg)
      val fault = dut.io.legacyFault.get
      for (target <- cfg.faultTargets.filter(_.code != FaultStructure.dataCode)) {
        offer(dut, 1, 1, target.bitWidth - 1, target.code.U)
        fault.cmd.ready.expect(true.B)
        dut.clock.step()
        offer(dut, 0, 0, 0, FaultStructure.data) // Held valid must not accept another command.
        for (_ <- 0 until 2) {
          fault.cmd.ready.expect(false.B)
          fault.resp.valid.expect(false.B)
          checkInjectionOnly(dut)
          dut.clock.step()
        }
        for (_ <- 0 until 4) {
          fault.cmd.ready.expect(false.B)
          fault.resp.valid.expect(true.B)
          fault.resp.bits.status.expect(FaultStatus.applied)
          checkInjectionOnly(dut)
          dut.clock.step()
        }
        fault.cmd.valid.poke(false.B)
        fault.resp.ready.poke(true.B)
        dut.clock.step()
        fault.resp.ready.poke(false.B)
        original = toggled(original, 1, 1, target, target.bitWidth - 1)
        assert(snapshot(dut, cfg) == original)
      }
    }
  }

  it should "wait for a stalled dirty eviction and refill before using the shared tag port" in {
    test(new ObservedFaultCache(cfg)) { dut =>
      dut.inspect.sample.poke(false.B)
      dut.inspect.set.poke(0.U)
      val h = new CacheHarness(dut, cfg, memLatency = 3, writeReqStall = 2,
        writeBeatStall = 2, writeAckLatency = 3, readBeatStall = 1)
      initializeMixed(h)
      val fault = dut.io.legacyFault.get
      val addr = 2L * cfg.numSets * cfg.lineBytes
      dut.io.req.valid.poke(true.B)
      dut.io.req.bits.addr.poke(addr.U)
      dut.io.req.bits.isWrite.poke(false.B)
      dut.io.resp.ready.poke(false.B)
      h.step()
      dut.io.req.valid.poke(false.B)
      offer(dut, 0, 0, 0, FaultStructure.tag)
      var waited = 0
      while (!dut.io.resp.valid.peekBoolean() && waited < 150) {
        fault.cmd.ready.expect(false.B)
        fault.resp.valid.expect(false.B)
        h.step()
        waited += 1
      }
      assert(dut.io.resp.valid.peekBoolean(), "eviction/refill exceeded 150 cycles")
      for (_ <- 0 until 3) {
        fault.cmd.ready.expect(false.B)
        dut.io.resp.bits.data.expect(h.expectedWord(addr).U)
        h.step()
      }
      dut.io.resp.ready.poke(true.B)
      h.step()
      inject(dut, 0, 0, 0, structure = FaultStructure.tag)
      val stored = snapshot(dut, cfg)
      assert(stored(0)(0).tag == ((BigInt(addr) >> (cfg.indexBits + cfg.offsetBits)) ^ 1))
      assert(h.writebacks.map(_.addr).toSeq == Seq(0L))
      val alias = addr ^ (1L << (cfg.indexBits + cfg.offsetBits))
      assert(h.read(alias).data == h.expectedWord(addr) && h.hits.last)
    }
  }

  it should "cancel pending mutation on reset and discard completion without undoing a committed RAM upset" in {
    test(new ObservedFaultCache(cfg)) { dut =>
      val h = harness(dut, cfg)
      val fault = dut.io.legacyFault.get
      for (target <- cfg.faultTargets; extraEdges <- 0 to 2) {
        initializeMixed(h)
        val original = snapshot(dut, cfg)
        val bit = target.bitWidth - 1
        offer(dut, 1, 1, bit, target.code.U)
        fault.cmd.ready.expect(true.B)
        dut.clock.step()
        fault.cmd.valid.poke(false.B)
        if (extraEdges > 0) dut.clock.step(extraEdges)
        dut.reset.poke(true.B)
        fault.cmd.ready.expect(false.B)
        fault.resp.valid.expect(false.B)
        dut.clock.step()
        dut.reset.poke(false.B)
        fault.cmd.ready.expect(true.B)
        fault.resp.valid.expect(false.B)
        val memory = if (extraEdges == 2) toggled(original, 1, 1, target, bit) else original
        val expected = memory.map(_.map(_.copy(valid = false, dirty = false)))
        assert(snapshot(dut, cfg) == expected, s"incorrect reset behavior for ${target.name} after $extraEdges edges")
      }
      initializeMixed(h)
      inject(dut, 0, 0, 0, structure = FaultStructure.tag)
    }
  }

  for (policy <- Seq(RoundRobin, TreePLRU, RandomReplacement)) {
    it should s"preserve $policy replacement behavior across all four injection targets" in {
      val c = cfg.copy(numWays = 4, capacityBytes = 128, replacementPolicy = policy, lfsrSeed = 7)
      test(new SetAssociativeCache(c)) { dut =>
        val h = new CacheHarness(dut, c, memLatency = 1)
        val ref = new RefCache(c)
        def read(addr: Long): Unit = {
          val expectedHit = ref.access(addr)
          assert(h.read(addr).data == h.expectedWord(addr))
          assert(h.hits.last == expectedHit)
        }
        for (way <- 0 until c.numWays; set <- 0 until c.numSets) read(lineAddress(c, set, way))
        read(lineAddress(c, 0, 1))
        for (target <- c.faultTargets) {
          inject(dut, 0, 2, 0, structure = target.code.U)
          inject(dut, 0, 2, 0, structure = target.code.U)
        }
        for (way <- c.numWays until c.numWays + 8) {
          read(lineAddress(c, 0, way))
          for (resident <- 0 until c.numWays) read(lineAddress(c, 0, resident))
          read(lineAddress(c, 1, way))
        }
      }
    }
  }
}
