package wildcat.pipeline

/** The benchmarks written in plain Scala: expected signatures that do not depend on our hardware. */
object Benchmarks {
  private val step = 0x9E3779B9
  /** Mix one value into the signature (as in MurmurHash3). A plain rotate-and-XOR is not good
    * enough: the same error read twice can cancel out, and a wrong result then looks correct. */
  private def mix(sig: Int, x: Int): Int = Integer.rotateLeft(sig ^ x, 13) * 5 + 0xE6546B64
  private def unsigned(x: Int): BigInt = BigInt(x & 0xFFFFFFFFL)

  /** prefix.s: fill, running sum, signature. */
  def prefix(words: Int = 1536): BigInt = {
    val sums = (1 to words).map(_ * step).scanLeft(0)(_ + _).tail
    unsigned(sums.foldLeft(0)(mix))
  }

  /** list.s: two laps over a linked list, every value goes up by 1 per visit. */
  def list(nodes: Int = 1024, hop: Int = 205, laps: Int = 2): BigInt = {
    val order = Iterator.iterate(0)(i => (i + hop) % nodes).take(nodes).toSeq
    val visits = for (lap <- 0 until laps; node <- order) yield (node + 1) * step + lap
    unsigned(visits.foldLeft(0)(mix))
  }

  val expected: Map[String, BigInt] = Map("prefix" -> prefix(), "list" -> list())

  /** Compiled programs, made by `make fi-apps`. */
  def file(app: String): String = s"build/fi/$app.out"
}
