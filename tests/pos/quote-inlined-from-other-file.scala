import scala.quoted.*

// `->` is an inline method of Predef, so the quote is pickled while the source file is Predef's
object Test:
  def f(using Quotes): (String, Expr[Unit]) =
    "a" -> '{ println(1) }
