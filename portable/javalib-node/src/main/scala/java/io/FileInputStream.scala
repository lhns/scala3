package java.io

import javalibnode.Fs

/** Reads the whole file on open (a compile only reads small inputs sequentially). */
class FileInputStream(file: File) extends InputStream:
  def this(name: String) = this(new File(name))

  private val bytes: Array[Byte] =
    if !file.isFile() then throw new FileNotFoundException(file.getPath() + (if file.exists() then " (Is a directory)" else " (No such file or directory)"))
    else Fs.readFile(file.getPath())
  private var pos = 0
  private var markPos = 0

  override def read(): Int =
    if pos >= bytes.length then -1 else { val b = bytes(pos) & 0xff; pos += 1; b }
  override def read(b: Array[Byte], off: Int, len: Int): Int =
    if len == 0 then 0
    else if pos >= bytes.length then -1
    else
      val n = math.min(len, bytes.length - pos)
      System.arraycopy(bytes, pos, b, off, n)
      pos += n
      n
  override def available(): Int = bytes.length - pos
  override def skip(n: Long): Long =
    val k = math.max(0L, math.min(n, (bytes.length - pos).toLong)).toInt
    pos += k
    k
  override def markSupported(): Boolean = true
  override def mark(readlimit: Int): Unit = markPos = pos
  override def reset(): Unit = pos = markPos
  override def close(): Unit = ()
