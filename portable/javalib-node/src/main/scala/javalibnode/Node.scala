package javalibnode

import scala.scalajs.js
import scala.scalajs.js.annotation.*
import scala.scalajs.js.typedarray.*

/** Facades over Node's synchronous APIs: the only place that touches Node.
 *  Everything else in this project is plain JDK API written against these. */
@js.native @JSImport("fs", JSImport.Namespace)
private[javalibnode] object FsNative extends js.Object:
  def readFileSync(path: String): Uint8Array = js.native
  def writeFileSync(path: String, data: ArrayBufferView): Unit = js.native
  def appendFileSync(path: String, data: ArrayBufferView): Unit = js.native
  def statSync(path: String, options: js.Object): js.UndefOr[Stats] = js.native
  def readdirSync(path: String): js.Array[String] = js.native
  def mkdirSync(path: String, options: js.Object): js.Any = js.native
  def unlinkSync(path: String): Unit = js.native
  def rmdirSync(path: String): Unit = js.native
  def renameSync(from: String, to: String): Unit = js.native
  def realpathSync(path: String): String = js.native
  def utimesSync(path: String, atime: Double, mtime: Double): Unit = js.native
  def openSync(path: String, flags: String): Int = js.native
  def writeSync(fd: Int, data: ArrayBufferView, offset: Int, length: Int): Int = js.native
  def closeSync(fd: Int): Unit = js.native

@js.native
private[javalibnode] trait Stats extends js.Object:
  val size: Double = js.native
  val mtimeMs: Double = js.native
  def isFile(): Boolean = js.native
  def isDirectory(): Boolean = js.native

@js.native @JSImport("path", JSImport.Namespace)
private[javalibnode] object PathNative extends js.Object:
  val sep: String = js.native
  val delimiter: String = js.native
  def isAbsolute(p: String): Boolean = js.native
  def resolve(parts: String*): String = js.native

@js.native @JSImport("zlib", JSImport.Namespace)
private[javalibnode] object ZlibNative extends js.Object:
  def inflateRawSync(data: ArrayBufferView): Uint8Array = js.native

/** Scala-level view of the file system. Node errors (`code`: ENOENT, ...) become JDK exceptions. */
object Fs:
  val sep: String = PathNative.sep
  val separatorChar: Char = sep.charAt(0)

  /** `p`, unless it is a Windows UNC path (`\\server\share`): the path classes here would silently drop one
   *  of its leading separators and name another file.
   */
  def rejectUnc(p: String): String =
    def isSep(c: Char) = c == '\\' || c == '/'
    if separatorChar == '\\' && p != null && p.length >= 2 && isSep(p.charAt(0)) && isSep(p.charAt(1)) then
      throw new IllegalArgumentException("UNC paths are not supported: " + p)
    p
  val pathSeparator: String = PathNative.delimiter

  def cwd: String = js.Dynamic.global.process.cwd().asInstanceOf[String]
  private val windows = separatorChar == '\\'

  private def hasDrive(p: String): Boolean = p.length >= 2 && p.charAt(1) == ':' && p.charAt(0).isLetter

  /** The length of `p`'s root as java.io.File counts it (`p` with the host's separators): `C:\`, `C:` or `\`. */
  def prefixLength(p: String): Int =
    if windows && hasDrive(p) then (if p.length > 2 && p.charAt(2) == '\\' then 3 else 2)
    else if p.nonEmpty && p.charAt(0) == separatorChar then 1
    else 0

  /** As on the JVM, and unlike Node: on Windows `\dir` and `C:dir` are relative. */
  def isAbsolute(p: String): Boolean =
    if windows then p.length >= 3 && hasDrive(p) && (p.charAt(2) == '\\' || p.charAt(2) == '/')
    else PathNative.isAbsolute(p)

  /** `p` (with the host's separators) made absolute against the current directory, as File.getAbsolutePath does:
   *  `..` is kept.
   */
  def absolute(p: String): String =
    def in(dir: String, rest: String): String =
      if rest.isEmpty then dir else if dir.endsWith(sep) then dir + rest else dir + sep + rest
    if isAbsolute(p) then p
    else if !windows then in(cwd, p)
    else if hasDrive(p) then // the current directory of that drive
      val drive = p.substring(0, 2)
      in(if cwd.regionMatches(true, 0, drive, 0, 2) then cwd else PathNative.resolve(drive), p.substring(2))
    else if p.startsWith(sep) then cwd.substring(0, 2) + p
    else in(cwd, p)

  /** Lexical normalization of an absolute path: `.` and `..` resolved. */
  def normalizeAbsolute(p: String): String = PathNative.resolve(p)

  /** Order of two path strings: Windows file names ignore case. */
  def compare(a: String, b: String): Int = if windows then a.compareToIgnoreCase(b) else a.compareTo(b)
  def same(a: String, b: String): Boolean = if windows then a.equalsIgnoreCase(b) else a == b
  def hash(p: String): Int = if windows then p.toLowerCase.hashCode else p.hashCode

  private val noThrow = js.Dynamic.literal(throwIfNoEntry = false)

  private def stat(p: String): Option[Stats] =
    try FsNative.statSync(p, noThrow).toOption catch case _: js.JavaScriptException => None

  def exists(p: String): Boolean = stat(p).isDefined
  def isFile(p: String): Boolean = stat(p).exists(_.isFile())
  def isDirectory(p: String): Boolean = stat(p).exists(_.isDirectory())
  def size(p: String): Long = stat(p).fold(0L)(_.size.toLong)
  def mtime(p: String): Long = stat(p).fold(0L)(_.mtimeMs.toLong)

  def toBytes(a: Uint8Array): Array[Byte] =
    int8Array2ByteArray(new Int8Array(a.buffer, a.byteOffset, a.length))

  def readFile(p: String): Array[Byte] = wrap(p)(toBytes(FsNative.readFileSync(p)))

  def writeFile(p: String, data: Array[Byte], append: Boolean): Unit = wrap(p) {
    val view = byteArray2Int8Array(data)
    if append then FsNative.appendFileSync(p, view) else FsNative.writeFileSync(p, view)
  }

  def list(p: String): Array[String] = wrap(p)(FsNative.readdirSync(p).toArray)

  def mkdir(p: String): Unit = wrap(p)(FsNative.mkdirSync(p, js.Dynamic.literal()))
  def mkdirs(p: String): Unit = wrap(p)(FsNative.mkdirSync(p, js.Dynamic.literal(recursive = true)))
  def delete(p: String): Unit =
    wrap(p)(if isDirectory(p) then FsNative.rmdirSync(p) else FsNative.unlinkSync(p))
  def rename(from: String, to: String): Unit = wrap(from)(FsNative.renameSync(from, to))
  def realpath(p: String): String = wrap(p)(FsNative.realpathSync(p))
  def setMtime(p: String, millis: Long): Unit =
    wrap(p)(FsNative.utimesSync(p, millis / 1000.0, millis / 1000.0))

  def openForWrite(p: String, append: Boolean): Int = wrap(p)(FsNative.openSync(p, if append then "a" else "w"))
  def write(fd: Int, b: Array[Byte], off: Int, len: Int): Unit =
    val view = byteArray2Int8Array(b)
    var done = 0
    while done < len do done += FsNative.writeSync(fd, view, off + done, len - done)
  def close(fd: Int): Unit = FsNative.closeSync(fd)

  def inflateRaw(data: Array[Byte]): Array[Byte] =
    toBytes(ZlibNative.inflateRawSync(byteArray2Int8Array(data)))

  /** Run a Node call, translating its error into the JDK exception javac-compiled callers expect. */
  def wrap[T](p: String)(body: => T): T =
    try body
    catch
      case e: js.JavaScriptException =>
        val code = e.exception.asInstanceOf[js.Dynamic].code.asInstanceOf[js.UndefOr[String]].toOption
        code match
          case Some("ENOENT") => throw new java.nio.file.NoSuchFileException(p)
          case Some("EEXIST") => throw new java.nio.file.FileAlreadyExistsException(p)
          case _ => throw new java.io.IOException(p + ": " + e.getMessage)
