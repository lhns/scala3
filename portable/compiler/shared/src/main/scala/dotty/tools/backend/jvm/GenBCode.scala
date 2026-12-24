// shadows compiler/src/dotty/tools/backend/jvm/GenBCode.scala @ bf94721d2a76c598f431d5d3e021acb764fbd8f9
package dotty.tools.backend.jvm

import dotty.tools.dotc.core.Contexts.Context
import dotty.tools.dotc.core.Phases.Phase

/** No bytecode backend here (scala-asm has no Scala.js or Native build). Upstream's `Compiler.phases`
 *  instantiates this stub and `PortablePhases` drops it, so it never runs.
 */
class GenBCode extends Phase:
  override def phaseName: String = GenBCode.name
  protected def run(using Context): Unit = throw new UnsupportedOperationException(phaseName)

object GenBCode:
  val name: String = "genBCode"
