package dotty.tools.portable

import java.io.{OutputStream, PrintStream}
import scala.scalajs.js
import scala.scalajs.js.typedarray.*

/** Node entry point: `node compiler.js <dotc args>`. Bypasses `dotc.Main`, which starts a
 *  big-stack thread (a JS gap, see docs/js-link-inventory.md). */
object PortableDotcMain:
  /** Bytes straight to a Node stream. Scala.js's `System.out`/`err` print `char`s with `console.log`, but
   *  dotc's reporter wraps them (`PrintWriter(Console.err)`) and so hands them UTF-8 bytes, which the
   *  console stream then reads as Latin-1: every non-ASCII character in a diagnostic came out garbled.
   */
  private final class NodeStream(stream: js.Dynamic) extends OutputStream:
    def write(b: Int): Unit = write(Array(b.toByte), 0, 1)
    override def write(bytes: Array[Byte], off: Int, len: Int): Unit =
      val copy = new Int8Array(len)
      var i = 0
      while i < len do { copy(i) = bytes(off + i); i += 1 }
      stream.write(js.Dynamic.global.Buffer.from(copy.buffer))

  def main(args: Array[String]): Unit =
    val process = js.Dynamic.global.process
    // before anything touches `Console`, which captures `System.out/err` on first use
    System.setOut(new PrintStream(new NodeStream(process.stdout), true, "UTF-8"))
    System.setErr(new PrintStream(new NodeStream(process.stderr), true, "UTF-8"))
    val argv = process.argv.asInstanceOf[js.Array[String]]
    val reporter = dotty.tools.dotc.Main.process(argv.drop(2).toArray)
    process.exitCode = if reporter.hasErrors then 1 else 0
