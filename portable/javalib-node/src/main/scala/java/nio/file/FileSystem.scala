package java.nio.file

import java.net.URI

abstract class FileSystem extends java.io.Closeable:
  def isOpen(): Boolean
  def getPath(first: String, more: Array[String]): Path
  def getRootDirectories(): java.lang.Iterable[Path]
  def getSeparator(): String
  def close(): Unit

/** Only the default (host) file system exists; zip file systems are not supported on Scala.js. */
object FileSystems:
  private object Default extends FileSystem:
    def isOpen(): Boolean = true
    def getPath(first: String, more: Array[String]): Path = Paths.get(first, more)
    def getRootDirectories(): java.lang.Iterable[Path] =
      val roots = if javalibnode.Fs.separatorChar == '\\' then Seq("C:\\") else Seq("/")
      val l = new java.util.ArrayList[Path]
      roots.foreach(r => l.add(Paths.get(r, Array.empty[String])))
      l
    def getSeparator(): String = javalibnode.Fs.sep
    def close(): Unit = throw new UnsupportedOperationException()

  def getDefault(): FileSystem = Default
  def getFileSystem(uri: URI): FileSystem =
    if uri.getScheme == "file" then Default
    else throw new FileSystemNotFoundException("Provider \"" + uri.getScheme + "\" not installed")
  def newFileSystem(uri: URI, env: java.util.Map[String, _]): FileSystem =
    throw new UnsupportedOperationException("not supported on Scala.js: zip file systems (" + uri + ")")
  def newFileSystem(path: Path, loader: ClassLoader): FileSystem =
    throw new UnsupportedOperationException("not supported on Scala.js: zip file systems (" + path + ")")
