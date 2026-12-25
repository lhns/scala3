package sweep

import java.io.StringWriter
import java.nio.ByteBuffer
import java.nio.file.{Files, Path}
import org.scalajs.ir.{Printers, Serializers, Trees}
import scala.scalanative.io.VirtualDirectory
import scala.scalanative.nir.serialization.deserializeBinary

/** IR files as text that does not depend on member order or positions. */
object Normalize:
  def apply(file: Path): String =
    if file.toString.endsWith(".sjsir") then sjsir(file) else nir(file)

  private def printed(op: Printers.IRTreePrinter => Unit): String =
    val w = StringWriter()
    op(Printers.IRTreePrinter(w))
    w.toString

  private def print(m: Trees.MemberDef): String = printed(_.print(m))
  private def print(e: Trees.TopLevelExportDef): String = printed(_.print(e))
  private def print(t: Trees.Tree): String = printed(_.print(t))
  private def print(p: Trees.ParamDef): String = printed(_.print(p))

  def sjsir(file: Path): String =
    val c = Serializers.deserialize(ByteBuffer.wrap(Files.readAllBytes(file)))
    val header = List(
      s"class ${c.name.name.nameString} ${c.kind} hints=${c.optimizerHints}",
      s"extends ${c.superClass.map(_.name.nameString)} implements ${c.interfaces.map(_.name.nameString)}",
      s"captures ${c.jsClassCaptures.map(_.map(print))} jsSuper ${c.jsSuperClass.map(print)} native ${c.jsNativeLoadSpec}")
    val members =
      c.fields.map(print) ++ c.methods.map(print) ++ c.jsConstructor.map(print) ++ c.jsMethodProps.map(print) ++
        c.jsNativeMembers.map(print) ++ c.topLevelExportDefs.map(print)
    var sorted = Vector.empty[String]
    members.foreach(m => sorted :+= m)
    (header ++ sorted.sorted).mkString("\n")

  def nir(file: Path): String =
    val defns = deserializeBinary(VirtualDirectory.local(file.getParent), file.getFileName)
    defns.map(_.show).sorted.mkString("\n")

  /** The sections of a `TastyPrinter` listing, addresses and references replaced by `N`. */
  def tastySections(listing: String): (Vector[String], Vector[String]) =
    val lines = listing.linesIterator.map(_.replaceFirst("^\\s*\\d+: ?", "").replaceAll("\\b\\d+\\b", "N")).toVector
    val names = lines.dropWhile(!_.startsWith("Names (")).drop(1).takeWhile(!_.startsWith("Trees ("))
    (names.sorted, lines.dropWhile(!_.startsWith("Trees (")))
