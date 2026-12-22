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

/** Paired program executions: one proven upset, different protection choices. */
class ParityProgramSpec extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Wildcat fail-stop data parity"
  private val base = CacheConfig(capacityBytes = 64, numWays = 2, enableFaultInjection = true)
  private val golden = Map("x1" -> BigInt(0x123), "x3" -> BigInt(0x123),
    "x4" -> BigInt(0), "x10" -> BigInt(0x123))
  private val sentinels = Map("x1" -> BigInt(0x123), "x3" -> BigInt(0x55),
    "x4" -> BigInt(0x66), "x10" -> BigInt(0x77))
  private val maxCycles = 1000L
  private val outputDir = Paths.get("target/fault-injection/parity")
  private case class Run(id: String, cfg: CacheConfig, latency: Int, injected: Boolean,
      marker: Long, storeAck: Long, accepted: Option[Long], applied: Option[Long],
      completion: Option[Long], termination: Long, detected: Boolean,
      outputs: Map[String, BigInt], requests: Vector[(Long, Long, Boolean)],
      responses: Vector[(Long, Long, Boolean, BigInt)]) {
    def pause: Long = storeAck - marker
    def classification: String = if (detected) "detected_error"
      else if (outputs == golden) "correct_execution" else "incorrect_result"
  }

  private def run(latency: Int, mode: String, parity: Boolean, inject: Boolean,
      equalPause: Option[Long] = None): Run = {
    val cfg = base.copy(enableDataParity = parity)
    val id = s"latency-$latency-$mode"
    var result: Option[Run] = None
    test(new FaultProgramTop(cfg, latency, initializeSentinels = true))
      .withAnnotations(Seq(TargetDirAnnotation(s"test_run_dir/parity-$id"))) { dut =>
        dut.clock.setTimeout(0)
        dut.io.holdStoreCompletion.poke((inject || equalPause.nonEmpty).B)
        dut.io.releaseStore.poke(false.B)
        val fault = dut.io.fault.get
        fault.cmd.valid.poke(false.B)
        fault.cmd.bits.structure.poke(FaultStructure.data)
        fault.cmd.bits.set.poke(0.U)
        fault.cmd.bits.way.poke(0.U)
        fault.cmd.bits.bit.poke(3.U)
        fault.resp.ready.poke(false.B)
        dut.reset.poke(true.B)
        dut.clock.step(2)
        dut.reset.poke(false.B)

        val requests = ArrayBuffer[(Long, Long, Boolean)]()
        val responses = ArrayBuffer[(Long, Long, Boolean, BigInt)]()
        var pending: Option[(Long, Boolean)] = None
        var marker: Option[Long] = None
        var storeAck: Option[Long] = None
        var accepted: Option[Long] = None
        var applied: Option[Long] = None
        var firstCompletion: Option[Long] = None
        var completion: Option[Long] = None
        var acceptedCount = 0
        var completionCount = 0
        def error: Boolean = dut.io.parityError.exists(_.valid.peekBoolean())
        def outputs: Map[String, BigInt] = Map("x1" -> dut.io.registers(1).peekInt(),
          "x3" -> dut.io.registers(3).peekInt(), "x4" -> dut.io.registers(4).peekInt(),
          "x10" -> dut.io.registers(10).peekInt())

        while (!dut.io.stop.peekBoolean() && !error && dut.io.cycle.peekInt() < maxCycles) {
          val cycle = dut.io.cycle.peekInt().toLong
          if (dut.io.marker.peekBoolean()) {
            assert(marker.isEmpty && requests.map(r => (r._2, r._3)).toVector == Vector((0L, true)))
            marker = Some(cycle)
            assert(outputs == sentinels, "destinations must have known values before injection")
          }
          assert(marker.nonEmpty || cycle < 200, s"$id: completed-store marker timed out")
          val held = dut.io.windowHeld.peekBoolean()
          val release = held && (if (inject) completion.nonEmpty
            else equalPause.exists(delay => marker.exists(t => cycle == t + delay)))
          dut.io.releaseStore.poke(release.B)
          if (held) {
            dut.io.quiescent.expect(true.B)
            dut.io.requestValid.expect(false.B)
            dut.io.targetValid.expect(true.B)
            dut.io.targetDirty.expect(true.B)
          }

          val offer = inject && held && accepted.isEmpty
          fault.cmd.valid.poke(offer.B)
          if (offer && fault.cmd.ready.peekBoolean()) {
            accepted = Some(cycle)
            acceptedCount += 1
          }
          if (fault.resp.valid.peekBoolean()) {
            fault.resp.bits.status.expect(FaultStatus.applied)
            assert(applied.nonEmpty, "completion must follow an observed physical payload mutation")
            if (firstCompletion.isEmpty) firstCompletion = Some(cycle)
          }
          val consume = fault.resp.valid.peekBoolean() && firstCompletion.exists(cycle - _ >= 3)
          fault.resp.ready.poke(consume.B)
          if (consume) {
            completion = Some(cycle)
            completionCount += 1
          }
          if (dut.io.dataWrite.peekBoolean() && held && accepted.nonEmpty) {
            assert(applied.isEmpty)
            dut.io.dataWriteSet.expect(0.U)
            dut.io.dataWriteWay.expect(0.U)
            dut.io.dataWriteLine.expect(0x12b.U)
            applied = Some(cycle)
          }
          if (dut.io.requestValid.peekBoolean()) {
            assert(pending.isEmpty)
            val address = dut.io.request.addr.peekInt().toLong
            val write = dut.io.request.isWrite.peekBoolean()
            requests += ((cycle, address, write))
            pending = Some((address, write))
          }
          if (dut.io.cpuAck.peekBoolean()) {
            val (address, write) = pending.getOrElse(fail(s"$id: acknowledgment without a request"))
            responses += ((cycle, address, write, dut.io.cpuReadData.peekInt()))
            if (write) storeAck = Some(cycle)
            pending = None
          }
          dut.io.writeback.expect(false.B)
          dut.io.memoryWrite.expect(false.B)
          accepted.filter(_ => completion.isEmpty).foreach(t =>
            assert(cycle - t < 40, s"$id: injection completion timed out"))
          dut.clock.step()
        }

        val termination = dut.io.cycle.peekInt().toLong
        assert(termination < maxCycles, s"$id: execution timed out without a detector report")
        assert(marker.nonEmpty && storeAck.nonEmpty)
        val detected = error
        if (detected) {
          assert(parity && inject)
          assert(pending.contains((0L, false)))
          assert(requests.map(r => (r._2, r._3)).toVector == Vector((0L, true), (0L, false)))
          assert(responses.map(r => (r._2, r._3, r._4)).toVector == Vector((0L, true, BigInt(0))))
          val report = dut.io.parityError.get
          for (_ <- 0 until 16) {
            report.valid.expect(true.B)
            report.bits.requestAddr.expect(0.U)
            report.bits.lineAddr.expect(0.U)
            report.bits.lineAddrValid.expect(true.B)
            report.bits.structure.expect(FaultStructure.data)
            report.bits.set.expect(0.U)
            report.bits.way.expect(0.U)
            report.bits.word.expect(0.U)
            report.bits.context.expect(ParityErrorContext.load)
            dut.io.cpuAck.expect(false.B)
            dut.io.requestValid.expect(false.B)
            dut.io.stop.expect(false.B)
            dut.io.memoryWrite.expect(false.B)
            dut.io.memoryAck.expect(false.B)
            dut.io.dataWrite.expect(false.B)
            fault.cmd.ready.expect(false.B)
            assert(outputs == sentinels, "the corrupted load or a later instruction committed")
            dut.clock.step()
          }
        } else {
          dut.io.stop.expect(true.B)
          assert(pending.isEmpty)
          val expected = if (inject) golden.updated("x3", BigInt(0x12b)).updated("x10", BigInt(0x12b)) else golden
          assert(outputs == expected)
          assert(requests.map(r => (r._2, r._3)).toVector ==
            Vector((0L, true), (0L, false), (4L, false)))
          assert(responses.size == 3)
        }
        assert(detected == (parity && inject))
        if (inject) {
          assert(acceptedCount == 1 && completionCount == 1)
          assert(applied.get == accepted.get + 2)
          assert(completion.get > applied.get && storeAck.get > completion.get)
        } else assert(acceptedCount == 0 && completionCount == 0 && applied.isEmpty)
        result = Some(Run(id, cfg, latency, inject, marker.get, storeAck.get, accepted, applied,
          completion, termination, detected, outputs, requests.toVector, responses.toVector))
      }
    result.get
  }

  private def json(value: Any): String = value match {
    case null => "null"
    case text: String => "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"")
      .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""
    case number: BigInt => json("0x" + number.toString(16))
    case flag: Boolean => flag.toString
    case number: Int => number.toString
    case number: Long => number.toString
    case entry: Option[_] => entry.map(json).getOrElse("null")
    case fields: Map[_, _] => fields.toSeq.sortBy(_._1.toString)
      .map { case (key, entry) => json(key.toString) + ":" + json(entry) }.mkString("{", ",", "}")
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
    val records = runs.map { r =>
      val manifest = FaultManifest.json(r.cfg)
      val manifestId = "\"manifestId\": \"([^\"]+)\"".r.findFirstMatchIn(manifest).get.group(1)
      FaultManifest.write(r.cfg, outputDir.resolve(s"${r.id}.manifest.json"))
      json(Map[String, Any](
        "schema" -> "parity-program-experiment", "schemaVersion" -> 1, "runId" -> r.id,
        "revision" -> revision, "dirtyWorktree" -> dirty,
        "replayCommand" -> "sbt -batch \"testOnly wildcat.ParityProgramSpec\"",
        "environment" -> Map("java" -> sys.props("java.version"), "scala" -> scala.util.Properties.versionNumberString,
          "sbt" -> sbt, "chisel" -> chisel, "chiseltest" -> chiseltest, "simulator" -> "treadle2",
          "os" -> sys.props("os.name"), "arch" -> sys.props("os.arch")),
        "targetManifestId" -> manifestId, "faultModel" -> FaultManifest.faultModel,
        "enableDataParity" -> r.cfg.enableDataParity,
        "enableMetadataParity" -> r.cfg.enableMetadataParity,
        "memory" -> Map("bytes" -> 64, "addedBeatLatency" -> r.latency,
          "initialization" -> "all 16 words zero in fresh elaboration"),
        "workload" -> Map("id" -> "parity-store-reload-sentinels-v1", "normalTermination" -> "ecall",
          "expectedOutputs" -> golden, "expectedOutputsAtDetection" -> sentinels),
        "trigger" -> Map("event" -> "cache_completed_store_address_0", "observedCycle" -> r.marker,
          "cpuStoreAckCycle" -> r.storeAck, "pauseCycles" -> r.pause),
        "target" -> Map("structure" -> 0, "set" -> 0, "way" -> 0, "bit" -> 3),
        "injection" -> Map("status" -> (if (r.injected) "applied" else "not_applied"),
          "acceptedCycle" -> r.accepted, "appliedCycle" -> r.applied, "completionCycle" -> r.completion),
        "execution" -> Map("status" -> (if (r.detected) "detected_stop" else "completed"),
          "terminationCycle" -> r.termination, "maxCycles" -> maxCycles, "outputs" -> r.outputs),
        "detection" -> Map("observed" -> r.detected,
          "firstCycle" -> (if (r.detected) Some(r.termination) else None),
          "detector" -> (if (r.detected) Some("word_data_parity") else None),
          "context" -> (if (r.detected) Some(Map("requestAddr" -> 0, "lineAddr" -> 0,
            "way" -> 0, "word" -> 0, "operation" -> "load", "structure" -> 0,
            "set" -> 0, "lineAddrValid" -> true)) else None)),
        "outputComparison" -> (if (r.detected) "not_completed" else if (r.outputs == golden) "matches" else "mismatches"),
        "classification" -> r.classification,
        "controlRunIds" -> runs.filter(x => !x.injected && x.id != r.id).map(_.id),
        "cpuRequests" -> r.requests.map { case (cycle, addr, write) =>
          Map("cycle" -> cycle, "address" -> addr, "write" -> write) },
        "cpuResponses" -> r.responses.map { case (cycle, addr, write, data) =>
          Map("cycle" -> cycle, "address" -> addr, "write" -> write, "data" -> data) }
      ))
    }
    Files.write(outputDir.resolve(s"latency-${runs.head.latency}.jsonl"),
      (records.mkString("\n") + "\n").getBytes(UTF_8))
  }

  for (latency <- Seq(0, 3)) {
    it should s"stop before a corrupted load commits with memory latency $latency" in {
      val unprotected = run(latency, "unprotected-control", parity = false, inject = false)
      val protectedControl = run(latency, "protected-control", parity = true, inject = false)
      val bad = run(latency, "unprotected-fault", parity = false, inject = true)
      val pause = run(latency, "protected-equal-pause", parity = true, inject = false, equalPause = Some(bad.pause))
      val detected = run(latency, "protected-fault", parity = true, inject = true)
      val replay = run(latency, "protected-replay", parity = true, inject = true)
      assert(unprotected.termination == protectedControl.termination)
      assert(pause.pause == bad.pause && detected.pause == bad.pause)
      assert((bad.marker, bad.accepted, bad.applied, bad.completion, bad.storeAck) ==
        (detected.marker, detected.accepted, detected.applied, detected.completion, detected.storeAck))
      assert(detected.copy(id = replay.id) == replay, "fresh-system replay must reproduce all recorded events")
      assert(bad.classification == "incorrect_result" && detected.classification == "detected_error")
      writeEvidence(Seq(unprotected, protectedControl, bad, pause, detected, replay))
    }
  }
}
