package java.security

/** Stock Scala Native 0.5.13's javalib has no `java.security.SecureRandom`; dotc's macro interpreter
 *  (`Interpreter#newStdlibCollection`) constructs one on behalf of interpreted code. Seeded from the
 *  OS entropy pool; the stream itself is `java.util.Random`'s, not cryptographic.
 */
class SecureRandom() extends java.util.Random(SecureRandom.entropySeed())

object SecureRandom {
  private def entropySeed(): Long =
    try {
      val in = new java.io.FileInputStream("/dev/urandom")
      try {
        var seed = 0L
        var i = 0
        while (i < 8) { seed = (seed << 8) | (in.read() & 0xff); i += 1 }
        seed
      } finally in.close()
    } catch { case _: java.io.IOException => System.nanoTime() }
}
