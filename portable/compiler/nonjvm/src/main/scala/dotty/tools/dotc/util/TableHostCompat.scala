package dotty.tools.dotc.util

import dotty.tools.dotc.transform.MiniPhaseOverrides

/** The reflective members of `HostCompat` on Scala.js and Native, which have no such reflection: answered
 *  from a table that `tools/GenMiniPhaseOverrides.java` generates from the JVM build's classes.
 */
trait TableHostCompat:
  def declaredMethodNames(cls: Class[?]): Array[String] =
    MiniPhaseOverrides.declaredMethodNames.getOrElse(cls.getName, missingEntry(cls)).toArray

  private def missingEntry(cls: Class[?]): Nothing =
    throw new IllegalStateException(s"MiniPhaseOverrides has no entry for ${cls.getName}")

  /** Known for the classes of `dotc.ast.Trees`, which `-Wunused` looks up; any other is not found. */
  def constructorParameterNames(className: String): List[String] =
    MiniPhaseOverrides.constructorParameterNames.getOrElse(className, throw new ClassNotFoundException(className))
