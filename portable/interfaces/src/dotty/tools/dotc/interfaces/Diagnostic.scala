// Scala port of interfaces/src/dotty/tools/dotc/interfaces/Diagnostic.java @ 19878a2fa105f22f0276420e9251dc8056d341b7
package dotty.tools.dotc.interfaces

import java.util.Optional

/** A diagnostic is a message emitted during the compilation process.
 *
 *  It can either be an error, a warning or an information.
 *
 *  User code should not implement this interface, but it may have to
 *  manipulate objects of this type.
 *
 *  Ported from `Diagnostic.java` -- see AbstractFile.scala's doc comment.
 */
trait Diagnostic {
  /** @return The message to report */
  def message: String

  /** @return Level of the diagnostic, can be either ERROR, WARNING or INFO */
  def level: Int

  /** @return The position in a source file of the code that caused this diagnostic
   *  to be emitted. */
  def position: Optional[SourcePosition]

  /** @return A list of additional messages together with their code positions */
  def diagnosticRelatedInformation: java.util.List[DiagnosticRelatedInformation]
}

object Diagnostic {
  final val ERROR = 2
  final val WARNING = 1
  final val INFO = 0
}
