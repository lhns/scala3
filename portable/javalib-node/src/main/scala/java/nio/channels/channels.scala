package java.nio.channels

import java.io.{IOException, InputStream, OutputStream}
import java.nio.ByteBuffer

trait Channel extends java.io.Closeable:
  def isOpen(): Boolean
  def close(): Unit

trait WritableByteChannel extends Channel:
  def write(src: ByteBuffer): Int

class ClosedChannelException extends IOException
class ClosedByInterruptException extends ClosedChannelException

object Channels:
  def newChannel(out: OutputStream): WritableByteChannel = new WritableByteChannel:
    private var open = true
    def isOpen(): Boolean = open
    def write(src: ByteBuffer): Int =
      val n = src.remaining()
      val a = new Array[Byte](n)
      src.get(a)
      out.write(a, 0, n)
      n
    def close(): Unit = { open = false; out.close() }

  def newOutputStream(ch: WritableByteChannel): OutputStream = new OutputStream:
    def write(b: Int): Unit = write(Array(b.toByte), 0, 1)
    override def write(b: Array[Byte], off: Int, len: Int): Unit =
      ch.write(ByteBuffer.wrap(b, off, len))
    override def close(): Unit = ch.close()
