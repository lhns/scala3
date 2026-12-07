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

  // `java.net.URLClassLoader` needs real reflection/dynamic classloading, unsupported by this
  // toolchain the same way `-Yreporter`'s `getConstructor` is (see Driver.scala). This value is
  // only ever passed as a constructor parameter to `Interpreter`/`Splicer.splice` (see their own
  // callers) -- neither ever calls `.loadClass` on it, since both are this project's own
  // reflection-free, tree-based macro execution (see docs/findings.md, "Macro execution") -- so
  // a real, already-existing classloader reference works just as well as constructing a new
  // classpath-derived one.
  private def makeMacroClassLoader(using Context): ClassLoader = dotty.tools.dotc.util.HostCompat.classLoaderOf(getClass).nn
}
