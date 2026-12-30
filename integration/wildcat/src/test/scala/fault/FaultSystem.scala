package wildcat.pipeline

import chisel3._
import chisel3.util._

import memory._
import soc._
import cache._
import adapter._

/** Simulation-only top level for the fault-injection experiments.
  *
  * Same CPU, cache adapter and memory as LittleCat, but without UART and LEDs. LittleCat stays
  * the board design. The benchmark reports to a small "signature device":
  *   store to 0xF0020000 -> signature (one word that summarises the whole result)
  *   store to 0xF0020004 -> done
  */
class FaultSystem(file: String, cfg: CacheConfig, memLatency: Int = 0, nrBytes: Int = 16384) extends Module {
  val io = IO(new Bundle {
    val done = Output(Bool())         // benchmark finished
    val signature = Output(UInt(32.W))
    val detected = Output(Bool())     // parity error seen, the cache has stopped
    val cycles = Output(UInt(32.W))   // stops counting at done or detected
    val hits = Output(UInt(32.W))
    val misses = Output(UInt(32.W))
  })

  val (program, _) = wildcat.Util.getCode(file)

  val cpu = Module(new ThreeCats())
  val imem = Module(new InstructionROM(program))
  cpu.io.imem <> imem.cpuPort

  // ---------------------------------------------------------------- data path, as in LittleCat
  val cacheAdapter = Module(new CacheAdapter(cfg))
  val csMem = cpu.io.dmem.address(31, 28) === 0.U
  cacheAdapter.cpuPort.address := cpu.io.dmem.address
  cacheAdapter.cpuPort.wrData := cpu.io.dmem.wrData
  cacheAdapter.cpuPort.wrMask := cpu.io.dmem.wrMask
  cacheAdapter.cpuPort.rd := csMem && cpu.io.dmem.rd
  cacheAdapter.cpuPort.wr := csMem && cpu.io.dmem.wr

  val dmem = Module(new DelayedMem(memLatency, nrBytes))
  dmem.cpuPort <> cacheAdapter.mem_port
  // A flipped tag can send a write-back to an address outside the memory. A small RAM ignores the
  // upper address bits, so that write would land in the right place by luck and hide the fault.
  // We drop it instead: byte mask 0 still gives an ack, but stores nothing.
  val inRange = cacheAdapter.mem_port.address < nrBytes.U
  dmem.cpuPort.wrMask := Mux(inRange, cacheAdapter.mem_port.wrMask, 0.U)

  // ---------------------------------------------------------------- signature device
  val csSig = cpu.io.dmem.address(31, 28) === 0xf.U && cpu.io.dmem.address(19, 16) === 2.U
  val signature = RegInit(0.U(32.W))
  val done = RegInit(false.B)
  when(csSig && cpu.io.dmem.wr) {
    when(cpu.io.dmem.address(2)) { done := true.B }.otherwise { signature := cpu.io.dmem.wrData }
  }
  val sigAck = RegNext(csSig && (cpu.io.dmem.rd || cpu.io.dmem.wr), false.B)

  cpu.io.dmem.rdData := cacheAdapter.cpuPort.rdData
  cpu.io.dmem.ack := cacheAdapter.cpuPort.ack || sigAck

  // ---------------------------------------------------------------- fault port and parity report
  val fault = if (cfg.faultInjection) Some(IO(Flipped(Decoupled(new FaultReq(cfg))))) else None
  fault.foreach(port => cacheAdapter.fault.get <> port)
  val detected = cacheAdapter.parityError.map(_.valid).getOrElse(false.B)

  // ---------------------------------------------------------------- measurements
  val cycles = RegInit(0.U(32.W))
  val hits = RegInit(0.U(32.W))
  val misses = RegInit(0.U(32.W))
  when(!done && !detected) {
    cycles := cycles + 1.U
    when(cacheAdapter.debug_hit) { hits := hits + 1.U }
    when(cacheAdapter.debug_miss) { misses := misses + 1.U }
  }

  io.done := done
  io.signature := signature
  io.detected := detected
  io.cycles := cycles
  io.hits := hits
  io.misses := misses
}
