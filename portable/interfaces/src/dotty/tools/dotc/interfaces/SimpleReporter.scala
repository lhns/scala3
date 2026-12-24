// Scala port of interfaces/src/dotty/tools/dotc/interfaces/SimpleReporter.java @ f4c80c0cf9969a2a2a7d5c0822c82a5e01d4c64e
package dotty.tools.dotc.interfaces

/** Report errors, warnings and info messages during the compilation process
 *
 *  You should implement this interface if you want to handle the diagnostics
 *  returned by the compiler yourself.
 *
 *  See the method `process` of `dotty.tools.dotc.Driver` for more information.
 *
 *  Ported from `SimpleReporter.java` -- see AbstractFile.scala's doc comment.
 */
trait SimpleReporter {
  /** Report a diagnostic.
   *  @param diag the diagnostic message to report
   */
  def report(diag: Diagnostic): Unit
}
