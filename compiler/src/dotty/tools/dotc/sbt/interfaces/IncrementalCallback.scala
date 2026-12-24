package dotty.tools.dotc.sbt.interfaces

import dotty.tools.dotc.sbt.{DependencyContext, UseScope}
import dotty.tools.dotc.util.SourceFile

import java.nio.file.Path

/** Scala port of `IncrementalCallback.java` (Scala Native and Scala.js cannot
 *  compile Java sources). User code should not implement this trait; it was
 *  intended to be a wrapper around `xsbti.AnalysisCallback`.
 *
 *  Trimmed to the methods `ExtractDependencies`, `sbt/package.scala` and
 *  `Contexts` call; the others were only used by `ExtractAPI`/`APIUtils`, which
 *  are not built.
 */
trait IncrementalCallback {

  // `scala.collection.Set`, not `immutable.Set` specifically -- must match
  // `ExtractDependencies.scala`'s own `import scala.collection.{Set, mutable}`
  // exactly, since `DefaultScopes`/`PatMatScopes` there are typed against
  // that same general (mutability-agnostic) `Set`.
  def usedName(className: String, name: String, useScopes: scala.collection.Set[UseScope]): Unit = ()

  def binaryDependency(onBinaryEntry: Path, onBinaryClassName: String, fromClassName: String,
      fromSourceFile: SourceFile, context: DependencyContext): Unit = ()

  def classDependency(onClassName: String, sourceClassName: String, context: DependencyContext): Unit = ()

  def apiPhaseCompleted(): Unit = ()

  def dependencyPhaseCompleted(): Unit = ()

  def enabled: Boolean = false
}
