package sweep

import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import scala.jdk.CollectionConverters.*

case class Options(
  suite: String = "T1", root: Path = Paths.get("."), limit: Int = 0, filter: String = "", rerun: Boolean = false,
  keep: Boolean = false, recycle: Int = 200, timeout: Int = 180, runTimeout: Int = 30, budget: Int = 0, jobs: Int = 1, sample: Boolean = false, out: String = "")

/** Exit codes: 0 done (or budget spent), 3 restart me (a compile hung or ran out of memory), 2 usage. */
@main def sweepMain(args: String*): Unit =
  def parse(a: List[String], o: Options): Options = a match
    case Nil => o
    case "--suite" :: v :: r => parse(r, o.copy(suite = v))
    case "--root" :: v :: r => parse(r, o.copy(root = Paths.get(v)))
    case "--out" :: v :: r => parse(r, o.copy(out = v))
    case "--limit" :: v :: r => parse(r, o.copy(limit = v.toInt))
    case "--sample" :: r => parse(r, o.copy(sample = true))
    case "--filter" :: v :: r => parse(r, o.copy(filter = v))
    case "--rerun" :: r => parse(r, o.copy(rerun = true))
    case "--keep" :: r => parse(r, o.copy(keep = true))
    case "--recycle" :: v :: r => parse(r, o.copy(recycle = v.toInt))
    case "--timeout" :: v :: r => parse(r, o.copy(timeout = v.toInt))
    case "--run-timeout" :: v :: r => parse(r, o.copy(runTimeout = v.toInt))
    case "--budget" :: v :: r => parse(r, o.copy(budget = v.toInt))
    case "--jobs" :: v :: r => parse(r, o.copy(jobs = v.toInt))
    case x :: _ => sys.error(s"unknown argument $x")
  val o = parse(args.toList, Options())
  Console.install()
  System.exit(Sweep(o).run())

class Sweep(o: Options):
  private val out = Console.out
  private val root = o.root.toAbsolutePath.normalize
  private val portable = root.resolve("portable")
  private val jars = portable.resolve("target/jars")
  private val results = if o.out.nonEmpty then Paths.get(o.out).toAbsolutePath else portable.resolve("target/sweep").resolve(o.suite)
  private val work = portable.resolve("target/sweep/work").resolve(ProcessHandle.current.pid.toString)
  private val nsc = Jars.list(jars.resolve("nscplugin.cp")).head
  private val userCp = Map("js" -> Jars.list(jars.resolve("js-user.cp")), "native" -> Jars.list(jars.resolve("native-user.cp")))
  private val publishedCp = Jars.list(jars.resolve("ref-compiler.cp"))
  private val oursCp = Jars.list(portable.resolve("target/jvm.cp"))

  /** One worker's two compilers: nothing is shared between workers. */
  private class Pair_(val published: Compiler, val ours: Compiler)
  private val sep = java.io.File.pathSeparator

  private case class Compiled(result: Result, out: List[Path], ms: Long)
  private val isRun = o.suite == "T2"

  private def flags(u: Unit_, options: List[String], isOurs: Boolean, classpath: List[Path], dest: Path): List[String] =
    val target = u.target match
      case "js" => List("-scalajs")
      case _ => "-Xplugin-require:scalanative" :: (if isOurs then Nil else List(s"-Xplugin:$nsc"))
    // the flags upstream's CompilationTests give these directories, without the -Y checks that only cost time
    val dirFlags = u.dir match
      case "pos" => List("-Wsafe-init")
      case "pos-macros" | "neg-macros" | "run-macros" => List("-Xcheck-macros")
      case _ => Nil
    List("-color:never", "-javabootclasspath", jars.resolve("java.base.jar").toString, "-classpath", classpath.mkString(sep),
      "-d", dest.toString, "-Xearly-tasty-output", dest.toString, "-sourceroot", root.toString,
      "-indent", "-pagewidth", "120", "-Wconf:id=E222:s", "-Yno-deep-subtypes", "-Yno-double-bindings")
      ++ target ++ dirFlags ++ (if isOurs && u.retain then List("-Yretain-trees") else Nil) ++ options

  /** The unit's steps in order, up to the first failing one. */
  private def compile(c: Compiler, isOurs: Boolean, u: Unit_, dir: Path): Compiled =
    val start = System.nanoTime
    var classpath = userCp(u.target)
    var outs = List.empty[Path]
    var diags = List.empty[Diag]
    var last = Result(false, Nil, None, false)
    val steps = u.steps.iterator.zipWithIndex
    while !last.errors && steps.hasNext do
      val (step, i) = steps.next()
      val dest = Files.createDirectories(dir.resolve(s"s${i + 1}"))
      last = c.compile(flags(u, step.options, isOurs, classpath, dest) ++ step.files.map(_.toString), o.timeout)
      diags ++= last.diags
      outs :+= dest
      classpath = dest :: classpath
    Compiled(last.copy(diags = diags), outs, (System.nanoTime - start) / 1000000)

  private def normalizeDiag(d: Diag, dir: Path): Diag =
    def clean(s: String) =
      List(dir.toString -> "<out>", dir.toString.replace('\\', '/') -> "<out>", root.toString -> "<root>", root.toString.replace('\\', '/') -> "<root>")
        .foldLeft(s)((s, r) => s.replace(r._1, r._2))
        .replaceAll("@[0-9a-f]{5,8}\\b", "@H").replace("\r", "").replace("<root>/", "")
    d.copy(file = clean(d.file.replace('\\', '/')), message = clean(d.message))

  private def files(dirs: List[Path]): Map[String, Path] =
    dirs.zipWithIndex.flatMap: (d, i) =>
      val s = Files.walk(d)
      try
        s.iterator.asScala.filter(f => Files.isRegularFile(f) && !f.toString.endsWith(".class"))
          .map(f => s"s${i + 1}/${d.relativize(f).toString.replace('\\', '/')}" -> f).toList
      finally s.close()
    .toMap

  private def firstDiff(a: String, b: String): String =
    val (x, y) = (a.linesIterator.toVector, b.linesIterator.toVector)
    val i = x.zipAll(y, "<end>", "<end>").indexWhere((l, r) => l != r)
    if i < 0 then "" else s"line $i\n  ours: ${x.lift(i).getOrElse("<end>").take(300)}\n  published: ${y.lift(i).getOrElse("<end>").take(300)}"

  private case class Verdict(kind: String, diff: String, note: String = "")

  private def compare(published: Compiler, u: Unit_, p: Compiled, q: Compiled, pDir: Path, qDir: Path): Verdict =
    val (a, b) = (p.result, q.result)
    if b.crash.isDefined then Verdict("published-fails", b.crash.get)
    else if a.crash.isDefined then Verdict("ours-crash", a.crash.get)
    else
      val da = a.diags.map(normalizeDiag(_, pDir))
      val db = b.diags.map(normalizeDiag(_, qDir))
      def show(l: List[Diag]) = l.map(_.toString).sorted
      val diagDiff =
        val (x, y) = (show(da), show(db))
        if x == y then ""
        else s"only ours:\n${x.diff(y).take(5).map(_.take(600)).mkString("\n")}\nonly published:\n${y.diff(x).take(5).map(_.take(600)).mkString("\n")}"
      if a.errors != b.errors then Verdict("exit-diff", s"ours ${if a.errors then "failed" else "passed"}\n$diagDiff")
      else if diagDiff.nonEmpty then
        def messages(l: List[Diag]) = l.map(d => (d.level, d.message)).sortBy(_.toString)
        Verdict("diag-diff", diagDiff, if messages(da) == messages(db) then "positions-only" else "")
      else
        val note = if da.map(_.toString) != db.map(_.toString) then "diag-order " else ""
        // a pos unit that both reject with the same diagnostics compares nothing
        if a.errors && u.dir.startsWith("pos") then Verdict("published-fails", show(db).take(5).mkString("\n"))
        else if a.errors then Verdict("same", "", note + "both-fail")
        else
          val (fa, fb) = (files(p.out), files(q.out))
          val missing = (fb.keySet -- fa.keySet).toList.sorted
          val extra = (fa.keySet -- fb.keySet).toList.sorted
          val differing = fa.keySet.intersect(fb.keySet).toList.sorted.filter(k => !java.util.Arrays.equals(Files.readAllBytes(fa(k)), Files.readAllBytes(fb(k))))
          val isIr = (k: String) => k.endsWith(".sjsir") || k.endsWith(".nir")
          val irs = differing.filter(isIr).flatMap: k =>
            val (x, y) = (Normalize(fa(k)), Normalize(fb(k)))
            Option.when(x != y)(s"$k ${firstDiff(x, y)}")
          val tasty = differing.filterNot(isIr)
          val sets = if missing.isEmpty && extra.isEmpty then "" else s"missing ${missing.take(5)} extra ${extra.take(5)}\n"
          if tasty.nonEmpty || (missing ++ extra).exists(!isIr(_)) then
            // the same names in the name table: most likely the same definitions in another order
            val listings = tasty.filter(_.endsWith(".tasty")).take(5).map: k =>
              def sections(f: Path) = Normalize.tastySections(published.printTasty(Files.readAllBytes(f)))
              (k, sections(fa(k)), sections(fb(k)))
            val sameNames = listings.nonEmpty && listings.forall((_, x, y) => x._1.nonEmpty && x._1 == y._1)
            val first = listings.headOption.map((k, x, y) => s"$k trees ${firstDiff(x._2.mkString("\n"), y._2.mkString("\n"))}").getOrElse("")
            Verdict("tasty-diff", s"$sets${tasty.size} of ${fb.size} files: ${tasty.take(5).mkString(" ")}\n$first\n${irs.take(2).mkString("\n")}",
              if sameNames && sets.isEmpty then "same-names" else "")
          else if irs.nonEmpty || sets.nonEmpty then Verdict("ir-diff", s"$sets${irs.size} files\n${irs.take(3).mkString("\n")}")
          else Verdict("same", "", note + (if differing.nonEmpty then "ir-reordered" else ""))

  /** The IR files that differ after normalizing: where a run failure of ours comes from. */
  private def irHint(p: Compiled, q: Compiled): String =
    val (fa, fb) = (files(p.out), files(q.out))
    val ir = (fa.keySet ++ fb.keySet).toList.sorted.filter(_.endsWith(".sjsir"))
    val missing = ir.filterNot(k => fa.contains(k) && fb.contains(k))
    val differing = ir.filter(k => fa.contains(k) && fb.contains(k)).flatMap: k =>
      if java.util.Arrays.equals(Files.readAllBytes(fa(k)), Files.readAllBytes(fb(k))) then None
      else
        val (x, y) = (Normalize(fa(k)), Normalize(fb(k)))
        Option.when(x != y)(s"$k ${firstDiff(x, y)}")
    if missing.isEmpty && differing.isEmpty then "IR: same"
    else s"IR: ${differing.size} files differ${if missing.isEmpty then "" else s", only in one: ${missing.take(5)}"}\n${differing.take(3).mkString("\n")}"

  /** T2: each compiler's output is linked and run; a unit the published compiler cannot pass is excluded. */
  private def runTest(runners: (Runner, Runner), u: Unit_, p: Compiled, q: Compiled, pDir: Path, qDir: Path): Verdict =
    def outcome(c: Compiled, runner: Runner, dir: Path): Option[Failed] =
      val r = c.result
      if r.crash.isDefined then Some(Failed("compile", r.crash.get, r.crash.get.startsWith("timeout after")))
      else if r.errors then
        Some(Failed("compile", r.diags.filter(_.level == 2).map(d => normalizeDiag(d, dir).toString.take(600)).take(5).mkString("\n")))
      else runner(c.out.reverse, dir, u.compliant, u.check, o.runTimeout)._1
    var oursDone: Either[Throwable, Option[Failed]] = Left(IllegalStateException("our link and run did not finish"))
    val link: Runnable = () => oursDone = try Right(outcome(p, runners._1, pDir)) catch case e: Throwable => Left(e)
    val other = Thread(null, link, "link-ours", 64L << 20)
    other.start()
    val published = outcome(q, runners._2, qDir)
    other.join()
    val ours = oursDone.fold(e => throw e, identity)
    published match
      case Some(f) =>
        Verdict("published-fails", s"${f.stage}: ${f.detail}", if ours.isEmpty then "ours-passes" else "")
      case None => ours match
        case None =>
          val differs = u.check.isEmpty && printed(pDir) != printed(qDir)
          Verdict("pass", "", if differs then "differs-from-published" else "")
        case Some(f) =>
          val kind = if f.timeout then "timeout" else if f.stage == "output" then "output-diff" else s"ours-${f.stage}-fail"
          Verdict(kind, s"${f.detail}\n${if f.stage == "compile" then "" else irHint(p, q)}")

  private def printed(dir: Path): String =
    List("stderr", "stdout").map(dir.resolve).filter(Files.exists(_)).map(Discovery.read(_).take(100000)).mkString

  private def delete(p: Path): Unit =
    if Files.exists(p) then
      val s = Files.walk(p)
      // the published compiler's macro class loaders may still hold files open on Windows
      try s.iterator.asScala.toList.reverse.foreach(f => try Files.delete(f) catch case _: java.io.IOException => ())
      finally s.close()

  private def resultFile(u: Unit_) = results.resolve(u.target).resolve(u.dir).resolve(u.name + ".json")

  def run(): Int =
    var units = Discovery.units(root, o.suite).filter(_.skip.isEmpty).filter(_.id.matches(if o.filter.isEmpty then ".*" else s".*(${o.filter}).*"))
    if o.limit > 0 then
      // --sample spreads the units over the whole directory
      units = if o.sample then units.grouped((units.size / o.limit) max 1).map(_.head).take(o.limit).toList else units.take(o.limit)
    val todo = units.filter(u => o.rerun || !Files.exists(resultFile(u)))
    out.println(s"${o.suite}: ${units.size} units, ${todo.size} to do")
    val start = System.currentTimeMillis
    val next = java.util.concurrent.atomic.AtomicInteger()
    val done = java.util.concurrent.atomic.AtomicInteger()
    @volatile var status = 0
    def worker(): Unit =
      val compilers = Pair_(Compiler("published", publishedCp), Compiler("ours", oursCp))
      lazy val runners = (Runner(userCp("js")), Runner(userCp("js")))
      var mine = 0
      var i = next.getAndIncrement()
      while status == 0 && i < todo.size && (o.budget == 0 || System.currentTimeMillis - start < o.budget * 1000L) do
        if mine > 0 && mine % o.recycle == 0 then { compilers.published.recycle(); compilers.ours.recycle() }
        mine += 1
        if runUnit(compilers, runners, todo(i), work.resolve(i.toString)) then status = 3
        val n = done.incrementAndGet()
        if n % 50 == 0 then
          val rt = Runtime.getRuntime
          out.println(f"-- $n/${todo.size}, ${(System.currentTimeMillis - start) / 1000.0 / n}%.2f s/unit, heap ${(rt.totalMemory - rt.freeMemory) >> 20}MB")
        i = next.getAndIncrement()
    val workers = List.tabulate(o.jobs): n =>
      // normalizing and printing trees recurse as deeply as compiling them
      val t = Thread(null, () => worker(), s"worker-$n", 256L << 20)
      t.start()
      t
    workers.foreach(_.join())
    out.println(s"${o.suite}: ${done.get} done, ${todo.size - done.get} left")
    if !o.keep && status == 0 then delete(work)
    status

  /** Compiles and compares one unit and writes its result; true if this JVM has to be restarted. */
  private def runUnit(compilers: Pair_, runners: => (Runner, Runner), u: Unit_, dir: Path): Boolean =
    delete(dir)
    val (pDir, qDir) = (dir.resolve("ours"), dir.resolve("published"))
    var msP, msQ = 0L
    var log = ""
    var fatal = false
    var errors = false
    val verdict =
      try
        // the two compilers share nothing (a class loader each), so they run at the same time
        var p, q: Compiled | Null = null
        Console.capture:
          val other = Thread(() => q = compile(compilers.published, false, u, qDir), "published")
          other.start()
          p = compile(compilers.ours, true, u, pDir)
          other.join()
        if q == null then sys.error("the published compile did not finish")
        msP = p.nn.ms
        msQ = q.nn.ms
        log = Console.captured
        fatal = p.nn.result.fatal || q.nn.result.fatal
        errors = p.nn.result.errors
        if isRun then runTest(runners, u, p.nn, q.nn, pDir, qDir)
        else compare(compilers.published, u, p.nn, q.nn, pDir, qDir)
      catch case e: Throwable =>
        fatal ||= e.isInstanceOf[OutOfMemoryError]
        Verdict("harness-error", s"$e\n${e.getStackTrace.take(10).mkString("\n")}")
    val json = ujson.Obj(
      "unit" -> u.id, "kind" -> verdict.kind, "status" -> (if verdict.kind == "same" || verdict.kind == "pass" then "pass" else if verdict.kind == "published-fails" then "excluded" else "fail"),
      "note" -> verdict.note.trim, "errors" -> errors, "diff" -> verdict.diff.take(4000), "ms" -> msP.toInt, "publishedMs" -> msQ.toInt)
    if verdict.kind == "ours-crash" && log.nonEmpty then json("log") = log.take(2000)
    val file = resultFile(u)
    Files.createDirectories(file.getParent)
    val tmp = file.resolveSibling(file.getFileName.toString + ".tmp")
    Files.writeString(tmp, ujson.write(json, indent = 1))
    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
    if verdict.kind != "same" && verdict.kind != "pass" then out.println(s"${verdict.kind} ${u.id} (${msP}ms/${msQ}ms)")
    if !o.keep then delete(dir)
    fatal
