// shadows compiler/src/dotty/tools/dotc/semanticdb/ExtractSemanticDB.scala @ 312381a288ddcb33bcaf59fd05b5993b97db0ec1
package dotty.tools.dotc
package semanticdb

import core.Contexts.Context
import core.Phases.Phase

// SemanticDB output is not supported. `PortablePhases` drops both phases, so they never run; they exist
// for `Compiler.phases`.

class ExtractSemanticInfo extends Phase:
  override def phaseName: String = "extractSemanticDBExtractSemanticInfo"
  protected def run(using Context): Unit = throw new UnsupportedOperationException(phaseName)

class AppendDiagnostics extends Phase:
  override def phaseName: String = "extractSemanticDBAppendDiagnostics"
  protected def run(using Context): Unit = throw new UnsupportedOperationException(phaseName)
