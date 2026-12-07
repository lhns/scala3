package dotty.tools.dotc.util

import java.io.InputStream
import scala.concurrent.ExecutionContext
import scala.scalajs.js

/** Scala.js implementation of `HostCompat` (the JVM/Native one is `compiler/src/.../util/HostCompat.scala`,
 *  excluded from this build). One thread, no class loading: everything runs inline.
 */
object HostCompat:
  def supportsThreads: Boolean = false

  /** The Node launcher runs the whole compiler in a worker with a big stack, so there is nothing to do. */
  def runWithBigStack[T](body: => T): T = body

  def withContextClassLoader[T](loader: ClassLoader)(body: => T): T = body

  /** Runs callbacks immediately: `Await` cannot block on JS, so futures must complete synchronously. */
  def executionContext: ExecutionContext = Inline

  private object Inline extends ExecutionContext:
    def execute(r: Runnable): Unit = r.run()
    def reportFailure(t: Throwable): Unit = t.printStackTrace()

  /** `scala.util.Properties` reads a resource, which Scala.js has no way to load: use the build's value. */
  def scalaLibraryVersionNumber: String = JsBuildInfo.scalaLibraryVersion
  def scalaLibraryVersionString: String = "version " + JsBuildInfo.scalaLibraryVersion
  def isJavaAtLeast(version: Int): Boolean = false

  def dumpStack(): Unit = new Throwable("Dump Stack").printStackTrace()

  def exit(code: Int): Nothing =
    js.Dynamic.global.process.exit(code)
    throw new IllegalStateException("unreachable")

  def classLoaderOf(cls: Class[?]): ClassLoader = null.asInstanceOf[ClassLoader]

  /** There are no resources on JS; the one the compiler reads (`compiler.properties`) is embedded by the build. */
  def resourceAsStream(cls: Class[?], name: String): InputStream | Null =
    if name == "/compiler.properties" then new java.io.ByteArrayInputStream(JsBuildInfo.compilerProperties.getBytes("UTF-8"))
    else null

  def classForName(name: String): Class[?] = throw new ClassNotFoundException(name)

  def hitEnd(m: java.util.regex.Matcher): Boolean =
    throw new UnsupportedOperationException("not supported on Scala.js: Matcher.hitEnd")

  def stringStream(s: String, name: String): Option[Object] = None
