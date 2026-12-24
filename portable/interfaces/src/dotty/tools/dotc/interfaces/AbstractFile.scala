// Scala port of interfaces/src/dotty/tools/dotc/interfaces/AbstractFile.java @ 286e7b2cf51df95276a685e8a89d0bf132e4253d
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
 *  Scala port of `AbstractFile.java`: Scala Native and Scala.js cannot compile
 *  Java sources.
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
