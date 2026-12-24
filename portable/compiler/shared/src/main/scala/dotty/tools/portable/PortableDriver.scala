package dotty.tools
package portable

import dotc.{Compiler, Driver}
import dotc.config.CompilerCommand
import dotc.core.Contexts.{Context, ctx}
import dotc.fromtasty.TASTYCompiler

/** `Driver` for the portable build: its context must not reach the reflective parts of upstream's, and
 *  its compilers run the portable phase plan.
 */
class PortableDriver extends Driver:
  override protected def initCtx: Context = (new PortableContextBase).initialCtx

  override protected def command: CompilerCommand = PortableScalacCommand

  override protected def newCompiler(using Context): Compiler =
    if ctx.settings.fromTasty.value then new TASTYCompiler with PortablePhases
    else new PortableCompiler
