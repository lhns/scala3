import scala.quoted.*

object Diverges:
  inline def forever: Int = ${ foreverImpl }

  private def loop(n: Int): Int = 1 + loop(n + 1)

  private def foreverImpl(using Quotes): Expr[Int] = Expr(loop(0))
