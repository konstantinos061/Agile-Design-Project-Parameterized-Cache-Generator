package cache

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec
import scala.collection.mutable.ArrayBuffer

/** Step 3: proves that each hook flips exactly the intended bit, by observing the effect
  * through the normal cache ports (we cannot peek inside SyncReadMem from a test).
  */
class FaultHookSpec extends AnyFlatSpec with ChiselScalatestTester {

  /** Main memory content: every word has a known, address-dependent value. */
  def memWord(addr: BigInt): BigInt = (addr * 7 + 0x1234) & 0xFFFFFFFFL

  /** Cycle-by-cycle main-memory model + CPU/fault helpers around one cache instance. */
  class Bench(c: SetAssociativeCache, cfg: CacheConfig) {
    var refillBase: Option[BigInt] = None
    var refillBeat = 0
    var wrAddr: BigInt = 0
    var wrBeat = 0
    var wrRespPending = false
    var misses = 0
    val writes = ArrayBuffer[(BigInt, BigInt)]() // (address, data) of every beat written to memory
    val beatsPerWrite = if (cfg.isWriteBack) cfg.beatsPerLine else 1

    c.io.req.valid.poke(false.B)
    c.io.resp.ready.poke(true.B)
    c.io.fault.foreach(_.valid.poke(false.B))

    /** Drive memory inputs, sample handshakes, advance one clock. */
    def cycle(): Unit = {
      c.io.memReq.ready.poke(refillBase.isEmpty.B)
      c.io.memResp.valid.poke(refillBase.nonEmpty.B)
      c.io.memResp.bits.data.poke(refillBase.map(b => memWord(b + 4 * refillBeat)).getOrElse(BigInt(0)).U)
      c.io.memWriteReq.ready.poke(true.B)
      c.io.memWriteData.ready.poke(true.B)
      c.io.memWriteResp.valid.poke(wrRespPending.B)
      c.io.memWriteResp.bits.ack.poke(true.B)

      val reqFire   = refillBase.isEmpty && c.io.memReq.valid.peek().litToBoolean
      val reqAddr   = c.io.memReq.bits.addr.peek().litValue
      val respFire  = refillBase.nonEmpty && c.io.memResp.ready.peek().litToBoolean
      val wReqFire  = c.io.memWriteReq.valid.peek().litToBoolean
      val wReqAddr  = c.io.memWriteReq.bits.addr.peek().litValue
      val wDataFire = c.io.memWriteData.valid.peek().litToBoolean
      val wData     = c.io.memWriteData.bits.data.peek().litValue
      val wRespFire = wrRespPending && c.io.memWriteResp.ready.peek().litToBoolean
      if (c.io.stat.miss.peek().litToBoolean) misses += 1

      c.clock.step()

      if (reqFire) { refillBase = Some(reqAddr); refillBeat = 0 }
      if (respFire) {
        refillBeat += 1
        if (refillBeat == cfg.beatsPerLine) refillBase = None
      }
      if (wReqFire) { wrAddr = wReqAddr; wrBeat = 0 }
      if (wDataFire) {
        writes += ((wrAddr + 4 * wrBeat, wData))
        wrBeat += 1
        if (wrBeat == beatsPerWrite) wrRespPending = true
      }
      if (wRespFire) wrRespPending = false
    }

    /** CPU load; returns (data, number of misses it caused). */
    def load(addr: BigInt): (BigInt, Int) = {
      val missesBefore = misses
      c.io.req.bits.addr.poke(addr.U)
      c.io.req.bits.isWrite.poke(false.B)
      c.io.req.bits.writeData.poke(0.U)
      c.io.req.bits.writeMask.poke(0.U)
      c.io.req.valid.poke(true.B)
      var guard = 0
      while (!c.io.req.ready.peek().litToBoolean) { cycle(); guard += 1; assert(guard < 100, "request never accepted") }
      cycle()                                   // the request is accepted in this cycle
      c.io.req.valid.poke(false.B)
      while (!c.io.resp.valid.peek().litToBoolean) { cycle(); guard += 1; assert(guard < 200, "no response") }
      val data = c.io.resp.bits.data.peek().litValue
      cycle()
      (data, misses - missesBefore)
    }

    /** Ask the hook to flip one bit and wait until the flip is done. */
    def inject(region: Int, set: Int, way: Int, bit: Int): Unit = {
      val f = c.io.fault.get
      f.bits.region.poke(region.U)
      f.bits.set.poke(set.U)
      f.bits.way.poke(way.U)
      f.bits.bit.poke(bit.U)
      f.valid.poke(true.B)
      var guard = 0
      while (!f.ready.peek().litToBoolean) { cycle(); guard += 1; assert(guard < 100, "fault never accepted") }
      cycle()                                   // accepted here
      f.valid.poke(false.B)
      cycle()                                   // tag/data write-back cycle
    }
  }

  import FaultRegionCode._
  val A: BigInt = 0x100 // line base, set 16 in both configs below

  val wb2 = CacheConfig(numWays = 2, writePolicy = WriteBack, faultInjection = true)  // 128 sets
  val wb1 = CacheConfig(numWays = 1, writePolicy = WriteBack, faultInjection = true)  // 256 sets

  behavior of "Fault hook"

  it should "flip exactly one data bit, in the chosen word and way" in {
    test(new SetAssociativeCache(wb2)) { c =>
      val b = new Bench(c, wb2)
      val B = A + 2048 // same set (16), lands in way 1
      assert(b.load(A) == ((memWord(A), 1)))
      assert(b.load(B) == ((memWord(B), 1)))

      b.inject(data, set = 16, way = 0, bit = 5)            // word 0, bit 5
      assert(b.load(A) == ((memWord(A) ^ (1 << 5), 0)), "word 0 should have bit 5 flipped, still a hit")
      assert(b.load(A + 8)._1 == memWord(A + 8), "word 2 must be untouched")
      assert(b.load(B)._1 == memWord(B), "the other way must be untouched")

      b.inject(data, set = 16, way = 1, bit = 2 * 32 + 3)    // way 1, word 2, bit 3
      assert(b.load(B + 8)._1 == (memWord(B + 8) ^ (1 << 3)))
      assert(b.load(A + 8)._1 == memWord(A + 8))
    }
  }

  it should "turn a hit into a miss when a tag bit flips" in {
    test(new SetAssociativeCache(wb2)) { c =>
      val b = new Bench(c, wb2)
      b.load(A)
      assert(b.load(A)._2 == 0, "second load must hit")
      b.inject(tag, set = 16, way = 0, bit = 0)
      assert(b.load(A) == ((memWord(A), 1)), "tag no longer matches: miss, correct data refetched")
    }
  }

  it should "turn a hit into a miss when a valid bit flips" in {
    test(new SetAssociativeCache(wb2)) { c =>
      val b = new Bench(c, wb2)
      b.load(A)
      b.inject(valid, set = 16, way = 0, bit = 0)
      assert(b.load(A) == ((memWord(A), 1)))
    }
  }

  it should "cause an extra write-back when the dirty bit of a clean line flips" in {
    test(new SetAssociativeCache(wb1)) { c =>
      val b = new Bench(c, wb1)
      val C = A + 4096 // same set in the direct-mapped cache: evicts A

      // Without a fault: clean line, eviction writes nothing.
      b.load(A); b.load(C)
      assert(b.writes.isEmpty)

      // With a fault: line A becomes "dirty", so evicting it writes it back.
      b.load(A)
      b.inject(dirty, set = 16, way = 0, bit = 0)
      b.load(C)
      val expected = (0 until wb1.beatsPerLine).map(i => (A + 4 * i, memWord(A + 4 * i)))
      assert(b.writes.toSeq == expected)
    }
  }
}
