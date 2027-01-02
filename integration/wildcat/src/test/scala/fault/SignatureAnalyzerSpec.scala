package wildcat.pipeline

import cache.fault.{Fault, FaultRegion}
import org.scalatest.flatspec.AnyFlatSpec

/** Is the judge itself right? Cases taken from real runs that we judged by hand. */
class SignatureAnalyzerSpec extends AnyFlatSpec {
  behavior of "SignatureAnalyzer"

  private val right = BigInt("25e14710", 16)
  private val golden = RunRecord(done = true, detected = false, right, 76429, Nil)
  private val oneFlip = Seq(Fault(100, FaultRegion.Data, 0, 0, 0))
  private def verdict(sig: String, cycles: Long, done: Boolean = true, detected: Boolean = false) =
    SignatureAnalyzer.classify(golden, RunRecord(done, detected, BigInt(sig, 16), cycles, oneFlip))

  it should "accept a right answer, also when the injection made the CPU wait 2 cycles" in {
    assert(verdict("25e14710", 76429) == "correct")
    assert(verdict("25e14710", 76431) == "correct")
  }
  it should "notice a right answer that took longer" in {
    assert(verdict("25e14710", 76442) == "correct_slow")
  }
  it should "notice a right answer that takes less" in {
    assert(verdict("25e14710", 76415) == "correct_fast")
  }
  it should "reject a wrong answer, even when the run was faster" in {
    assert(verdict("76d1da55", 76415) == "wrong")
  }
  it should "recognise a hang" in { assert(verdict("0", 229287, done = false) == "hang") }
  it should "recognise a parity alarm" in {
    assert(verdict("0", 40000, done = false, detected = true) == "detected")
  }
}
