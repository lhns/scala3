package dotty.tools.dotc.interfaces

/** Ported from `DiagnosticRelatedInformation.java` -- see AbstractFile.scala's doc comment. */
trait DiagnosticRelatedInformation {
  def position(): SourcePosition
  def message(): String
}
