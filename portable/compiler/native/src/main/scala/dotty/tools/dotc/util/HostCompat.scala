// shadows compiler/src/dotty/tools/dotc/util/HostCompat.scala @ d9a01cc8f544fb3404407a06162a786797cc0d23
package dotty.tools.dotc.util

/** The portable build's `HostCompat` on Scala Native. */
object HostCompat extends ThreadedHostCompat, TableHostCompat
