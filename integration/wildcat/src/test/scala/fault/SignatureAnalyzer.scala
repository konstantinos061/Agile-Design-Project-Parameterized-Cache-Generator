package wildcat.pipeline

/** ===================== AUGUST: your part goes here =====================
  * Compare a faulty run with the golden (fault-free) run and return one of `outcomes`.
  * The campaign calls classify() once per run and writes the answer to the CSV column `outcome`.
  *
  * Suggested rules, in this order:
  *   detected       run.detected                      parity stopped the cache
  *   hang           !run.done                         no result before the cycle limit
  *   wrong          run.signature != golden.signature
  *   correct_slow   run.cycles > golden.cycles
  *   correct        everything else
  * Note: each injected flip makes the CPU wait 1-2 cycles, so allow for 2 * run.injected.size
  * extra cycles before calling a run "slow".
  */
object SignatureAnalyzer {
  val outcomes: Seq[String] = Seq("correct", "correct_slow", "wrong", "hang", "detected")

  def classify(golden: RunRecord, run: RunRecord): String = "TODO"
}
