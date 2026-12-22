package cache.fault

import cache._
import chisel3._
import chisel3.util._

/** Preserve the four-region public hook while storage owns parity/check-bit packing.
  * Flags change at acceptance; RAM targets change at the following rising edge.
  */
object CacheFaultHook {
  def connect(cfg: CacheConfig, hook: DecoupledIO[FaultReq],
      storage: CacheStorageMutationPort, resetting: Bool): Unit = {
    val pending = RegInit(false.B)
    val saved = Reg(new FaultReq(cfg))
    val ramTarget = hook.bits.region === FaultRegionCode.data.U ||
      hook.bits.region === FaultRegionCode.tag.U
    val targetWidth = MuxLookup(hook.bits.region, 0.U)(
      cfg.storageTargets.take(4).map(t => t.code.U -> t.bitWidth.U))
    val legal = hook.bits.set < cfg.numSets.U && hook.bits.way < cfg.numWays.U &&
      targetWidth =/= 0.U && hook.bits.bit < targetWidth

    // This protocol has no rejection channel. Invalid commands are not accepted.
    hook.ready := storage.canStart && !pending && legal
    storage.busy := hook.valid || pending
    storage.read.valid := hook.fire && ramTarget && !resetting
    storage.read.bits.target := hook.bits.region
    storage.read.bits.set := hook.bits.set
    storage.read.bits.way := hook.bits.way

    val selected = Mux(pending, saved, hook.bits)
    val flagTarget = hook.bits.region === FaultRegionCode.valid.U ||
      (cfg.isWriteBack.B && hook.bits.region === FaultRegionCode.dirty.U)
    storage.flip.valid := (pending || (hook.fire && flagTarget)) && !resetting
    storage.flip.bits.target := selected.region
    storage.flip.bits.set := selected.set
    storage.flip.bits.way := selected.way
    storage.flip.bits.bit := selected.bit

    when(hook.fire && ramTarget) { saved := hook.bits; pending := true.B }
    when(pending) { pending := false.B }
  }
}
