package dotty.tools.dotc.util

import java.util.zip.ZipFile

import dotty.tools.dotc.core.Contexts.ContextBase
import dotty.tools.portable.PortableContextBase

/** The members of `HostCompat` that all hosts of the portable build share. Each host's `HostCompat` (under
 *  `compiler/{jvm,native,js}/`) replaces the one in `compiler/src`, which scala3's own build compiles.
 */
trait PortableHostCompat:
  /** No `jrt:/` to pick by release: claims to be newer than any. */
  def runtimeJavaFeatureVersion: Int = Int.MaxValue

  /** No `Runtime.Version` on Scala.js and Native: the release-specific entries of a multi-release jar are not selected. */
  def openMultiReleaseJar(file: java.io.File, release: String): ZipFile = new ZipFile(file)

  /** No instantiation by name. */
  def newInstance(className: String): Any = throw new ClassNotFoundException(className)

  /** No run-time plugin loading, which needs class loading. */
  def newContextBase(): ContextBase = new PortableContextBase

  /** The portable build's `DependencyContext` always has it. */
  def zincHasDependencyByMacroExpansion: Boolean = true

  /** No `java.util.Locale` on Scala.js and Native. Lower-cases each char on its own, whatever the default locale;
   *  unlike `Locale.ENGLISH`'s special casing, U+0130 yields one char, not two.
   */
  def toLowerCaseEnglish(s: String): String = s.map(_.toLower)

  /** The JDK's classes come from `-javabootclasspath` only, on the JVM too: the output must not depend on the host. */
  inline def ifHasJrt[T](inline lookup: Option[T]): Option[T] = None
