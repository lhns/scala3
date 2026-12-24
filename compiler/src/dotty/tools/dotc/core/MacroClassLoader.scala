package dotty.tools.dotc.core

import dotty.tools.dotc.core.Contexts.*
import dotty.tools.dotc.core.Mode
import dotty.tools.dotc.util.Property

object MacroClassLoader {

  /** A key to be used in a context property that caches the class loader used for macro expansion */
  private val MacroClassLoaderKey = new Property.Key[ClassLoader]

  /** Get the macro class loader */
  def fromContext(using Context): ClassLoader =
    if ctx.mode.is(Mode.Interactive) then
      // In interactive mode (:dep/:jar), classpath can change during the session.
      // Recompute on demand from the current platform classpath.
      makeMacroClassLoader
    else
      ctx.property(MacroClassLoaderKey).getOrElse(makeMacroClassLoader)

  /** Context with a cached macro class loader that can be accessed with `macroClassLoader` */
  def init(ctx: FreshContext): ctx.type =
    ctx.setProperty(MacroClassLoaderKey, makeMacroClassLoader(using ctx))

  // No `URLClassLoader` without a JVM. `Interpreter`/`Splicer.splice` only pass this
  // on and never load a class from it, so an existing loader will do.
  private def makeMacroClassLoader(using Context): ClassLoader = dotty.tools.dotc.util.HostCompat.classLoaderOf(getClass)
}
