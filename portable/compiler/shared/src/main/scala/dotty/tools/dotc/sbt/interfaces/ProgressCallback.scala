// Scala port of compiler/src/dotty/tools/dotc/sbt/interfaces/ProgressCallback.java @ 39f5ca39962bec799ba626a33009f47d4bc7d918
package dotty.tools.dotc.sbt.interfaces

import dotty.tools.dotc.CompilationUnit

trait ProgressCallback {
  /** Record that the cancellation signal has been received during the Zinc run. */
  def cancel(): Unit = ()

  /** Report on if there was a cancellation signal for the current Zinc run. */
  def isCancelled(): Boolean = false

  /** Record that a unit has started compiling in the given phase. */
  def informUnitStarting(phase: String, unit: CompilationUnit): Unit = ()

  /** Record the current compilation progress.
   *  @param current `completedPhaseCount * totalUnits + completedUnitsInCurrPhase + completedLate`
   *  @param total `totalPhases * totalUnits + totalLate`
   *  @return true if the compilation should continue (callers are expected to cancel if this returns false)
   */
  def progress(current: Int, total: Int, currPhase: String, nextPhase: String): Boolean = true
}
