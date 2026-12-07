package java.nio.file

import java.io.*
import java.nio.charset.Charset
import java.nio.file.attribute.*
import java.util.stream.Stream
import javalibnode.Fs

object Files:
  private def s(p: Path): String = p.toString()

  def exists(path: Path, options: Array[LinkOption]): Boolean = Fs.exists(s(path))
  def notExists(path: Path, options: Array[LinkOption]): Boolean = !Fs.exists(s(path))
  def isDirectory(path: Path, options: Array[LinkOption]): Boolean = Fs.isDirectory(s(path))
  def isRegularFile(path: Path, options: Array[LinkOption]): Boolean = Fs.isFile(s(path))
  def isReadable(path: Path): Boolean = Fs.exists(s(path))
  def isWritable(path: Path): Boolean = Fs.exists(s(path))
  def isSymbolicLink(path: Path): Boolean = false
  def size(path: Path): Long =
    if !Fs.exists(s(path)) then throw new NoSuchFileException(s(path)) else Fs.size(s(path))
  def getLastModifiedTime(path: Path, options: Array[LinkOption]): FileTime =
    if !Fs.exists(s(path)) then throw new NoSuchFileException(s(path))
    else FileTime.fromMillis(Fs.mtime(s(path)))

  def readAttributes[A <: BasicFileAttributes](path: Path, tpe: Class[A], options: Array[LinkOption]): A =
    val p = s(path)
    if !Fs.exists(p) then throw new NoSuchFileException(p)
    val time = FileTime.fromMillis(Fs.mtime(p))
    val file = Fs.isFile(p)
    val dir = Fs.isDirectory(p)
    val sz = Fs.size(p)
    (new BasicFileAttributes:
      def lastModifiedTime(): FileTime = time
      def lastAccessTime(): FileTime = time
      def creationTime(): FileTime = time
      def isRegularFile(): Boolean = file
      def isDirectory(): Boolean = dir
      def isSymbolicLink(): Boolean = false
      def isOther(): Boolean = false
      def size(): Long = sz
      def fileKey(): Object = null).asInstanceOf[A]

  def newInputStream(path: Path, options: Array[OpenOption]): InputStream =
    if !Fs.exists(s(path)) then throw new NoSuchFileException(s(path))
    new FileInputStream(s(path))

  def newOutputStream(path: Path, options: Array[OpenOption]): OutputStream =
    val opts = options.toSet[OpenOption]
    val p = s(path)
    if opts.contains(StandardOpenOption.CREATE_NEW) && Fs.exists(p) then throw new FileAlreadyExistsException(p)
    if opts.nonEmpty && !opts.contains(StandardOpenOption.CREATE) && !opts.contains(StandardOpenOption.CREATE_NEW) && !Fs.exists(p) then
      throw new NoSuchFileException(p)
    try new FileOutputStream(p, opts.contains(StandardOpenOption.APPEND))
    catch case e: FileNotFoundException => throw new NoSuchFileException(p)

  def newBufferedWriter(path: Path, options: Array[OpenOption]): BufferedWriter =
    new BufferedWriter(new OutputStreamWriter(newOutputStream(path, options), "UTF-8"))
  def newBufferedWriter(path: Path, cs: Charset, options: Array[OpenOption]): BufferedWriter =
    new BufferedWriter(new OutputStreamWriter(newOutputStream(path, options), cs))
  def newBufferedReader(path: Path): BufferedReader =
    new BufferedReader(new InputStreamReader(newInputStream(path, Array.empty), "UTF-8"))

  def readAllBytes(path: Path): Array[Byte] = Fs.readFile(s(path))
  def readString(path: Path): String = new String(readAllBytes(path), "UTF-8")
  def readAllLines(path: Path): java.util.List[String] =
    val r = newBufferedReader(path)
    try
      val l = new java.util.ArrayList[String]
      var line = r.readLine()
      while line != null do { l.add(line); line = r.readLine() }
      l
    finally r.close()
  def lines(path: Path): Stream[String] =
    import scala.jdk.CollectionConverters.*
    Stream.of(readAllLines(path).asScala.toSeq)

  def write(path: Path, bytes: Array[Byte], options: Array[OpenOption]): Path =
    val out = newOutputStream(path, options)
    try out.write(bytes) finally out.close()
    path
  def writeString(path: Path, csq: CharSequence, options: Array[OpenOption]): Path =
    write(path, csq.toString.getBytes("UTF-8"), options)

  def createDirectory(dir: Path, attrs: Array[FileAttribute[_]]): Path =
    if Fs.exists(s(dir)) then throw new FileAlreadyExistsException(s(dir))
    Fs.mkdir(s(dir)); dir
  def createDirectories(dir: Path, attrs: Array[FileAttribute[_]]): Path =
    if Fs.isDirectory(s(dir)) then dir
    else if Fs.exists(s(dir)) then throw new FileAlreadyExistsException(s(dir))
    else { Fs.mkdirs(s(dir)); dir }
  def createFile(path: Path, attrs: Array[FileAttribute[_]]): Path =
    if Fs.exists(s(path)) then throw new FileAlreadyExistsException(s(path))
    Fs.writeFile(s(path), Array.emptyByteArray, append = false); path
  def delete(path: Path): Unit = Fs.delete(s(path))
  def deleteIfExists(path: Path): Boolean =
    if Fs.exists(s(path)) then { Fs.delete(s(path)); true } else false

  def list(dir: Path): Stream[Path] =
    if !Fs.isDirectory(s(dir)) then throw new NotDirectoryException(s(dir))
    Stream.of(Fs.list(s(dir)).toSeq.map(dir.resolve(_: String)))
  def walk(start: Path, options: Array[FileVisitOption]): Stream[Path] = walk(start, Int.MaxValue, options)
  def walk(start: Path, maxDepth: Int, options: Array[FileVisitOption]): Stream[Path] =
    def go(p: Path, depth: Int): Seq[Path] =
      if depth < maxDepth && Fs.isDirectory(s(p)) then p +: Fs.list(s(p)).toSeq.flatMap(n => go(p.resolve(n), depth + 1))
      else Seq(p)
    if !Fs.exists(s(start)) then throw new NoSuchFileException(s(start))
    Stream.of(go(start, 0))

class NotDirectoryException(file: String) extends FileSystemException(file)
