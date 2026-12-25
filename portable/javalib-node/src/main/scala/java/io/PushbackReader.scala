package java.io

class PushbackReader(underlying: Reader, size: Int) extends FilterReader(underlying):
  def this(in: Reader) = this(in, 1)
  private val buf = new Array[Char](size)
  private var pos = size

  override def read(): Int =
    if pos < size then { val c = buf(pos); pos += 1; c } else underlying.read()
  override def read(cbuf: Array[Char], off: Int, len: Int): Int =
    if len == 0 then 0
    else if pos < size then
      val n = math.min(len, size - pos)
      System.arraycopy(buf, pos, cbuf, off, n)
      pos += n
      // as on the JVM, filled up from the underlying reader
      if n < len then n + math.max(0, underlying.read(cbuf, off + n, len - n)) else n
    else underlying.read(cbuf, off, len)
  def unread(c: Int): Unit =
    if pos == 0 then throw new IOException("Pushback buffer overflow")
    pos -= 1
    buf(pos) = c.toChar
  override def ready(): Boolean = pos < size || underlying.ready()
  override def markSupported(): Boolean = false
