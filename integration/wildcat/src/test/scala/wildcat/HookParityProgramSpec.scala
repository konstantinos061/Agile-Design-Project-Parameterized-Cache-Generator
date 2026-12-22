package wildcat

import adapter.CacheAdapter
import cache._
import chisel3._
import chisel3.util._
import chisel3.util.experimental.BoringUtils
import chiseltest._
import memory.{DelayedMem, InstructionROM}
import org.scalatest.flatspec.AnyFlatSpec
import wildcat.pipeline.ThreeCats

/** Test-only completed-store pause and observations for this one program. */
private class ParityProgramTop(cfg: CacheConfig, latency: Int) extends Module {
  require(cfg.faultInjection && cfg.hasParity)
  val io = IO(new Bundle {
    val releaseStore = Input(Bool())
    val hook = Flipped(Decoupled(new FaultReq(cfg)))
    val parityError = Output(Valid(new ParityErrorInfo(cfg)))
    val registers = Output(Vec(32, UInt(32.W)))
    val stop = Output(Bool())
    val cycle = Output(UInt(64.W))
    val windowHeld = Output(Bool())
    val quiescent = Output(Bool())
    val cpuAck = Output(Bool())
    val dataWrite = Output(Bool())
    val dataWriteSet = Output(UInt(cfg.setBits.W))
    val dataWriteWay = Output(UInt(cfg.wayBits.W))
    val dataWriteLine = Output(UInt(cfg.lineBits.W))
    val tagWrite = Output(Bool())
    val tagWriteSet = Output(UInt(cfg.setBits.W))
    val tagWriteWay = Output(UInt(cfg.wayBits.W))
    val tagWriteTag = Output(UInt(cfg.tagBits.W))
    val targetValid = Output(Bool())
    val targetDirty = Output(Bool())
    val memoryAck = Output(Bool())
    val memoryWrite = Output(Bool())
  })
  val cpu = Module(new ThreeCats())
  val imem = Module(new InstructionROM(Array(
    0x05500193, 0x06600213, 0x07700513, // destination sentinels
    0x12300093, // addi x1, x0, 0x123
    0x00102023, // store x1 to address 0
    0x00002183, // load address 0 to x3
    0x00402203, // load neighboring word to x4
    0x00018513, // copy result to x10
    0x00000073  // ecall
  )))
  val adapter = Module(new CacheAdapter(cfg))
  val memory = Module(new DelayedMem(latency, 64)) // all sixteen backing words initialized
  cpu.io.imem <> imem.cpuPort
  adapter.cpuPort.rd := cpu.io.dmem.rd
  adapter.cpuPort.wr := cpu.io.dmem.wr
  adapter.cpuPort.address := cpu.io.dmem.address
  adapter.cpuPort.wrData := cpu.io.dmem.wrData
  adapter.cpuPort.wrMask := cpu.io.dmem.wrMask
  memory.cpuPort <> adapter.mem_port
  io.hook <> adapter.fault.get
  io.parityError := adapter.parityError.get

  val cycles = RegInit(0.U(64.W))
  cycles := cycles + 1.U
  io.cycle := cycles
  val pending = RegInit(false.B)
  val pendingWrite = Reg(Bool())
  val markerSeen = RegInit(false.B)
  val holding = RegInit(false.B)
  val request = cpu.io.dmem.rd || cpu.io.dmem.wr
  when(request) {
    assert(!pending, "CPU request before the previous acknowledgment")
    pending := true.B
    pendingWrite := cpu.io.dmem.wr
  }
  val marker = adapter.cpuPort.ack && pending && pendingWrite && !markerSeen
  when(marker) { markerSeen := true.B; holding := true.B }
  cpu.io.dmem.ack := Mux(holding, io.releaseStore, adapter.cpuPort.ack && !marker)
  cpu.io.dmem.rdData := adapter.cpuPort.rdData // the held store's response data is unused
  when(cpu.io.dmem.ack) { pending := false.B }
  when(holding && io.releaseStore) { holding := false.B }
  when(holding || marker) { assert(!request && pending && pendingWrite) }
  when(io.hook.fire) { assert(holding, "inject only after the completed store") }
  io.windowHeld := holding
  io.quiescent := adapter.debug_state === CacheState.sIdle.asUInt &&
    adapter.debug_cpu_state === 0.U && adapter.debug_mem_state === 0.U
  io.cpuAck := cpu.io.dmem.ack
  io.memoryAck := memory.cpuPort.ack && (adapter.mem_port.rd || adapter.mem_port.wr)
  io.memoryWrite := adapter.mem_port.wr

  def observe[T <: Data](source: T, sink: T): Unit = {
    sink := DontCare
    BoringUtils.bore(source, Seq(sink))
  }
  observe(adapter.cache.dataWriteEnable, io.dataWrite)
  observe(adapter.cache.dataWriteIdx, io.dataWriteSet)
  observe(adapter.cache.dataWriteWay, io.dataWriteWay)
  observe(adapter.cache.dataWriteLine, io.dataWriteLine)
  observe(adapter.cache.tagWriteEnable, io.tagWrite)
  observe(adapter.cache.tagWriteIdx, io.tagWriteSet)
  observe(adapter.cache.tagWriteWay, io.tagWriteWay)
  observe(adapter.cache.tagWriteTag, io.tagWriteTag)
  observe(adapter.cache.validBits(0)(0), io.targetValid)
  observe(adapter.cache.dirtyBits(0)(0), io.targetDirty)
  observe(cpu.debugRegs, io.registers)
  observe(cpu.stop, io.stop)
}

/** Execute ThreeCats with the actual public four-region hook and both protections. */
class HookParityProgramSpec extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Wildcat parity through feature/fault-injector"

  for (latency <- Seq(0, 3); region <- 0 to 3) {
    it should s"stop target $region before its load commits with latency $latency" in {
      val cfg = CacheConfig(capacityBytes = 64, numWays = 2, faultInjection = true,
        enableDataParity = true, enableMetadataParity = true)
      test(new ParityProgramTop(cfg, latency)) { dut =>
        dut.clock.setTimeout(0)
        val hook = dut.io.hook
        hook.valid.poke(false.B)
        hook.bits.region.poke(region.U)
        hook.bits.set.poke(0.U)
        hook.bits.way.poke(0.U)
        hook.bits.bit.poke(0.U)
        dut.io.releaseStore.poke(false.B)
        var waited = 0
        while (!(dut.io.windowHeld.peekBoolean() && dut.io.quiescent.peekBoolean()) && waited < 500) {
          dut.io.stop.expect(false.B)
          dut.clock.step()
          waited += 1
        }
        assert(waited < 500, "completed-store injection window did not arrive")
        dut.io.targetValid.expect(true.B)
        dut.io.targetDirty.expect(true.B)
        hook.valid.poke(true.B)
        hook.ready.expect(true.B)
        val accepted = dut.io.cycle.peekInt()
        dut.clock.step()
        hook.valid.poke(false.B)
        val applied = if (region <= 1) {
          if (region == 0) {
            dut.io.dataWrite.expect(true.B)
            dut.io.dataWriteSet.expect(0.U)
            dut.io.dataWriteWay.expect(0.U)
            assert((dut.io.dataWriteLine.peekInt() & 0xffffffffL) == 0x122)
          } else {
            dut.io.tagWrite.expect(true.B)
            dut.io.tagWriteSet.expect(0.U)
            dut.io.tagWriteWay.expect(0.U)
            dut.io.tagWriteTag.expect(1.U)
          }
          val edge = dut.io.cycle.peekInt()
          dut.clock.step()
          assert(edge == accepted + 1)
          edge
        } else {
          if (region == 2) dut.io.targetValid.expect(false.B) else dut.io.targetDirty.expect(false.B)
          accepted
        }
        dut.io.parityError.valid.expect(false.B)
        dut.io.releaseStore.poke(true.B)
        dut.io.cpuAck.expect(true.B) // Deliver only the held, completed store acknowledgment.
        dut.clock.step()
        dut.io.releaseStore.poke(false.B)
        waited = 0
        while (!dut.io.parityError.valid.peekBoolean() && waited < 200) {
          dut.io.cpuAck.expect(false.B)
          dut.io.stop.expect(false.B)
          dut.clock.step()
          waited += 1
        }
        assert(waited < 200, "hook upset was not detected at the next load")
        val detected = dut.io.cycle.peekInt()
        for (_ <- 0 until 16) {
          val error = dut.io.parityError
          error.valid.expect(true.B)
          error.bits.structure.expect(region.U)
          error.bits.requestAddr.expect(0.U)
          error.bits.set.expect(0.U)
          error.bits.way.expect(0.U)
          error.bits.lineAddrValid.expect((region == 0).B)
          dut.io.registers(3).expect(0x55.U)
          dut.io.registers(4).expect(0x66.U)
          dut.io.registers(10).expect(0x77.U)
          dut.io.cpuAck.expect(false.B)
          dut.io.memoryAck.expect(false.B)
          dut.io.memoryWrite.expect(false.B)
          dut.io.stop.expect(false.B)
          hook.ready.expect(false.B)
          dut.clock.step()
        }
        println(s"[hook-parity] latency=$latency region=$region accepted=$accepted applied=$applied detected=$detected")
      }
    }
  }
}
