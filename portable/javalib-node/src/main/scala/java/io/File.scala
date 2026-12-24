package java.io

import java.net.URI
import java.nio.file.Path
import javalibnode.Fs

/** java.io.File over Node's fs. Path strings are normalised as the JDK does (separators, duplicates, trailing). */
class File private (private val path: String, unused: Unit) extends Comparable[File] with Serializable:
  def this(pathname: String) = this(File.normalize(Fs.rejectUnc(pathname)), ())
  def this(parent: String, child: String) = this(File.join(parent, child), ())
  def this(parent: File, child: String) = this(File.join(if parent == null then null else parent.path, child), ())

  def getPath(): String = path
  def getName(): String = path.substring(path.lastIndexOf(File.separatorChar) + 1)
  def getParent(): String =
    val i = path.lastIndexOf(File.separatorChar)
    // the root of a drive keeps its separator: `C:\foo`'s parent is `C:\`, and `C:\` has none
    if i == 2 && File.separatorChar == '\\' && path.charAt(1) == ':' then (if path.length > 3 then path.substring(0, 3) else null)
    else if i > 0 then path.substring(0, i)
    else if i == 0 && path.length > 1 then path.substring(0, 1)
    else null
  def getParentFile(): File = getParent() match
    case null => null
    case p => new File(p)
  def isAbsolute(): Boolean = Fs.isAbsolute(path)
  def getAbsolutePath(): String =
    if isAbsolute() then path
    else if path.isEmpty then Fs.cwd
    else File.join(Fs.cwd, path)
  def getAbsoluteFile(): File = new File(getAbsolutePath())
  def getCanonicalPath(): String = if exists() then Fs.realpath(path) else getAbsolutePath()
  def getCanonicalFile(): File = new File(getCanonicalPath())

  def exists(): Boolean = Fs.exists(path)
  def isFile(): Boolean = Fs.isFile(path)
  def isDirectory(): Boolean = Fs.isDirectory(path)
  def canRead(): Boolean = exists()
  def canWrite(): Boolean = exists()
  def length(): Long = Fs.size(path)
  def lastModified(): Long = Fs.mtime(path)
  def setLastModified(time: Long): Boolean = attempt(Fs.setMtime(path, time))

  def list(): Array[String] = if isDirectory() then Fs.list(path) else null
  def listFiles(): Array[File] = list() match
    case null => null
    case names => names.map(new File(this, _))
  def listFiles(filter: FileFilter): Array[File] = listFiles() match
    case null => null
    case fs => fs.filter(filter.accept(_))

  def mkdir(): Boolean = attempt(Fs.mkdir(path))
  def mkdirs(): Boolean = !exists() && attempt(Fs.mkdirs(path))
  def delete(): Boolean = attempt(Fs.delete(path))
  def deleteOnExit(): Unit = ()
  def renameTo(dest: File): Boolean = attempt(Fs.rename(path, dest.path))
  def createNewFile(): Boolean =
    if exists() then false else attempt(Fs.writeFile(path, Array.emptyByteArray, append = false))

  def toPath(): Path = java.nio.file.NodePath.parse(path)
  def toURI(): URI =
    val abs = getAbsolutePath().replace(File.separatorChar, '/')
    val withSlash = (if isDirectory() && !abs.endsWith("/") then abs + "/" else abs)
    new URI("file", null, if withSlash.startsWith("/") then withSlash else "/" + withSlash, null)

  override def compareTo(other: File): Int = path.compareTo(other.path)
  override def equals(other: Any): Boolean = other match
    case f: File => path == f.path
    case _ => false
  override def hashCode(): Int = path.hashCode ^ 1234321
  override def toString(): String = path

  private def attempt(body: => Unit): Boolean =
    try { body; true } catch case _: IOException => false

object File:
  val separatorChar: Char = Fs.separatorChar
  val separator: String = Fs.sep
  val pathSeparatorChar: Char = Fs.pathSeparator.charAt(0)
  val pathSeparator: String = Fs.pathSeparator

  /** Collapse duplicate separators, accept `/` on Windows, drop a trailing separator (but not a root). */
  private def normalize(p: String): String =
    if p == null then throw new NullPointerException
    val sb = new java.lang.StringBuilder
    var prevSep = false
    var i = 0
    while i < p.length do
      val c = p.charAt(i)
      val isSep = c == separatorChar || c == '/'
      if isSep then { if !prevSep then sb.append(separatorChar) }
      else sb.append(c)
      prevSep = isSep
      i += 1
    var n = sb.length
    val minLen = if separatorChar == '\\' && n >= 3 && sb.charAt(1) == ':' then 3 else 1
    while n > minLen && sb.charAt(n - 1) == separatorChar do n -= 1
    sb.substring(0, n)

  private def join(parent: String, child: String): String =
    if child == null then throw new NullPointerException
    Fs.rejectUnc(if parent == null || parent.isEmpty then child else parent)
    if parent == null then normalize(child)
    else if parent.isEmpty then normalize(separator + child)
    else normalize(parent + separator + child)
