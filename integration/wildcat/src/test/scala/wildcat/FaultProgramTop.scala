package wildcat

import adapter.CacheAdapter
import cache._
import chisel3._
import chisel3.util._
import chisel3.util.experimental.BoringUtils
import memory.{DelayedMem, InstructionROM}
import wildcat.pipeline.ThreeCats

/** Test-only program, acknowledgement gate, and observation wiring.
  * The gate consumes the cache's completed store response and delays delivery to
  * the CPU. ThreeCats therefore stalls without dropping its one-cycle requests.
  */
class FaultProgramTop(cfg: CacheConfig, latency: Int, initializeSentinels: Boolean = false) extends Module {
  require(cfg.capacityBytes == 64 && cfg.lineBytes == 16 && cfg.numWays == 2)
  require(cfg.writePolicy == WriteBack && cfg.replacementPolicy == RoundRobin)
  val io = IO(new Bundle {
    val holdStoreCompletion = Input(Bool())
    val releaseStore = Input(Bool())
    val hook = if (cfg.faultInjection) Some(Flipped(Decoupled(new FaultReq(cfg)))) else None
    val fault = if (cfg.enableFaultInjection) Some(new FaultInjectionIO(cfg)) else None
    val parityError = if (cfg.hasParity) Some(Output(Valid(new ParityErrorInfo(cfg)))) else None
    val registers = Output(Vec(32, UInt(32.W)))
    val stop = Output(Bool())
    val cycle = Output(UInt(64.W))
    val marker = Output(Bool())
    val windowHeld = Output(Bool())
    val quiescent = Output(Bool())
    val requestValid = Output(Bool())
    val request = Output(new CacheReq(cfg))
    val cpuAck = Output(Bool())
    val cpuReadData = Output(UInt(32.W))
    val hit = Output(Bool())
    val miss = Output(Bool())
    val writeback = Output(Bool())
    val lookupWay = Output(UInt(cfg.wayBits.W))
    val dataWrite = Output(Bool())
    val dataWriteSet = Output(UInt(math.max(1, cfg.indexBits).W))
    val dataWriteWay = Output(UInt(cfg.wayBits.W))
    val dataWriteLine = Output(UInt(cfg.lineBits.W))
    val tagWrite = Output(Bool())
    val tagWriteSet = Output(UInt(math.max(1, cfg.indexBits).W))
    val tagWriteWay = Output(UInt(cfg.wayBits.W))
    val tagWriteTag = Output(UInt(cfg.tagBits.W))
    val targetValid = Output(Bool())
    val targetDirty = Output(Bool())
    val memoryAck = Output(Bool())
    val memoryWrite = Output(Bool())
    val memoryAddress = Output(UInt(32.W))
    val memoryData = Output(UInt(32.W))
  })

  val cpu = Module(new ThreeCats())
  // The parity experiment gives destinations known values before the failing load.
  val prefix = if (initializeSentinels) Array(0x05500193, 0x06600213, 0x07700513) else Array.emptyIntArray
  val imem = Module(new InstructionROM(prefix ++ Array(
    0x12300093, // addi x1, x0, 0x123
    0x00102023, // sw x1, 0(x0): the completed cache store is the marker
    0x00002183, // lw x3, 0(x0): must not start before the held ack is released
    0x00402203, // lw x4, 4(x0): independently checked neighboring word
    0x00018513, // addi x10, x3, 0
    0x00000073  // ecall
  )))
  val adapter = Module(new CacheAdapter(cfg))
  // DelayedMem initializes sixteen words. With 64 bytes, the entire backing
  // memory is initialized, unlike a larger memory with the same preload array.
  val memory = Module(new DelayedMem(latency, 64))
  cpu.io.imem <> imem.cpuPort
  adapter.cpuPort.rd := cpu.io.dmem.rd
  adapter.cpuPort.wr := cpu.io.dmem.wr
  adapter.cpuPort.address := cpu.io.dmem.address
  adapter.cpuPort.wrData := cpu.io.dmem.wrData
  adapter.cpuPort.wrMask := cpu.io.dmem.wrMask
  memory.cpuPort <> adapter.mem_port
  io.hook.foreach(_ <> adapter.fault.get)
  io.fault.foreach(_ <> adapter.legacyFault.get)
  io.parityError.foreach(_ := adapter.parityError.get)

  val cycles = RegInit(0.U(64.W))
  cycles := cycles + 1.U
  io.cycle := cycles
  val pending = RegInit(false.B)
  val pendingWrite = Reg(Bool())
  val pendingAddress = Reg(UInt(32.W))
  val markerSeen = RegInit(false.B)
  val holding = RegInit(false.B)
  val heldData = Reg(UInt(32.W))
  val request = cpu.io.dmem.rd || cpu.io.dmem.wr
  when(request) {
    assert(!pending, "CPU issued another data request before its acknowledgement")
    pending := true.B
    pendingWrite := cpu.io.dmem.wr
    pendingAddress := cpu.io.dmem.address
  }
  when(adapter.cpuPort.ack) { assert(pending, "cache completion without a pending CPU request") }
  val marker = adapter.cpuPort.ack && pending && pendingWrite && pendingAddress === 0.U && !markerSeen
  val holdNow = marker && io.holdStoreCompletion
  when(marker) { markerSeen := true.B }
  when(holdNow) {
    holding := true.B
    heldData := adapter.cpuPort.rdData
  }
  cpu.io.dmem.ack := Mux(holding, io.releaseStore, adapter.cpuPort.ack && !holdNow)
  cpu.io.dmem.rdData := Mux(holding, heldData, adapter.cpuPort.rdData)
  when(cpu.io.dmem.ack) { pending := false.B }
  when(holding && io.releaseStore) { holding := false.B }
  when(holding || holdNow) {
    assert(!request, "the CPU must remain stalled before issuing the target load")
    assert(pending && pendingWrite && pendingAddress === 0.U)
  }

  val acceptedFault = RegInit(false.B)
  io.hook.foreach { hook =>
    when(hook.fire) {
      assert(holding && markerSeen, "fault hook outside the completed-store window")
      assert(!acceptedFault, "the one-shot program accepted more than one hook command")
      acceptedFault := true.B
    }
  }
  io.fault.foreach { fault =>
    when(fault.cmd.fire) {
      assert(holding && markerSeen, "fault command outside the completed-store window")
      assert(!acceptedFault, "the one-shot program experiment accepted more than one command")
      acceptedFault := true.B
    }
  }
  io.marker := marker
  io.windowHeld := holding
  io.quiescent := adapter.debug_state === CacheState.sIdle.asUInt &&
    adapter.debug_cpu_state === 0.U && adapter.debug_mem_state === 0.U
  io.requestValid := request
  io.request.addr := cpu.io.dmem.address
  io.request.isWrite := cpu.io.dmem.wr
  io.request.writeData := cpu.io.dmem.wrData
  io.request.writeMask := cpu.io.dmem.wrMask
  io.cpuAck := cpu.io.dmem.ack
  io.cpuReadData := cpu.io.dmem.rdData
  io.hit := adapter.debug_hit
  io.miss := adapter.debug_miss
  io.writeback := adapter.debug_writeback
  io.memoryAck := memory.cpuPort.ack && (adapter.mem_port.rd || adapter.mem_port.wr)
  io.memoryWrite := adapter.mem_port.wr
  io.memoryAddress := adapter.mem_port.address
  io.memoryData := Mux(adapter.mem_port.wr, adapter.mem_port.wrData, memory.cpuPort.rdData)

  // Test-only observations of the existing tag write port.
  io.tagWrite := DontCare
  BoringUtils.bore(adapter.cache.tagWriteEnable, Seq(io.tagWrite))
  io.tagWriteSet := DontCare
  BoringUtils.bore(adapter.cache.tagWriteIdx, Seq(io.tagWriteSet))
  io.tagWriteWay := DontCare
  BoringUtils.bore(adapter.cache.tagWriteWay, Seq(io.tagWriteWay))
  io.tagWriteTag := DontCare
  BoringUtils.bore(adapter.cache.tagWriteTag, Seq(io.tagWriteTag))
  // Payload write observations identify mutation independently of completion consumption.
  // No production RAM read/write port is added.
  io.lookupWay := DontCare
  BoringUtils.bore(adapter.cache.io.stat.way, Seq(io.lookupWay))
  io.dataWrite := DontCare
  BoringUtils.bore(adapter.cache.dataWriteEnable, Seq(io.dataWrite))
  io.dataWriteSet := DontCare
  BoringUtils.bore(adapter.cache.dataWriteIdx, Seq(io.dataWriteSet))
  io.dataWriteWay := DontCare
  BoringUtils.bore(adapter.cache.dataWriteWay, Seq(io.dataWriteWay))
  io.dataWriteLine := DontCare
  BoringUtils.bore(adapter.cache.dataWriteLine, Seq(io.dataWriteLine))
  io.targetValid := DontCare
  BoringUtils.bore(adapter.cache.validBits(0)(0), Seq(io.targetValid))
  io.targetDirty := DontCare
  BoringUtils.bore(adapter.cache.dirtyBits(0)(0), Seq(io.targetDirty))
  io.registers := DontCare
  BoringUtils.bore(cpu.debugRegs, Seq(io.registers))
  io.stop := DontCare
  BoringUtils.bore(cpu.stop, Seq(io.stop))
}
