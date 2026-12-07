package dotty.tools.portable

import scala.scalajs.js

/** Node entry point: `node compiler.js <dotc args>`. Bypasses `dotc.Main`, which starts a
 *  big-stack thread (a JS gap, see docs/js-link-inventory.md). */
object PortableDotcMain:
  def main(args: Array[String]): Unit =
    val process = js.Dynamic.global.process
    val argv = process.argv.asInstanceOf[js.Array[String]]
    val reporter = dotty.tools.dotc.Main.process(argv.drop(2).toArray)
    process.exitCode = if reporter.hasErrors then 1 else 0
