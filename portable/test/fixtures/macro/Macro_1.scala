import scala.quoted.*

// One macro per object: dotc orders an object's static forwarders by name-table position (an
// implementation detail that differs between the published compiler and ours), so a single
// forwarder per class keeps the output comparable byte for byte.

object Describe:
  /** Expands to a string computed at compile time with stdlib collections and string ops. */
  inline def describe(inline names: String*): String = ${ describeImpl('names) }

  private def describeImpl(names: Expr[Seq[String]])(using Quotes): Expr[String] =
    val ns = names.valueOrAbort.toList
    val lengths: Map[String, Int] = ns.map(n => n -> n.length).toMap
    val sorted = ns.sortBy(n => (lengths(n), n))
    val text = sorted.map(n => n.capitalize + "=" + lengths(n)).mkString("[", ", ", "]") +
      " total " + lengths.values.sum + " rev " + ns.reverse.map(_.toUpperCase).mkString("/")
    Expr(text)

object Squares:
  /** A compile-time computed list literal. */
  inline def squares(inline n: Int): List[Int] = ${ squaresImpl('n) }

  private def squaresImpl(n: Expr[Int])(using Quotes): Expr[List[Int]] =
    val xs = (1 to n.valueOrAbort).toList.map(i => i * i).filter(_ % 2 == 1)
    Expr.ofList(xs.map(Expr(_)))

object Simplify:
  /** Pattern matching on a quoted expression. */
  inline def simplify(inline e: Int): Int = ${ simplifyImpl('e) }

  private def simplifyImpl(e: Expr[Int])(using Quotes): Expr[Int] =
    e match
      case '{ ($a: Int) + 0 } => a
      case '{ 0 + ($a: Int) } => a
      case _ => e

object Stdlib:
  /** Interprets a wider range of stdlib code: mutable buffers, grouping, regexes, builders, BigInt, folds. */
  inline def run(inline xs: Int*): String = ${ runImpl('xs) }

  private def runImpl(xs: Expr[Seq[Int]])(using Quotes): Expr[String] =
    val ns = xs.valueOrAbort.toVector
    val buf = scala.collection.mutable.ArrayBuffer.empty[Int]
    ns.foreach(n => buf += n * 2)
    buf.update(0, buf.head + 1)
    val grouped = ns.groupBy(_ % 3).toList.sortBy(_._1).map((k, v) => s"$k->${v.sorted.mkString("+")}")
    val sb = new StringBuilder
    sb.append("n=").append(ns.size).append(';')
    val re = """([0-9]+)-([0-9]+)""".r
    val parsed = "10-20" match
      case re(a, b) => a.toInt + b.toInt
      case _ => -1
    val opt = ns.find(_ > 100).map(_.toString).getOrElse("none")
    val big = (1L << 40).toString + Long.MaxValue.toHexString
    val folded = ns.foldLeft(0L)((a, b) => a * 31 + b)
    val zipped = ns.zipWithIndex.map((v, i) => v * i).sum
    val words = "the quick brown fox".split(' ').toList.map(w => w.head.toUpper + w.tail).reverse
    Expr(s"${sb}buf=${buf.mkString(",")} g=${grouped.mkString("|")} parsed=$parsed opt=$opt big=$big fold=$folded zip=$zipped words=$words")

object Consts:
  /** Literals of every primitive type built inside the macro: JS numbers do not tell Int from Double or Byte. */
  inline def all: (Double, Float, Long, Char, Byte, Short, Int, Boolean) = ${ allImpl }

  private def allImpl(using Quotes): Expr[(Double, Float, Long, Char, Byte, Short, Int, Boolean)] =
    val d = 3.0 * 2
    val f = 1.5f * 2
    val l = 40L + 2
    val c = ('a' + 1).toChar
    val b = (100 + 27).toByte
    val s = (30000 + 767).toShort
    val i = 7 & 3 | 8 << 1
    val z = d > 5.0 && l > 41L
    '{ (${Expr(d)}, ${Expr(f)}, ${Expr(l)}, ${Expr(c)}, ${Expr(b)}, ${Expr(s)}, ${Expr(i)}, ${Expr(z)}) }
