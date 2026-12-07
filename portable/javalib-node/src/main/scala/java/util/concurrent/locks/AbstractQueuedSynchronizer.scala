package java.util.concurrent.locks

/** Only what `scala.concurrent.impl.CompletionLatch` needs. There are no threads on Scala.js, so a
 *  thread that would have to wait never gets woken: acquiring an unavailable latch fails loudly.
 */
abstract class AbstractQueuedSynchronizer extends Serializable:
  private var state = 0

  protected final def getState(): Int = state
  protected final def setState(newState: Int): Unit = state = newState
  protected final def compareAndSetState(expect: Int, update: Int): Boolean =
    if state == expect then { state = update; true } else false

  protected def tryAcquireShared(arg: Int): Int = throw new UnsupportedOperationException
  protected def tryReleaseShared(arg: Int): Boolean = throw new UnsupportedOperationException

  final def acquireSharedInterruptibly(arg: Int): Unit =
    if tryAcquireShared(arg) < 0 then cannotBlock()
  final def tryAcquireSharedNanos(arg: Int, nanosTimeout: Long): Boolean =
    tryAcquireShared(arg) >= 0
  final def releaseShared(arg: Int): Boolean = tryReleaseShared(arg)

  private def cannotBlock(): Nothing =
    throw new IllegalStateException("not supported on Scala.js: blocking on an incomplete future (single thread)")
