package sweep

import java.io.{ByteArrayOutputStream, OutputStream, PrintStream}
import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.net.URLClassLoader
import java.nio.file.{Path, Paths}

case class Diag(level: Int, file: String, line: Int, message: String):
  override def toString = s"${List("info", "warn", "error").lift(level).getOrElse(level)} $file:$line: $message"

/** One compile: the diagnostics and whether it failed, or why it did not finish. */
case class Result(errors: Boolean, diags: List[Diag], crash: Option[String], fatal: Boolean)

/** A dotc in its own class loader (only the JDK as parent), driven through `Main.process` with a
 *  `SimpleReporter` proxy, on a thread with a big stack.
 */
class Compiler(val name: String, classpath: List[Path]):
  private var loader: URLClassLoader | Null = null
  private var process: (Array[String] => Result) | Null = null

  def recycle(): Unit =
    if loader != null then loader.nn.close()
    loader = null
    process = null

  /** `TastyPrinter`'s listing of a .tasty file, without colours. */
  def printTasty(bytes: Array[Byte]): String =
    val c = loader.nn.loadClass("dotty.tools.dotc.core.tasty.TastyPrinter")
    val printer = c.getConstructor(classOf[Array[Byte]]).newInstance(bytes)
    // a printer crash only loses the `same-names` hint and the excerpt
    try c.getMethod("showContents").invoke(printer).asInstanceOf[String].replaceAll("\u001b\\[[0-9;]*m", "")
    catch case e: InvocationTargetException => s"TastyPrinter failed: ${e.getCause}"

  private def load(): Array[String] => Result =
    val l = URLClassLoader(classpath.map(_.toUri.toURL).toArray, ClassLoader.getPlatformClassLoader)
    loader = l
    val main = l.loadClass("dotty.tools.dotc.Main$")
    val module = main.getField("MODULE$").get(null)
    val iface = l.loadClass("dotty.tools.dotc.interfaces.SimpleReporter")
    val callback = l.loadClass("dotty.tools.dotc.interfaces.CompilerCallback")
    val run = main.getMethod("process", classOf[Array[String]], iface, callback)
    val result = l.loadClass("dotty.tools.dotc.interfaces.ReporterResult")
    val hasErrors = result.getMethod("hasErrors")
    val diag = l.loadClass("dotty.tools.dotc.interfaces.Diagnostic")
    val message = diag.getMethod("message")
    val level = diag.getMethod("level")
    val position = diag.getMethod("position")
    val pos = l.loadClass("dotty.tools.dotc.interfaces.SourcePosition")
    val line = pos.getMethod("line")
    val source = pos.getMethod("source")
    val path = l.loadClass("dotty.tools.dotc.interfaces.SourceFile").getMethod("path")
    args =>
      val diags = List.newBuilder[Diag]
      val handler: InvocationHandler = (self: Object, m: Method, a: Array[Object]) =>
        m.getName match
          case "report" =>
            val d = a(0)
            val p = position.invoke(d).asInstanceOf[java.util.Optional[Object]]
            val (file, ln) = if p.isPresent then (path.invoke(source.invoke(p.get)).toString, line.invoke(p.get).asInstanceOf[Int] + 1) else ("", 0)
            diags.synchronized(diags += Diag(level.invoke(d).asInstanceOf[Int], file, ln, message.invoke(d).asInstanceOf[String]))
            null
          case "hashCode" => Int.box(System.identityHashCode(self))
          case "equals" => Boolean.box(self eq a(0))
          case _ => "sweep reporter"
      val reporter = Proxy.newProxyInstance(l, Array(iface), handler)
      val r = run.invoke(module, args, reporter, null)
      Result(hasErrors.invoke(r).asInstanceOf[Boolean], diags.result(), None, fatal = false)

  def compile(args: List[String], timeoutSeconds: Int): Result =
    if process == null then process = load()
    val f = process.nn
    var result: Result | Null = null
    val task: Runnable = () =>
      Thread.currentThread.setContextClassLoader(loader)
      result =
        try f(args.toArray)
        catch
          case e: Throwable =>
            var c: Throwable = e match
              case i: InvocationTargetException => i.getCause
              case _ => e
            val fatal = c.isInstanceOf[OutOfMemoryError]
            val trace = c.getStackTrace.take(8).map(s => s"  at $s").mkString("\n")
            while c.getCause != null && c.getCause != c do c = c.getCause
            Result(true, Nil, Some(s"$c\n$trace"), fatal)
    val t = Thread(null, task, s"$name-compile", 256L << 20)
    t.setDaemon(true)
    t.start()
    t.join(timeoutSeconds * 1000L)
    if t.isAlive then Result(true, Nil, Some(s"timeout after ${timeoutSeconds}s"), fatal = true)
    else result.nn

/** The compilers print to stdout/stderr (crash reports, -Xprint): kept per unit, not on the console. The
 *  buffer is inherited by the threads the unit starts. Installed before any compiler is loaded, so that their
 *  `scala.Console` sees these streams too.
 */
object Console:
  val out: PrintStream = System.out
  private val buffer = InheritableThreadLocal[ByteArrayOutputStream | Null]()
  private val stream = PrintStream(new OutputStream:
    def write(b: Int): Unit =
      val o = buffer.get
      if o != null && o.size < 100000 then o.write(b)
    override def write(b: Array[Byte], off: Int, len: Int): Unit =
      val o = buffer.get
      if o != null && o.size < 100000 then o.write(b, off, len)
  , true, "UTF-8")
  def install(): Unit =
    System.setOut(stream)
    System.setErr(stream)
  def capture(op: => Unit): Unit =
    buffer.set(ByteArrayOutputStream())
    op
  def captured: String = buffer.get.nn.toString("UTF-8")

object Jars:
  private def path(s: String): Path =
    // fetch-jars.sh writes Git Bash paths (/c/...) on Windows
    val w = if s.matches("/[a-zA-Z]/.*") && System.getProperty("os.name").startsWith("Windows") then s"${s(1)}:${s.drop(2)}" else s
    Paths.get(w).normalize
  def list(file: Path): List[Path] =
    Discovery.read(file).split("[\r\n;]+|:(?=/)").toList.map(_.trim).filter(_.nonEmpty).map(path)
