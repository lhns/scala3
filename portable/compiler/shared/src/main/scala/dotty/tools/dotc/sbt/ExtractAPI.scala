// shadows compiler/src/dotty/tools/dotc/sbt/ExtractAPI.scala @ d12eb7c5cfe9cabd55bacb08a582c3640fffbbaf
package dotty.tools.dotc
package sbt

import core.Contexts.Context
import core.Phases.Phase

/** Incremental compilation is not supported (no `xsbti.api`). `PortablePhases` drops this phase, so it
 *  never runs; it exists for `Compiler.phases` and `Phases.sbtExtractAPIPhase`.
 */
class ExtractAPI extends Phase:
  override def phaseName: String = "sbt-api"
  protected def run(using Context): Unit = throw new UnsupportedOperationException(phaseName)
