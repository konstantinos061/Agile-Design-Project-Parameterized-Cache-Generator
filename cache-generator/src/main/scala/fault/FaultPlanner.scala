package cache.fault

import cache._
import scala.util.Random

/** The storage structures of the cache that we can flip a bit in. */
sealed trait FaultRegion { def name: String }
object FaultRegion {
  case object Data  extends FaultRegion { val name = "data"  }
  case object Tag   extends FaultRegion { val name = "tag"   }
  case object Valid extends FaultRegion { val name = "valid" }
  case object Dirty extends FaultRegion { val name = "dirty" }

  val all: Seq[FaultRegion] = Seq(Data, Tag, Valid, Dirty)

  /** Numeric code used on the hardware hook port (defined once, in model.scala). */
  def code(r: FaultRegion): Int = r match {
    case Data  => FaultRegionCode.data
    case Tag   => FaultRegionCode.tag
    case Valid => FaultRegionCode.valid
    case Dirty => FaultRegionCode.dirty
  }

  def parse(s: String): FaultRegion = all.find(_.name == s.trim.toLowerCase).getOrElse(
    throw new IllegalArgumentException(s"unknown fault region '$s'; use data, tag, valid or dirty"))
}

/** One planned bit flip: at `cycle`, flip bit `bit` of `region` in (`set`, `way`). */
case class Fault(cycle: Long, region: FaultRegion, set: Int, way: Int, bit: Int) {
  def csv: String = s"$cycle:${region.name}:$set:$way:$bit"
}

/** How many bits each region holds for a given cache configuration (the "parameter count"). */
case class BitBudget(cfg: CacheConfig) {
  private val isWriteBack = cfg.writePolicy == WriteBack

  /** Width of one entry, i.e. bits per (set, way). */
  def width(r: FaultRegion): Int = r match {
    case FaultRegion.Data  => cfg.lineBits
    case FaultRegion.Tag   => cfg.tagBits
    case FaultRegion.Valid => 1
    case FaultRegion.Dirty => 1
  }

  /** Regions that exist in this configuration (write-through has no dirty bits). */
  val regions: Seq[FaultRegion] =
    FaultRegion.all.filter(r => r != FaultRegion.Dirty || isWriteBack)

  def bits(r: FaultRegion): Long =
    if (regions.contains(r)) cfg.numSets.toLong * cfg.numWays * width(r) else 0L

  val total: Long = regions.map(bits).sum

  def share(r: FaultRegion): Double = bits(r).toDouble / total

  /** Turn a flat index inside one region into (set, way, bit). */
  def locate(r: FaultRegion, idx: Long): (Int, Int, Int) = {
    val w     = width(r)
    val bit   = (idx % w).toInt
    val entry = idx / w                    // entry = set * numWays + way
    ((entry / cfg.numWays).toInt, (entry % cfg.numWays).toInt, bit)
  }

  def table: String = {
    val rows = regions.map { r =>
      f"  ${r.name}%-6s ${bits(r)}%8d bits  ${100 * share(r)}%6.2f %%"
    }
    (s"Bit budget: ${cfg.numSets} sets x ${cfg.numWays} ways, ${cfg.writePolicy}" +:
      rows :+ f"  total  $total%8d bits").mkString("\n")
  }
}

/** Builds the list of faults for one run. Same seed -> same faults, so every run is reproducible. */
object FaultPlanner {

  /** Random mode: `n` faults, each on a uniformly random storage bit, so every region gets a
    * share equal to its share of the bits. No bit is chosen twice (two flips would cancel).
    * Each fault gets a random cycle in [firstCycle, lastCycle). Result is sorted by cycle.
    */
  def random(cfg: CacheConfig, n: Int, seed: Long, firstCycle: Long, lastCycle: Long): Seq[Fault] = {
    val budget = BitBudget(cfg)
    require(n >= 0 && n <= budget.total, s"n must be between 0 and ${budget.total}")
    require(lastCycle > firstCycle, "lastCycle must be larger than firstCycle")
    val rng = new Random(seed)

    // Cumulative ranges: data = [0, d), tag = [d, d + t), ...
    val ranges = budget.regions.scanLeft(0L)(_ + budget.bits(_)).zip(budget.regions)

    val picked = scala.collection.mutable.LinkedHashSet[Long]()
    while (picked.size < n) picked += nextLong(rng, budget.total)

    picked.toSeq.map { flat =>
      val (start, region) = ranges.filter(_._1 <= flat).last
      val (set, way, bit) = budget.locate(region, flat - start)
      Fault(firstCycle + nextLong(rng, lastCycle - firstCycle), region, set, way, bit)
    }.sortBy(_.cycle)
  }

  /** Targeted mode: the user decides. Faults are spread round-robin over `regions`
    * (e.g. Seq(Tag) or Seq(Valid, Dirty)). Any of set/way/bit/cycle left as None is drawn at
    * random inside the chosen region.
    */
  def targeted(cfg: CacheConfig, n: Int, seed: Long, regions: Seq[FaultRegion],
               firstCycle: Long, lastCycle: Long,
               set: Option[Int] = None, way: Option[Int] = None,
               bit: Option[Int] = None, cycle: Option[Long] = None): Seq[Fault] = {
    val budget = BitBudget(cfg)
    require(regions.nonEmpty, "targeted mode needs at least one region")
    regions.foreach(r => require(budget.regions.contains(r), s"region ${r.name} does not exist in this configuration"))
    set.foreach(s => require(s >= 0 && s < cfg.numSets, s"set must be < ${cfg.numSets}"))
    way.foreach(w => require(w >= 0 && w < cfg.numWays, s"way must be < ${cfg.numWays}"))
    val rng = new Random(seed)

    (0 until n).map { i =>
      val r = regions(i % regions.length)
      bit.foreach(b => require(b >= 0 && b < budget.width(r), s"bit must be < ${budget.width(r)} for ${r.name}"))
      Fault(
        cycle  = cycle.getOrElse(firstCycle + nextLong(rng, lastCycle - firstCycle)),
        region = r,
        set    = set.getOrElse(rng.nextInt(cfg.numSets)),
        way    = way.getOrElse(rng.nextInt(cfg.numWays)),
        bit    = bit.getOrElse(rng.nextInt(budget.width(r))))
    }.sortBy(_.cycle)
  }

  /** Uniform Long in [0, bound). */
  private def nextLong(rng: Random, bound: Long): Long = {
    require(bound > 0)
    (rng.nextLong() & Long.MaxValue) % bound
  }
}
