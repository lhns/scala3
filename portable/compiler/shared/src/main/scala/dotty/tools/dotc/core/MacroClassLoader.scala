// shadows compiler/src/dotty/tools/dotc/core/MacroClassLoader.scala @ fd10df55d4adbc114a63ce8f8ba934efb12d3419
package dotty.tools.dotc.core

import dotty.tools.dotc.core.Contexts.*

/** Macros are interpreted and no classes are loaded: there is no macro class loader. `Driver` and `Inliner`
 *  call these, and `Splicer.splice` ignores the loader it is handed.
 */
object MacroClassLoader {
  def fromContext(using Context): ClassLoader = null.asInstanceOf[ClassLoader]

  def init(ctx: FreshContext): ctx.type = ctx
}
