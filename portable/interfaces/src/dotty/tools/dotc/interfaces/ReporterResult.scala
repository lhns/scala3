// Scala port of interfaces/src/dotty/tools/dotc/interfaces/ReporterResult.java @ f75519db2d2ef906bd940a386941e965e4b25b57
package dotty.tools.dotc.interfaces

/** Summary of the diagnostics emitted by a Reporter.
 *
 *  User code should not implement this interface, but it may have to
 *  manipulate objects of this type.
 *
 *  Ported from `ReporterResult.java` -- see AbstractFile.scala's doc comment.
 */
trait ReporterResult {
  /** @return Have we emitted any error? */
  def hasErrors: Boolean
  /** @return Number of errors that have been emitted */
  def errorCount: Int

  /** @return Have we emitted any warning ? */
  def hasWarnings: Boolean
  /** @return Number of warnings that have been emitted */
  def warningCount: Int
}
