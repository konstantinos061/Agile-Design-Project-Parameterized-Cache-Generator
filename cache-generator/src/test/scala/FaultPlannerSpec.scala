package cache.fault

import cache._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** Pure Scala tests: no hardware, runs in a second. */
class FaultPlannerSpec extends AnyFlatSpec with Matchers {
  import FaultRegion._

  val wb2 = CacheConfig(numWays = 2, writePolicy = WriteBack)      // 4 KiB, 16 B lines
  val wt2 = CacheConfig(numWays = 2, writePolicy = WriteThrough)

  behavior of "BitBudget"

  it should "count the bits of each region (4 KiB, 16 B lines, 2-way, write-back)" in {
    val b = BitBudget(wb2)
    println(b.table)
    b.bits(Data)  shouldBe 2 * 128 * 128
    b.bits(Tag)   shouldBe 2 * 128 * 21
    b.bits(Valid) shouldBe 256
    b.bits(Dirty) shouldBe 256
    b.total       shouldBe 38656
  }

  it should "have no dirty bits for write-through" in {
    val b = BitBudget(wt2)
    b.regions should not contain Dirty
    b.bits(Dirty) shouldBe 0
    b.total shouldBe 38400
  }

  behavior of "FaultPlanner.random"

  it should "give the same faults for the same seed and different faults for another seed" in {
    val a = FaultPlanner.random(wb2, 16, seed = 7, firstCycle = 100, lastCycle = 5000)
    val b = FaultPlanner.random(wb2, 16, seed = 7, firstCycle = 100, lastCycle = 5000)
    val c = FaultPlanner.random(wb2, 16, seed = 8, firstCycle = 100, lastCycle = 5000)
    a shouldBe b
    a should not be c
  }

  it should "stay inside the cache, be sorted by cycle and never pick the same bit twice" in {
    val faults = FaultPlanner.random(wb2, 500, seed = 1, firstCycle = 100, lastCycle = 5000)
    faults.map(_.cycle) shouldBe sorted
    faults.map(f => (f.region, f.set, f.way, f.bit)).distinct.size shouldBe 500
    val b = BitBudget(wb2)
    faults.foreach { f =>
      f.cycle should (be >= 100L and be < 5000L)
      f.set   should (be >= 0 and be < wb2.numSets)
      f.way   should (be >= 0 and be < wb2.numWays)
      f.bit   should (be >= 0 and be < b.width(f.region))
    }
  }

  it should "spread faults over the regions in proportion to their bit count" in {
    val faults = FaultPlanner.random(wb2, 5000, seed = 3, firstCycle = 0, lastCycle = 1000)
    val dataShare = faults.count(_.region == Data).toDouble / faults.size
    println(f"data share: $dataShare%.3f (expected ${BitBudget(wb2).share(Data)}%.3f)")
    dataShare shouldBe BitBudget(wb2).share(Data) +- 0.02
  }

  it should "never pick a dirty bit in a write-through cache" in {
    FaultPlanner.random(wt2, 2000, seed = 5, 0, 1000).map(_.region) should not contain Dirty
  }

  behavior of "FaultPlanner.targeted"

  it should "keep the fields the user fixed and round-robin over the chosen regions" in {
    val faults = FaultPlanner.targeted(wb2, n = 4, seed = 2, regions = Seq(Valid, Dirty),
      firstCycle = 0, lastCycle = 1000, set = Some(5), cycle = Some(300))
    faults.map(_.region).toSet shouldBe Set(Valid, Dirty)
    faults.count(_.region == Valid) shouldBe 2
    all(faults.map(_.set))   shouldBe 5
    all(faults.map(_.cycle)) shouldBe 300L
    all(faults.map(_.bit))   shouldBe 0   // valid/dirty are 1 bit wide
  }

  it should "refuse a region that does not exist" in {
    an[IllegalArgumentException] should be thrownBy
      FaultPlanner.targeted(wt2, 1, 0, Seq(Dirty), 0, 1000)
  }
}
