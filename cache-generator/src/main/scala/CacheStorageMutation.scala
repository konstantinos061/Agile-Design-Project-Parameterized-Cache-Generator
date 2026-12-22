package cache

import chisel3._
import chisel3.util._

/** A physical storage region and its payload-independent bit numbering. */
case class CacheStorageTargetInfo(name: String, code: Int, bitWidth: Int)

/** Cache-owned locations. Check bits are separate targets, never payload bit indices. */
object CacheStorageTarget {
  val width = 3
  val dataCode = CacheStructure.dataCode
  val tagCode = CacheStructure.tagCode
  val validCode = CacheStructure.validCode
  val dirtyCode = CacheStructure.dirtyCode
  val dataParityCode = 4
  val tagParityCode = 5
  val validParityCode = 6
  val dirtyParityCode = 7
  def data: UInt = dataCode.U(width.W)
  def tag: UInt = tagCode.U(width.W)
  def valid: UInt = validCode.U(width.W)
  def dirty: UInt = dirtyCode.U(width.W)
  def dataParity: UInt = dataParityCode.U(width.W)
  def tagParity: UInt = tagParityCode.U(width.W)
  def validParity: UInt = validParityCode.U(width.W)
  def dirtyParity: UInt = dirtyParityCode.U(width.W)

  def targets(cfg: CacheConfig): Seq[CacheStorageTargetInfo] = Seq(
    CacheStorageTargetInfo("data", dataCode, cfg.lineBits),
    CacheStorageTargetInfo("tag", tagCode, cfg.tagBits),
    CacheStorageTargetInfo("valid", validCode, 1),
    CacheStorageTargetInfo("dirty", dirtyCode, 1)
  ) ++ (if (cfg.enableDataParity)
    Seq(CacheStorageTargetInfo("dataParity", dataParityCode, cfg.wordsPerLine)) else Seq.empty) ++
    (if (cfg.enableMetadataParity) Seq(
      CacheStorageTargetInfo("tagParity", tagParityCode, 1),
      CacheStorageTargetInfo("validParity", validParityCode, 1),
      CacheStorageTargetInfo("dirtyParity", dirtyParityCode, 1)) else Seq.empty)
}

class CacheStorageLocation(cfg: CacheConfig) extends Bundle {
  val target = UInt(CacheStorageTarget.width.W)
  val set = UInt(cfg.storageSetBits.W)
  val way = UInt(cfg.wayBits.W)
}

class CacheStorageBitFlip(cfg: CacheConfig) extends CacheStorageLocation(cfg) {
  val bit = UInt(cfg.storageBitBits.W)
}

/** Internal hook with exactly one owner; it adds no external production port.
  *
  * The cache drives canStart. An injector adapter reserves the idle cache with busy,
  * pulses read for a RAM target, then pulses flip on the following cycle using the
  * same location. Register targets need only flip. Requests must already be valid.
  * The cache owns RAM packing and preserves every non-target bit. Scheduling,
  * validation responses, seeds, and completion backpressure belong to the adapter.
  */
class CacheStorageMutationPort(cfg: CacheConfig) extends Bundle {
  val canStart = Bool()
  val busy = Bool()
  val read = Valid(new CacheStorageLocation(cfg))
  val flip = Valid(new CacheStorageBitFlip(cfg))
}
