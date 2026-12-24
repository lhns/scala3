package dotty.tools.dotc.util

import java.io.File
import java.util.jar.JarFile
import java.util.zip.ZipFile
import scala.concurrent.ExecutionContext

import dotty.tools.dotc.core.Contexts.ContextBase

/** What dotc needs from the host that not every host's javalib supplies. This is the implementation
 *  scala3's own build compiles, for the JVM. The portable build (`portable/`) replaces the file, on
 *  Scala.js, Scala Native and its JVM build, with one of the same API.
 */
object HostCompat:
  /** The context for futures completed by the compiler's background work. */
  def executionContext: ExecutionContext = ExecutionContext.global

  /** The Scala library's version. */
  def scalaLibraryVersionNumber: String = scala.util.Properties.versionNumberString
  def scalaLibraryVersionString: String = scala.util.Properties.versionString

  def runtimeJavaFeatureVersion: Int = Runtime.version().feature()

  /** Opens a jar, selecting the class files of `release` in a multi-release one ("": the running JDK's). */
  def openMultiReleaseJar(file: File, release: String): ZipFile =
    new JarFile(file, true, ZipFile.OPEN_READ, if release == "" then Runtime.version() else Runtime.Version.parse(release))

  /** Scala.js's `URI` has no `toURL`. */
  def toURL(uri: java.net.URI): java.net.URL = uri.toURL

  /** `lookup` reads the running JDK's classes, from `jrt:/` or `ct.sym`. Inline, so that a host without them
   *  does not even compile the code.
   */
  inline def ifHasJrt[T](inline lookup: Option[T]): Option[T] = lookup

  def dumpStack(): Unit = Thread.dumpStack()

  def exit(code: Int): Nothing =
    System.exit(code)
    throw new IllegalStateException("unreachable")

  def newInstance(className: String): Any = Class.forName(className).getDeclaredConstructor().newInstance()

  /** For code that needs a context of its own. The portable build's has no run-time plugin loading. */
  def newContextBase(): ContextBase = new ContextBase

  def declaredMethodNames(cls: Class[?]): Array[String] = cls.getDeclaredMethods.map(_.nn.getName)

  /** The parameter names of the first public constructor of the named class. */
  def constructorParameterNames(className: String): List[String] =
    Class.forName(className).getConstructors.head.getParameters.map(p => p.getName).toList

  /** Whether Zinc's `DependencyContext` has `DependencyByMacroExpansion`, which older versions lack. */
  def zincHasDependencyByMacroExpansion: Boolean =
    classOf[xsbti.api.DependencyContext].getFields().exists(_.getName() == "DependencyByMacroExpansion")

  def toLowerCaseEnglish(s: String): String = s.toLowerCase(java.util.Locale.ENGLISH)
