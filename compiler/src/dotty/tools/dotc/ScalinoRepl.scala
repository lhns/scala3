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
import interactive.Completion
import printing.{ReplPrinter, SyntaxHighlighting}
import quoted.{Interpreter, InterpretedInstance, InterpretedThrow, ModuleValue, ProgramExit}
import reporting.{ConsoleReporter, Diagnostic, Reporter, StoreReporter}
import transform.{Inlining, PostInlining, PostTyper}
import typer.TyperPhase
import util.{SourceFile, SourcePosition}
import util.Spans.Span

import java.io.{BufferedReader, InputStreamReader, PrintStream, PrintWriter}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import scala.collection.mutable

/** `scalino-dotc --repl`: a Scala 3 REPL whose inputs run on the tree interpreter
 *  (`quoted.Interpreter`), so no JVM and no linking (`scalino repl`).
 *
 *  Usage: `scalino-dotc --repl [--interactive] [--edit] [--color] [--init-script <code>] [--quit-after-init] <compiler options>`.
 *  `--interactive` (stdin is a terminal) prints the welcome banner and prompts, `--edit` (stdin and
 *  stdout are a terminal) reads inputs with `ScalinoLineReader`, `--color` colors the output as
 *  the stock REPL does (syntax-highlighted definitions, pprint's colors for values). The options
 *  carry the classpath (the project's classes and dependencies) and the javalib TASTy setting.
 *
 *  Values print with pprint, as in the stock REPL; instances of classes defined in the session
 *  are the interpreter's `InterpretedInstance`s, which `pprintHandlers` renders like the case
 *  class (or `toString`) they stand for.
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

  /** Typing only, for completions. */
  private final class TypecheckCompiler extends Compiler:
    override def phases: List[List[Phase]] = List(List(new parsing.Parser), List(new TyperPhase))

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
    val typecheckCompiler = new TypecheckCompiler
    val session = new Interpreter.Session
    /** Top-level imports every later input starts with: the earlier wrappers' members and the
     *  user's own imports, in input order (a later one shadows an earlier one). */
    val preamble = mutable.ArrayBuffer.empty[String]
    var line = 0
    var resCount = 0

  private val Prompt = "scala> "
  private val Continue = "     | "
  /** The line editor's continuation prompt, as JLine's in the stock REPL. */
  private val EditContinue = "       "
  /** Lines of a rendered value before `...`, as in the stock REPL. */
  private val MaxValueHeight = 50
  /** Longest rendered value (characters). */
  private val MaxValueLength = 50000

  /** `--color`: highlighted definitions, colored values and diagnostics. */
  private var color = false
  /** Columns values are laid out in. */
  private var width = 80

  def run(args: Array[String]): Unit =
    var initScript: String | Null = null
    var quitAfterInit = false
    var interactive = false
    var edit = false
    var rest = args.toList
    var more = true
    while more do
      rest match
        case "--init-script" :: code :: tail => initScript = code; rest = tail
        case "--quit-after-init" :: tail => quitAfterInit = true; rest = tail
        // stdin is a terminal (the caller knows: this javalib has no `System.console`)
        case "--interactive" :: tail => interactive = true; rest = tail
        case "--edit" :: tail => edit = true; rest = tail
        case "--color" :: tail => color = true; rest = tail
        case _ => more = false
    // E230: the wrappers' `$` names, which are ours
    val options = rest ++ List("-Yretain-trees", if color then "-color:always" else "-color:never", "-Wconf:id=E230:s")
    def newState(): State =
      driver.setupFor(options.toArray, (new ContextBase).initialCtx) match
        case Some((_, ctx)) => State(ctx)
        case None => sys.exit(2)
    var state = newState()
    val in = new BufferedReader(new InputStreamReader(System.in, UTF_8))
    val out = System.out
    val reader =
      if !edit then None
      else
        val history = Option(System.getenv("HOME")).filter(_.nonEmpty).orElse(Option(System.getProperty("user.home"))).map(h => Paths.get(h, ".scalino_history"))
        val r = new ScalinoLineReader(history, isIncomplete(state, _), highlight(state, _), completions(state, _, _))
        if r.init() then Some(r) else None
    if interactive then
      out.println(s"Welcome to Scala ${config.Properties.simpleVersionString} (scalino, interpreted: no JVM, no linking).")
      out.println("Type in expressions for evaluation. Or try :help.")
      if !edit then out.println() // the line editor starts each prompt on a fresh line
    if initScript != null then evalInput(state, initScript.nn, out)
    var done = quitAfterInit
    while !done do
      val input = reader match
        case Some(r) =>
          out.println()
          out.flush()
          val read = r.readLine(if color then s"\u001b[35m$Prompt\u001b[0m" else Prompt, EditContinue)
          width = r.columns
          read
        case None => readInput(state, in, out, interactive)
      input match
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
    reader.foreach(_.restore())
    if interactive && reader.isEmpty then out.println()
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
        |In a terminal: Tab completes, Up/Down go through the lines of the input and the history
        |(~/.scalino_history), Enter on an unfinished input starts a new line (Alt-Enter always does,
        |an empty line submits it), Ctrl-C drops the input, Ctrl-D on an empty line exits.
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
    // as the stock REPL (`ParseResult.isIncomplete`): the parser reports running out of input
    // through the reporter's incomplete handler, and only when the input is otherwise fine
    val reporter = new StoreReporter(null)
    val source = SourceFile.virtual("<console>", code, maybeIncomplete = true)
    given Context = state.rootCtx.fresh
      .setCompilationUnit(CompilationUnit(source, mustExistIfNotNull = false)(using state.rootCtx))
      .setReporter(reporter)
    var needsMore = false
    reporter.withIncompleteHandler((_, _) => needsMore = true) {
      new Parsers.Parser(source).blockStatSeq(outermost = true)
    }
    needsMore && !reporter.hasErrors

  /** Parses `code` into its top-level statements (None on a syntax error, reported). */
  private def parseStats(state: State, code: String, out: PrintStream): Option[List[untpd.Tree]] =
    val reporter = newReporter(out)
    given Context = state.rootCtx.fresh.setReporter(reporter)
    val source = SourceFile.virtual("<console>", code)
    val stats = new Parsers.Parser(source).blockStatSeq(outermost = true)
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
      // types print as the stock REPL's, shortened by what is imported (`mutable.Map[K, V]`)
      var withImports: Context = ctx
      def addImports(trees: List[tpd.Tree]): Unit = trees.foreach {
        case imp: tpd.Import => withImports = withImports.importContext(imp, imp.symbol)
        case _ =>
      }
      compiler.installTrees.units.foreach { case tpd.PackageDef(_, topLevel) => addImports(topLevel); case _ => }
      addImports(stats)
      printCtx = withImports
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
      case vdef: tpd.ValDef if !vdef.symbol.isOneOf(Synthetic | Module) =>
        val sym = vdef.symbol
        val res = resNames.get(sym.name.toString)
        // an expression of type Unit shows nothing, and leaves its `resK` to the next one
        if res.isDefined && sym.info.widenExpr.widenDealias.isRef(defn.UnitClass) then None
        else
          val dcl = showDcl(sym)
          if sym.is(Lazy) then out.println(dcl)
          else
            val prefix = dcl + " = "
            val offset = ScalinoLineReader.visibleLength(prefix.linesIterator.toSeq.lastOption.getOrElse(""))
            out.println(prefix + render(value, offset))
          res
      case ddef: tpd.DefDef if !ddef.symbol.isOneOf(Synthetic | Accessor) && !ddef.symbol.isConstructor =>
        out.println(showDcl(ddef.symbol))
        None
      case tdef: tpd.TypeDef if !tdef.symbol.is(Synthetic) =>
        val sym = tdef.symbol
        // as the stock REPL: `// defined case class P`, `// defined alias type T = Int`
        val c = noColors
        val dcl = stripWrappers(new ReplPrinter(c).dclText(if sym.is(ModuleClass) then sym.sourceModule else sym).mkString(width))
        val what =
          if sym.is(ModuleClass) then s"object ${sym.name.stripModuleClassSuffix}"
          else if sym.isClass then dcl
          else s"alias $dcl"
        out.println(highlighted(s"// defined $what"))
        None
      case _ => None

  private val WrapperPrefix = java.util.regex.Pattern.compile("rs\\$line\\d+\\$?\\.")

  /** Types as the user wrote them: without the `rs$lineN.` prefix of the wrapper objects. */
  private def stripWrappers(s: String): String = WrapperPrefix.matcher(s).replaceAll("")

  /** The last compiled input's context with its imports, for printing its definitions. */
  private var printCtx: Context | Null = null

  private def noColors(using Context): Context =
    val c = if printCtx != null then printCtx.nn else ctx
    c.fresh.setSetting(c.settings.color, "never")

  private def showType(t: Type)(using Context): String =
    val c = noColors
    stripWrappers(new ReplPrinter(c).toText(t).mkString(width))

  /** `val x: T`, `def f(a: A): B`, as the stock REPL prints a definition (`ReplPrinter`). */
  private def showDcl(sym: Symbol)(using Context): String =
    val c = noColors
    highlighted(stripWrappers(new ReplPrinter(c).dclText(sym).mkString(width)))

  private def highlighted(s: String)(using Context): String =
    if color then SyntaxHighlighting.highlight(s) else s

  /** The line editor's input highlighting. */
  private def highlight(state: State, code: String): String =
    if !color then code
    else SyntaxHighlighting.highlight(code)(using state.rootCtx)

  /** A value as the stock REPL prints it: pprint, `offset` columns into its first line. */
  def render(value: Object, offset: Int)(using Context): String =
    val printer = pprint.PPrinter.Color.copy(additionalHandlers = pprintHandlers)
    val str = printer.apply(value, width = width, height = MaxValueHeight, initialOffset = offset, showFieldNames = true)
    val s = if color then str.render else str.plainText
    if str.length > MaxValueLength then
      (if color then str.substring(0, MaxValueLength).render else str.plainText.take(MaxValueLength)) +
        " ... large output truncated, print value to show all"
    else s

  /** pprint for the interpreter's own values: an instance of a case class defined in the session
   *  prints as the case class would (`P(x = 1, name = "a")`), any other instance through its
   *  interpreted `toString` (enum cases, case objects, user-defined `toString`). */
  private def pprintHandlers(using Context): PartialFunction[Any, pprint.Tree] =
    // `1 to 5` is an interpreted `Range`: printed as the host one it stands for, `Range(1, 2, 3, 4, 5)`
    case inst: InterpretedInstance if inst.cls.derivesFrom(rangeClass) && hostRange(inst).isDefined =>
      val printer = pprint.PPrinter.Color.copy(additionalHandlers = pprintHandlers)
      printer.treeify(hostRange(inst).get, escapeUnicode = false, showFieldNames = true)
    // an object of the session (a `case object`, an `enum` case without parameters): its name
    case ModuleValue(moduleClass) =>
      val name = moduleClass.name.stripModuleClassSuffix.toString
      if moduleClass.is(Case) || moduleClass.isAllOf(EnumCase) then pprint.Tree.Lazy(_ => Iterator(name))
      else pprint.Tree.Lazy(_ => Iterator(s"$name$$"))
    case inst: InterpretedInstance =>
      val cls = inst.cls
      val fields =
        if cls.isClass && cls.is(Case) && !hasOwnToString(cls) then
          cls.asClass.classDenot.paramAccessors.filter(_.is(CaseAccessor))
        else Nil
      if fields.isEmpty then pprint.Tree.Lazy(_ => Iterator(stripWrappers(String.valueOf(inst))))
      else
        val printer = pprint.PPrinter.Color.copy(additionalHandlers = pprintHandlers)
        def tree(v: Object) = printer.treeify(v, escapeUnicode = false, showFieldNames = true)
        val children =
          if fields.length < 2 then fields.iterator.map(f => tree(inst.fields.getOrElse(f.name.toString, null)))
          else fields.iterator.map(f => pprint.Tree.KeyValue(f.name.toString, tree(inst.fields.getOrElse(f.name.toString, null))))
        pprint.Tree.Apply(cls.name.stripModuleClassSuffix.toString, children)

  private def rangeClass(using Context): Symbol = requiredClass("scala.collection.immutable.Range")

  private def hostRange(inst: InterpretedInstance)(using Context): Option[scala.collection.immutable.Range] =
    (inst.fields.get("start"), inst.fields.get("end"), inst.fields.get("step")) match
      case (Some(s: Integer), Some(e: Integer), Some(st: Integer)) =>
        try
          Some(if inst.cls.name.toString == "Inclusive" then scala.collection.immutable.Range.inclusive(s, e, st) else scala.collection.immutable.Range(s, e, st))
        catch case _: IllegalArgumentException => None
      case _ => None

  /** Does `cls` define (or inherit from user code) a `toString` other than the case-class one. */
  private def hasOwnToString(cls: Symbol)(using Context): Boolean =
    val m = cls.info.member(nme.toString_).suchThat(s => s.is(Method) && s.info.firstParamTypes.isEmpty).symbol
    m.exists && !m.is(Synthetic) && m.owner != defn.AnyClass && m.owner != defn.ObjectClass && !m.owner.is(JavaDefined)
      && m.owner != defn.ProductClass

  private val Commands = List(":help", ":load", ":quit", ":type", ":imports", ":reset", ":exit")

  /** The line editor's completions at `cursor`: the input typed in a wrapper like an input's. */
  private def completions(state: State, code: String, cursor: Int): (Int, List[String]) =
    if code.trim.startsWith(":") then
      val word = code.trim
      (code.indexOf(':'), Commands.filter(_.startsWith(word)))
    else
      val header = (state.preamble :+ "object rs$complete {").mkString("; ") + "\n"
      val text = header + code + "\n}\n"
      given ctx0: Context = state.rootCtx.fresh.setReporter(new StoreReporter(null))
      val run = state.typecheckCompiler.newRun
      val source = SourceFile.virtual("<completions>", text, maybeIncomplete = true)
      run.compileSources(List(source))
      run.units.headOption match
        case None => (cursor, Nil)
        case Some(unit) =>
          given Context = run.runContext.fresh.setCompilationUnit(unit)
          val (start, cs) = Completion.completions(SourcePosition(source, Span(header.length + cursor)))
          (start - header.length, cs.map(_.label).filterNot(l => l.startsWith("rs$") || l.contains("$")))

  /** `:type <expr>`: compiles the expression without running it. */
  private def typeOf(state: State, expr: String, out: PrintStream): Unit =
    state.line += 1
    compileWrapper(state, s"rs$$line${state.line}", s"def typeOf = $expr", out) match
      case None =>
      case Some((_, stats, ctx1)) =>
        given Context = ctx1
        stats.collectFirst { case d: tpd.DefDef if d.name.toString == "typeOf" => d.symbol.info.finalResultType.widenExpr }
          .foreach(t => out.println(showType(t)))
