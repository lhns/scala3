package java.io

class BufferedWriter(underlying: Writer, size: Int) extends Writer:
  def this(out: Writer) = this(out, 8192)
  private val sb = new java.lang.StringBuilder
  private var closed = false

  override def write(c: Int): Unit = { sb.append(c.toChar); if sb.length >= size then flushBuffer() }
  override def write(cbuf: Array[Char], off: Int, len: Int): Unit =
    sb.append(cbuf, off, len)
    if sb.length >= size then flushBuffer()
  override def write(s: String, off: Int, len: Int): Unit =
    sb.append(s, off, off + len)
    if sb.length >= size then flushBuffer()
  def newLine(): Unit = write(System.lineSeparator())
  private def flushBuffer(): Unit =
    if sb.length > 0 then { underlying.write(sb.toString); sb.setLength(0) }
  override def flush(): Unit = { flushBuffer(); underlying.flush() }
  override def close(): Unit =
    if !closed then { closed = true; flush(); underlying.close() }
