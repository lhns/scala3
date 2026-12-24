package dotty.tools
package portable

import dotc.Compiler
import dotc.core.Phases.Phase

/** Upstream's phase plan without the phases this build lacks, which are stubs here. Filtering what
 *  `super.phases` instantiates keeps their `run` methods unreachable for the linkers.
 */
trait PortablePhases extends Compiler:
  override def phases: List[List[Phase]] =
    super.phases.map(_.filterNot(PortablePhases.isAbsent)).filter(_.nonEmpty)

object PortablePhases:
  private def isAbsent(p: Phase): Boolean =
    p.isInstanceOf[backend.jvm.GenBCode] || p.isInstanceOf[dotc.sbt.ExtractAPI] ||
    p.isInstanceOf[dotc.semanticdb.ExtractSemanticInfo] || p.isInstanceOf[dotc.semanticdb.AppendDiagnostics]

class PortableCompiler extends Compiler with PortablePhases
