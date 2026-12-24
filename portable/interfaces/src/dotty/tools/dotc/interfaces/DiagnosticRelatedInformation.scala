// Scala port of interfaces/src/dotty/tools/dotc/interfaces/DiagnosticRelatedInformation.java @ 3ebea03f4362a0567f72d20daa9c586411ef28dd
package dotty.tools.dotc.interfaces

/** Ported from `DiagnosticRelatedInformation.java` -- see AbstractFile.scala's doc comment. */
trait DiagnosticRelatedInformation {
  def position: SourcePosition
  def message: String
}
