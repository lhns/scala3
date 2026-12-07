package dotty.tools.dotc.interfaces

import java.io.File
import java.util.Optional

/** An abstract file may either be a file on disk or a virtual file.
 *
 *  Do not rely on the identity of instances of this class.
 *
 *  User code should not implement this interface, but it may have to
 *  manipulate objects of this type.
 *
 *  Ported from the original `AbstractFile.java` (`scala3-interfaces` has no
 *  Scala Native cross-build -- confirmed empirically, `cs fetch
 *  org.scala-lang:scala3-interfaces_native0.5_3:3.8.4` fails with "not
 *  found" -- and Scala Native's own dotc can't compile `.java` sources into
 *  itself, so this module's real source, found at `vendor/scala3/interfaces/src`,
 *  needed the same Scala port every other `.java` file in this reduced
 *  source set did. See docs/findings.md's "frontend-only smoke test" scoping.)
 */
trait AbstractFile {
  /** @return The name of this file, note that two files may have the same name. */
  def name: String

  /** @return The path of this file, this might be a virtual path of an unspecified format. */
  def path: String

  /** @return If this is a real file on disk, a `java.io.File` that corresponds to this file.
   *  Otherwise, an empty `Optional`.
   */
  def jfile: Optional[File]
}
