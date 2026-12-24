package java.util

/** Scala Native's javalib has no `Timer`. This one never runs a task, so on Native dotc prints no periodic
 *  progress, and an import suggestion's per-candidate timeout is inert: only the overall budget applies.
 */
class Timer():
  def schedule(task: TimerTask, delay: Long): Unit = task.scheduled = true
  def schedule(task: TimerTask, delay: Long, period: Long): Unit = task.scheduled = true
  def cancel(): Unit = ()
