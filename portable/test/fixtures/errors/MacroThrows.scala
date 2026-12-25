import scala.quoted.*

object Throws:
  inline def fail: Int = ${ failImpl }

  private def failImpl(using Quotes): Expr[Int] =
    throw new RuntimeException("boom " + (6 * 7))
