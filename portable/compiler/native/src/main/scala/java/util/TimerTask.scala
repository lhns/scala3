package java.util

abstract class TimerTask extends Runnable:
  private[util] var scheduled = false

  /** True if the task was scheduled and this call is what keeps it from running. `ImportSuggestions`
   *  busy-waits for the task to run when this is false, so it must be true for every scheduled task.
   */
  def cancel(): Boolean =
    val prevented = scheduled
    scheduled = false
    prevented
