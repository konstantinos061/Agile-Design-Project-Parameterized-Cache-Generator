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

/** Host-side target description shared by hardware validation and experiment tools. */
case class FaultTarget(name: String, code: Int, bitWidth: Int)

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
    enableFaultInjection: Boolean = false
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

  // Include an out-of-range value even for power-of-two and singleton geometries.
  val faultSetBits = math.max(1, log2Ceil(numSets + 1))
  val faultWayBits = math.max(1, log2Ceil(numWays + 1))
  val faultBitBits = math.max(1, log2Ceil(math.max(lineBits, tagBits) + 1))
  val faultTargets: Seq[FaultTarget] = Seq(
    FaultTarget("data", FaultStructure.dataCode, lineBits),
    FaultTarget("tag", FaultStructure.tagCode, tagBits),
    FaultTarget("valid", FaultStructure.validCode, 1),
    FaultTarget("dirty", FaultStructure.dirtyCode, 1)
  )

  // Address split: | tag | index | offset |
  def tagOf(a: UInt): UInt = a(addrWidth - 1, indexBits + offsetBits)
  def indexOf(a: UInt): UInt =
    if (indexBits == 0) 0.U else a(indexBits + offsetBits - 1, offsetBits)
  def wordIdxOf(a: UInt): UInt = if (wordIdxBits == 0) 0.U else a(offsetBits - 1, byteOffsetBits)
  def lineBaseOf(a: UInt): UInt = Cat(a(addrWidth - 1, offsetBits), 0.U(offsetBits.W))
  def wordBaseOf(a: UInt): UInt =
    if (byteOffsetBits == 0) a else Cat(a(addrWidth - 1, byteOffsetBits), 0.U(byteOffsetBits.W))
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

/** Stable wire encodings; values 4 through 7 are reserved. */
object FaultStructure {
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

class FaultCommand(cfg: CacheConfig) extends Bundle {
  val structure = UInt(FaultStructure.width.W)
  val set = UInt(cfg.faultSetBits.W)
  val way = UInt(cfg.faultWayBits.W)
  // Data bits run from bit zero of the lowest-addressed byte through the line.
  val bit = UInt(cfg.faultBitBits.W)
}

object FaultStatus extends ChiselEnum {
  val applied, unsupportedStructure, invalidSet, invalidWay, invalidBit = Value
}

class FaultCompletion extends Bundle {
  val status = FaultStatus()
}

class FaultInjectionIO(cfg: CacheConfig) extends Bundle {
  val cmd = Flipped(Decoupled(new FaultCommand(cfg)))
  val resp = Decoupled(new FaultCompletion)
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
  val fault = if (cfg.enableFaultInjection) Some(new FaultInjectionIO(cfg)) else None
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
