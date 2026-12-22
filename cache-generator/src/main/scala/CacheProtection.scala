package cache

import chisel3._
import chisel3.util._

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

/** Encoding used only by legitimate cache writes and integrity checks. */
object CacheParity {
  def wordParities(line: UInt, cfg: CacheConfig): UInt =
    VecInit((0 until cfg.wordsPerLine).map { word =>
      line((word + 1) * cfg.wordBits - 1, word * cfg.wordBits).xorR
    }).asUInt

  def tagParity(tag: UInt): Bool = tag.xorR
}
