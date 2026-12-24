// shadows compiler/src/dotty/tools/dotc/util/HostCompat.scala @ d9a01cc8f544fb3404407a06162a786797cc0d23
package dotty.tools.dotc.util

import scala.concurrent.ExecutionContext
import scala.scalajs.js

/** The portable build's `HostCompat` on Scala.js. One thread: everything runs inline. */
object HostCompat extends PortableHostCompat, TableHostCompat:
  /** The Node launcher runs the whole compiler in a worker with a big stack, so there is nothing to do. */
  def runWithBigStack[T](body: => T): T = body

  /** Runs callbacks immediately: `Await` cannot block on JS, so futures must complete synchronously. */
  def executionContext: ExecutionContext = Inline

  private object Inline extends ExecutionContext:
    def execute(r: Runnable): Unit = r.run()
    def reportFailure(t: Throwable): Unit = t.printStackTrace()

  /** `scala.util.Properties` reads a resource, which Scala.js has no way to load: use the build's value. */
  def scalaLibraryVersionNumber: String = JsBuildInfo.scalaLibraryVersion
  def scalaLibraryVersionString: String = "version " + JsBuildInfo.scalaLibraryVersion

  /** No `URI#toURL` in Scala.js's javalib; `java.net.URL` is this build's (`compiler/nonjvm`). */
  def toURL(uri: java.net.URI): java.net.URL = new java.net.URL(uri.toString)

  def dumpStack(): Unit = new Throwable("Dump Stack").printStackTrace()

  def exit(code: Int): Nothing =
    js.Dynamic.global.process.exit(code)
    throw new IllegalStateException("unreachable")

  def hitEnd(m: java.util.regex.Matcher): Boolean =
    throw new UnsupportedOperationException("not supported on Scala.js: Matcher.hitEnd")

  def stringStream(s: String, name: String): Option[Object] = None
