// Unused pattern variables in quotes.reflect extractors: one named like the parameter of the tree class
// behind the extractor is not reported, which dotc finds out from that class's constructor. Compared
// with the reference's diagnostics, like `neg`.
import scala.quoted.*

object Patterns:
  def check(using q: Quotes)(term: q.reflect.Term, tree: q.reflect.TypeTree): Unit =
    import q.reflect.*
    term match
      case Apply(fun, args) => ()
      case Select(qualifier, name) => ()
      case _ => ()
    term match
      case Apply(function, arguments) => ()
      case Select(receiver, member) => ()
      case _ => ()
    // no tree class of this name
    tree match
      case TypeIdent(name) => ()
      case _ => ()
