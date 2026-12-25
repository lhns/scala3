package java.nio.file

import java.io.File
import java.net.URI
import java.util.Iterator
import javalibnode.Fs

/** A path as `root` + `names`, parsed with the platform separator (Node's `path.sep`). */
trait Path extends Comparable[Path] with java.lang.Iterable[Path]:
  def getFileSystem(): FileSystem
  def isAbsolute(): Boolean
  def getRoot(): Path
  def getFileName(): Path
  def getParent(): Path
  def getNameCount(): Int
  def getName(index: Int): Path
  def subpath(beginIndex: Int, endIndex: Int): Path
  def startsWith(other: Path): Boolean
  def startsWith(other: String): Boolean
  def endsWith(other: Path): Boolean
  def endsWith(other: String): Boolean
  def normalize(): Path
  def resolve(other: Path): Path
  def resolve(other: String): Path
  def resolveSibling(other: Path): Path
  def resolveSibling(other: String): Path
  def relativize(other: Path): Path
  def toUri(): URI
  def toAbsolutePath(): Path
  def toRealPath(options: Array[LinkOption]): Path
  def toFile(): File
  def compareTo(other: Path): Int
  override def iterator(): Iterator[Path]

object Path:
  def of(first: String, more: Array[String]): Path = Paths.get(first, more)
  def of(uri: URI): Path = Paths.get(uri)

object Paths:
  def get(first: String, more: Array[String]): Path =
    Fs.rejectUnc(first)
    val all = if more.isEmpty then first else (first +: more.filter(_.nonEmpty)).filter(_.nonEmpty).mkString(Fs.sep)
    NodePath.parse(all)
  def get(uri: URI): Path =
    if uri.getScheme != "file" then throw new FileSystemNotFoundException("Provider \"" + uri.getScheme + "\" not installed")
    val p = uri.getPath
    // file:///C:/dir on Windows
    NodePath.parse(if Fs.separatorChar == '\\' && p.matches("/[A-Za-z]:.*") then p.substring(1) else p)

class FileSystemNotFoundException(msg: String) extends RuntimeException(msg)

private[java] final class NodePath(val root: String, val names: Array[String]) extends Path:
  import NodePath.*

  def getFileSystem(): FileSystem = FileSystems.getDefault()
  def isAbsolute(): Boolean = Fs.isAbsolute(toString())
  def getRoot(): Path = if root.isEmpty then null else new NodePath(root, Array.empty)
  def getFileName(): Path =
    if names.isEmpty then (if root.isEmpty then this else null)
    else new NodePath("", Array(names.last))
  def getParent(): Path =
    if names.length > 1 then new NodePath(root, names.init)
    else if names.length == 1 && root.nonEmpty then new NodePath(root, Array.empty)
    else null
  def getNameCount(): Int = if names.isEmpty && root.isEmpty then 1 else names.length
  def getName(index: Int): Path =
    if index < 0 || index >= getNameCount() then throw new IllegalArgumentException
    if names.isEmpty then this else new NodePath("", Array(names(index)))
  def subpath(beginIndex: Int, endIndex: Int): Path = new NodePath("", names.slice(beginIndex, endIndex))
  def startsWith(other: Path): Boolean = other match
    case o: NodePath =>
      if o.isEmpty then isEmpty
      else Fs.same(root, o.root) && names.length >= o.names.length && sameNames(names.take(o.names.length), o.names)
    case _ => false
  def startsWith(other: String): Boolean = startsWith(parse(other))
  def endsWith(other: Path): Boolean = other match
    case o: NodePath =>
      if o.isEmpty then isEmpty
      else if o.root.nonEmpty then this == o
      else names.length >= o.names.length && sameNames(names.takeRight(o.names.length), o.names)
    case _ => false
  def endsWith(other: String): Boolean = endsWith(parse(other))

  private def isEmpty: Boolean = root.isEmpty && names.isEmpty
  private def sameNames(a: Array[String], b: Array[String]): Boolean =
    a.length == b.length && a.indices.forall(i => Fs.same(a(i), b(i)))

  def normalize(): Path =
    val out = scala.collection.mutable.ArrayBuffer.empty[String]
    for n <- names do
      if n == "." then ()
      else if n == ".." && out.nonEmpty && out.last != ".." then out.remove(out.length - 1)
      else if n == ".." && root.nonEmpty then ()
      else out += n
    new NodePath(root, out.toArray)

  def resolve(other: Path): Path = other match
    case o: NodePath =>
      if o.isAbsolute() then o
      else if o.names.isEmpty then this
      else if names.isEmpty && root.isEmpty then o
      else if o.root.isEmpty then new NodePath(root, names ++ o.names)
      // Windows: `\y` is taken on this path's drive, `C:y` below this path if that is on drive C
      else if o.root == "\\" then new NodePath(if root.length >= 2 then root.substring(0, 2) + o.root else o.root, o.names)
      else if root.regionMatches(true, 0, o.root, 0, 2) then new NodePath(root, names ++ o.names)
      else o
    case _ => throw new ClassCastException
  def resolve(other: String): Path = resolve(parse(other))
  def resolveSibling(other: Path): Path = getParent() match
    case null => other
    case p => p.resolve(other)
  def resolveSibling(other: String): Path = resolveSibling(parse(other))

  def relativize(other: Path): Path = other match
    case o: NodePath =>
      if !Fs.same(root, o.root) then throw new IllegalArgumentException("'other' is different type of Path")
      var i = 0
      while i < names.length && i < o.names.length && Fs.same(names(i), o.names(i)) do i += 1
      new NodePath("", Array.fill(names.length - i)("..") ++ o.names.drop(i))
    case _ => throw new ClassCastException

  // `file:///dir`, where File.toURI gives `file:/dir`; on POSIX the JDK also encodes what is not ASCII
  def toUri(): URI =
    val uri = new File(toAbsolutePath().toString()).toURI()
    val full = new URI(uri.getScheme, "", uri.getPath, null, null)
    if Fs.separatorChar == '/' then new URI(full.toASCIIString) else full
  def toAbsolutePath(): Path = if isAbsolute() then this else parse(Fs.absolute(toString()))
  def toRealPath(options: Array[LinkOption]): Path = parse(Fs.realpath(toString()))
  def toFile(): File = new File(toString())

  override def iterator(): Iterator[Path] =
    val it = (0 until getNameCount()).iterator.map(getName(_))
    new Iterator[Path]:
      def hasNext(): Boolean = it.hasNext
      def next(): Path = it.next()
  override def compareTo(other: Path): Int = Fs.compare(toString(), other.toString())
  override def equals(other: Any): Boolean = other match
    case o: NodePath => Fs.same(root, o.root) && sameNames(names, o.names)
    case _ => false
  override def hashCode(): Int = Fs.hash(toString())
  override def toString(): String = root + names.mkString(Fs.sep)

private[java] object NodePath:
  /** Split into root and names; `/` is also a separator on Windows. */
  def parse(s: String): NodePath =
    val win = Fs.separatorChar == '\\'
    val p = if win then s.replace('/', '\\') else s
    var rest = p
    var root = ""
    if win then
      if p.length >= 2 && p.charAt(1) == ':' && p.charAt(0).isLetter then
        root = p.substring(0, 2)
        rest = p.substring(2)
        if rest.startsWith("\\") then { root += "\\"; rest = rest.dropWhile(_ == '\\') }
      else if p.startsWith("\\") then { root = "\\"; rest = p.dropWhile(_ == '\\') }
    else if p.startsWith("/") then { root = "/"; rest = p.dropWhile(_ == '/') }
    if p.indexOf('\u0000') >= 0 then throw new InvalidPathException(s, "Nul character not allowed")
    new NodePath(root, rest.split(Fs.separatorChar).filter(_.nonEmpty))
