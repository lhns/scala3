package dotty.tools.dotc.util

import java.util.concurrent.{Callable, ExecutionException, ExecutorService, Executors}
import scala.concurrent.ExecutionContext

/** The members of `HostCompat` that the JVM and Scala Native share: the hosts with threads. */
trait ThreadedHostCompat extends PortableHostCompat:
  private final val BigStackThreadName = "dotc-macro"

  /** Runs `body` on a dedicated thread with a very large stack and waits for it; on that thread, runs it directly.
   *
   *  `Main` runs the whole compiler on it (the inliner's recursive tree walks overflow a default stack), and
   *  macro expansion asks for it too, for callers that do not enter through `Main`: every interpreted call
   *  costs several large native frames. The stack is only reserved, not committed. A single thread serves
   *  every call: a thread per call exhausts the runtime's thread resources on macro heavy code (upickle, http4s).
   */
  def runWithBigStack[T](body: => T): T =
    if Thread.currentThread().getName == BigStackThreadName then body
    else
      try bigStackThread.submit(new Callable[T] { def call(): T = body }).get()
      catch case e: ExecutionException => throw e.getCause

  private lazy val bigStackThread: ExecutorService =
    Executors.newSingleThreadExecutor { task =>
      val thread = new Thread(null, task, BigStackThreadName, 512L * 1024 * 1024)
      thread.setDaemon(true)
      thread
    }

  /** The context for futures completed by the compiler's background work. */
  def executionContext: ExecutionContext = ExecutionContext.global

  /** The Scala library's version. */
  def scalaLibraryVersionNumber: String = scala.util.Properties.versionNumberString
  def scalaLibraryVersionString: String = scala.util.Properties.versionString

  def toURL(uri: java.net.URI): java.net.URL = uri.toURL

  def dumpStack(): Unit = Thread.dumpStack()

  def exit(code: Int): Nothing =
    System.exit(code)
    throw new IllegalStateException("unreachable")

  /** `Matcher#hitEnd`, which Scala.js's regex does not track (there it throws). */
  def hitEnd(m: java.util.regex.Matcher): Boolean = m.hitEnd()

  /** `String#chars`/`codePoints`/`lines` (Java streams); `None` where the host has no `java.util.stream`. */
  def stringStream(s: String, name: String): Option[Object] = name match
    case "chars" => Some(s.chars)
    case "codePoints" => Some(s.codePoints)
    case "lines" => Some(s.lines)
    case _ => None
