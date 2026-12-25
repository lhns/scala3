package sweep

import java.nio.file.{Files, Path}
import java.util.concurrent.TimeUnit
import scala.concurrent.{Await, ExecutionContext}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import org.scalajs.linker.{PathIRContainer, PathOutputDirectory, StandardImpl}
import org.scalajs.linker.interface.*
import org.scalajs.logging.{Level, Logger}

/** Why a compiler's output of a run test did not get as far as matching: the stage that failed. */
case class Failed(stage: String, detail: String, timeout: Boolean = false)

/** T2: links one compiler's output as upstream's `ScalaJSLink` does (checkIR, `Test.main`, a script), runs it
 *  with node and compares the output with the check file as `FileDiff` does. One instance per thread.
 */
class Runner(libraries: List[Path]):
  private val cache = Runner.irFiles.newCache

  private def link(dirs: List[Path], dest: Path, compliant: Boolean): Either[Failed, Path] =
    given ExecutionContext = ExecutionContext.global
    val messages = StringBuilder()
    val logger = new Logger:
      def keep(s: String) = messages.synchronized(if messages.length < 4000 then messages.append(s).append('\n'))
      def log(level: Level, message: => String): Unit = if level >= Level.Warn then keep(message)
      def trace(t: => Throwable): Unit = keep(t.toString)
    val checked = CheckedBehavior.Compliant
    val semantics =
      if !compliant then Semantics.Defaults
      else Semantics.Defaults.withAsInstanceOfs(checked).withArrayIndexOutOfBounds(checked).withArrayStores(checked)
        .withNegativeArraySizes(checked).withNullPointers(checked).withStringIndexOutOfBounds(checked).withModuleInit(checked)
    try
      val config = StandardConfig().withCheckIR(true).withSourceMap(false).withBatchMode(true).withSemantics(semantics)
      val main = List(ModuleInitializer.mainMethodWithArgs("Test", "main", Nil))
      Files.createDirectories(dest)
      val report = Await.result(
        PathIRContainer.fromClasspath(dirs ++ libraries).map(_._1).flatMap(cache.cached)
          .flatMap(StandardImpl.linker(config).link(_, main, PathOutputDirectory(dest), logger)),
        180.seconds)
      Right(dest.resolve(report.publicModules.head.jsFileName))
    catch case e: Throwable =>
      // a linker that runs out of memory may never complete its future: our trouble, not a verdict on the output
      if e.isInstanceOf[OutOfMemoryError] || e.isInstanceOf[java.util.concurrent.TimeoutException] then throw e
      Left(Failed("link", s"$e\n$messages".take(3000)))

  /** Compiled output to verdict: None if it passes, with what it printed. */
  def apply(dirs: List[Path], dir: Path, compliant: Boolean, check: Option[Path], timeoutSeconds: Int): (Option[Failed], String) =
    link(dirs, dir.resolve("js"), compliant) match
      case Left(f) => (Some(f), "")
      case Right(js) =>
        val (out, err) = (dir.resolve("stdout"), dir.resolve("stderr"))
        val p = ProcessBuilder("node", "--max-old-space-size=2048", js.toString)
          .directory(dir.toFile).redirectOutput(out.toFile).redirectError(err.toFile).start()
        p.getOutputStream.close()
        val done = p.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if !done then
          p.destroyForcibly()
          p.waitFor()
        // upstream's JSRun: stderr, then stdout
        def head(f: Path) =
          val in = Files.newInputStream(f)
          try new String(in.readNBytes(1 << 20), "UTF-8")
          finally in.close()
        val printed = head(err) + head(out)
        if !done then (Some(Failed("run", s"timeout after ${timeoutSeconds}s\n${printed.take(1000)}", timeout = true)), printed)
        else if p.exitValue != 0 then
          // the reason is near the end (node prints the failing source line first) or at the first error
          val lines = printed.linesIterator.map(_.take(200)).toList
          val error = lines.filter(_.matches(".*(Error|Exception)\\b.*")).take(4)
          (Some(Failed("run", s"exit ${p.exitValue}\n${(error ++ lines.takeRight(8)).mkString("\n")}")), printed)
        else (check.flatMap(Runner.diff(printed, _)).map(Failed("output", _)), printed)

object Runner:
  /** Shared by all caches, so the libraries' IR is read once. */
  private lazy val irFiles = StandardImpl.irFileCache()

  /** `FileDiff.check`: the same number of lines, `\` also matching `/` on Windows. */
  def diff(printed: String, check: Path): Option[String] =
    val actual = printed.linesIterator.toVector
    val expected = Discovery.read(check).linesIterator.toVector
    def matches(a: String, e: String) = a == e || java.io.File.separatorChar == '\\' && a.replace('\\', '/') == e
    val i = actual.zipAll(expected, null, null).indexWhere((a, e) => a == null || e == null || !matches(a, e))
    Option.when(i >= 0):
      def at(l: Vector[String]) = l.lift(i).fold("<end>")(_.take(300))
      s"line $i of ${actual.size} (check has ${expected.size})\n  actual: ${at(actual)}\n  check: ${at(expected)}"
