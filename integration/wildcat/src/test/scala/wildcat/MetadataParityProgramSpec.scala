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

class MetadataParityProgramSpec extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "Wildcat metadata parity"
  private val base = CacheConfig(capacityBytes = 64, numWays = 2, enableFaultInjection = true)
  private val golden = Map("x1" -> BigInt(0x123), "x3" -> BigInt(0x123), "x4" -> BigInt(0), "x10" -> BigInt(0x123))
  private val sentinels = Map("x1" -> BigInt(0x123), "x3" -> BigInt(0x55), "x4" -> BigInt(0x66), "x10" -> BigInt(0x77))
  private val outputDir = Paths.get("target/fault-injection/metadata-parity")
  private case class Run(id: String, cfg: CacheConfig, target: Int, latency: Int,
      injected: Boolean, marker: Long, storeAck: Long, accepted: Option[Long],
      applied: Option[Long], completion: Option[Long], termination: Long,
      detected: Boolean, outputs: Map[String, BigInt], requests: Vector[(Long, Long, Boolean)],
      responses: Vector[(Long, Long, Boolean, BigInt)]) {
    def pause: Long = storeAck - marker
    def classification: String = if (detected) "detected_error"
      else if (outputs == golden) "correct_execution" else "incorrect_result"
  }

  private def run(target: Int, latency: Int, mode: String, metadata: Boolean,
      data: Boolean, inject: Boolean, equalPause: Option[Long] = None): Run = {
    val cfg = base.copy(enableDataParity = data, enableMetadataParity = metadata)
    val id = s"latency-$latency-target-$target-$mode"
    var result: Option[Run] = None
    test(new FaultProgramTop(cfg, latency, initializeSentinels = true))
      .withAnnotations(Seq(TargetDirAnnotation(s"test_run_dir/metadata-$id"))) { dut =>
        dut.clock.setTimeout(0)
        dut.io.holdStoreCompletion.poke((inject || equalPause.nonEmpty).B)
        dut.io.releaseStore.poke(false.B)
        val fault = dut.io.fault.get
        fault.cmd.valid.poke(false.B)
        fault.cmd.bits.structure.poke(target.U)
        fault.cmd.bits.set.poke(0.U)
        fault.cmd.bits.way.poke(0.U)
        fault.cmd.bits.bit.poke(0.U)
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

        while (!dut.io.stop.peekBoolean() && !error && dut.io.cycle.peekInt() < 1000) {
          val cycle = dut.io.cycle.peekInt().toLong
          if (dut.io.marker.peekBoolean()) {
            assert(marker.isEmpty && outputs == sentinels)
            assert(requests.map(r => (r._2, r._3)).toVector == Vector((0L, true)))
            marker = Some(cycle)
          }
          assert(marker.nonEmpty || cycle < 200, s"$id: no completed-store marker")
          val held = dut.io.windowHeld.peekBoolean()
          dut.io.releaseStore.poke((held && (if (inject) completion.nonEmpty
            else equalPause.exists(delay => marker.exists(t => cycle == t + delay)))).B)
          if (held) {
            dut.io.quiescent.expect(true.B)
            dut.io.requestValid.expect(false.B)
          }
          val offer = inject && held && accepted.isEmpty
          fault.cmd.valid.poke(offer.B)
          if (offer && fault.cmd.ready.peekBoolean()) {
            accepted = Some(cycle)
            acceptedCount += 1
          }
          // RAM writes are observed before their edge. State changes are observed
          // after their edge, so their mutation edge is the current counter minus one.
          if (held && accepted.nonEmpty && applied.isEmpty) {
            if (target == FaultStructure.tagCode && dut.io.tagWrite.peekBoolean()) {
              dut.io.tagWriteSet.expect(0.U)
              dut.io.tagWriteWay.expect(0.U)
              dut.io.tagWriteTag.expect(1.U)
              applied = Some(cycle)
            } else if ((target == FaultStructure.validCode && !dut.io.targetValid.peekBoolean()) ||
                       (target == FaultStructure.dirtyCode && !dut.io.targetDirty.peekBoolean())) {
              applied = Some(cycle - 1)
            }
          }
          if (fault.resp.valid.peekBoolean()) {
            assert(applied.nonEmpty, "completion preceded the independently observed mutation")
            fault.resp.bits.status.expect(FaultStatus.applied)
            if (firstCompletion.isEmpty) firstCompletion = Some(cycle)
          }
          val consume = fault.resp.valid.peekBoolean() && firstCompletion.exists(cycle - _ >= 3)
          fault.resp.ready.poke(consume.B)
          if (consume) { completion = Some(cycle); completionCount += 1 }
          if (dut.io.requestValid.peekBoolean()) {
            assert(pending.isEmpty)
            val address = dut.io.request.addr.peekInt().toLong
            val write = dut.io.request.isWrite.peekBoolean()
            requests += ((cycle, address, write))
            pending = Some((address, write))
          }
          if (dut.io.cpuAck.peekBoolean()) {
            val (address, write) = pending.getOrElse(fail(s"$id: unexpected CPU acknowledgment"))
            responses += ((cycle, address, write, dut.io.cpuReadData.peekInt()))
            if (write) storeAck = Some(cycle)
            pending = None
          }
          dut.io.memoryWrite.expect(false.B)
          accepted.filter(_ => completion.isEmpty).foreach(t => assert(cycle - t < 40))
          dut.clock.step()
        }
        val termination = dut.io.cycle.peekInt().toLong
        assert(termination < 1000 && marker.nonEmpty && storeAck.nonEmpty, s"$id: execution bound exceeded")
        val detected = error
        assert(detected == (metadata && inject))
        if (detected) {
          assert(pending.contains((0L, false)))
          assert(requests.map(r => (r._2, r._3)).toVector == Vector((0L, true), (0L, false)))
          assert(responses.map(r => (r._2, r._3, r._4)).toVector == Vector((0L, true, BigInt(0))))
          val report = dut.io.parityError.get
          for (_ <- 0 until 16) {
            report.valid.expect(true.B)
            report.bits.structure.expect(target.U)
            report.bits.requestAddr.expect(0.U)
            report.bits.set.expect(0.U)
            report.bits.way.expect(0.U)
            report.bits.lineAddrValid.expect(false.B)
            report.bits.lineAddr.expect(0.U)
            report.bits.context.expect(ParityErrorContext.metadataLookup)
            dut.io.cpuAck.expect(false.B)
            dut.io.requestValid.expect(false.B)
            dut.io.memoryWrite.expect(false.B)
            dut.io.memoryAck.expect(false.B)
            dut.io.dataWrite.expect(false.B)
            dut.io.tagWrite.expect(false.B)
            dut.io.stop.expect(false.B)
            fault.cmd.ready.expect(false.B)
            assert(outputs == sentinels)
            dut.clock.step()
          }
        } else {
          dut.io.stop.expect(true.B)
          assert(pending.isEmpty && responses.size == 3)
          // Dirty corruption is latent in this short program: standalone tests
          // separately force eviction and verify that metadata parity blocks it.
          val losesLine = inject && target != FaultStructure.dirtyCode
          val expected = if (losesLine) golden.updated("x3", BigInt(0)).updated("x10", BigInt(0)) else golden
          assert(outputs == expected)
        }
        if (inject) {
          assert(acceptedCount == 1 && completionCount == 1)
          assert(applied.get == accepted.get + 2 && completion.get > applied.get && storeAck.get > completion.get)
        } else assert(acceptedCount == 0 && completionCount == 0 && applied.isEmpty)
        result = Some(Run(id, cfg, target, latency, inject, marker.get, storeAck.get,
          accepted, applied, completion, termination, detected, outputs, requests.toVector, responses.toVector))
      }
    result.get
  }

  private def json(value: Any): String = value match {
    case null => "null"
    case s: String => "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"")
      .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""
    case n: BigInt => json("0x" + n.toString(16))
    case b: Boolean => b.toString
    case n: Int => n.toString
    case n: Long => n.toString
    case option: Option[_] => option.map(json).getOrElse("null")
    case m: Map[_, _] => m.toSeq.sortBy(_._1.toString)
      .map { case (k, v) => json(k.toString) + ":" + json(v) }.mkString("{", ",", "}")
    case xs: Iterable[_] => xs.map(json).mkString("[", ",", "]")
    case x => throw new IllegalArgumentException(s"unsupported evidence value $x")
  }

  private def evidence(runs: Seq[Run]): Unit = {
    Files.createDirectories(outputDir)
    val revision = Process(Seq("git", "rev-parse", "HEAD")).!!.trim
    val dirty = Process(Seq("git", "status", "--porcelain")).!!.nonEmpty
    val build = Files.readString(Paths.get("build.sbt"))
    val chisel = "val chiselVersion = \"([^\"]+)\"".r.findFirstMatchIn(build).get.group(1)
    val chiseltest = "\"chiseltest\" % \"([^\"]+)\"".r.findFirstMatchIn(build).get.group(1)
    val records = runs.map { r =>
      val manifest = FaultManifest.json(r.cfg)
      val manifestId = "\"manifestId\": \"([^\"]+)\"".r.findFirstMatchIn(manifest).get.group(1)
      FaultManifest.write(r.cfg, outputDir.resolve(s"${r.id}.manifest.json"))
      json(Map[String, Any]("schema" -> "metadata-parity-program-experiment", "schemaVersion" -> 1,
        "runId" -> r.id, "revision" -> revision, "dirtyWorktree" -> dirty,
        "replayCommand" -> "sbt -batch \"testOnly wildcat.MetadataParityProgramSpec\"",
        "environment" -> Map("java" -> sys.props("java.version"), "scala" -> scala.util.Properties.versionNumberString,
          "chisel" -> chisel, "chiseltest" -> chiseltest, "simulator" -> "treadle2"),
        "targetManifestId" -> manifestId, "faultModel" -> FaultManifest.faultModel,
        "enableDataParity" -> r.cfg.enableDataParity, "enableMetadataParity" -> r.cfg.enableMetadataParity,
        "workload" -> Map("id" -> "parity-store-reload-sentinels-v1", "expectedOutputs" -> golden,
          "expectedOutputsAtDetection" -> sentinels),
        "memory" -> Map("bytes" -> 64, "addedBeatLatency" -> r.latency, "initialization" -> "all 16 words zero"),
        "target" -> Map("structure" -> r.target, "set" -> 0, "way" -> 0, "bit" -> 0),
        "trigger" -> Map("event" -> "cache_completed_store_address_0", "observedCycle" -> r.marker,
          "cpuStoreAckCycle" -> r.storeAck, "pauseCycles" -> r.pause),
        "injection" -> Map("status" -> (if (r.injected) "applied" else "not_applied"),
          "acceptedCycle" -> r.accepted, "appliedCycle" -> r.applied, "completionCycle" -> r.completion),
        "execution" -> Map("status" -> (if (r.detected) "detected_stop" else "completed"),
          "terminationCycle" -> r.termination, "maxCycles" -> 1000, "outputs" -> r.outputs),
        "detection" -> Map("observed" -> r.detected, "firstCycle" -> (if (r.detected) Some(r.termination) else None),
          "structure" -> (if (r.detected) Some(r.target) else None),
          "context" -> (if (r.detected) Some("metadata_lookup") else None),
          "lineAddrValid" -> (if (r.detected) Some(false) else None),
          "lineAddr" -> None, "set" -> (if (r.detected) Some(0) else None), "way" -> (if (r.detected) Some(0) else None)),
        "classification" -> r.classification,
        "outputComparison" -> (if (r.detected) "not_completed" else if (r.outputs == golden) "matches" else "mismatches"),
        "controlRunIds" -> runs.filter(x => !x.injected && x.id != r.id).map(_.id),
        "cpuRequests" -> r.requests.map { case (c, a, w) => Map("cycle" -> c, "address" -> a, "write" -> w) },
        "cpuResponses" -> r.responses.map { case (c, a, w, d) => Map("cycle" -> c, "address" -> a, "write" -> w, "data" -> d) }))
    }
    Files.write(outputDir.resolve(s"latency-${runs.head.latency}-target-${runs.head.target}.jsonl"),
      (records.mkString("\n") + "\n").getBytes(UTF_8))
  }

  for (latency <- Seq(0, 3); target <- Seq(1, 2, 3)) {
    it should s"isolate and replay target $target with memory latency $latency" in {
      val control = run(target, latency, "control", metadata = false, data = false, inject = false)
      val protectedControl = run(target, latency, "protected-control", metadata = true, data = true, inject = false)
      val bad = run(target, latency, "unprotected-fault", metadata = false, data = false, inject = true)
      val dataOnly = run(target, latency, "data-only-fault", metadata = false, data = true, inject = true)
      val pause = run(target, latency, "equal-pause", metadata = true, data = true, inject = false, equalPause = Some(bad.pause))
      val metadataOnly = run(target, latency, "metadata-only-fault", metadata = true, data = false, inject = true)
      val combined = run(target, latency, "combined-fault", metadata = true, data = true, inject = true)
      val replay = run(target, latency, "combined-replay", metadata = true, data = true, inject = true)
      assert(control.termination == protectedControl.termination)
      assert(bad.outputs == dataOnly.outputs && bad.termination == dataOnly.termination)
      for (r <- Seq(metadataOnly, combined)) {
        assert((r.marker, r.accepted, r.applied, r.completion, r.storeAck) ==
          (bad.marker, bad.accepted, bad.applied, bad.completion, bad.storeAck))
      }
      assert(pause.pause == bad.pause)
      assert(combined.copy(id = replay.id) == replay)
      evidence(Seq(control, protectedControl, bad, dataOnly, pause, metadataOnly, combined, replay))
    }
  }
}
