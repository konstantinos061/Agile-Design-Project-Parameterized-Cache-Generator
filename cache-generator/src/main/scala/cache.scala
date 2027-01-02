package cache

import chisel3._
import chisel3.util._
import chisel3.util.random.LFSR

/** Blocking, set-associative cache with selectable write-back or write-through policy.
  * Write-back stores allocate on a miss. Write-through stores do not.
  */
class SetAssociativeCache(cfg: CacheConfig) extends Module {
  import CacheState._

  val io = IO(new CacheIO(cfg))

  // ---------------------------------------------------------------- storage
  val validBits = RegInit(VecInit(Seq.fill(cfg.numSets)(VecInit(Seq.fill(cfg.numWays)(false.B)))))
  val dirtyBits = RegInit(VecInit(Seq.fill(cfg.numSets)(VecInit(Seq.fill(cfg.numWays)(false.B)))))
  // Boolean parity is a duplicate check bit; both copies start at zero on reset.
  val validParity = if (cfg.enableMetadataParity)
    Some(RegInit(VecInit(Seq.fill(cfg.numSets)(VecInit(Seq.fill(cfg.numWays)(false.B)))))) else None
  val dirtyParity = if (cfg.enableMetadataParity)
    Some(RegInit(VecInit(Seq.fill(cfg.numSets)(VecInit(Seq.fill(cfg.numWays)(false.B)))))) else None
  if (cfg.enableMetadataParity) {
    // Both copies are intentional independent storage, including without injection.
    // Downstream synthesis must also preserve the flops; see preserve-metadata.ys.
    dontTouch(validBits)
    dontTouch(dirtyBits)
    dontTouch(validParity.get)
    dontTouch(dirtyParity.get)
  }
  val tagMem = Seq.fill(cfg.numWays)(SyncReadMem(cfg.numSets, UInt(cfg.storedTagBits.W)))
  // Payload stays in the low bits; parity bit i protects payload word i. structure: | P3 P2 P1 P0 | word3 | word2 | word1 | word0 |
  val dataMem = Seq.fill(cfg.numWays)(SyncReadMem(cfg.numSets, UInt(cfg.storedLineBits.W)))
  val nextVictim = if (cfg.numWays > 1 && cfg.replacementPolicy == RoundRobin)
    Some(RegInit(VecInit(Seq.fill(cfg.numSets)(0.U(cfg.wayBits.W))))) else None
  private val plru = if (cfg.numWays > 1 && cfg.replacementPolicy == TreePLRU)
    Some(new TreePLRULogic(cfg.numWays)) else None
  val plruState = plru.map(tree => RegInit(VecInit(Seq.fill(cfg.numSets)(0.U(tree.stateBits.W)))))
  val victimWay = Reg(UInt(cfg.wayBits.W))

  // ---------------------------------------------------------------- state
  val state = RegInit(sIdle)
  // A failure was detected and must remain remembered
  private val parityFailed = if (cfg.hasParity) Some(RegInit(false.B)) else None
  // Registers holding the failure’s location and context
  private val parityFailure = if (cfg.hasParity) Some(Reg(new ParityErrorInfo(cfg))) else None
  // Convenient reference to the sticky failure flag
  private val halted = parityFailed.getOrElse(false.B)
  // A mismatch is being detected during this cycle
  private val parityTrip = WireDefault(false.B)
  private val dataTrip = WireDefault(false.B)
  private val metadataTrip = WireDefault(false.B)
  io.parityError.foreach { error =>
    error.valid := parityFailed.get
    error.bits := parityFailure.get
  }
  val addrReg = Reg(UInt(cfg.addrWidth.W)) // latched request address
  val isWriteReg = Reg(Bool())
  val writeDataReg = Reg(UInt(cfg.wordBits.W))
  val writeMaskReg = Reg(UInt(cfg.wordBytes.W))
  val respData = Reg(UInt(cfg.wordBits.W)) // word returned in RESPOND
  val evictAddr = Reg(UInt(cfg.addrWidth.W))
  val evictLine = Reg(UInt(cfg.lineBits.W))
  val refillBuf = Reg(Vec(cfg.beatsPerLine, UInt(cfg.beatBits.W)))
  val beatCntWidth = math.max(1, log2Ceil(cfg.beatsPerLine))
  val beatCnt = RegInit(0.U(beatCntWidth.W))

  val reqIdx = cfg.indexOf(addrReg)
  val reqTag = cfg.tagOf(addrReg)
  val reqWord = cfg.wordIdxOf(addrReg)

  def touchPlru(way: UInt): Unit = plru.foreach { tree =>
    val sets = plruState.get
    val bits = if (cfg.numSets == 1) sets(0) else sets(reqIdx)
    bits := tree.touch(bits, way)
  }

  // ---------------------------------------------------------------- defaults
  io.req.ready := false.B
  io.resp.valid := false.B
  io.resp.bits.data := respData
  io.memReq.valid := false.B
  io.memReq.bits.addr := cfg.lineBaseOf(addrReg)
  io.memResp.ready := false.B

  io.memWriteReq.valid := false.B
  io.memWriteReq.bits.addr := evictAddr
  io.memWriteData.valid := false.B
  val evictBeats = evictLine.asTypeOf(Vec(cfg.beatsPerLine, UInt(cfg.beatBits.W)))
  io.memWriteData.bits.data := (if (cfg.beatsPerLine == 1) evictBeats(0) else evictBeats(beatCnt))
  io.memWriteData.bits.mask := Fill(cfg.memBeatBytes, 1.U(1.W))
  io.memWriteResp.ready := false.B

  io.stat.hit := false.B
  io.stat.miss := false.B
  io.stat.writeback := false.B
  io.stat.writeThrough := false.B
  io.stat.state := state.asUInt

  // init for cache visualizer
  io.stat.way := 0.U
  io.stat.evict := false.B
  io.stat.evictDirty := false.B
  io.stat.evictAddr := 0.U

  io.req.ready := state === sIdle && !halted && !reset.asBool
  // The optional injector borrows these RAM read ports; normal writes encode parity.
  val faultDataRead = WireDefault(false.B)
  val faultTagRead = WireDefault(false.B)
  val faultReadSet = WireDefault(0.U(cfg.setBits.W))
  val faultReadWay = WireDefault(0.U(cfg.wayBits.W))
  val readIdx = cfg.indexOf(io.req.bits.addr)
  val dataReadIdx = Mux(faultDataRead, faultReadSet, readIdx)
  val tagReadIdx = Mux(faultTagRead, faultReadSet, readIdx)
  val storedTagsRd = VecInit(tagMem.zipWithIndex.map { case (mem, w) =>
    val injectRead = faultTagRead && faultReadWay === w.U
    mem.read(tagReadIdx, io.req.fire || injectRead)
  })
  val tagsRd = VecInit(storedTagsRd.map(_(cfg.tagBits - 1, 0)))
  private val tagParitiesRd = if (cfg.enableMetadataParity)
    Some(VecInit(storedTagsRd.map(_(cfg.tagBits)))) else None
  val storedLinesRd = VecInit(dataMem.zipWithIndex.map { case (mem, w) =>
    val injectRead = faultDataRead && faultReadWay === w.U
    mem.read(dataReadIdx, io.req.fire || injectRead)
  })
  val linesRd = VecInit(storedLinesRd.map(_(cfg.lineBits - 1, 0)))
  private val paritiesRd = if (cfg.enableDataParity)
    Some(VecInit(storedLinesRd.map(_(cfg.storedLineBits - 1, cfg.lineBits)))) else None
  val setValid = if (cfg.numSets == 1) validBits(0) else validBits(reqIdx)
  val setDirty = if (cfg.numSets == 1) dirtyBits(0) else dirtyBits(reqIdx)
  private val setValidParity = validParity.map(p => if (cfg.numSets == 1) p(0) else p(reqIdx))
  private val setDirtyParity = dirtyParity.map(p => if (cfg.numSets == 1) p(0) else p(reqIdx))
  def wayBit(bits: Vec[Bool], way: UInt): Bool =
    if (cfg.numWays == 1) bits(0) else bits(way)

  // Normal updates maintain check bits. Injection deliberately bypasses these helpers.
  def writeValid(way: UInt, value: Bool): Unit = {
    wayBit(setValid, way) := value
    setValidParity.foreach(p => wayBit(p, way) := value)
  }
  def writeDirty(way: UInt, value: Bool): Unit = {
    wayBit(setDirty, way) := value
    setDirtyParity.foreach(p => wayBit(p, way) := value)
  }

  val hits = VecInit((0 until cfg.numWays).map(w => setValid(w) && tagsRd(w) === reqTag))
  val hit = hits.asUInt.orR
  val hitWay = if (cfg.numWays == 1) 0.U else PriorityEncoder(hits)
  val invalid = VecInit(setValid.map(v => !v))
  val invalidWay = if (cfg.numWays == 1) 0.U else PriorityEncoder(invalid)
  val replacement = if (cfg.numWays == 1) 0.U else cfg.replacementPolicy match {
    case RoundRobin =>
      val next = nextVictim.get
      if (cfg.numSets == 1) next(0) else next(reqIdx)
    case TreePLRU =>
      val sets = plruState.get
      plru.get.victim(if (cfg.numSets == 1) sets(0) else sets(reqIdx))
    case RandomReplacement =>
      val evict = state === sCompare && !hit && !invalid.asUInt.orR &&
        (!isWriteReg || cfg.isWriteBack.B) && !halted && !parityTrip && !reset.asBool
      LFSR(cfg.randomBits, increment = evict, seed = Some(cfg.lfsrSeed))(cfg.wayBits - 1, 0)
  }
  val selectedVictim = Mux(invalid.asUInt.orR, invalidWay, replacement)
  val lookupWay = Mux(hit, hitWay, selectedVictim)
  val tagRd = if (cfg.numWays == 1) tagsRd(0) else tagsRd(lookupWay)
  val lineRd = if (cfg.numWays == 1) linesRd(0) else linesRd(lookupWay)

  // Stores, refills and injection share one physical write port in each way.
  val dataWriteEnable = WireDefault(false.B)
  val dataWriteLine = WireDefault(0.U(cfg.lineBits.W))
  private val dataWriteParity = if (cfg.enableDataParity)
    Some(WireDefault(0.U(cfg.wordsPerLine.W))) else None
  val dataWriteWay = WireDefault(victimWay)
  val dataWriteIdx = WireDefault(reqIdx)
  val tagWriteEnable = WireDefault(false.B)
  val tagWriteTag = WireDefault(reqTag)
  private val tagWriteParity = if (cfg.enableMetadataParity) Some(WireDefault(tagWriteTag.xorR)) else None
  val tagWriteWay = WireDefault(victimWay)
  val tagWriteIdx = WireDefault(reqIdx)
  for (w <- 0 until cfg.numWays) {
    when(dataWriteEnable && dataWriteWay === w.U) {
      val stored = dataWriteParity.map(p => Cat(p, dataWriteLine)).getOrElse(dataWriteLine)
      dataMem(w).write(dataWriteIdx, stored)
    }
    when(tagWriteEnable && tagWriteWay === w.U) {
      val stored = tagWriteParity.map(p => Cat(p, tagWriteTag)).getOrElse(tagWriteTag)
      tagMem(w).write(tagWriteIdx, stored)
    }
  }

  def selectWord(line: UInt, wordIdx: UInt): UInt =
    line.asTypeOf(Vec(cfg.wordsPerLine, UInt(cfg.wordBits.W)))(wordIdx)

  def mergeWord(old: UInt, data: UInt, mask: UInt): UInt =
    VecInit((0 until cfg.wordBytes).map { i =>
      Mux(mask(i), data(8 * i + 7, 8 * i), old(8 * i + 7, 8 * i))
    }).asUInt

  def replaceWord(line: UInt, wordIdx: UInt, data: UInt, mask: UInt): UInt = {
    val source = line.asTypeOf(Vec(cfg.wordsPerLine, UInt(cfg.wordBits.W)))
    val words = WireInit(source)
    if (cfg.wordsPerLine == 1) words(0) := mergeWord(source(0), data, mask)
    else words(wordIdx) := mergeWord(source(wordIdx), data, mask)
    words.asUInt
  }

  /** One even-parity bit per word. XORing it with the word must yield zero. 
   * XORs all 32 bits of a word together.
   * Result is 1 if the word has an odd number of 1s, and 0 if even.
   *  */
  def wordParities(line: UInt): UInt =
    VecInit((0 until cfg.wordsPerLine).map { word =>
      line((word + 1) * cfg.wordBits - 1, word * cfg.wordBits).xorR
    }).asUInt

  private val lookupParity = paritiesRd.map(p => if (cfg.numWays == 1) p(0) else p(lookupWay))
  if (cfg.enableMetadataParity) {
    // Check state even when valid=0: a valid-bit upset must not mask itself.
    val badValid = VecInit((0 until cfg.numWays).map(w => setValid(w) ^ setValidParity.get(w)))
    val badDirty = VecInit((0 until cfg.numWays).map(w => setDirty(w) ^ setDirtyParity.get(w)))
    // Invalid tag RAM is uninitialized. Only independently validated live tags count.
    val badTag = VecInit((0 until cfg.numWays).map(w =>
      setValid(w) && !badValid(w) && (tagsRd(w).xorR ^ tagParitiesRd.get(w))))
    val validError = badValid.asUInt.orR
    val dirtyError = badDirty.asUInt.orR
    val tagError = badTag.asUInt.orR
    val failingWays = Mux(validError, badValid.asUInt, Mux(dirtyError, badDirty.asUInt, badTag.asUInt))
    metadataTrip := state === sCompare && !halted && !reset.asBool &&
      (validError || dirtyError || tagError)
    when(metadataTrip) {
      parityFailed.get := true.B
      val error = parityFailure.get
      error.requestAddr := addrReg
      error.lineAddr := 0.U
      error.lineAddrValid := false.B
      error.structure := Mux(validError, CacheStructure.valid, Mux(dirtyError, CacheStructure.dirty, CacheStructure.tag))
      error.set := reqIdx
      error.way := (if (cfg.numWays == 1) 0.U else PriorityEncoder(failingWays))
      error.word := 0.U // Only data-error records have a word index.
      error.context := ParityErrorContext.metadataLookup
    }
  }
  if (cfg.enableDataParity) {
    val mismatches = wordParities(lineRd) ^ lookupParity.get
    val requestedMismatch = if (cfg.wordsPerLine == 1) mismatches(0) else mismatches(reqWord)
    val partialStore = isWriteReg && writeMaskReg.orR && !writeMaskReg.andR
    val checkHit = hit && (!isWriteReg || partialStore)
    val checkVictim = !hit && cfg.isWriteBack.B &&
      wayBit(setValid, selectedVictim) && wayBit(setDirty, selectedVictim)
    dataTrip := state === sCompare && !halted && !metadataTrip && !reset.asBool &&
      ((checkHit && requestedMismatch) || (checkVictim && mismatches.orR))
    when(dataTrip) {
      parityFailed.get := true.B
      val error = parityFailure.get
      error.requestAddr := addrReg
      error.structure := CacheStructure.data
      error.set := reqIdx
      error.lineAddrValid := true.B
      error.lineAddr := Mux(checkVictim,
        (if (cfg.indexBits == 0) Cat(tagRd, 0.U(cfg.offsetBits.W))
         else Cat(tagRd, reqIdx, 0.U(cfg.offsetBits.W))), cfg.lineBaseOf(addrReg))
      error.way := lookupWay
      error.word := Mux(checkVictim,
        (if (cfg.wordsPerLine == 1) 0.U else PriorityEncoder(mismatches)), reqWord)
      error.context := Mux(checkVictim, ParityErrorContext.writeback,
        Mux(isWriteReg, ParityErrorContext.partialStore, ParityErrorContext.load))
    }
  }

  // ---------------------------------------------------------------- FSM
  parityTrip := metadataTrip || dataTrip
  // Gate effects in the detection cycle too: a sticky flag alone is one cycle late.
  when(!halted && !parityTrip && !reset.asBool) {
    switch(state) {
      is(sIdle) {
        when(io.req.fire) {
          addrReg := io.req.bits.addr
          isWriteReg := io.req.bits.isWrite
          writeDataReg := io.req.bits.writeData
          writeMaskReg := io.req.bits.writeMask
          state := sCompare
        }
      }

      is(sCompare) {
        io.stat.hit := hit
        io.stat.miss := !hit

        // for cache visualizer
        io.stat.way := Mux(hit, hitWay, selectedVictim)

        io.stat.evict := !hit && wayBit(setValid, selectedVictim)

        io.stat.evictDirty :=
          !hit &&
          wayBit(setValid, selectedVictim) &&
          wayBit(setDirty, selectedVictim)

        io.stat.evictAddr :=
          (if (cfg.indexBits == 0)
            Cat(tagRd, 0.U(cfg.offsetBits.W))
          else
            Cat(tagRd, reqIdx, 0.U(cfg.offsetBits.W)))


        when(hit) {
          touchPlru(hitWay)
          val hitData = Mux(isWriteReg, 0.U, selectWord(lineRd, reqWord))
          io.resp.valid := (if (cfg.isWriteThrough) !isWriteReg else true.B)
          io.resp.bits.data := hitData
          when(isWriteReg) {
            dataWriteEnable := true.B
            dataWriteWay := hitWay
            dataWriteLine := replaceWord(lineRd, reqWord, writeDataReg, writeMaskReg)
            dataWriteParity.foreach { parity =>
              // A physical whole-line write must not bless corruption in other words.
              val updated = WireInit(lookupParity.get.asTypeOf(Vec(cfg.wordsPerLine, Bool())))
              when(writeMaskReg.orR) {
                if (cfg.wordsPerLine == 1) updated(0) := selectWord(dataWriteLine, reqWord).xorR
                else updated(reqWord) := selectWord(dataWriteLine, reqWord).xorR
              }
              parity := updated.asUInt
            }
            if (cfg.isWriteBack) writeDirty(hitWay, true.B)
          }
          if (cfg.isWriteThrough) {
            when(isWriteReg) {
              state := sWriteThroughReq
            }.otherwise {
              when(io.resp.fire) { state := sIdle }.otherwise {
                respData := hitData
                state := sRespond
              }
            }
          } else {
            when(io.resp.fire) { state := sIdle }.otherwise {
              respData := hitData
              state := sRespond
            }
          }
        }.otherwise {
          victimWay := selectedVictim
          if (cfg.isWriteThrough) {
            when(isWriteReg) { state := sWriteThroughReq }
              .otherwise { state := sRefillReq }
          } else {
            when(wayBit(setValid, selectedVictim) && wayBit(setDirty, selectedVictim)) {
              // Capture synchronous RAM outputs now; they need not remain valid.
              evictAddr := (if (cfg.indexBits == 0) Cat(tagRd, 0.U(cfg.offsetBits.W))
                else Cat(tagRd, reqIdx, 0.U(cfg.offsetBits.W)))
              evictLine := lineRd
              state := sWritebackReq
            }.otherwise {
              state := sRefillReq
            }
          }
        }
      }

      is(sWritebackReq) {
        io.memWriteReq.valid := true.B
        when(io.memWriteReq.fire) {
          beatCnt := 0.U
          state := sWritebackSend
        }
      }

      is(sWritebackSend) {
        io.memWriteData.valid := true.B
        when(io.memWriteData.fire) {
          when(beatCnt === (cfg.beatsPerLine - 1).U) {
            state := sWritebackWait
          }.otherwise {
            beatCnt := beatCnt + 1.U
          }
        }
      }

      is(sWritebackWait) {
        io.memWriteResp.ready := true.B
        when(io.memWriteResp.fire) {
          assert(io.memWriteResp.bits.ack, "writeback completion must acknowledge success")
          writeDirty(victimWay, false.B)
          io.stat.writeback := true.B
          state := sRefillReq
        }
      }

      is(sWriteThroughReq) {
        io.memWriteReq.valid := true.B
        io.memWriteReq.bits.addr := cfg.wordBaseOf(addrReg)
        when(io.memWriteReq.fire) { state := sWriteThroughSend }
      }

      is(sWriteThroughSend) {
        io.memWriteData.valid := true.B
        io.memWriteData.bits.data := writeDataReg
        io.memWriteData.bits.mask := writeMaskReg
        when(io.memWriteData.fire) { state := sWriteThroughWait }
      }

      is(sWriteThroughWait) {
        io.memWriteResp.ready := true.B
        when(io.memWriteResp.fire) {
          assert(io.memWriteResp.bits.ack, "write-through completion must acknowledge success")
          io.stat.writeThrough := true.B
          respData := 0.U
          state := sRespond
        }
      }

      is(sRefillReq) {
        io.memReq.valid := true.B
        when(io.memReq.fire) {
          beatCnt := 0.U
          state := sRefillWait
        }
      }

      is(sRefillWait) {
        io.memResp.ready := true.B
        when(io.memResp.fire) {
          if (cfg.beatsPerLine == 1) {
            refillBuf(0) := io.memResp.bits.data
          } else {
            refillBuf(beatCnt) := io.memResp.bits.data
          }
          beatCnt := beatCnt + 1.U

          when(beatCnt === (cfg.beatsPerLine - 1).U) {
            val beats = WireInit(refillBuf)
            if (cfg.beatsPerLine == 1) {
              beats(0) := io.memResp.bits.data
            } else {
              beats(beatCnt) := io.memResp.bits.data
            }
            val newLine = beats.asUInt
            val installedLine = Mux(isWriteReg,
              replaceWord(newLine, reqWord, writeDataReg, writeMaskReg), newLine)

            dataWriteEnable := true.B
            dataWriteLine := installedLine
            dataWriteParity.foreach(_ := wordParities(installedLine))
            tagWriteEnable := true.B
            writeValid(victimWay, true.B)
            writeDirty(victimWay, isWriteReg && cfg.isWriteBack.B)
            nextVictim.foreach { next =>
              val replacement = if (cfg.numSets == 1) next(0) else next(reqIdx)
              replacement := Mux(victimWay === (cfg.numWays - 1).U, 0.U, victimWay + 1.U)
            }
            touchPlru(victimWay)

            respData := Mux(isWriteReg, 0.U, selectWord(newLine, reqWord))
            state := sRespond
          }
        }
      }

      is(sRespond) {
        io.resp.valid := true.B
        when(io.resp.ready) {
          state := sIdle
        }
      }
    }
  }

  // Existing four-region injector: flags change at acceptance, RAM one edge later.
  // These raw updates preserve check bits; legitimate updates above maintain them.
  io.fault.foreach { fault =>
    val pending = RegInit(false.B)
    val saved = Reg(new FaultReq(cfg))
    val ramTarget = fault.bits.region === FaultRegionCode.data.U ||
      fault.bits.region === FaultRegionCode.tag.U
    val targetWidth = MuxLookup(fault.bits.region, 1.U)(Seq(
      FaultRegionCode.data.U -> cfg.lineBits.U, FaultRegionCode.tag.U -> cfg.tagBits.U))
    val legal = fault.bits.set < cfg.numSets.U && fault.bits.way < cfg.numWays.U &&
      fault.bits.bit < targetWidth
    fault.ready := state === sIdle && !pending && !halted && !reset.asBool && legal
    io.req.ready := state === sIdle && !pending && !fault.valid && !halted && !reset.asBool
    faultDataRead := fault.fire && fault.bits.region === FaultRegionCode.data.U
    faultTagRead := fault.fire && fault.bits.region === FaultRegionCode.tag.U
    faultReadSet := fault.bits.set
    faultReadWay := fault.bits.way

    def flagSet(bits: Vec[Vec[Bool]], set: UInt): Vec[Bool] =
      if (cfg.numSets == 1) bits(0) else bits(set)
    when(fault.fire) {
      when(ramTarget) { saved := fault.bits; pending := true.B }
      when(fault.bits.region === FaultRegionCode.valid.U) {
        val bit = wayBit(flagSet(validBits, fault.bits.set), fault.bits.way)
        bit := !bit
      }
      if (cfg.isWriteBack) {
        when(fault.bits.region === FaultRegionCode.dirty.U) {
          val bit = wayBit(flagSet(dirtyBits, fault.bits.set), fault.bits.way)
          bit := !bit
        }
      }
    }
    when(pending && !reset.asBool && !halted) {
      pending := false.B
      when(saved.region === FaultRegionCode.data.U) {
        dataWriteEnable := true.B
        dataWriteIdx := saved.set
        dataWriteWay := saved.way
        val old = if (cfg.numWays == 1) linesRd(0) else linesRd(saved.way)
        dataWriteLine := old ^ UIntToOH(saved.bit, cfg.lineBits)
        dataWriteParity.foreach(_ := (if (cfg.numWays == 1) paritiesRd.get(0) else paritiesRd.get(saved.way)))
      }.otherwise {
        tagWriteEnable := true.B
        tagWriteIdx := saved.set
        tagWriteWay := saved.way
        val old = if (cfg.numWays == 1) tagsRd(0) else tagsRd(saved.way)
        tagWriteTag := old ^ UIntToOH(saved.bit, cfg.tagBits)
        tagWriteParity.foreach(_ := (if (cfg.numWays == 1) tagParitiesRd.get(0) else tagParitiesRd.get(saved.way)))
      }
    }
  }

}

class DirectMappedReadCache(cfg: CacheConfig) extends SetAssociativeCache(cfg) {
  require(cfg.numWays == 1, "DirectMappedReadCache requires numWays == 1; use SetAssociativeCache")
}

object GenerateCache extends App {
  val cfg = CacheConfig(
    capacityBytes = 1024,
    addrWidth = 32,
    lineBytes = 4,
    wordBytes = 4,
    memBeatBytes = 4,
    numWays = if (args.nonEmpty) args(0).toInt else 1,
    replacementPolicy = if (args.length > 2) ReplacementPolicy.parse(args(2)) else RoundRobin,
    lfsrSeed = if (args.length > 3) BigInt(args(3)) else 1
  )
  val targetDir = if (args.length > 1) args(1) else "generated"
  emitVerilog(if (cfg.numWays == 1) new DirectMappedReadCache(cfg) else new SetAssociativeCache(cfg),
    Array("--target-dir", targetDir))
}
