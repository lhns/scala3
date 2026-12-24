package dotty.tools
package dotc

import util.HostCompat

/** Main class of the `dotc` batch compiler.
 *
 *  It runs on a thread with a very large stack: the main thread's is the OS default (8MB on macOS
 *  and Linux), which the inliner's recursive tree walks overflow on a 254-field case class
 *  (magnolia's tests) where a JVM run with `-Xss` does not. */
object Main extends Driver {
  override def main(args: Array[String]): Unit =
    HostCompat.runWithBigStack(super.main(args))
}
