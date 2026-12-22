package cache

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec

trait FaultInjectionTestSupport {
  protected def lineAddress(c: CacheConfig, set: Int, way: Int): Long =
    way.toLong * c.numSets * c.lineBytes + set.toLong * c.lineBytes

  /** Fill invalid ways in ascending order using ordinary, full-word stores. */
  protected def initialize(h: CacheHarness): Map[Long, BigInt] = {
    (for (way <- 0 until h.cfg.numWays; set <- 0 until h.cfg.numSets;
          word <- 0 until h.cfg.wordsPerLine) yield {
      val addr = lineAddress(h.cfg, set, way) + word.toLong * h.cfg.wordBytes
      val value = (BigInt("a596785a10203048", 16) + addr * 0x10101L) &
        ((BigInt(1) << h.cfg.wordBits) - 1)
      h.write(addr, value)
      addr -> value
    }).toMap
  }

  protected def checkWords(h: CacheHarness, expected: Map[Long, BigInt]): Unit = {
    val fetches = h.fetches.size
    for ((addr, value) <- expected.toSeq.sortBy(_._1)) {
      assert(h.read(addr).data == value, s"unexpected data at 0x${addr.toHexString}")
      assert(h.hits.last, s"injection changed the mapping of 0x${addr.toHexString}")
    }
    assert(h.fetches.size == fetches, "readback must observe resident storage, without a refill")
  }

  protected def offer(dut: SetAssociativeCache, set: Int, way: Int, bit: Int,
      structure: UInt = FaultStructure.data): Unit = {
    val cmd = dut.io.legacyFault.get.cmd
    cmd.bits.structure.poke(structure)
    cmd.bits.set.poke(set.U)
    cmd.bits.way.poke(way.U)
    cmd.bits.bit.poke(bit.U)
    cmd.valid.poke(true.B)
  }

  protected def checkInjectionOnly(dut: SetAssociativeCache): Unit = {
    dut.io.req.ready.expect(false.B)
    dut.io.resp.valid.expect(false.B)
    dut.io.memReq.valid.expect(false.B)
    dut.io.memWriteReq.valid.expect(false.B)
    dut.io.memWriteData.valid.expect(false.B)
    dut.io.stat.hit.expect(false.B)
    dut.io.stat.miss.expect(false.B)
    dut.io.stat.writeback.expect(false.B)
    dut.io.stat.writeThrough.expect(false.B)
    dut.io.stat.evict.expect(false.B)
    dut.io.stat.state.expect(CacheState.sIdle.litValue.U)
  }

  /** Bounded public protocol driver; never updates CacheHarness's golden model. */
  protected def inject(dut: SetAssociativeCache, set: Int, way: Int, bit: Int,
      expected: FaultStatus.Type = FaultStatus.applied,
      structure: UInt = FaultStructure.data, responseStall: Int = 0): Unit = {
    val fault = dut.io.legacyFault.get
    offer(dut, set, way, bit, structure)
    var waited = 0
    while (!fault.cmd.ready.peekBoolean() && waited < 20) {
      dut.clock.step()
      waited += 1
    }
    assert(fault.cmd.ready.peekBoolean(), "injection acceptance exceeded 20 cycles")
    checkInjectionOnly(dut)
    dut.clock.step() // Accept and latch all fields.
    fault.cmd.valid.poke(false.B)
    // Change every payload field after acceptance: the update must use the latch.
    fault.cmd.bits.structure.poke(7.U)
    fault.cmd.bits.set.poke(((BigInt(1) << fault.cmd.bits.set.getWidth) - 1).U)
    fault.cmd.bits.way.poke(0.U)
    fault.cmd.bits.bit.poke(0.U)

    if (expected == FaultStatus.applied) {
      for (_ <- 0 until 2) {
        fault.cmd.ready.expect(false.B)
        fault.resp.valid.expect(false.B)
        checkInjectionOnly(dut)
        dut.clock.step() // Synchronous read, then the actual memory write.
      }
    }
    fault.resp.valid.expect(true.B)
    fault.resp.bits.status.expect(expected)
    for (_ <- 0 until responseStall) {
      checkInjectionOnly(dut)
      fault.cmd.ready.expect(false.B)
      fault.resp.valid.expect(true.B)
      fault.resp.bits.status.expect(expected)
      dut.clock.step()
    }
    fault.resp.ready.poke(true.B)
    dut.clock.step()
    fault.resp.ready.poke(false.B)
    fault.resp.valid.expect(false.B)
    fault.cmd.ready.expect(true.B)
  }
}

class FaultInjectionSpec extends AnyFlatSpec with ChiselScalatestTester with FaultInjectionTestSupport {
  behavior of "Cache data fault injection"

  private val cfg = CacheConfig(capacityBytes = 64, numWays = 2,
    writePolicy = WriteBack, replacementPolicy = RoundRobin, enableFaultInjection = true)

  it should "flip set 0 way 0 bit 3 in storage and restore it with a second injection" in {
    test(new SetAssociativeCache(cfg)) { dut =>
      val h = new CacheHarness(dut, cfg, memLatency = 2)
      val original = initialize(h)
      checkWords(h, original)
      inject(dut, set = 0, way = 0, bit = 3, responseStall = 4)
      val corrupted = original.updated(0L, original(0L) ^ 8)
      checkWords(h, corrupted) // Every word of every physical line, including neighbors.
      assert(h.read(0).data == corrupted(0L)) // Persistent across later lookups.
      assert(h.expectedWord(0) == original(0L)) // The independent oracle stays fault-free.
      inject(dut, set = 0, way = 0, bit = 3)
      checkWords(h, original)
      assert(h.writebacks.isEmpty)
    }
  }

  it should "preserve other bits at data boundaries and across every set and way" in {
    test(new SetAssociativeCache(cfg)) { dut =>
      val h = new CacheHarness(dut, cfg, memLatency = 1)
      val original = initialize(h)
      for ((set, way, bit) <- Seq((0, 0, 0), (1, 1, cfg.lineBits - 1),
          (0, 1, cfg.wordBits + 3), (1, 0, cfg.wordBits - 1))) {
        val addr = lineAddress(cfg, set, way) + (bit / cfg.wordBits).toLong * cfg.wordBytes
        val corrupted = original.updated(addr, original(addr) ^ (BigInt(1) << (bit % cfg.wordBits)))
        inject(dut, set, way, bit)
        checkWords(h, corrupted)
        inject(dut, set, way, bit)
        checkWords(h, original)
      }
    }
  }

  it should "give injection priority and hold a CPU request until completion is consumed" in {
    test(new SetAssociativeCache(cfg)) { dut =>
      val h = new CacheHarness(dut, cfg, memLatency = 1)
      val original = initialize(h)
      val fault = dut.io.legacyFault.get
      dut.io.req.valid.poke(true.B)
      dut.io.req.bits.addr.poke(0.U)
      dut.io.req.bits.isWrite.poke(false.B)
      offer(dut, set = 0, way = 0, bit = 3)
      fault.cmd.ready.expect(true.B)
      checkInjectionOnly(dut)
      dut.clock.step()
      // Keep input valid high with a different payload while the first command is pending.
      offer(dut, set = 1, way = 1, bit = cfg.lineBits - 1)
      for (_ <- 0 until 2) {
        fault.cmd.ready.expect(false.B)
        fault.resp.valid.expect(false.B)
        checkInjectionOnly(dut)
        dut.clock.step()
      }
      for (_ <- 0 until 5) {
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
      dut.io.req.ready.expect(true.B)
      dut.clock.step() // Only now can the waiting CPU request be accepted.
      dut.io.req.valid.poke(false.B)
      dut.io.resp.valid.expect(true.B)
      dut.io.resp.bits.data.expect((original(0L) ^ 8).U)
      dut.clock.step()
      checkWords(h, original.updated(0L, original(0L) ^ 8))
    }
  }

  it should "finish an active refill and stalled CPU response before accepting injection" in {
    test(new SetAssociativeCache(cfg)) { dut =>
      val h = new CacheHarness(dut, cfg, memLatency = 3, readBeatStall = 1)
      val fault = dut.io.legacyFault.get
      dut.io.req.valid.poke(true.B)
      dut.io.req.bits.addr.poke(cfg.lineBytes.U)
      dut.io.resp.ready.poke(false.B)
      h.step() // Begin a normal cold load into set 1, way 0.
      dut.io.req.valid.poke(false.B)
      offer(dut, set = 1, way = 0, bit = 3)
      var waited = 0
      while (!dut.io.resp.valid.peekBoolean() && waited < 100) {
        fault.cmd.ready.expect(false.B)
        fault.resp.valid.expect(false.B)
        h.step()
        waited += 1
      }
      assert(dut.io.resp.valid.peekBoolean(), "refill exceeded 100 cycles")
      for (_ <- 0 until 3) {
        fault.cmd.ready.expect(false.B)
        dut.io.resp.bits.data.expect(h.expectedWord(cfg.lineBytes).U)
        h.step()
      }
      dut.io.resp.ready.poke(true.B)
      h.step()
      // The completed refill initialized the storage before injection acceptance.
      inject(dut, set = 1, way = 0, bit = 3)
      for (word <- 0 until cfg.wordsPerLine) {
        val addr = cfg.lineBytes + word.toLong * cfg.wordBytes
        assert(h.read(addr).data == (h.expectedWord(addr) ^ (if (word == 0) BigInt(8) else BigInt(0))))
        assert(h.hits.last)
      }
    }
  }

  it should "reject unsupported and out-of-range commands without changing storage" in {
    test(new SetAssociativeCache(cfg)) { dut =>
      val h = new CacheHarness(dut, cfg, memLatency = 1)
      val original = initialize(h)
      for (structure <- (4 to 7).map(_.U)) {
        inject(dut, 0, 0, 0, FaultStatus.unsupportedStructure, structure, responseStall = 2)
      }
      inject(dut, cfg.numSets, 0, 0, FaultStatus.invalidSet)
      inject(dut, 0, cfg.numWays, 0, FaultStatus.invalidWay)
      inject(dut, 0, 0, cfg.lineBits, FaultStatus.invalidBit)
      inject(dut, 0, 0, (1 << cfg.faultBitBits) - 1, FaultStatus.invalidBit)
      checkWords(h, original)
      inject(dut, 0, 0, 3) // Rejection must not leave the interface stuck.
      checkWords(h, original.updated(0L, original(0L) ^ 8))
    }
  }

  it should "leave clean and dirty metadata and round-robin victim selection unchanged" in {
    test(new SetAssociativeCache(cfg)) { dut =>
      val h = new CacheHarness(dut, cfg, memLatency = 1)
      for (way <- 0 until cfg.numWays; set <- 0 until cfg.numSets) {
        h.read(lineAddress(cfg, set, way)) // Initialize clean lines, victim pointers return to zero.
      }
      inject(dut, 0, 1, 3)
      h.read(2L * cfg.numSets * cfg.lineBytes) // Way 0 must still be the next victim.
      assert(h.read(lineAddress(cfg, 0, 1)).data == (h.expectedWord(lineAddress(cfg, 0, 1)) ^ 8))
      assert(h.hits.last)
      h.read(0) // The next miss evicts corrupted but clean way 1, without a write-back.
      assert(!h.hits.last)
      assert(h.writebacks.isEmpty)

      // A store dirties the new way 1 line; injection preserves that dirty state.
      val value = BigInt("12345678", 16)
      h.write(0, value)
      inject(dut, 0, 1, 3)
      h.read(3L * cfg.numSets * cfg.lineBytes) // Evict clean way 0.
      h.read(4L * cfg.numSets * cfg.lineBytes) // Evict dirty way 1.
      assert(h.writebacks.map(_.addr).toSeq == Seq(0L))
      assert(h.backingWord(0) == (value ^ 8))
    }
  }

  it should "cancel pending work and completion on reset and accept fresh commands" in {
    test(new SetAssociativeCache(cfg)) { dut =>
      val h = new CacheHarness(dut, cfg, memLatency = 1)
      val fault = dut.io.legacyFault.get
      for (extraEdges <- 0 to 2) { // Reset before read, before write, and with completion pending.
        h.read(0)
        offer(dut, 0, 0, 3)
        fault.cmd.ready.expect(true.B)
        dut.clock.step()
        fault.cmd.valid.poke(false.B)
        if (extraEdges > 0) dut.clock.step(extraEdges)
        dut.reset.poke(true.B)
        fault.cmd.ready.expect(false.B)
        fault.resp.valid.expect(false.B)
        dut.clock.step()
        dut.reset.poke(false.B)
        fault.resp.valid.expect(false.B)
        fault.cmd.ready.expect(true.B)
        // Reset invalidates lines; reinitialize through a normal refill.
        assert(h.read(0).data == h.expectedWord(0))
        inject(dut, 0, 0, 3)
        assert(h.read(0).data == (h.expectedWord(0) ^ 8))
        dut.reset.poke(true.B)
        dut.clock.step()
        dut.reset.poke(false.B)
      }
    }
  }

  for (c <- Seq(cfg.copy(numWays = 1), cfg.copy(numWays = 4),
      cfg.copy(capacityBytes = 16, lineBytes = 4, numWays = 4),
      cfg.copy(wordBytes = 8, memBeatBytes = 8))) {
    it should s"handle data boundaries and invalid indices with ${c.numSets} sets, ${c.numWays} ways and ${c.lineBytes}/${c.wordBytes} byte lines/words" in {
      test(new SetAssociativeCache(c)) { dut =>
        val h = new CacheHarness(dut, c, memLatency = 1)
        val original = initialize(h)
        val set = c.numSets - 1
        val way = c.numWays - 1
        val addr = lineAddress(c, set, way) + c.lineBytes - c.wordBytes
        inject(dut, set, way, c.lineBits - 1)
        checkWords(h, original.updated(addr, original(addr) ^ (BigInt(1) << (c.wordBits - 1))))
        inject(dut, set, way, c.lineBits - 1)
        inject(dut, c.numSets, 0, 0, FaultStatus.invalidSet)
        inject(dut, 0, c.numWays, 0, FaultStatus.invalidWay)
        inject(dut, 0, 0, c.lineBits, FaultStatus.invalidBit)
        checkWords(h, original)
      }
    }
  }
}
