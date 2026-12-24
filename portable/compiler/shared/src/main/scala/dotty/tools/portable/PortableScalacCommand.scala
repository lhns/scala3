package dotty.tools
package portable

import dotc.ScalacCommand
import dotc.config.CompilerCommand
import dotc.core.Contexts.Context

/** `ScalacCommand`, except that `-Xshow-phases` lists the portable phase plan (upstream's asks a `new Compiler`). */
object PortableScalacCommand extends CompilerCommand:
  override def cmdName: String = ScalacCommand.cmdName
  override def versionMsg: String = ScalacCommand.versionMsg
  override def ifErrorsMsg: String = ScalacCommand.ifErrorsMsg

  override protected def phasesMessage(using Context): String =
    val phases = new PortableCompiler().phases
    val formatter = Columnator("phase name", "description", maxField = 25)
    formatter(phases.map(mega => mega.map(p => (p.phaseName, p.description))))
