// Targets where Scala.js's runtime (and so a dotc running on it) differs from the JVM's: floating
// point, Long arithmetic, number-to-string conversion in constant folding, Unicode handling.
// (A class with a one-method companion: the static forwarders of an object with several methods are
// ordered by the name table, which differs between the published compiler and ours.)
class Semantics:
  // Double / Float / Long literals and edge values
  val nan = Double.NaN
  val negZero = -0.0
  val posZero = 0.0
  val inf = 1e308 * 10
  val negInf = -1e308 * 10
  val minPosD = Double.MinPositiveValue
  val maxD = Double.MaxValue
  val minPosF = Float.MinPositiveValue
  val maxF = Float.MaxValue
  val longMin = Long.MinValue
  val longMax = Long.MaxValue
  val longOverflow = Long.MaxValue + 1L
  val longMinNeg = -Long.MinValue
  val longMul = 3037000500L * 3037000500L
  val longDiv = Long.MinValue / -1L
  val longRem = Long.MinValue % -1L
  val longShift = 1L << 63
  val longShiftBig = 1L << 65
  val longUShift = -1L >>> 1
  val intOverflow = Int.MaxValue + 1
  val intMinDiv = Int.MinValue / -1
  val intMul = 123456789 * 987654321
  val hexLong = 0xFFFFFFFFFFFFFFFFL
  val hexInt = 0x80000000
  val binLit = 0b1010_1010
  val bigLit = 9007199254740993L // 2^53 + 1, not representable as a Double
  val bigLitD = 9007199254740993.0
  val tiny = 4.9e-324
  val subnormal = 2.2250738585072014E-308 / 2
  val f1 = 16777217f // 2^24 + 1 rounds as a float
  val f2 = 0.1f + 0.2f
  val d1 = 0.1 + 0.2
  val d2 = 1.0 / 3.0
  val f3 = (0.1f).toDouble
  val d3 = (0.1).toFloat
  val d4 = 1e23
  val d5 = 123456789012345678.0
  val d6 = 5e-324 * 0.5
  val d7 = 1.7976931348623157E308 + 1e292
  val longToD = Long.MaxValue.toDouble
  val longToF = Long.MaxValue.toFloat
  val dToLong = (1e30).toLong
  val dToInt = (-1e30).toInt
  val nanToInt = Double.NaN.toInt
  val nanToLong = Double.NaN.toLong
  val fToByte = (300.7f).toByte
  val negToChar = (-1).toChar
  val longToInt = 0x1_0000_0001L.toInt
  val nanEq = Double.NaN == Double.NaN
  val zeroEq = 0.0 == -0.0
  val zeroDiv = 1.0 / -0.0
  val modD = -7.5 % 2.0
  val modF = 7.5f % -2.0f
  val intDiv = -7 / 2
  val intMod = -7 % 3
  val ulp = 1.0 + 2.220446049250313E-16 / 2

  // Constant folding with strings
  val s1 = "a" + 1.0
  val s2 = "a" + 1.0f
  val s3 = 1.0f + ""
  val s4 = 1.0 + ""
  val s5 = 100.0 + ""
  val s6 = 1e7 + ""
  val s7 = 1.0E-4 + ""
  val s8 = 0.001 + ""
  val s9 = 1234567.0f + ""
  val s10 = 1.0E10f + ""
  val s11 = Double.NaN + ""
  val s12 = -0.0 + ""
  val s13 = Double.MinPositiveValue + ""
  val s14 = Double.MaxValue + ""
  val s15 = Float.MinPositiveValue + ""
  val s16 = Float.MaxValue + ""
  val s17 = Long.MinValue + ""
  val s18 = (1e308 * 10) + ""
  val s19 = "x" + (-1e308 * 10)
  val s20 = 0.1f + "|" + 0.1 + "|" + (0.1f + 0.2f) + "|" + (0.1 + 0.2)
  val s21 = 123456789.0f + "|" + 1.0e-5f + "|" + 3.4028235e38f
  val s22 = 'a' + 1 + ""
  val s23 = "" + 'a' + 1
  val s24 = ('a' + 1).toChar + ""
  val s25 = "c=" + 'c' + 'd'
  val s26 = "c=" + ('c' + 'd')
  val s27 = "" + (1: Byte) + (2: Short) + 3L + true + null + ()
  val s28 = 4.0E-5 + "|" + 2.5E-4f + "|" + 9.999999E6f + "|" + 1.0E7f + "|" + 9999999.0 + "|" + 1.0E-3

  final val c1 = 1
  final val c2 = c1 + 1
  final val c3 = c2 * 3.5
  final val c4 = "v" + c3 + c2
  final val c5 = c4 + 'x' + c1.toLong + 2.0f
  final val c6 = c3 > 6.0 && c2 == 2
  final val c7 = (c1 << 31) >> 31
  final val c8 = c1.toChar + 'a'
  final val c9: Long = c1 + Int.MaxValue
  final val c10: Float = c1 / 3f
  final val c11: Double = c10
  final val c12 = if c6 then c4 else "no"
  final val c13 = c4.length
  final val c14 = "abc".length + "ü€𝔘".length
  final val cs = ('a' + 'b').toChar
  final val cmp = 'a' < 'b' && "a" + 1 == "a1"

  // Unicode: identifiers, strings, escapes, supplementary characters
  val größe = "Ωmega ✓ 𝔘"
  val `naïve ident` = 1
  val Σ = 3
  def λ(x: Int) = x + Σ
  val 日本語 = "日本語テキスト"
  val emoji = "😀 \uD83D\uDE00 \u0041\u0042"
  val escapes = "tab\t nl\n cr\r bs\b ff\f quote\" back\\ nul\u0000 del\u007f \u00e9 \u2713 \uFFFF"
  val lone = "\uD800 lone \uDC00"
  val chars = Array('\u0000', '\uFFFF', '\'', '\\', 'é', '\u00e9', '\uD83D')
  val astral = "𝔘".length + "𝔘".codePointCount(0, 2)
  val triple = """raw \n \u0041 "quoted" ö"""
  val interp = s"größe=${größe.length} \u0041 ${Σ}"
  val multi =
    """line1
      |  line2 ✓
      |""".stripMargin
  val bigSplit = "0123456789" + "abcdefghij" + "ABCDEFGHIJ" + "ÄÖÜäöüß€😀"

  final val inl = "inline" + 1.5 + 2L
  def pm(s: String) = s match
    case "größe" => 1
    case "Ωmega ✓ 𝔘" => 2
    case _ => 0
  def dm(d: Double) = d match
    case 0.0 => "zero"
    case Double.NaN => "nan"
    case 1e308 => "big"
    case _ => "other"
  def lm(l: Long) = l match
    case Long.MinValue => "min"
    case 0x7fffffffffffffffL => "max"
    case _ => "other"

  def show(): Unit =
    println(List(s1, s2, s3, s4, s5, s6, s7, s8, s9, s10, s11, s12, s13, s14, s15, s16, s17, s18, s19))
    println(List(s20, s21, s22, s23, s24, s25, s26, s27, s28, c4, c5, c12))
    println(List(nan, negZero, inf, minPosD, maxD, f2, d1, d2, d4, d5, dToLong, longMul))
    println(List(größe, 日本語, emoji, escapes, lone, triple, interp, multi, bigSplit, inl))

object Semantics:
  def main(args: Array[String]): Unit = new Semantics().show()
