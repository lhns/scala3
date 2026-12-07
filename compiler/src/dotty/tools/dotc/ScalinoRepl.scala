package dotty.tools
package dotc

import ast.{tpd, untpd}
import core.Contexts.*
import core.Decorators.*
import core.NameOps.*
import core.Flags.*
import core.Phases.Phase
import core.StdNames.nme
import core.Symbols.*
import core.Types.*
import parsing.Parsers
import quoted.{Interpreter, InterpretedThrow, ProgramExit}
import reporting.{ConsoleReporter, Diagnostic, Reporter, StoreReporter}
import transform.{Inlining, PostInlining, PostTyper}
import typer.TyperPhase
import util.SourceFile

import java.io.{BufferedReader, InputStreamReader, PrintStream, PrintWriter}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import scala.collection.mutable

/** `scalino-dotc --repl`: a Scala 3 REPL whose inputs run on the tree interpreter
 *  (`quoted.Interpreter`), so no JVM and no linking (`scalino repl`).
 *
 *  Usage: `scalino-dotc --repl [--interactive] [--init-script <code>] [--quit-after-init] <compiler options>`.
 *  `--interactive` (stdin is a terminal) prints the welcome banner. The options carry the
 *  classpath (the project's classes and dependencies) and the javalib TASTy setting.
 *
 *  Each input is compiled in one long-lived context (one `Run` per input, so the symbols of
 *  earlier inputs stay entered, as in `ScalinoDaemon`) as
 *
 *  {{{
 *  import rs$line1.{*, given}; ...; object rs$lineN {
 *  <input, each expression statement `e` as `val resK = e`>
 *  }
 *  }}}
 *
 *  through the frontend, `postTyper`, `inlining` and `postInlining`; then the wrapper's statements
 *  are interpreted in order, sharing one `Interpreter.Session` (the state of every object) with all
 *  earlier inputs, and its new definitions are printed like the stock REPL does.
 */
object ScalinoRepl:

  private final class InstallTrees extends Phase:
    def phaseName: String = "scalinoInstallTrees"
    var units: List[tpd.Tree] = Nil
    var lastCtx: Context | Null = null
    protected def run(using Context): Unit =
      val tree = ctx.compilationUnit.tpdTree
      ScalinoInterpret.install(tree)
      units = units :+ tree
      lastCtx = ctx

  private final class ReplCompiler extends Compiler:
    /** The last run's (a phase instance serves one run only). */
    var installTrees = new InstallTrees
    override def phases: List[List[Phase]] =
      installTrees = new InstallTrees
      List(List(new parsing.Parser), List(new TyperPhase), List(new PostTyper), List(new Inlining), List(new PostInlining), List(installTrees))

  private object driver extends Driver:
    override protected def sourcesRequired: Boolean = false
    def setupFor(args: Array[String], rootCtx: Context): Option[(List[io.AbstractFile], Context)] = setup(args, rootCtx)

  /** Everything that `:reset` drops. */
  private final class State(val rootCtx: Context):
    val compiler = new ReplCompiler
    val session = new Interpreter.Session
    /** Top-level imports every later input starts with: the earlier wrappers' members and the
     *  user's own imports, in input order (a later one shadows an earlier one). */
    val preamble = mutable.ArrayBuffer.empty[String]
    var line = 0
    var resCount = 0

  private val Prompt = "scala> "
  private val Continue = "     | "
  /** Longest rendered value, as in the stock REPL. */
  private val MaxValueLength = 1000

  def run(args: Array[String]): Unit =
    var initScript: String | Null = null
    var quitAfterInit = false
    var interactive = false
    var rest = args.toList
    var more = true
    while more do
      rest match
        case "--init-script" :: code :: tail => initScript = code; rest = tail
        case "--quit-after-init" :: tail => quitAfterInit = true; rest = tail
        // stdin is a terminal (the caller knows: this javalib has no `System.console`)
        case "--interactive" :: tail => interactive = true; rest = tail
        case _ => more = false
    // E230: the wrappers' `$` names, which are ours
    val options = rest ++ List("-Yretain-trees", "-color:never", "-Wconf:id=E230:s")
    def newState(): State =
      driver.setupFor(options.toArray, (new ContextBase).initialCtx) match
        case Some((_, ctx)) => State(ctx)
        case None => sys.exit(2)
    var state = newState()
    val in = new BufferedReader(new InputStreamReader(System.in, UTF_8))
    val out = System.out
    if interactive then
      out.println(s"Welcome to Scala ${config.Properties.simpleVersionString} (scalino, interpreted: no JVM, no linking).")
      out.println("Type in expressions for evaluation. Or try :help.")
      out.println()
    if initScript != null then evalInput(state, initScript.nn, out)
    var done = quitAfterInit
    while !done do
      readInput(state, in, out, interactive) match
        case None => done = true
        case Some(input) =>
          val trimmed = input.trim
          if trimmed.isEmpty then ()
          else if trimmed.startsWith(":") then
            val (cmd, arg) = trimmed.span(!_.isWhitespace) match { case (c, a) => (c, a.trim) }
            cmd match
              case ":quit" | ":q" | ":exit" => done = true
              case ":help" | ":h" => printHelp(out)
              case ":reset" =>
                state = newState()
                out.println("Resetting REPL state.")
              case ":imports" =>
                state.preamble.filterNot(_.startsWith("import rs$line")).foreach(out.println)
              case ":type" | ":t" =>
                if arg.isEmpty then out.println(":type <expression>") else typeOf(state, arg, out)
              case ":load" =>
                val p = Paths.get(arg)
                if arg.isEmpty || !Files.isRegularFile(p) then out.println(s"File '$arg' does not exist.")
                else evalInput(state, new String(Files.readAllBytes(p), UTF_8), out)
              case _ => out.println(s"Unknown command: \"$cmd\", run \":help\" for a list of commands")
          else
            try evalInput(state, input, out)
            catch case ProgramExit(status) =>
              out.flush()
              sys.exit(status)
    if interactive then out.println()
    sys.exit(0)

  private def printHelp(out: PrintStream): Unit =
    out.println(
      """The REPL has several commands available:
        |
        |:help                    print this summary
        |:load <path>             interpret lines in a file
        |:quit                    exit the REPL
        |:type <expression>       evaluate the type of the given expression
        |:imports                 show import history
        |:reset                   reset the REPL to its initial state, forgetting all session entries
        |
        |Inputs are interpreted (scalino-dotc's tree interpreter), not linked: code that needs the
        |native runtime (@extern, scala.scalanative.unsafe, threads) is not supported here.""".stripMargin)

  /** One complete input, reading continuation lines while the parser reports it unfinished;
   *  None at end of input. */
  private def readInput(state: State, in: BufferedReader, out: PrintStream, interactive: Boolean): Option[String] =
    // Prompts only for a terminal: piped input gets just the results.
    def prompt(p: String): Unit = if interactive then { out.print(p); out.flush() }
    prompt(Prompt)
    val first = in.readLine()
    if first == null then None
    else if first.trim.startsWith(":") then Some(first)
    else
      val buf = new StringBuilder(first)
      var more = isIncomplete(state, buf.toString)
      var eof = false
      while more && !eof do
        prompt(Continue)
        val next = in.readLine()
        if next == null then eof = true
        else
          buf.append('\n').append(next)
          // an empty line ends an unfinishable input too, as in the stock REPL after two of them
          more = next.trim.nonEmpty && isIncomplete(state, buf.toString)
      Some(buf.toString)

  /** Does `code` end inside an unfinished construct (an open brace, a dangling operator)? */
  private def isIncomplete(state: State, code: String): Boolean =
    given Context = state.rootCtx.fresh.setReporter(new StoreReporter(null))
    val source = SourceFile.virtual("<console>", code, maybeIncomplete = true)
    val parser = new Parsers.Parser(source)
    parser.blockStatSeq()
    ctx.reporter.allErrors.exists(_.pos.span.end >= code.length) || code.trim.endsWith("=")

  /** Parses `code` into its top-level statements (None on a syntax error, reported). */
  private def parseStats(state: State, code: String, out: PrintStream): Option[List[untpd.Tree]] =
    val reporter = newReporter(out)
    given Context = state.rootCtx.fresh.setReporter(reporter)
    val source = SourceFile.virtual("<console>", code)
    val stats = new Parsers.Parser(source).blockStatSeq()
    if reporter.hasErrors then None else Some(stats)

  private def newReporter(out: PrintStream): ConsoleReporter =
    val w = new PrintWriter(out, true)
    new ConsoleReporter(null, w, w)

  private def isExpression(t: untpd.Tree)(using Context): Boolean = t match
    case _: untpd.MemberDef | _: untpd.Import | _: untpd.Export | _: untpd.PackageDef => false
    case _: untpd.PatDef => false
    case _ => t.isTerm

  /** Compiles one wrapper object; its typed body statements and the context to interpret them
   *  in, or None after reporting compile errors. */
  private def compileWrapper(state: State, wrapperName: String, body: String, out: PrintStream): Option[(Symbol, List[tpd.Tree], Context)] =
    val header = (state.preamble :+ s"object $wrapperName {").mkString("; ")
    val text = header + "\n" + body + "\n}\n"
    val reporter = newReporter(out)
    val ctx0 = state.rootCtx.fresh.setReporter(reporter)
    val compiler = state.compiler
    try
      val run = compiler.newRun(using ctx0)
      run.compileSources(List(SourceFile.virtual(s"$wrapperName.scala", text)))
      reporter.flush()(using ctx0)
    catch case e: Exception =>
      out.println(s"error: the compiler crashed on this input: $e")
      return None
    if reporter.hasErrors || compiler.installTrees.lastCtx == null then None
    else
      given ctx: Context = compiler.installTrees.lastCtx.nn.fresh.setCompilationUnit(NoCompilationUnit)
      val wrapper = defn.EmptyPackageClass.info.decl(wrapperName.toTermName).symbol.moduleClass
      val stats = compiler.installTrees.units.flatMap(templateStats(_, wrapper))
      Some((wrapper, stats, ctx))

  /** The body statements of `wrapper`'s template inside a compiled unit. */
  private def templateStats(unit: tpd.Tree, wrapper: Symbol)(using Context): List[tpd.Tree] = unit match
    case tpd.PackageDef(_, stats) => stats.flatMap(templateStats(_, wrapper))
    case td: tpd.TypeDef if td.symbol == wrapper =>
      td.rhs match
        case t: tpd.Template => t.body
        case _ => Nil
    case _ => Nil

  /** Compiles, runs and prints one input. */
  private def evalInput(state: State, code: String, out: PrintStream): Unit =
    parseStats(state, code, out) match
      case None =>
      case Some(stats) =>
        state.line += 1
        val wrapperName = s"rs$$line${state.line}"
        // Each expression statement becomes `val resK = <expr>` (its source text, untouched).
        val resNames = mutable.Map.empty[String, Int]
        var nextRes = state.resCount
        val body = new StringBuilder
        var last = 0
        given Context = state.rootCtx
        for stat <- stats do
          val span = stat.span
          if isExpression(stat) && span.exists then
            body.append(code.substring(last, span.start))
            val name = s"res$nextRes"
            resNames(name) = nextRes
            nextRes += 1
            body.append(s"val $name = ").append(code.substring(span.start, span.end))
            last = span.end
        body.append(code.substring(last))
        compileWrapper(state, wrapperName, body.toString, out) match
          case None =>
          case Some((wrapper, typedStats, ctx1)) =>
            given Context = ctx1
            val interpreter = new Interpreter(wrapper.srcPos, null, state.session)
            var usedRes = state.resCount
            var failed = false
            val imports = mutable.ArrayBuffer.empty[String]
            for stat <- typedStats if !failed do
              stat match
                case imp: tpd.Import => imports += s"import ${imp.show.stripPrefix("import ")}"
                case _ =>
              val value =
                try Right(interpreter.evalStatement(stat, wrapper))
                catch
                  case e: ProgramExit => throw e
                  case e: Interpreter.StopInterpretation =>
                    out.println(s"-- can't interpret: ${e.msg.message}")
                    for sym <- interpreter.stopStack.take(8) do out.println(s"  in ${sym.showLocated}")
                    Left(())
                  case e @ InterpretedThrow(v) =>
                    out.println(ScalinoInterpret.describeException(v))
                    for sym <- if interpreter.lastThrown eq e then interpreter.lastThrowStack else Nil do
                      out.println(s"  at ${sym.owner.fullName.toString.stripSuffix("$")}.${sym.name}")
                    Left(())
                  case e: StackOverflowError =>
                    out.println("java.lang.StackOverflowError")
                    Left(())
                  case e: Throwable if !e.isInstanceOf[scala.util.control.ControlThrowable] =>
                    out.println(e.toString)
                    for sym <- if interpreter.lastThrown eq e then interpreter.lastThrowStack else Nil do
                      out.println(s"  at ${sym.owner.fullName.toString.stripSuffix("$")}.${sym.name}")
                    Left(())
              value match
                case Left(_) => failed = true
                case Right(v) => show(stat, v, resNames, out).foreach { r => usedRes = usedRes max (r + 1) }
            out.flush()
            state.resCount = usedRes
            // Later inputs see this one's definitions (also after a failure part-way: what ran stays run).
            state.preamble ++= imports
            state.preamble += s"import $wrapperName.{*, given}"

  /** Prints what one statement defined; the `resK` number it used, if any. */
  private def show(stat: tpd.Tree, value: Object, resNames: collection.Map[String, Int], out: PrintStream)(using Context): Option[Int] =
    stat match
      case vdef: tpd.ValDef if !vdef.symbol.is(Synthetic) =>
        val sym = vdef.symbol
        val name = sym.name.toString
        val res = resNames.get(name)
        val tpe = sym.info.widenExpr
        // an expression of type Unit shows nothing, and leaves its `resK` to the next one
        if res.isDefined && tpe.widenDealias.isRef(defn.UnitClass) then None
        else
          if sym.is(Lazy) then out.println(s"lazy val $name: ${showType(tpe)}")
          else out.println(s"${if sym.is(Mutable) then "var" else "val"} $name: ${showType(tpe)} = ${render(value)}")
          res
      case ddef: tpd.DefDef if !ddef.symbol.isOneOf(Synthetic | Accessor) && !ddef.symbol.isConstructor =>
        out.println(stripWrappers(ddef.symbol.showDcl))
        None
      case tdef: tpd.TypeDef if !tdef.symbol.is(Synthetic) =>
        val sym = tdef.symbol
        val kind =
          if sym.is(ModuleClass) then "object"
          else if sym.is(Trait) then "trait"
          else if sym.is(Case) then "case class"
          else if sym.isClass then "class"
          else if sym.isOpaqueAlias then "opaque type"
          else "type"
        val name = if sym.is(ModuleClass) then sym.name.stripModuleClassSuffix else sym.name
        out.println(s"// defined $kind $name")
        None
      case _ => None

  private val WrapperPrefix = java.util.regex.Pattern.compile("rs\\$line\\d+\\.")

  /** Types as the user wrote them: without the `rs$lineN.` prefix of the wrapper objects. */
  private def stripWrappers(s: String): String = WrapperPrefix.matcher(s).replaceAll("")

  private def showType(t: Type)(using Context): String = stripWrappers(t.show)

  /** A value as the stock REPL prints it (`Array(1, 2)`, at most `MaxValueLength` characters). */
  def render(value: Object): String =
    val s = value match
      case null => "null"
      // boxes before the array test: on this toolchain a small boxed Int is a tagged pointer,
      // which an `Array[?]` type test dereferences (SIGSEGV), while a class test is tag-aware
      case n: Number => n.toString
      case c: Character => c.toString
      case b: java.lang.Boolean => b.toString
      case s: String => s
      case a: Array[?] => a.map(x => render(x.asInstanceOf[Object])).mkString("Array(", ", ", ")")
      case other => String.valueOf(other)
    if s.length > MaxValueLength then s.take(MaxValueLength) + " ... large output truncated, print value to show all"
    else s

  /** `:type <expr>`: compiles the expression without running it. */
  private def typeOf(state: State, expr: String, out: PrintStream): Unit =
    state.line += 1
    compileWrapper(state, s"rs$$line${state.line}", s"def typeOf = $expr", out) match
      case None =>
      case Some((_, stats, ctx1)) =>
        given Context = ctx1
        stats.collectFirst { case d: tpd.DefDef if d.name.toString == "typeOf" => d.symbol.info.finalResultType.widenExpr }
          .foreach(t => out.println(showType(t)))
