// shadows compiler/src/dotty/tools/dotc/util/concurrent.scala @ cd83948ba58afed11b6cc6500c1109a40f9df123
package dotty.tools.dotc.util

import scala.util.Try

/** Scala.js version of `util.concurrent` (the JVM one is a thread with a work queue): there are no
 *  threads, so work runs at once on `schedule`. Same API, so `Pickler` needs no platform split.
 */
object concurrent:

  class NoCompletion extends RuntimeException

  class Future[T](result: Try[T]):
    def force: Try[T] = result

  class Executor[T]:
    def start(): Unit = ()
    def schedule(op: () => T): Future[T] = new Future(Try(op()))
    def close(): Unit = ()
end concurrent
