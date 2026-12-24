package dotty.tools
package portable

import dotc.core.Contexts.{Context, ContextBase, ctx}
import dotc.plugins.Plugin

/** A `ContextBase` without run-time plugin loading (`-Xplugin`), which needs class loading. The one
 *  plugin, Scala Native's `nscplugin`, is built in.
 */
class PortableContextBase extends ContextBase:
  /** Gated on `-Xplugin-require:scalanative`: the plugin's phases are ordered against `PostTyper`,
   *  which frontend-only phase plans do not have, so scheduling it there would fail.
   */
  override protected def loadRoughPluginsList(using Context): List[Plugin] =
    if ctx.settings.require.value.contains("scalanative") then
      List(new scala.scalanative.nscplugin.ScalaNativePlugin())
    else Nil
