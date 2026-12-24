package java.io

import javalibnode.Fs

class FileOutputStream(file: File, append: Boolean) extends OutputStream:
  def this(file: File) = this(file, false)
  def this(name: String) = this(new File(name), false)
  def this(name: String, append: Boolean) = this(new File(name), append)

  private var fd: Int =
    try Fs.openForWrite(file.getPath(), append)
    catch case e: IOException => throw new FileNotFoundException(file.getPath() + " (" + e.getMessage + ")")

  override def write(b: Int): Unit = write(Array(b.toByte), 0, 1)
  override def write(b: Array[Byte]): Unit = write(b, 0, b.length)
  override def write(b: Array[Byte], off: Int, len: Int): Unit =
    if fd < 0 then throw new IOException("Stream Closed")
    Fs.write(fd, b, off, len)
  override def close(): Unit =
    if fd >= 0 then { Fs.close(fd); fd = -1 }
