package cache

import chisel3._
import chisel3.util._

/** Host-side target description shared by hardware validation and experiment tools. */
case class FaultTarget(name: String, code: Int, bitWidth: Int)

/** Compatibility names for the existing injector protocol. Storage owns the encodings. */
object FaultStructure {
  val width = CacheStorageTarget.width
  val dataCode = CacheStorageTarget.dataCode
  val tagCode = CacheStorageTarget.tagCode
  val validCode = CacheStorageTarget.validCode
  val dirtyCode = CacheStorageTarget.dirtyCode
  val dataParityCode = CacheStorageTarget.dataParityCode
  val tagParityCode = CacheStorageTarget.tagParityCode
  val validParityCode = CacheStorageTarget.validParityCode
  val dirtyParityCode = CacheStorageTarget.dirtyParityCode
  def data: UInt = dataCode.U(width.W)
  def tag: UInt = tagCode.U(width.W)
  def valid: UInt = validCode.U(width.W)
  def dirty: UInt = dirtyCode.U(width.W)
  def dataParity: UInt = dataParityCode.U(width.W)
  def tagParity: UInt = tagParityCode.U(width.W)
  def validParity: UInt = validParityCode.U(width.W)
  def dirtyParity: UInt = dirtyParityCode.U(width.W)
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

/** Scheduling and completion are properties of this injector, not cache parity. */
private object FaultState extends ChiselEnum {
  val idle, read, write, respond = Value
}

/** Adapter from the existing command/response protocol to the cache-owned mutation hook. */
object CacheFaultInjector {
  def connect(cfg: CacheConfig, fault: FaultInjectionIO,
      storage: CacheStorageMutationPort, resetting: Bool): Unit = {
    val state = RegInit(FaultState.idle)
    val command = Reg(new FaultCommand(cfg))
    val status = Reg(FaultStatus())
    val idle = state === FaultState.idle
    val targetWidth = MuxLookup(fault.cmd.bits.structure, 0.U)(
      cfg.faultTargets.map(target => target.code.U -> target.bitWidth.U))

    storage.busy := !idle || fault.cmd.valid
    fault.cmd.ready := storage.canStart && idle
    fault.resp.valid := state === FaultState.respond && !resetting
    fault.resp.bits.status := status
    storage.read.valid := state === FaultState.read && !resetting
    storage.read.bits.target := command.structure
    storage.read.bits.set := command.set
    storage.read.bits.way := command.way
    storage.flip.valid := state === FaultState.write && !resetting
    storage.flip.bits.target := command.structure
    storage.flip.bits.set := command.set
    storage.flip.bits.way := command.way
    storage.flip.bits.bit := command.bit

    switch(state) {
      is(FaultState.idle) {
        when(fault.cmd.fire) {
          command := fault.cmd.bits
          state := FaultState.respond
          when(targetWidth === 0.U) {
            status := FaultStatus.unsupportedStructure
          }.elsewhen(fault.cmd.bits.set >= cfg.numSets.U) {
            status := FaultStatus.invalidSet
          }.elsewhen(fault.cmd.bits.way >= cfg.numWays.U) {
            status := FaultStatus.invalidWay
          }.elsewhen(fault.cmd.bits.bit >= targetWidth) {
            status := FaultStatus.invalidBit
          }.otherwise {
            status := FaultStatus.applied
            state := FaultState.read
          }
        }
      }
      is(FaultState.read) { state := FaultState.write }
      is(FaultState.write) { state := FaultState.respond }
      is(FaultState.respond) { when(fault.resp.fire) { state := FaultState.idle } }
    }
  }
}
