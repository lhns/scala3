package sweep

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/** One unit of a tests/ directory, read the way upstream's vulpix reads it: a source file, or a
 *  directory whose files are compiled together, in separate ordered steps when they have `_N` suffixes.
 */
case class Step(files: List[Path], options: List[String])

/** `skip` is why the unit is not compiled at all; `check` and `compliant` matter for run tests. */
case class Unit_(target: String, dir: String, name: String, steps: List[Step], retain: Boolean, skip: Option[String] = None,
    check: Option[Path] = None, compliant: Boolean = false):
  def id = s"$target/$dir/$name"

object Discovery:
  val dirs = Map(
    "T1" -> (List("js"), List("pos", "neg")),
    "T1n" -> (List("native"), List("pos", "neg")),
    "T2" -> (List("js"), List("run", "run-macros")),
    "T3" -> (List("js", "native"), List("pos-macros", "neg-macros")))

  def units(root: Path, suite: String): List[Unit_] =
    val (targets, ds) = dirs.getOrElse(suite, sys.error(s"unknown suite $suite"))
    for t <- targets; d <- ds; u <- unitsOf(root.resolve("tests").resolve(d), t, d) yield u

  private def list(p: Path): List[Path] =
    val s = Files.list(p)
    try s.iterator.asScala.toList.sortBy(_.getFileName.toString)
    finally s.close()

  private def isSource(p: Path) =
    val n = p.getFileName.toString
    Files.isRegularFile(p) && (n.endsWith(".scala") || n.endsWith(".java"))

  private def unitsOf(d: Path, target: String, dir: String): List[Unit_] =
    list(d).flatMap: p =>
      val name = p.getFileName.toString
      val files = if Files.isDirectory(p) then list(p).filter(isSource) else if isSource(p) then List(p) else Nil
      val heads = files.map(f => f -> header(f))
      // vulpix: `//> using target.platform x` drops the file elsewhere
      val platform = if target == "js" then "scala-js" else "native"
      val kept = heads.filter((_, h) => h.platform.forall(_ == platform))
      def names = kept.map(_._1.getFileName.toString)
      def skipped(why: String) = List(Unit_(target, dir, name, Nil, false, Some(why)))
      if files.isEmpty then Nil
      else if kept.isEmpty then skipped("platform")
      else if target == "js" && heads.exists((_, h) => h.scalajsSkip) then skipped("scalajs --skip")
      // no javac step here, so later steps could not see Java classes (upstream's JS tests skip these units too)
      else if names.exists(_.endsWith(".java")) then skipped("java sources")
      // other compiler versions (`_c3.x` suffixes) are not reproducible here
      else if names.exists(_.matches(".*_c[0-9.]+([_.].*)?")) then skipped("other compiler version")
      else
        // like vulpix, a step is compiled with the options of its own files
        val steps = kept.groupBy((f, _) => ordinal(f)).toList.sortBy(_._1).map((_, fs) => Step(fs.map(_._1), fs.flatMap(_._2.options)))
        val retain = dir.endsWith("-macros") || kept.exists((f, _) => read(f).contains("quoted"))
        val base = name.stripSuffix(".scala")
        val check = List(s"$base.scala-js.check", s"$base.check").map(p.resolveSibling(_)).find(Files.exists(_))
        val compliant = heads.exists((_, h) => h.compliant)
        List(Unit_(target, dir, name, steps, retain, check = check, compliant = compliant))

  private def ordinal(f: Path): Int =
    val n = f.getFileName.toString
    n.dropWhile(_ != '_').stripSuffix(".scala").stripSuffix(".java").split("_").find(_.matches("\\d+")).map(_.toInt).getOrElse(Int.MinValue)

  def read(f: Path): String = new String(Files.readAllBytes(f), "UTF-8")

  private case class Header(options: List[String], platform: Option[String], scalajsSkip: Boolean, compliant: Boolean)

  /** The leading comment lines: `//> using ...` directives, and `// scalajs: --skip` in the first ten lines. */
  private def header(f: Path): Header =
    val lines = read(f).linesIterator.map(_.trim).toList
    var options = List.empty[String]
    var platform = Option.empty[String]
    var inComment = false
    val head = lines.takeWhile: l =>
      if inComment then { inComment = !l.contains("*/"); true }
      else if l.startsWith("/*") then { inComment = !l.drop(2).contains("*/"); true }
      else l.isEmpty || l.startsWith("//")
    for l <- head if l.startsWith("//>") do
      val t = tokenize(l.drop(3).trim)
      t match
        case "using" :: ("options" | "option") :: rest => options ++= rest.takeWhile(!_.startsWith("//"))
        case "using" :: "target.platform" :: p :: _ => platform = Some(p)
        case _ =>
    val skip = lines.take(10).exists(_.matches("(?i).*// ?scalajs:.*--skip.*"))
    val compliant = lines.take(10).exists(_.matches("(?i).*// ?scalajs:.*--compliant-semantics.*"))
    Header(options, platform, skip, compliant)

  def tokenize(s: String): List[String] =
    val out = List.newBuilder[String]
    val cur = StringBuilder()
    var quote = 0.toChar
    var has = false
    for c <- s do
      if quote != 0 then (if c == quote then quote = 0 else cur += c)
      else if c == '"' || c == '\'' then { quote = c; has = true }
      else if c.isWhitespace || c == ',' && cur.isEmpty then
        if has || cur.nonEmpty then { out += cur.toString; cur.clear(); has = false }
      else cur += c
    if has || cur.nonEmpty then out += cur.toString
    out.result()
