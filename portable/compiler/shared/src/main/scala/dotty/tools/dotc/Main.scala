// shadows compiler/src/dotty/tools/dotc/Main.scala @ 3288fded52a273aee5a063a03ca04d642ea40d64
package dotty.tools
package dotc

import util.HostCompat

/** The portable build's `dotc` batch compiler.
 *
 *  It runs on a thread with a very large stack: the main thread's is the OS default (8MB on macOS
 *  and Linux), which the inliner's recursive tree walks overflow on a 254-field case class
 *  (magnolia's tests) where a JVM run with `-Xss` does not. Scala.js enters through `process`
 *  instead (see `PortableDotcMain`).
 */
object Main extends dotty.tools.portable.PortableDriver:
  override def main(args: Array[String]): Unit =
    HostCompat.runWithBigStack(super.main(args))
