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
  *   correct_fast   run.cycles < golden.cycles (maybe??)
  *   correct        everything else
  * Note: each injected flip makes the CPU wait 1-2 cycles, so allow for 2 * run.injected.size
  * extra cycles before calling a run "slow".
  */
object SignatureAnalyzer {
  val outcomes: Seq[String] = Seq("correct", "correct_slow", "correct_fast", "wrong", "hang", "detected")

  def classify(golden: RunRecord, run: RunRecord): String = {
    // Every flip makes the CPU wait at most 2 clock cycles. That comes from the injector, not the damage.
    val normalCycles = golden.cycles + 2*run.injected.size

    if (run.detected) "detected" // Parity noticed the flip and stopped the cache on purpose.
    else if (!run.done) "hang" // Nothing noticed the fault; the cpu got lost or stuck.

    // golden.cycles: the program + normal misses.
    // normalCycles: the program + normal misses + the waiting time causes by injector (at most 2CCs per flip).
    // run.cycles: measured CCs, aka stopwatch.
    else if (run.signature != golden.signature) "wrong"

    // If measured cycles (run.cycles) takes longer than golden CCs + normal misses + FI CCs,
    // this means that a side effect caused by FIs causes the additional delay.
    else if (run.cycles > normalCycles) "correct_slow"

    // If measured cycles (run.cycles) takes less than the golden CCs + normal misses,
    // this means that a side effect caused by FIs causes accidental increase in efficiency.
    // Probably, flipped a unused dirty bit s.t. the cache now does not have to write back to MM saving time.
    else if (run.cycles < golden.cycles) "correct_fast"

    // Anything else it must be correct without any FI side effects.
    else "correct"
  }
}
