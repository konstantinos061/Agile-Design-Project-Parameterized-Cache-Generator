package wildcat

import cache._
import chisel3._
import chiseltest._
import firrtl2.options.TargetDirAnnotation
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import org.scalatest.flatspec.AnyFlatSpec
import scala.collection.mutable.ArrayBuffer
import scala.sys.process._

class FaultProgramSpec extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Wildcat controlled cache fault experiment"

  private val base = CacheConfig(capacityBytes = 64, numWays = 2)
  private val storedValue = BigInt(0x123)
  private val targetBit = 3
  private val corruptedValue = storedValue ^ (BigInt(1) << targetBit)
  private val goldenOutputs = Map("x1" -> storedValue, "x3" -> storedValue,
    "x4" -> BigInt(0), "x10" -> storedValue)
  private val maxCycles = 1000L
  private val markerBound = 200L
  private val acceptanceBound = 20L
  private val applicationBound = 20L
  private val completionBound = 40L
  private val completionStall = 3L
  private val outputDir = Paths.get("target/fault-injection/stage3")
  private val replayCommand = "sbt -batch \"testOnly wildcat.FaultProgramSpec\""

  private case class Access(cycle: Long, address: Long, write: Boolean, data: BigInt, mask: Int)
  private case class Response(cycle: Long, address: Long, write: Boolean, data: BigInt)
  private case class LineWrite(cycle: Long, set: Int, way: Int, data: BigInt)
  private case class MemoryEvent(cycle: Long, address: Long, write: Boolean, data: BigInt)
  private case class Run(
      id: String, mode: String, cfg: CacheConfig, latency: Int,
      trigger: Long, storeAck: Long, requested: Option[Long], accepted: Option[Long],
      applied: Option[Long], completionObserved: Option[Long], completion: Option[Long],
      termination: Long, outputs: Map[String, BigInt], requests: Vector[Access],
      responses: Vector[Response], writes: Vector[LineWrite], memory: Vector[MemoryEvent],
      cacheEvents: Vector[(Long, String, Int)]) {
    def pauseCycles: Long = storeAck - trigger
  }

  private def run(latency: Int, mode: String, equalPause: Option[Long] = None): Run = {
    val enabled = mode != "disabled"
    val inject = mode == "fault" || mode == "fault_replay"
    val hold = inject || mode == "equal_pause"
    val cfg = base.copy(enableFaultInjection = enabled)
    val id = s"latency-$latency-$mode"
    var result: Option[Run] = None
    test(new FaultProgramTop(cfg, latency))
      .withAnnotations(Seq(TargetDirAnnotation(s"test_run_dir/stage3-$id"))) { dut =>
        dut.clock.setTimeout(0) // All waits below have explicit phase/overall bounds.
        dut.io.holdStoreCompletion.poke(hold.B)
        dut.io.releaseStore.poke(false.B)
        dut.io.fault.foreach { fault =>
          fault.cmd.valid.poke(false.B)
          fault.cmd.bits.structure.poke(FaultStructure.data)
          fault.cmd.bits.set.poke(0.U)
          fault.cmd.bits.way.poke(0.U)
          fault.cmd.bits.bit.poke(targetBit.U)
          fault.resp.ready.poke(false.B)
        }
        dut.reset.poke(true.B)
        dut.clock.step(2)
        dut.reset.poke(false.B)
        dut.io.cycle.expect(0.U)

        val requests = ArrayBuffer[Access]()
        val responses = ArrayBuffer[Response]()
        val writes = ArrayBuffer[LineWrite]()
        val memory = ArrayBuffer[MemoryEvent]()
        val cacheEvents = ArrayBuffer[(Long, String, Int)]()
        var pending: Option[Access] = None
        var trigger: Option[Long] = None
        var storeAck: Option[Long] = None
        var requested: Option[Long] = None
        var accepted: Option[Long] = None
        var applied: Option[Long] = None
        var completionObserved: Option[Long] = None
        var completion: Option[Long] = None
        var acceptedCount = 0
        var completionCount = 0

        while (!dut.io.stop.peekBoolean() && dut.io.cycle.peekInt().toLong < maxCycles) {
          val cycle = dut.io.cycle.peekInt().toLong // Number of the upcoming rising edge.
          if (dut.io.marker.peekBoolean()) {
            assert(trigger.isEmpty, s"$id: marker fired twice")
            trigger = Some(cycle)
            assert(requests.map(a => (a.address, a.write)).toVector == Vector((0L, true)),
              s"$id: target load was already outstanding at the completed-store marker")
            assert(writes.toVector.map(w => (w.set, w.way, w.data)) == Vector((0, 0, storedValue)),
              s"$id: the completed store did not initialize the intended physical line")
          }
          assert(trigger.nonEmpty || cycle < markerBound, s"$id: no completed-store marker before $markerBound")

          val held = dut.io.windowHeld.peekBoolean()
          val release = held && (if (inject) completion.nonEmpty
            else equalPause.exists(delay => trigger.exists(t => cycle == t + delay)))
          dut.io.releaseStore.poke(release.B)
          if (held) {
            dut.io.quiescent.expect(true.B)
            dut.io.requestValid.expect(false.B)
            dut.io.targetValid.expect(true.B)
            dut.io.targetDirty.expect(true.B)
            assert(requests.size == 1, s"$id: CPU accessed the cache inside the injection window")
            if (!release) dut.io.cpuAck.expect(false.B)
            if (!inject) assert(equalPause.exists(delay => cycle <= trigger.get + delay),
              s"$id: equal-pause release edge was missed")
          }

          dut.io.fault.foreach { fault =>
            val offer = inject && held && accepted.isEmpty
            fault.cmd.valid.poke(offer.B)
            if (offer && requested.isEmpty) {
              assert(writes.size == 1 && writes.head.set == 0 && writes.head.way == 0)
              assert(cacheEvents.map(_._2).toVector == Vector("miss"))
              requested = Some(cycle)
            }
            if (offer && fault.cmd.ready.peekBoolean()) {
              assert(held && trigger.exists(_ < cycle))
              accepted = Some(cycle)
              acceptedCount += 1
            }
            val response = fault.resp.valid.peekBoolean()
            if (response) {
              assert(inject && accepted.nonEmpty && applied.nonEmpty, s"$id: completion before mutation")
              fault.resp.bits.status.expect(FaultStatus.applied)
              if (completionObserved.isEmpty) completionObserved = Some(cycle)
            }
            val consume = response && completionObserved.exists(first => cycle - first >= completionStall)
            fault.resp.ready.poke(consume.B)
            if (consume) {
              completion = Some(cycle)
              completionCount += 1
            }
          }

          if (dut.io.requestValid.peekBoolean()) {
            assert(pending.isEmpty, s"$id: duplicate CPU request")
            val write = dut.io.request.isWrite.peekBoolean()
            val access = Access(cycle, dut.io.request.addr.peekInt().toLong, write,
              if (write) dut.io.request.writeData.peekInt() else BigInt(0),
              if (write) dut.io.request.writeMask.peekInt().toInt else 0)
            requests += access
            pending = Some(access)
          }
          if (dut.io.cpuAck.peekBoolean()) {
            val access = pending.getOrElse(fail(s"$id: CPU ack without a request"))
            responses += Response(cycle, access.address, access.write, dut.io.cpuReadData.peekInt())
            if (access.write) {
              assert(storeAck.isEmpty)
              storeAck = Some(cycle)
            }
            pending = None
          }
          if (dut.io.dataWrite.peekBoolean()) {
            val write = LineWrite(cycle, dut.io.dataWriteSet.peekInt().toInt,
              dut.io.dataWriteWay.peekInt().toInt, dut.io.dataWriteLine.peekInt())
            if (held && accepted.nonEmpty) {
              assert(applied.isEmpty, s"$id: more than one mutation write")
              assert(write.set == 0 && write.way == 0 && write.data == corruptedValue,
                s"$id: incorrect physical mutation write")
              applied = Some(cycle)
            }
            writes += write
          }
          if (dut.io.hit.peekBoolean()) cacheEvents += ((cycle, "hit", dut.io.lookupWay.peekInt().toInt))
          if (dut.io.miss.peekBoolean()) cacheEvents += ((cycle, "miss", dut.io.lookupWay.peekInt().toInt))
          dut.io.writeback.expect(false.B)
          if (dut.io.memoryAck.peekBoolean()) {
            memory += MemoryEvent(cycle, dut.io.memoryAddress.peekInt().toLong,
              dut.io.memoryWrite.peekBoolean(), dut.io.memoryData.peekInt())
          }
          requested.filter(_ => accepted.isEmpty).foreach(t =>
            assert(cycle - t < acceptanceBound, s"$id: injection acceptance exceeded $acceptanceBound cycles"))
          accepted.filter(_ => applied.isEmpty).foreach(t =>
            assert(cycle - t < applicationBound, s"$id: mutation exceeded $applicationBound cycles"))
          accepted.filter(_ => completion.isEmpty).foreach(t =>
            assert(cycle - t < completionBound, s"$id: completion exceeded $completionBound cycles"))
          dut.clock.step()
        }

        assert(dut.io.stop.peekBoolean(), s"$id: no ecall before $maxCycles cycles")
        assert(pending.isEmpty && trigger.nonEmpty && storeAck.nonEmpty)
        assert(requests.map(a => (a.address, a.write, a.data, a.mask)).toVector ==
          Vector((0L, true, storedValue, 15), (0L, false, BigInt(0), 0), (4L, false, BigInt(0), 0)))
        assert(responses.size == 3 && cacheEvents.map(_._2).toVector == Vector("miss", "hit", "hit"))
        assert(cacheEvents.forall(_._3 == 0), s"$id: target line changed way")
        assert(memory.map(m => (m.address, m.write, m.data)).toVector ==
          Vector(0L, 4L, 8L, 12L).map(addr => (addr, false, BigInt(0))))
        val expected = if (inject) corruptedValue else storedValue
        val outputs = Map("x1" -> dut.io.registers(1).peekInt(), "x3" -> dut.io.registers(3).peekInt(),
          "x4" -> dut.io.registers(4).peekInt(), "x10" -> dut.io.registers(10).peekInt())
        assert(outputs == Map("x1" -> storedValue, "x3" -> expected, "x4" -> BigInt(0), "x10" -> expected))
        assert(responses.map(_.data).toVector == Vector(BigInt(0), expected, BigInt(0)))
        if (inject) {
          assert(acceptedCount == 1 && completionCount == 1 && writes.size == 2)
          assert(applied.get == accepted.get + 2)
          assert(completion.get > applied.get && storeAck.get > completion.get)
          assert(completion.get - completionObserved.get == completionStall)
        } else {
          assert(acceptedCount == 0 && completionCount == 0 && writes.size == 1)
          assert(requested.isEmpty && accepted.isEmpty && applied.isEmpty && completion.isEmpty)
        }
        result = Some(Run(id, mode, cfg, latency, trigger.get, storeAck.get, requested, accepted,
          applied, completionObserved, completion, dut.io.cycle.peekInt().toLong, outputs,
          requests.toVector, responses.toVector, writes.toVector, memory.toVector, cacheEvents.toVector))
      }
    result.get
  }

  private def quote(value: String): String = "\"" + value.replace("\\", "\\\\")
    .replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""
  private def json(value: Any): String = value match {
    case null => "null"
    case text: String => quote(text)
    case flag: Boolean => flag.toString
    case number: Int => number.toString
    case number: Long => number.toString
    case number: BigInt => quote("0x" + number.toString(16))
    case option: Option[_] => option.map(json).getOrElse("null")
    case fields: Map[_, _] => fields.toSeq.sortBy(_._1.toString)
      .map { case (key, entry) => quote(key.toString) + ":" + json(entry) }.mkString("{", ",", "}")
    case entries: Iterable[_] => entries.map(json).mkString("[", ",", "]")
    case other => throw new IllegalArgumentException(s"unsupported evidence value: $other")
  }

  private def writeEvidence(runs: Seq[Run]): Unit = {
    Files.createDirectories(outputDir)
    val revision = Process(Seq("git", "rev-parse", "HEAD")).!!.trim
    val dirty = Process(Seq("git", "status", "--porcelain")).!!.nonEmpty
    val build = Files.readString(Paths.get("build.sbt"))
    val chisel = "val chiselVersion = \"([^\"]+)\"".r.findFirstMatchIn(build).get.group(1)
    val chiseltest = "\"chiseltest\" % \"([^\"]+)\"".r.findFirstMatchIn(build).get.group(1)
    val sbt = Files.readString(Paths.get("project/build.properties")).trim.stripPrefix("sbt.version=")
    val controls = runs.filter(r => Set("disabled", "enabled_unused", "equal_pause")(r.mode)).map(_.id)
    val records = runs.map { r =>
      val manifest = FaultManifest.json(r.cfg)
      val manifestId = "\"manifestId\": \"([^\"]+)\"".r.findFirstMatchIn(manifest).get.group(1)
      FaultManifest.write(r.cfg, outputDir.resolve(s"${r.id}.manifest.json"))
      val faulted = r.applied.nonEmpty
      val matches = r.outputs == goldenOutputs
      val record: Map[String, Any] = Map(
        "schema" -> "stage3-program-experiment", "schemaVersion" -> 1, "runId" -> r.id, "mode" -> r.mode,
        "revision" -> revision, "dirtyWorktree" -> dirty, "replayCommand" -> replayCommand,
        "environment" -> Map("java" -> sys.props("java.version"), "scala" -> scala.util.Properties.versionNumberString,
          "sbt" -> sbt, "chisel" -> chisel, "chiseltest" -> chiseltest,
          "os" -> sys.props("os.name"), "arch" -> sys.props("os.arch")),
        "cache" -> r.cfg.productElementNames.zip(r.cfg.productIterator).map { case (name, value) =>
          name -> (value match {
            case number: BigInt => number.toString
            case policy: WritePolicy => policy.toString
            case policy: ReplacementPolicy => policy.toString
            case other => other
          })
        }.toMap,
        "targetManifestId" -> manifestId, "faultModel" -> FaultManifest.faultModel,
        "memory" -> Map("bytes" -> 64, "addedBeatLatency" -> r.latency, "initialization" -> "all 16 words zero in fresh elaboration"),
        "workload" -> Map("id" -> "store-reload-neighbor-v1", "normalTermination" -> "ecall",
          "inputs" -> Map("storeValue" -> storedValue, "targetAddress" -> 0, "neighborAddress" -> 4),
          "expectedOutputs" -> goldenOutputs),
        "trigger" -> Map("mode" -> "event", "event" -> "cache_completed_store_address_0", "occurrence" -> 1,
          "observedCycle" -> r.trigger, "cpuStoreAckCycle" -> r.storeAck, "pauseCycles" -> r.pauseCycles),
        "target" -> Map("structure" -> 0, "set" -> 0, "way" -> 0, "bit" -> targetBit,
          "placementEvidence" -> "single cold store; observed write port set/way and lookup way; valid/dirty observed while held"),
        "injection" -> Map("status" -> (if (faulted) "applied" else "not_applied"),
          "reason" -> (if (faulted) "applied" else "control_no_command"), "requestedCycle" -> r.requested,
          "acceptedCycle" -> r.accepted, "appliedCycle" -> r.applied,
          "firstCompletionObservedCycle" -> r.completionObserved, "completionCycle" -> r.completion),
        "execution" -> Map("status" -> "completed", "terminationCycle" -> r.termination, "outputs" -> r.outputs),
        "outputComparison" -> (if (matches) "matches" else "mismatches"),
        "detection" -> Map("observed" -> false, "detector" -> None, "firstCycle" -> None),
        "classification" -> (if (!faulted) None else Some(if (matches) "correct_execution" else "incorrect_result")),
        "controlRunIds" -> controls.filterNot(_ == r.id),
        "limits" -> Map("marker" -> markerBound, "acceptance" -> acceptanceBound, "application" -> applicationBound,
          "completion" -> completionBound, "execution" -> maxCycles),
        "cpuRequests" -> r.requests.map(a => Map("cycle" -> a.cycle, "address" -> a.address,
          "write" -> a.write, "data" -> a.data, "mask" -> a.mask)),
        "cpuResponses" -> r.responses.map(a => Map("cycle" -> a.cycle, "address" -> a.address,
          "write" -> a.write, "data" -> a.data)),
        "dataWrites" -> r.writes.map(w => Map("cycle" -> w.cycle, "set" -> w.set, "way" -> w.way, "line" -> w.data)),
        "memoryEvents" -> r.memory.map(m => Map("cycle" -> m.cycle, "address" -> m.address,
          "write" -> m.write, "data" -> m.data)),
        "cacheEvents" -> r.cacheEvents.map { case (cycle, event, way) => Map("cycle" -> cycle, "event" -> event, "way" -> way) }
      )
      println(s"[stage3] ${r.id}: x10=0x${r.outputs("x10").toString(16)}, marker=${r.trigger}, " +
        s"accepted=${r.accepted}, applied=${r.applied}, completion=${r.completion}, pause=${r.pauseCycles}, stop=${r.termination}")
      json(record)
    }
    Files.write(outputDir.resolve(s"latency-${runs.head.latency}.jsonl"), (records.mkString("\n") + "\n").getBytes(UTF_8))
  }

  for (latency <- Seq(0, 3)) {
    it should s"isolate and replay one stored data-bit fault with latency $latency" in {
      val disabled = run(latency, "disabled")
      val unused = run(latency, "enabled_unused")
      val fault = run(latency, "fault")
      val pause = run(latency, "equal_pause", Some(fault.pauseCycles))
      val replay = run(latency, "fault_replay")
      assert(disabled.requests == unused.requests && disabled.responses == unused.responses &&
        disabled.writes == unused.writes && disabled.memory == unused.memory &&
        disabled.cacheEvents == unused.cacheEvents && disabled.termination == unused.termination)
      assert(disabled.pauseCycles == 0 && unused.pauseCycles == 0)
      assert(pause.requests == fault.requests && pause.cacheEvents == fault.cacheEvents &&
        pause.responses.map(_.cycle) == fault.responses.map(_.cycle) && pause.termination == fault.termination)
      assert(pause.pauseCycles == fault.pauseCycles && pause.termination - unused.termination == fault.pauseCycles)
      assert(disabled.memory == fault.memory && disabled.memory == pause.memory)
      assert(fault.copy(id = replay.id, mode = replay.mode) == replay, "fresh-system fault replay must be identical")
      writeEvidence(Seq(disabled, unused, pause, fault, replay))
    }
  }
}
