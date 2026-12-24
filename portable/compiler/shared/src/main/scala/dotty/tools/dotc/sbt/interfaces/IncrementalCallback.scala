// Scala port of compiler/src/dotty/tools/dotc/sbt/interfaces/IncrementalCallback.java @ ebdb1b7b24d43153a5405a9ee9f3c30a4bd52af9
package dotty.tools.dotc.sbt.interfaces

import dotty.tools.dotc.util.SourceFile

import java.nio.file.Path
import java.util.EnumSet

/** The Java interface (which only the JVM can compile) as a trait. User code should not implement
 *  it, it is intended to be a wrapper around `xsbti.AnalysisCallback`.
 *
 *  `enabled` has no parentheses, unlike the Java method: `Contexts` selects it without them, which
 *  Scala only allows for Java methods. (The `enabled()` caller, `backend/jvm`, is not built here.)
 */
trait IncrementalCallback:
  def api(sourceFile: SourceFile, classApi: xsbti.api.ClassLike): Unit = ()

  def startSource(sourceFile: SourceFile): Unit = ()

  def mainClass(sourceFile: SourceFile, className: String): Unit = ()

  def enabled: Boolean = false

  def usedName(className: String, name: String, useScopes: EnumSet[xsbti.UseScope]): Unit = ()

  def binaryDependency(onBinaryEntry: Path, onBinaryClassName: String, fromClassName: String,
      fromSourceFile: SourceFile, context: xsbti.api.DependencyContext): Unit = ()

  def classDependency(onClassName: String, sourceClassName: String, context: xsbti.api.DependencyContext): Unit = ()

  def generatedLocalClass(source: SourceFile, classFile: Path): Unit = ()

  def generatedNonLocalClass(source: SourceFile, classFile: Path, binaryClassName: String,
      srcClassName: String): Unit = ()

  def apiPhaseCompleted(): Unit = ()

  def dependencyPhaseCompleted(): Unit = ()
