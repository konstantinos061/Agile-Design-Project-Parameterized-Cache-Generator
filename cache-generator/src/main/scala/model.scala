package cache

import chisel3._
import chisel3.util._

sealed trait WritePolicy
case object WriteThrough extends WritePolicy
case object WriteBack extends WritePolicy

/** Replacement policy chosen at elaboration time. */
sealed trait ReplacementPolicy
case object RoundRobin extends ReplacementPolicy
case object TreePLRU extends ReplacementPolicy
case object RandomReplacement extends ReplacementPolicy

object ReplacementPolicy {
  def parse(value: String): ReplacementPolicy = value match {
    case "rr" => RoundRobin
    case "plru" => TreePLRU
    case "random" => RandomReplacement
    case other => throw new IllegalArgumentException(s"unknown replacement policy '$other'; use rr, plru or random")
  }
}

case class CacheConfig(
    capacityBytes: Int = 4096, // total data capacity
    addrWidth: Int = 32,
    lineBytes: Int = 16, // one cache line (block)
    wordBytes: Int = 4, // width of the CPU-side response
    memBeatBytes: Int = 4, // width of the memory-side data bus
    writePolicy: WritePolicy = WriteBack,
    numWays: Int = 1,
    replacementPolicy: ReplacementPolicy = RoundRobin,
    lfsrSeed: BigInt = 1,
    faultInjection: Boolean = false, // SWITCH1: just the fault injector [ELAB].
    enableDataParity: Boolean = false, // SWITCH2: protect data bits only [ELAB].
    enableMetadataParity: Boolean = false // SWITCH3: tag + 1 (parity), dirty + 1 (copy), valid + 1 (copy) [ELAB].
) {
  require(isPow2(capacityBytes), "capacityBytes must be a power of two")
  require(isPow2(lineBytes), "lineBytes must be a power of two")
  require(isPow2(wordBytes), "wordBytes must be a power of two")
  require(isPow2(memBeatBytes), "memBeatBytes must be a power of two")
  require(lineBytes >= wordBytes, "a line must hold at least one word")
  require(lineBytes >= memBeatBytes, "a line must hold at least one memory beat")
  require(capacityBytes >= 2 * lineBytes, "need at least two lines")
  require(writePolicy != WriteThrough || memBeatBytes == wordBytes,
    "write-through currently requires memBeatBytes == wordBytes")

  val isWriteBack = writePolicy == WriteBack
  val isWriteThrough = writePolicy == WriteThrough

  val numLines = capacityBytes / lineBytes
  require(numWays > 0 && isPow2(numWays), "numWays must be a positive power of two")
  require(numWays <= numLines, "numWays cannot exceed the total number of lines")
  val numSets = numLines / numWays
  val wayBits = math.max(1, log2Ceil(numWays))
  val randomBits = math.max(16, wayBits + 1)
  require(lfsrSeed > 0 && lfsrSeed < (BigInt(1) << randomBits),
    s"lfsrSeed must fit in $randomBits bits and be non-zero")
  val wordsPerLine = lineBytes / wordBytes
  val beatsPerLine = lineBytes / memBeatBytes

  val offsetBits = log2Ceil(lineBytes)
  val indexBits = log2Ceil(numSets)
  val tagBits = addrWidth - indexBits - offsetBits
  require(tagBits > 0, "address too narrow for this capacity/line size")

  val byteOffsetBits = log2Ceil(wordBytes) // byte inside a word
  val wordIdxBits = log2Ceil(wordsPerLine) // word inside a line
  val wordBits = wordBytes * 8
  val beatBits = memBeatBytes * 8
  val lineBits = lineBytes * 8
  val dataParityBits = if (enableDataParity) wordsPerLine else 0 // parity bit for every 32 bit word in cache line.
  val storedLineBits = lineBits + dataParityBits // total data + total parity per cache line.
  val storedTagBits = tagBits + (if (enableMetadataParity) 1 else 0) // if parity for tag, then tag_bits + 1, else tag_bits.
  val hasParity = enableDataParity || enableMetadataParity

  // Existing four-region injector widths.
  val setBits = math.max(1, indexBits)
  val faultBitWidth = log2Ceil(math.max(lineBits, tagBits))

  // Address split: | tag | index | offset |
  def tagOf(a: UInt): UInt = a(addrWidth - 1, indexBits + offsetBits)
  def indexOf(a: UInt): UInt =
    if (indexBits == 0) 0.U else a(indexBits + offsetBits - 1, offsetBits)
  def wordIdxOf(a: UInt): UInt = if (wordIdxBits == 0) 0.U else a(offsetBits - 1, byteOffsetBits)
  def lineBaseOf(a: UInt): UInt = Cat(a(addrWidth - 1, offsetBits), 0.U(offsetBits.W))
  def wordBaseOf(a: UInt): UInt =
    if (byteOffsetBits == 0) a else Cat(a(addrWidth - 1, byteOffsetBits), 0.U(byteOffsetBits.W))
}

/** Region codes on the hook port. FaultPlanner uses the same numbers. */
object FaultRegionCode {
  val data = CacheStructure.dataCode
  val tag = CacheStructure.tagCode
  val valid = CacheStructure.validCode
  val dirty = CacheStructure.dirtyCode
}

/** "flip bit `bit` of `region` in entry (`set`, `way`)".
  * The cache accepts it (ready) only while idle; tag/data flips take one extra cycle.
  */
class FaultReq(cfg: CacheConfig) extends Bundle {
  val region = UInt(2.W)
  val set = UInt(cfg.setBits.W)
  val way = UInt(cfg.wayBits.W)
  val bit = UInt(cfg.faultBitWidth.W)
}

/** Protection groups, independent of injection targets and command protocols.
  * Keep the existing three-bit report encoding: data=0, tag=1, valid=2, dirty=3.
  */
object CacheStructure {
  val width = 3
  val dataCode = 0
  val tagCode = 1
  val validCode = 2
  val dirtyCode = 3
  def data: UInt = dataCode.U(width.W)
  def tag: UInt = tagCode.U(width.W)
  def valid: UInt = validCode.U(width.W)
  def dirty: UInt = dirtyCode.U(width.W)
}

object ParityErrorContext extends ChiselEnum {
  val load, partialStore, writeback, metadataLookup = Value
}

/** First parity error. Metadata cannot establish a trusted resident line address. */
class ParityErrorInfo(cfg: CacheConfig) extends Bundle {
  val requestAddr = UInt(cfg.addrWidth.W)
  val lineAddr = UInt(cfg.addrWidth.W)
  val lineAddrValid = Bool()
  val structure = UInt(CacheStructure.width.W)
  val set = UInt(math.max(1, cfg.indexBits).W)
  val way = UInt(cfg.wayBits.W)
  val word = UInt(math.max(1, cfg.wordIdxBits).W)
  val context = ParityErrorContext()
}

/** CPU request. writeMask selects the bytes updated by a store. */
class CacheReq(cfg: CacheConfig) extends Bundle {
  val addr = UInt(cfg.addrWidth.W)
  val isWrite = Bool()
  val writeData = UInt(cfg.wordBits.W)
  val writeMask = UInt(cfg.wordBytes.W)
}

class CacheResp(cfg: CacheConfig) extends Bundle {
  // Reads return the requested word; stores acknowledge completion with zero.
  val data = UInt(cfg.wordBits.W)
}

/** Memory read request: block-aligned line address. */
class MemReq(cfg: CacheConfig) extends Bundle {
  val addr = UInt(cfg.addrWidth.W)
}

/** Write base address: line-aligned for write-back, word-aligned for write-through.
  * Accepted before its data; completion follows separately on memWriteResp.
  */
class MemWriteReq(cfg: CacheConfig) extends Bundle {
  val addr = UInt(cfg.addrWidth.W)
}

/** Write-back sends beatsPerLine beats; write-through sends one word beat.
  * Addresses start at the request address and increase by memBeatBytes.
  */
class MemWriteData(cfg: CacheConfig) extends Bundle {
  val data = UInt(cfg.beatBits.W)
  val mask = UInt(cfg.memBeatBytes.W)
}

/** Memory response: one beat of the line, delivered in order. */
class MemResp(cfg: CacheConfig) extends Bundle {
  val data = UInt(cfg.beatBits.W)
}

/** Completion after all write beats have been accepted and the write is done.
  * A valid completion carries ack = true.
  */
class MemWriteResp(cfg: CacheConfig) extends Bundle {
  val ack = Bool()
}

class CacheIO(cfg: CacheConfig) extends Bundle {
  val req = Flipped(Decoupled(new CacheReq(cfg)))
  val resp = Decoupled(new CacheResp(cfg))
  val memReq = Decoupled(new MemReq(cfg))
  val memResp = Flipped(Decoupled(new MemResp(cfg)))
  val memWriteReq = Decoupled(new MemWriteReq(cfg))
  val memWriteData = Decoupled(new MemWriteData(cfg))
  val memWriteResp = Flipped(Decoupled(new MemWriteResp(cfg)))
  val stat = Output(new CacheStats(cfg))
  val fault = if (cfg.faultInjection) Some(Flipped(Decoupled(new FaultReq(cfg)))) else None
  val parityError = if (cfg.hasParity) Some(Output(Valid(new ParityErrorInfo(cfg)))) else None
}

class CacheStats(cfg: CacheConfig) extends Bundle {
  val hit = Bool()
  val miss = Bool()
  val writeback = Bool()
  val writeThrough = Bool()
  val state = UInt(CacheState.getWidth.W)
  // extended to support visualizer
  val way = UInt(cfg.wayBits.W)
  val evict = Bool()
  val evictDirty = Bool()
  val evictAddr = UInt(cfg.addrWidth.W)
}

object CacheState extends ChiselEnum {
  val sIdle, sCompare, sWritebackReq, sWritebackSend, sWritebackWait,
      sWriteThroughReq, sWriteThroughSend, sWriteThroughWait,
      sRefillReq, sRefillWait, sRespond = Value
}
