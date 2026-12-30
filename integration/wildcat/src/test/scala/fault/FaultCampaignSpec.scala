package wildcat.pipeline

import cache._
import cache.fault.{FaultPlanner, FaultRegion}
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec

import java.io.{File, FileWriter, PrintWriter}

/** One point of an experiment: `runs` runs with the same settings and different seeds. */
case class Point(cfg: CacheConfig, app: String, mode: String, region: String, n: Int, runs: Int)

object Campaign {
  val header = "policy,ways,line,data_parity,meta_parity,app,mode,region,n,run,seed,injected," +
    "golden_sig,sig,golden_cycles,cycles,done,detected,outcome,faults"
  private val keyColumns = 10                 // policy .. run identify one run
  val counts: Seq[Int] = Seq(1, 2, 4, 8, 16, 32, 64, 128)

  private def config(policy: WritePolicy, ways: Int, data: Boolean = false, meta: Boolean = false) =
    CacheConfig(writePolicy = policy, numWays = ways, faultInjection = true,
      enableDataParity = data, enableMetadataParity = meta)
  private val plain = for (p <- Seq(WriteBack, WriteThrough); w <- Seq(1, 2, 4)) yield config(p, w)

  /** A: which configuration loses correctness fastest?  Random faults, no parity. */
  def reliability(runs: Int): Seq[Point] =
    for (cfg <- plain; app <- Seq("prefix", "list"); n <- counts) yield Point(cfg, app, "random", "all", n, runs)

  /** B: which region is the weakest spot?  One targeted fault, no parity. */
  def regions(runs: Int): Seq[Point] =
    for (cfg <- plain; r <- FaultRegion.all if r != FaultRegion.Dirty || cfg.isWriteBack)
      yield Point(cfg, "prefix", "targeted", r.name, 1, 2 * runs)

  /** C: what does parity buy?  Its no-parity baseline is already part of A. */
  def parity(runs: Int): Seq[Point] =
    for ((d, m) <- Seq((false, false), (true, false), (false, true), (true, true)); n <- counts)
      yield Point(config(WriteBack, 2, d, m), "prefix", "random", "all", n, runs)

  def key(p: Point, run: Int): String =
    Seq(p.cfg.writePolicy, p.cfg.numWays, p.cfg.lineBytes, p.cfg.enableDataParity,
      p.cfg.enableMetadataParity, p.app, p.mode, p.region, p.n, run).mkString(",")

  /** Same settings, same seed, on every laptop. */
  def seed(base: Long, p: Point, run: Int): Long =
    scala.util.hashing.MurmurHash3.stringHash(s"$base,${p.app},${p.mode},${p.region},${p.n},$run").toLong

  /** True if the last run was cut off in the middle of writing its row. */
  def endsMidRow(csv: File): Boolean = csv.exists && csv.length > 0 && {
    val f = new java.io.RandomAccessFile(csv, "r")
    try { f.seek(f.length - 1); f.read() != '\n' } finally f.close()
  }

  /** Runs that are already in the CSV, so an interrupted campaign can continue. */
  def finished(csv: File): Set[String] = if (!csv.exists) Set.empty else {
    val src = scala.io.Source.fromFile(csv)
    try src.getLines().map(_.split(",")).filter(_.length == header.split(",").length)
      .map(_.take(keyColumns).mkString(",")).toSet
    finally src.close()
  }
}

/** Runs every experiment and writes one CSV row per run. Start it with `make campaign`.
  * Settings (environment): FI_EXP=A,B,C  FI_RUNS=100  FI_POLICY=all|wb|wt  FI_SEED=1  FI_CSV=...
  */
class FaultCampaignSpec extends AnyFlatSpec with ChiselScalatestTester {
  import Campaign._
  behavior of "Fault campaign"

  private val runs = sys.env.getOrElse("FI_RUNS", "3").toInt
  private val baseSeed = sys.env.getOrElse("FI_SEED", "1").toLong
  private val csv = new File(sys.env.getOrElse("FI_CSV", "build/fi/quick.csv"))
  private val experiments = sys.env.getOrElse("FI_EXP", "A,B,C").split(",").map(_.trim).toSet
  private val policy = sys.env.getOrElse("FI_POLICY", "all")

  private val points = (
    (if (experiments("A")) reliability(runs) else Nil) ++
    (if (experiments("B")) regions(runs) else Nil) ++
    (if (experiments("C")) parity(runs) else Nil)
  ).distinct.filter(p => policy == "all" || (policy == "wb") == p.cfg.isWriteBack)

  // The program sits in the ROM, so there is one simulator per (configuration, benchmark).
  for ((cfg, app) <- points.map(p => (p.cfg, p.app)).distinct) {
    val name = s"$app ${cfg.writePolicy} ways=${cfg.numWays} dataParity=${cfg.enableDataParity} " +
      s"metaParity=${cfg.enableMetadataParity}"
    it should s"run $name" in {
      val already = finished(csv)
      val todo = for (p <- points if p.cfg == cfg && p.app == app; r <- 0 until p.runs
        if !already(key(p, r))) yield (p, r)
      if (todo.isEmpty) println(s"[campaign] $name: already complete")
      else test(new FaultSystem(Benchmarks.file(app), cfg)).withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
        dut.clock.setTimeout(0)
        val driver = new FaultDriver(dut)
        val golden = driver.run(Nil, 1000000)
        assert(golden.done && golden.signature == Benchmarks.expected(app), "golden run is wrong, stopping")

        Option(csv.getParentFile).foreach(_.mkdirs())
        val isNew = !csv.exists
        val cutOff = endsMidRow(csv)
        val out = new PrintWriter(new FileWriter(csv, true))
        val start = System.nanoTime()
        try {
          if (isNew) out.println(header)
          if (cutOff) out.println()
          for (((p, r), i) <- todo.zipWithIndex) {
            val s = seed(baseSeed, p, r)
            val plan =
              if (p.mode == "random") FaultPlanner.random(cfg, p.n, s, 0, golden.cycles)
              else FaultPlanner.targeted(cfg, p.n, s, Seq(FaultRegion.parse(p.region)), 0, golden.cycles)
            val rec = driver.run(plan, 3 * golden.cycles)
            out.println(Seq(key(p, r), s, rec.injected.size, golden.signature.toString(16),
              rec.signature.toString(16), golden.cycles, rec.cycles, rec.done, rec.detected,
              SignatureAnalyzer.classify(golden, rec), rec.injected.map(_.csv).mkString(";")).mkString(","))
            out.flush()                       // a crash loses at most the current run
            if ((i + 1) % 100 == 0 || i + 1 == todo.size) {
              val perRun = (System.nanoTime() - start) / 1e6 / (i + 1)
              println(f"[campaign] $name: ${i + 1}/${todo.size} runs, $perRun%.0f ms per run")
            }
          }
        } finally out.close()
      }
    }
  }
}
