package java.util.zip

import java.io.*
import java.util.{Date, Enumeration}
import javalibnode.Fs

class ZipException(msg: String) extends IOException(msg):
  def this() = this(null)

class ZipEntry(private var name: String) extends Cloneable:
  private[zip] var size: Long = -1
  private[zip] var csize: Long = -1
  private[zip] var crc: Long = -1
  private[zip] var time: Long = -1
  private[zip] var method: Int = -1
  private[zip] var extra: Array[Byte] = null
  private[zip] var comment: String = null
  private[zip] var localOffset: Long = 0

  def this(e: ZipEntry) =
    this(e.name)
    size = e.size; csize = e.csize; crc = e.crc; time = e.time; method = e.method

  def getName(): String = name
  def isDirectory(): Boolean = name.endsWith("/")
  def getSize(): Long = size
  def setSize(s: Long): Unit = size = s
  def getCompressedSize(): Long = csize
  def setCompressedSize(s: Long): Unit = csize = s
  def getCrc(): Long = crc
  def setCrc(c: Long): Unit = crc = c
  def getTime(): Long = time
  def setTime(t: Long): Unit = time = t
  def getMethod(): Int = method
  def setMethod(m: Int): Unit = method = m
  def getExtra(): Array[Byte] = extra
  def setExtra(e: Array[Byte]): Unit = extra = e
  def getComment(): String = comment
  def setComment(c: String): Unit = comment = c
  override def hashCode(): Int = name.hashCode
  override def toString(): String = name

object ZipEntry:
  final val STORED = 0
  final val DEFLATED = 8

/** Reads a zip archive held in memory: central directory parsed here, entries inflated by Node's zlib. */
private[java] final class ZipArchiveBytes(bytes: Array[Byte]):
  private def u16(o: Int): Int = (bytes(o) & 0xff) | ((bytes(o + 1) & 0xff) << 8)
  private def u32(o: Int): Long = (u16(o) | (u16(o + 2) << 16)).toLong & 0xffffffffL

  val entries: Array[ZipEntry] =
    var eocd = bytes.length - 22
    while eocd >= 0 && u32(eocd) != 0x06054b50L do eocd -= 1
    if eocd < 0 then throw new ZipException("zip END header not found")
    // ZIP64 moves a value that does not fit into a record of its own and leaves all ones behind
    def zip64(): Nothing = throw new ZipException("ZIP64 archives are not supported")
    val count = u16(eocd + 10)
    if count == 0xffff || u32(eocd + 16) == 0xffffffffL then zip64()
    var p = u32(eocd + 16).toInt
    val out = new Array[ZipEntry](count)
    var i = 0
    while i < count do
      if u32(p) != 0x02014b50L then throw new ZipException("invalid CEN header")
      val nameLen = u16(p + 28); val extraLen = u16(p + 30); val commentLen = u16(p + 32)
      val e = new ZipEntry(new String(bytes, p + 46, nameLen, "UTF-8"))
      e.method = u16(p + 10)
      e.time = dosToMillis(u16(p + 14), u16(p + 12))
      e.crc = u32(p + 16)
      e.csize = u32(p + 20)
      e.size = u32(p + 24)
      e.localOffset = u32(p + 42)
      if e.csize == 0xffffffffL || e.size == 0xffffffffL || e.localOffset == 0xffffffffL then zip64()
      out(i) = e
      p += 46 + nameLen + extraLen + commentLen
      i += 1
    out

  def read(e: ZipEntry): Array[Byte] =
    val o = e.localOffset.toInt
    if u32(o) != 0x04034b50L then throw new ZipException("invalid LOC header")
    val start = o + 30 + u16(o + 26) + u16(o + 28)
    val data = java.util.Arrays.copyOfRange(bytes, start, start + e.csize.toInt)
    e.method match
      case ZipEntry.STORED => data
      case ZipEntry.DEFLATED => Fs.inflateRaw(data)
      case m => throw new ZipException("unsupported compression method " + m)

  // the deprecated constructor takes local time, as the DOS format does, and Scala.js has no GregorianCalendar
  @scala.annotation.nowarn("cat=deprecation")
  private def dosToMillis(date: Int, time: Int): Long =
    new Date(((date >> 9) & 0x7f) + 80, ((date >> 5) & 0xf) - 1, date & 0x1f,
      (time >> 11) & 0x1f, (time >> 5) & 0x3f, (time & 0x1f) * 2).getTime

class ZipFile(file: File) extends Closeable:
  def this(name: String) = this(new File(name))

  private var archive: ZipArchiveBytes =
    if !file.exists() then throw new java.nio.file.NoSuchFileException(file.getPath())
    else new ZipArchiveBytes(Fs.readFile(file.getPath()))
  private lazy val byName: Map[String, ZipEntry] = archive.entries.map(e => e.getName() -> e).toMap

  def getName(): String = file.getPath()
  def size(): Int = archive.entries.length
  def entries(): Enumeration[? <: ZipEntry] =
    val it = archive.entries.iterator
    new Enumeration[ZipEntry]:
      def hasMoreElements(): Boolean = it.hasNext
      def nextElement(): ZipEntry = it.next()
  def getEntry(name: String): ZipEntry = byName.getOrElse(name, null)
  def getInputStream(entry: ZipEntry): InputStream = new ByteArrayInputStream(archive.read(entry))
  def close(): Unit = ()

class CRC32 extends Checksum:
  private var crc = 0xffffffff
  def update(b: Int): Unit = crc = CRC32.table((crc ^ b) & 0xff) ^ (crc >>> 8)
  def update(b: Array[Byte], off: Int, len: Int): Unit =
    var i = off
    while i < off + len do { update(b(i) & 0xff); i += 1 }
  def update(b: Array[Byte]): Unit = update(b, 0, b.length)
  def getValue(): Long = (~crc).toLong & 0xffffffffL
  def reset(): Unit = crc = 0xffffffff

object CRC32:
  private val table: Array[Int] = Array.tabulate(256) { n =>
    var c = n
    var k = 0
    while k < 8 do { c = if (c & 1) != 0 then 0xedb88320 ^ (c >>> 1) else c >>> 1; k += 1 }
    c
  }

trait Checksum:
  def update(b: Int): Unit
  def update(b: Array[Byte], off: Int, len: Int): Unit
  def getValue(): Long
  def reset(): Unit

/** Writing archives is not needed to compile to a directory. */
class ZipOutputStream(out: OutputStream) extends FilterOutputStream(out):
  private def unsupported: Nothing = throw new UnsupportedOperationException("not supported on Scala.js: writing jar/zip files")
  def putNextEntry(e: ZipEntry): Unit = unsupported
  def closeEntry(): Unit = unsupported
  def setMethod(m: Int): Unit = unsupported
  def setLevel(l: Int): Unit = unsupported
  override def write(b: Int): Unit = unsupported
  override def write(b: Array[Byte], off: Int, len: Int): Unit = unsupported
