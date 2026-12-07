package java.io

class BufferedOutputStream(underlying: OutputStream, size: Int) extends FilterOutputStream(underlying):
  def this(out: OutputStream) = this(out, 8192)
  private val buf = new Array[Byte](size)
  private var count = 0

  private def flushBuffer(): Unit =
    if count > 0 then { underlying.write(buf, 0, count); count = 0 }
  override def write(b: Int): Unit =
    if count >= buf.length then flushBuffer()
    buf(count) = b.toByte
    count += 1
  override def write(b: Array[Byte], off: Int, len: Int): Unit =
    if len >= buf.length then { flushBuffer(); underlying.write(b, off, len) }
    else
      if len > buf.length - count then flushBuffer()
      System.arraycopy(b, off, buf, count, len)
      count += len
  override def flush(): Unit = { flushBuffer(); underlying.flush() }
  override def close(): Unit = { flush(); underlying.close() }
