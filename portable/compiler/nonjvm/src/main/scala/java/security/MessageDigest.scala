package java.security

/** `java.security.MessageDigest`, which neither Scala.js's nor Scala Native's javalib has, for MD5 only:
 *  `core.NameOps.compactify` hashes long class names with it, and the names must equal the JVM's.
 */
final class MessageDigest private () {
  private val input = new java.io.ByteArrayOutputStream

  def update(bytes: Array[Byte]): Unit = input.write(bytes, 0, bytes.length)

  /** The digest of everything passed to `update`; resets, as the JDK's does. */
  def digest(): Array[Byte] = {
    val result = MD5.hash(input.toByteArray())
    input.reset()
    result
  }
}

object MessageDigest {
  def getInstance(algorithm: String): MessageDigest =
    if (algorithm.equalsIgnoreCase("MD5")) new MessageDigest()
    else throw new UnsupportedOperationException("only MD5 is supported, not " + algorithm)
}

/** RFC 1321. */
private object MD5 {
  private val shifts = Array(7, 12, 17, 22, 5, 9, 14, 20, 4, 11, 16, 23, 6, 10, 15, 21)

  // floor(abs(sin(i + 1)) * 2^32), written out: `math.sin`'s precision is the host's
  private val constants = Array(
    0xd76aa478, 0xe8c7b756, 0x242070db, 0xc1bdceee, 0xf57c0faf, 0x4787c62a, 0xa8304613, 0xfd469501,
    0x698098d8, 0x8b44f7af, 0xffff5bb1, 0x895cd7be, 0x6b901122, 0xfd987193, 0xa679438e, 0x49b40821,
    0xf61e2562, 0xc040b340, 0x265e5a51, 0xe9b6c7aa, 0xd62f105d, 0x02441453, 0xd8a1e681, 0xe7d3fbc8,
    0x21e1cde6, 0xc33707d6, 0xf4d50d87, 0x455a14ed, 0xa9e3e905, 0xfcefa3f8, 0x676f02d9, 0x8d2a4c8a,
    0xfffa3942, 0x8771f681, 0x6d9d6122, 0xfde5380c, 0xa4beea44, 0x4bdecfa9, 0xf6bb4b60, 0xbebfbc70,
    0x289b7ec6, 0xeaa127fa, 0xd4ef3085, 0x04881d05, 0xd9d4d039, 0xe6db99e5, 0x1fa27cf8, 0xc4ac5665,
    0xf4292244, 0x432aff97, 0xab9423a7, 0xfc93a039, 0x655b59c3, 0x8f0ccc92, 0xffeff47d, 0x85845dd1,
    0x6fa87e4f, 0xfe2ce6e0, 0xa3014314, 0x4e0811a1, 0xf7537e82, 0xbd3af235, 0x2ad7d2bb, 0xeb86d391)

  def hash(message: Array[Byte]): Array[Byte] = {
    // message, 0x80, zeros, then the length in bits as 8 bytes, to a multiple of 64 bytes
    val data = java.util.Arrays.copyOf(message, ((message.length + 8) / 64 + 1) * 64)
    data(message.length) = 0x80.toByte
    val bits = message.length.toLong * 8
    for (i <- 0 until 8) data(data.length - 8 + i) = (bits >>> (8 * i)).toByte

    val state = Array(0x67452301, 0xefcdab89, 0x98badcfe, 0x10325476)
    val words = new Array[Int](16)
    for (block <- 0 until data.length by 64) {
      for (i <- 0 until 16) {
        val at = block + 4 * i
        words(i) = (data(at) & 0xff) | (data(at + 1) & 0xff) << 8 | (data(at + 2) & 0xff) << 16 | data(at + 3) << 24
      }
      var a = state(0)
      var b = state(1)
      var c = state(2)
      var d = state(3)
      for (i <- 0 until 64) {
        val round = i / 16
        val mix = round match {
          case 0 => (b & c) | (~b & d)
          case 1 => (d & b) | (~d & c)
          case 2 => b ^ c ^ d
          case _ => c ^ (b | ~d)
        }
        val word = round match {
          case 0 => i
          case 1 => (5 * i + 1) % 16
          case 2 => (3 * i + 5) % 16
          case _ => (7 * i) % 16
        }
        val sum = a + mix + constants(i) + words(word)
        a = d
        d = c
        c = b
        b += Integer.rotateLeft(sum, shifts(4 * round + i % 4))
      }
      state(0) += a
      state(1) += b
      state(2) += c
      state(3) += d
    }
    Array.tabulate(16)(i => (state(i / 4) >>> (8 * (i % 4))).toByte)
  }
}
