import scala.annotation.{experimental, MacroAnnotation}
import scala.quoted.*

@experimental
class boom extends MacroAnnotation:
  def transform(using Quotes)(
      definition: quotes.reflect.Definition,
      companion: Option[quotes.reflect.Definition]
  ): List[quotes.reflect.Definition] =
    throw new RuntimeException("boom " + (6 * 7))
