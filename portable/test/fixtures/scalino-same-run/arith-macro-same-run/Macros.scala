// Adapted from Scala 3's own tests/run-macros/quote-simple-macro (originally
// split across quoted_1.scala/quoted_2.scala for separate compilation; split
// into two same-run files here instead, to cover a macro which gets defined and
// expanded within one and the same compilation run of the compiler as well.
import scala.quoted.*

object Macros {
  inline def foo(inline i: Int, dummy: Int, j: Int): Int = ${ bar('i, 'j) }
  def bar(x: Expr[Int], y: Expr[Int]) (using Quotes): Expr[Int] = '{ ${Expr(x.valueOrAbort)} + $y }
}
