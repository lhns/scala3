package dotty.tools.dotc.util

import java.io.InputStream
import java.util.concurrent.{Callable, ExecutionException, ExecutorService, Executors}
import scala.concurrent.ExecutionContext

/** What dotc needs from the host that Scala.js's javalib cannot supply (threads, class loading, process exit).
 *  This is the JVM/Scala Native implementation; the Scala.js build excludes this file and compiles
 *  `portable/compiler/js/.../HostCompat.scala`, which has the same API.
 */
object HostCompat:
  /** Whether background threads exist (parallel pickling, `Await`). When false, run inline. */
  def supportsThreads: Boolean = true

  /** Runs `body` on a dedicated thread with a very large stack and waits for it.
   *
   *  The tree-walking macro interpreter recurses natively (every interpreted call costs several
   *  large native frames), and a real derivation such as chimney's nests hundreds of interpreted
   *  calls: the default main-thread stack overflows long before the macro finishes. The stack is
   *  only reserved, not committed. A single thread serves every call: a thread per call exhausts
   *  the runtime's thread resources on macro heavy code (upickle, http4s).
   */
  def runWithBigStack[T](body: => T): T =
    if Thread.currentThread().getName == "scalino-macro" then body
    else
      try macroThread.submit(new Callable[T] { def call(): T = body }).get()
      catch case e: ExecutionException => throw e.getCause

  private lazy val macroThread: ExecutorService =
    Executors.newSingleThreadExecutor { task =>
      val thread = new Thread(null, task, "scalino-macro", 512L * 1024 * 1024)
      thread.setDaemon(true)
      thread
    }

  /** Runs `body` with `loader` as the thread's context class loader. */
  def withContextClassLoader[T](loader: ClassLoader)(body: => T): T =
    val old = Thread.currentThread().getContextClassLoader
    Thread.currentThread().setContextClassLoader(loader)
    try body
    finally Thread.currentThread().setContextClassLoader(old)

  /** The context for futures completed by the compiler's background work. */
  def executionContext: ExecutionContext = ExecutionContext.global

  /** The Scala 2.13 library's version (`scala.util.Properties`, which reads a resource Scala.js cannot). */
  def scalaLibraryVersionNumber: String = scala.util.Properties.versionNumberString
  def scalaLibraryVersionString: String = scala.util.Properties.versionString
  def isJavaAtLeast(version: Int): Boolean = scala.util.Properties.isJavaAtLeast(version)

  def dumpStack(): Unit = Thread.dumpStack()

  def exit(code: Int): Nothing =
    System.exit(code)
    throw new IllegalStateException("unreachable")

  /** The class loader of `cls` (null for none); only handed on, never asked to load anything. */
  def classLoaderOf(cls: Class[?]): ClassLoader = cls.getClassLoader.asInstanceOf[ClassLoader]

  def resourceAsStream(cls: Class[?], name: String): InputStream | Null = cls.getResourceAsStream(name)

  def classForName(name: String): Class[?] = Class.forName(name)

  /** `Matcher#hitEnd`, which Scala.js's regex does not track; false there. */
  def hitEnd(m: java.util.regex.Matcher): Boolean = m.hitEnd()

  /** `String#chars`/`codePoints`/`lines` (Java streams); `None` where the host has no `java.util.stream`. */
  def stringStream(s: String, name: String): Option[Object] = name match
    case "chars" => Some(s.chars)
    case "codePoints" => Some(s.codePoints)
    case "lines" => Some(s.lines)
    case _ => None
