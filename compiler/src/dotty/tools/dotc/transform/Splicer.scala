package dotty.tools.dotc
package transform


import java.io.{PrintWriter, StringWriter}
import java.util.concurrent.{Callable, ExecutionException, ExecutorService, Executors}
import java.lang.reflect.{InvocationTargetException, Method => JLRMethod}

import dotty.tools.dotc.ast.tpd
import dotty.tools.dotc.ast.TreeTypeMap
import dotty.tools.dotc.core.Contexts.*
import dotty.tools.dotc.core.Decorators.*
import dotty.tools.dotc.core.Flags.*
import dotty.tools.dotc.core.NameKinds.FlatName
import dotty.tools.dotc.core.Names.Name
import dotty.tools.dotc.core.StdNames.*
import dotty.tools.dotc.core.Types.*
import dotty.tools.dotc.core.Symbols.*
import dotty.tools.dotc.core.Denotations.staticRef
import dotty.tools.dotc.core.TypeErasure
import dotty.tools.dotc.core.Constants.Constant

import dotty.tools.dotc.quoted.Interpreter

import dotty.tools.dotc.util.SrcPos

import scala.reflect.ClassTag

import dotty.tools.dotc.quoted.PickledQuotes

import scala.quoted.Quotes
import scala.quoted.runtime.impl.*
import dotty.tools.dotc.core.NameKinds

/** Utility class to splice quoted expressions */
object Splicer {
  import tpd.*
  import Interpreter.*

  /** Splice the Tree for a Quoted expression. `${'{xyz}}` becomes `xyz`
   *  and for `$xyz` the tree of `xyz` is interpreted for which the
   *  resulting expression is returned as a `Tree`
   *
   *  See: `Staging`
   */
  /** Runs `body` on a dedicated thread with a very large stack and waits for it.
   *
   *  The tree-walking macro interpreter recurses natively (every interpreted
   *  call costs several large native frames), and a real derivation such as
   *  chimney's nests hundreds of interpreted calls: the compiler's own
   *  (default, 8MB) main-thread stack overflows long before the macro
   *  finishes. The stack is only reserved, not committed, so this costs
   *  nothing for small macros.
   *
   *  A single thread serves every expansion: a thread per expansion exhausts
   *  the runtime's thread resources on macro heavy code (upickle, http4s).
   */
  private lazy val macroThread: ExecutorService =
    Executors.newSingleThreadExecutor { task =>
      val thread = new Thread(null, task, "scalino-macro", 512L * 1024 * 1024)
      thread.setDaemon(true)
      thread
    }

  /** Interpreter for running a macro annotation: the same one used for splices (quotes, `Type.of`, ...). */
  private[dotc] def macroAnnotationInterpreter(pos: SrcPos, classLoader: ClassLoader)(using Context): Interpreter =
    new SpliceInterpreter(pos, classLoader)

  private[dotc] def onBigStack[T](body: => T): T =
    if Thread.currentThread().getName == "scalino-macro" then body
    else
      try macroThread.submit(new Callable[T] { def call(): T = body }).get()
      catch case e: ExecutionException => throw e.getCause

  def splice(tree: Tree, splicePos: SrcPos, spliceExpansionPos: SrcPos, classLoader: ClassLoader)(using Context): Tree = tree match {
    case Quote(quotedTree, Nil) => quotedTree
    case _ =>
      val owner = ctx.owner
      val macroOwner = newSymbol(owner, nme.MACROkw, Macro | Synthetic, defn.AnyType, coord = tree.span)
      try onBigStack {
        val sliceContext = SpliceScope.contextWithNewSpliceScope(splicePos.sourcePos).withOwner(macroOwner)
        inContext(sliceContext) {
          val oldContextClassLoader = Thread.currentThread().getContextClassLoader
          Thread.currentThread().setContextClassLoader(classLoader)
          try {
            val interpreter = new SpliceInterpreter(splicePos, classLoader)

            // Some parts of the macro are evaluated during the unpickling performed in quotedExprToTree
            val interpretedExpr = interpreter.interpret[Quotes => scala.quoted.Expr[Any]](tree)
            val rawInterpretedTree = interpretedExpr.fold(tree)(macroClosure => PickledQuotes.quotedExprToTree(macroClosure(QuotesImpl())))
            // A literal constant reached through cross-module TASTy
            // unpickling (`resolveExternalDefTree`'s `rootTreeContaining`,
            // for a symbol/tree that lives in a *dependency* jar rather
            // than this run's own in-memory typer output) can come back
            // with `NoSpan` -- unlike `-Yretain-trees`, which just keeps
            // the original, already-positioned in-memory tree object for
            // this run's own symbols, position info surviving a real
            // pickle/unpickle round-trip for an arbitrary dependency's TASTy
            // isn't guaranteed for every leaf (observed via porcupine's
            // `sql"..."` macro: a bare `""` literal it builds as its fold's
            // starting accumulator). Typer's own `position not set for
            // $tree` assertion fires on *any* spliced-in tree missing a
            // span, so backfill every such node with the macro call site's
            // own span (the best position available -- there's no better
            // synthetic answer for a tree with no real source of its own).
            val interpretedTree = new tpd.TreeMap {
              override def transform(t: Tree)(using Context): Tree =
                val t1 = super.transform(t)
                // `EmptyTree`/`EmptyValDef` are shared immutable singletons
                // (no span to sensibly set, and `withSpan` on them asserts).
                if t1.span.exists || t1.isEmpty then t1 else t1.withSpan(splicePos.span)
            }.transform(rawInterpretedTree)

            checkEscapedVariables(interpretedTree, macroOwner)
          } finally {
            Thread.currentThread().setContextClassLoader(oldContextClassLoader)
          }
        }.changeOwner(macroOwner, ctx.owner)
      }
      catch {
        case ex: CompilationUnit.SuspendException =>
          throw ex
        case ex: scala.quoted.runtime.StopMacroExpansion =>
          if !ctx.reporter.hasErrors then
            report.error("Macro expansion was aborted by the macro without any errors reported. Macros should issue errors to end-users when aborting a macro expansion with StopMacroExpansion.", splicePos)
          // errors have been emitted
          ref(defn.Predef_undefined).withType(ErrorType(em"macro expansion was stopped"))
        case ex: StopInterpretation =>
          report.error(ex.msg, ex.pos)
          ref(defn.Predef_undefined).withType(ErrorType(ex.msg))
        // `InterpretedThrow` always carries a null `getMessage` (see its
        // definition) -- the *interpreted* exception value it wraps (an
        // `InterpretedInstance` for a macro-defined exception class, or a
        // real `Throwable` for a JVM one) is where the actual message
        // lives, so unwrap it here rather than reporting a blank cause.
        case dotty.tools.dotc.quoted.InterpretedThrow(value) =>
          val valueMsg = value match
            case t: Throwable if t.getMessage != null => t.getMessage
            case other => other.toString
          val msg =
            em"""Failed to evaluate macro.
                |  Caused by ${value.getClass}: $valueMsg
              """
          report.error(msg, spliceExpansionPos)
          ref(defn.Predef_undefined).withType(ErrorType(msg))
        case ex: Exception =>
          val msg =
            em"""Failed to evaluate macro.
                |  Caused by ${ex.getClass}: ${if (ex.getMessage == null) "" else ex.getMessage}
                |    ${ex.getStackTrace.takeWhile(_.getClassName != "dotty.tools.dotc.transform.Splicer$").drop(1).mkString("\n    ")}
              """
          report.error(msg, spliceExpansionPos)
          ref(defn.Predef_undefined).withType(ErrorType(msg))
      }
  }

  /** Checks that no symbol that was generated within the macro expansion has an out of scope reference */
  def checkEscapedVariables(tree: Tree, expansionOwner: Symbol)(using Context): tree.type =
    new TreeTraverser {
      private var locals = Set.empty[Symbol]
      private def markSymbol(sym: Symbol)(using Context): Unit =
          locals = locals + sym
      private def markDef(tree: Tree)(using Context): Unit = tree match {
        case tree: DefTree => markSymbol(tree.symbol)
        case _ =>
      }
      def traverse(tree: Tree)(using Context): Unit =
        def traverseOver(lastEntered: Set[Symbol]) =
          try traverseChildren(tree)
          finally locals = lastEntered
        tree match
          case tree: Ident if isEscapedVariable(tree.symbol) =>
            val sym = tree.symbol
            report.error(em"While expanding a macro, a reference to $sym was used outside the scope where it was defined", tree.srcPos)
          case Block(stats, _) =>
            val last = locals
            stats.foreach(markDef)
            traverseOver(last)
          case CaseDef(pat, guard, body) =>
            val last = locals
            tpd.patVars(pat).foreach(markSymbol)
            traverseOver(last)
          case _ =>
            markDef(tree)
            traverseChildren(tree)
      private def isEscapedVariable(sym: Symbol)(using Context): Boolean =
        sym.exists && !sym.is(Package)
        && sym.owner.ownersIterator.exists(x =>
          x == expansionOwner || // symbol was generated within this macro expansion
          { // symbol was generated within another macro expansion
            isMacroOwner(x) &&
            !ctx.owner.ownersIterator.contains(x)
          }
        )
        && !locals.contains(sym) // symbol is not in current scope
    }.traverse(tree)
    tree


  /** Check that the Tree can be spliced. `${'{xyz}}` becomes `xyz`
    *  and for `$xyz` the tree of `xyz` is interpreted for which the
    *  resulting expression is returned as a `Tree`
    *
    *  See: `Staging`
    */
  def checkValidMacroBody(tree: Tree)(using Context): Unit = tree match {
    case Quote(_, Nil) => // ok
    case _ =>
      type Env = Set[Symbol]

      def checkValidStat(tree: Tree)(using Env): Env = tree match {
        case tree: ValDef if tree.symbol.is(Synthetic) =>
          // Check val from `foo(j = x, i = y)` which it is expanded to
          // `val j$1 = x; val i$1 = y; foo(i = i$1, j = j$1)`
          checkIfValidArgument(tree.rhs)
          summon[Env] + tree.symbol
        case _ =>
          report.error("Macro should not have statements", tree.srcPos)
          summon[Env]
      }

      def checkIfValidArgument(tree: Tree)(using Env): Unit = tree match {
        case Block(Nil, expr) => checkIfValidArgument(expr)
        case Typed(expr, _) => checkIfValidArgument(expr)

        case Apply(Select(Quote(body, _), nme.apply), _) =>
          val noSpliceChecker = new TreeTraverser {
            def traverse(tree: Tree)(using Context): Unit = tree match
              case Splice(_) =>
                report.error("Quoted argument of macros may not have splices", tree.srcPos)
              case _ =>
                traverseChildren(tree)
          }
          noSpliceChecker.traverse(body)

        case Apply(TypeApply(fn, List(quoted)), _)if fn.symbol == defn.QuotedTypeModule_of =>
          // OK

        case Literal(Constant(value)) =>
          // OK

        case NamedArg(_, arg) =>
          checkIfValidArgument(arg)

        case SeqLiteral(elems, _) =>
          elems.foreach(checkIfValidArgument)

        case tree: Ident if summon[Env].contains(tree.symbol) || tree.symbol.is(Inline, butNot = Method) =>
          // OK

        case _ =>
          val extra = if tree.span.isZeroExtent then ": " + tree.show else ""
          report.error(
            s"""Malformed macro parameter$extra
              |
              |Parameters may only be:
              | * Quoted parameters or fields
              | * Literal values of primitive types
              | * References to `inline val`s
              |""".stripMargin, tree.srcPos)
      }

      def checkIfValidStaticCall(tree: Tree)(using Env): Unit = tree match {
        case closureDef(ddef @ DefDef(_, ValDefs(ev :: Nil) :: Nil, _, _)) if ddef.symbol.info.isContextualMethod =>
          checkIfValidStaticCall(ddef.rhs)(using summon[Env] + ev.symbol)

        case Block(stats, expr) =>
          val newEnv = stats.foldLeft(summon[Env])((env, stat) => checkValidStat(stat)(using env))
          checkIfValidStaticCall(expr)(using newEnv)

        case Typed(expr, _) =>
          checkIfValidStaticCall(expr)

        case Apply(Select(Quote(quoted, Nil), nme.apply), _) =>
          // OK, canceled and warning emitted

        case Call(fn, args)
            if (fn.symbol.isConstructor && fn.symbol.owner.owner.is(Package)) ||
               fn.symbol.is(Module) || fn.symbol.isStatic ||
               (fn.qualifier.symbol.is(Module) && fn.qualifier.symbol.isStatic) =>
          if (fn.symbol.flags.is(Inline))
            report.error("Macro cannot be implemented with an `inline` method", fn.srcPos)
          args.flatten.foreach(checkIfValidArgument)

        case Call(fn, args) if fn.symbol.name.is(NameKinds.InlineAccessorName) =>
          // TODO suggest use of @binaryAPI once we have the annotation
          report.error(
            i"""Macro implementation is not statically accessible.
              |
              |Non-static inline accessor was generated in ${fn.symbol.owner}
              |""".stripMargin, tree.srcPos)
        case _ =>
          report.error(
            """Malformed macro.
              |
              |Expected the splice ${...} to contain a single call to a static method.
              |""".stripMargin, tree.srcPos)
      }

      checkIfValidStaticCall(tree)(using Set.empty)
  }

  /** Is this the dummy owner of a macro expansion */
  def isMacroOwner(sym: Symbol)(using Context): Boolean =
    sym.is(Macro, butNot = Method) && sym.name == nme.MACROkw

  /** Is this the dummy owner of a macro expansion */
  def inMacroExpansion(using Context) =
    ctx.owner.ownersIterator.exists(isMacroOwner)

  /** Tree interpreter that evaluates the tree.
   *  Interpreter is assumed to start at quotation level -1.
   */
  private class SpliceInterpreter(pos: SrcPos, classLoader: ClassLoader)(using Context) extends Interpreter(pos, classLoader) {

    override protected  def interpretTree(tree: Tree)(implicit env: Env): Object = tree match {
      // Interpret level -1 quoted code `'{...}` (assumed without level 0 splices)
      case Apply(Select(Quote(body, _), nme.apply), _) =>
        if Interpreter.debugEnabled then
          Console.err.println(s"[quoteApplyCase] body.show=${body.show}")
        val body1 = body match {
          case expr: Ident if expr.symbol.isAllOf(InlineByNameProxy) =>
            // inline proxy for by-name parameter
            expr.symbol.defTree.asInstanceOf[DefDef].rhs
          case tree: Inlined if tree.inlinedFromOuterScope => tree.expansion
          case _ => body
        }
        // Force every lazy field (a `DefDef`'s `.rhs`, most importantly)
        // reachable from `body1` *now*, before any of the transformations
        // below touch it. Mirrors what real dotc's own `PickledQuotes
        // .unpickle` already does right after unpickling a quote ("Make
        // sure trees and positions are fully loaded", `tree.foreachSubTree
        // (identity)`) for the `unpickleExprV2` path -- this `body`, reached
        // via a literal, retained-source `Quote` node instead, never went
        // through that warm-up. Without it, a nested lambda buried in
        // `body1` (e.g. jsoniter-scala's own `x => ${writeVal(out, 'x)}`
        // inside `genWriteArray`) has its own lazy, TASTY-backed `.rhs`
        // force-read for the first time much later, deep inside
        // `changeNonLocalOwners`'s `TreeTypeMap` walk below -- which,
        // empirically (confirmed via `SCALINO_INTERP_DEBUG=1`, which forces
        // things via its own `.show` calls and happens to avoid this).
        // sometimes corrupts the TASTY reader's position, crashing with a
        // `MatchError` on a stray modifier-flag byte
        // (`readSimpleType`/`readConstant` don't expect one, since it's only
        // ever legal inside a modifier list, never as a standalone tree/type
        // tag) deep in `TreeUnpickler`. Forcing everything upfront, in one
        // coherent pass, avoids whatever ordering-sensitive state this
        // depends on.
        body1.foreachSubTree(identity)
        // A quote's own body can locally declare a `val` (e.g.
        // jsoniter-scala's `genReadCollection`'s `val x = $newBuilder`)
        // whose *retained-tree* symbol still has its ORIGINAL, foreign,
        // other-compilation-run owner, and (for a generic helper) an
        // unsubstituted bare type-parameter type (`B`, not yet
        // `ArrayBuffer[Int]`). `resolveNestedSplices` below, resolving a
        // nested splice inside e.g. `x.addOne(${...})`'s own arguments,
        // forces `TypedTreeCopier` to rebuild and immediately *re-typecheck*
        // the enclosing `x.addOne(...)` Apply as soon as its args change --
        // which re-derives `x`'s member `addOne` against that still-foreign,
        // still-abstract symbol *before* either substitution below (at their
        // usual, post-`resolveNestedSplices` spot) ever used to run, so the
        // lookup genuinely failed ("undefined: x.addOne ... at inlining";
        // confirmed via `SCALINO_INTERP_DEBUG=1`: `x`'s symbol's denotation
        // isn't valid at the current period, and its owner is still the
        // original, foreign `method genReadCollection`). Rebasing owners AND
        // substituting type bindings first, on the raw retained body, means
        // every reference `resolveNestedSplices` later touches -- including
        // ones nested inside not-yet-evaluated `Quote`/`Splice` subtrees,
        // like the `'x` argument to `readVal('x)` -- already carries a
        // fresh, current-run-valid, fully-substituted symbol.
        //
        // The type-bindings substitution here is restricted to *type*
        // symbols (`sym.isType`), unlike the equivalent, unfiltered one
        // further below: `env` can also map a *term* symbol directly to a
        // raw `Type` (a `given Type[V]` parameter, e.g. `evidence$2`, bound
        // this way by this interpreter's own call-binding convention, not a
        // genuine type variable). Substituting that in too here corrupts any
        // still-unevaluated nested splice that references it as a *value*
        // (e.g. `genNullValue[V](...)(evidence$2, ...)`): `Type#subst`
        // replaces the whole `TermRef` with the bare `Type` itself, so the
        // interpreter later tries to evaluate that argument expression as if
        // it were calling the type's own class. Applying the substitution
        // only to genuine type variables here avoids that; the unfiltered,
        // later application (on the fully-resolved `body2`, where such
        // term-level references are already actual values, not `Ident`
        // trees) is unaffected either way and is left as-is.
        val givenBindings = givenTypeBindings(body1)
        val earlyTypeBindings = env.iterator.collect { case (sym, tp: Type) if sym.isType => (sym, tp) }.toList ++ givenBindings
        val body1b =
          if earlyTypeBindings.isEmpty then body1
          else
            // The substitution lists are built once, not per type the map visits.
            val (from, to) = earlyTypeBindings.unzip
            new TreeTypeMap(typeMap = _.subst(from, to)).transform(body1)
        val body1c = body1b.changeNonLocalOwners(ctx.owner)
        // The "without level 0 splices" assumption above doesn't always hold:
        // a derivation macro can build a quote wrapping a class whose OWN
        // method bodies are themselves splices (e.g. jsoniter-scala's
        // generated `JsonValueCodec` anonymous class, one splice per
        // method). Left alone, those splices' literal, unevaluated source
        // text (still referencing this interpretation's `this`/locals) would
        // leak verbatim into the final spliced-in tree. Resolve them here,
        // in this same interpretation context, while `env` is still valid.
        val body2 = resolveNestedSplices(body1c)
        // A term-level quote pattern's bound type variable (e.g. `h` in
        // `case '{ $head: Encoder[h] } => '{ ... contramapN[h *: EmptyTuple] ... } }`,
        // see `Interpreter.unifyPatternType`) is bound in `env` to the real,
        // concrete `Type` it was solved to -- but that's only an `env`
        // entry, and this quote's own literal `body` (reused verbatim from
        // the macro's retained source, e.g. `contramapN[h *: EmptyTuple]`'s
        // type argument, or the nested `case h *: EmptyTuple => ...`
        // deconstruction's own type ascriptions) still refers to `h`'s
        // ORIGINAL symbol, not that concrete type. Left alone, that
        // unresolved symbol reference leaks into the final spliced-in tree
        // and surfaces downstream as a bare, unconstrained type (e.g. macro
        // callers seeing `Encoder[h]` instead of `Encoder[Long]`). Substitute
        // every such binding throughout the copied tree before wrapping it,
        // the same way inlining substitutes a type parameter for its
        // argument.
        val typeBindings = env.iterator.collect { case (sym, tp: Type) => (sym, tp) }.toList ++ givenBindings
        if Interpreter.debugEnabled then
          Console.err.println(s"[quoteTypeBindings] body2=${body2.show} typeBindings=${typeBindings.map((s, t) => s"$s(${System.identityHashCode(s)})->${t.show}")} fullEnvKeys=${env.keys.map(k => s"$k(${System.identityHashCode(k)})").mkString(",")}")
        val body3 =
          if typeBindings.isEmpty then body2
          else
            val (from, to) = typeBindings.unzip
            new TreeTypeMap(typeMap = tp => resolveDependentType(tp.subst(from, to))).transform(body2)
        if Interpreter.debugEnabled then
          Console.err.println(s"[quoteBody3] body2.show=${body2.show} body3.show=${body3.show} body3.tpe=${body3.tpe.show}")
        new ExprImpl(Inlined(EmptyTree, Nil, withOwner(body3)).withSpan(body3.span), SpliceScope.getCurrent)

      // Interpret level -1 `Type.of[T]`
      case Apply(TypeApply(fn, quoted :: Nil), _) if fn.symbol == defn.QuotedTypeModule_of =>
        // `quoted` is usually a type parameter of the macro implementation
        // (`Type.of[T]` with `T: Type`) or a quote-pattern-bound type
        // variable (`Type.of[t]` under `case '[List[t]] =>`): `env` binds
        // those symbols to the concrete `Type` they were instantiated or
        // solved to, but the tree itself still names the symbol. Substitute,
        // as the term-quote case above does, so the resulting `Type[T]`
        // carries the real type (it's what `case '[List[t]]` then matches).
        val typeBindings = env.iterator.collect { case (sym, tp: Type) => (sym, tp) }.toList ++ givenTypeBindings(quoted)
        // Also path-dependent types (`init.Underlying`, with `init` an
        // interpreted value): see `Interpreter#resolveDependentType`.
        val (from, to) = typeBindings.unzip
        val quoted1 = new TreeTypeMap(typeMap = tp => resolveDependentType(tp.subst(from, to))).transform(quoted)
        new TypeImpl(quoted1.changeNonLocalOwners(ctx.owner), SpliceScope.getCurrent)

      case _ =>
        if Interpreter.debugEnabled && tree.isInstanceOf[tpd.Apply] && tree.show.length < 60 then
          Console.err.println(s"[spliceFallback] treeClass=${tree.getClass.getSimpleName} show=${tree.show}")
        super.interpretTree(tree)
    }

    /** Replaces every `Splice(expr)` found anywhere within `tree` with the
     *  tree of the `Expr` it evaluates to -- `expr` is typically a
     *  `Quotes ?=> Expr[X]` closure (one fresh `QuotesImpl` per splice, same
     *  shape the compiler generates for a splice nested inside a locally
     *  quoted class/method body), but a splice needing no fresh `Quotes` at
     *  all interprets directly to an `ExprImpl` too. Recurses into the
     *  result in case it contains further nested splices.
     */
    /** The quote's tree as the `Expr` it evaluates to: `tree.changeNonLocalOwners(ctx.owner)`,
     *  unless its definitions already belong to `ctx.owner` (they do once the quote's body was
     *  moved there above): the change copies them even then, and an `Expr` a nested splice built
     *  from one of them (borer's `renderEach` keeps `Val.of('x)` of the `val x` the quote defines)
     *  would then refer to a definition no longer in the tree. Not for a spliced `Expr`, which is
     *  copied on purpose (see `resolveNestedSplices`).
     */
    private def withOwner(tree: Tree): Tree =
      val owners = new tpd.TreeAccumulator[Set[Symbol]] {
        def apply(ss: Set[Symbol], t: Tree)(using Context) = t match
          case t: DefTree =>
            val sym = t.symbol
            if sym.exists && !sym.owner.is(Package) then ss + sym.owner else ss
          case _ => foldOver(ss, t)
      }.apply(Set.empty, tree)
      if owners.forall(_ == ctx.owner) then tree else tree.changeNonLocalOwners(ctx.owner)

    private def resolveNestedSplices(tree: Tree)(implicit env: Env): Tree =
      val resolver = new tpd.TreeMap {
        override def transform(t: Tree)(using Context): Tree = t match
          case Splice(expr) =>
            // `expr` is typically a single `Quotes ?=> Expr[X]` closure, but
            // a splice built from further-nested splices/quotes (e.g. a
            // curried callback: `Quotes ?=> Expr[A] => Quotes ?=> Expr[B]`,
            // itself invoked with a real value argument by the *rest* of the
            // interpreted tree before this Splice node is even reached) can
            // still bottom out several context-function layers deep -- keep
            // feeding a fresh `QuotesImpl` while the result is still an
            // unapplied function, rather than assuming exactly one layer.
            @annotation.tailrec
            def resolve(v: Object, fuel: Int): ExprImpl = v match
              case e: ExprImpl => e
              case f: (AnyRef => Object) @unchecked if fuel > 0 => resolve(f(QuotesImpl()), fuel - 1)
              case other =>
                if Interpreter.debugEnabled then
                  Console.err.println(s"[resolveNestedSplices] FAILED expr.show=${expr.show} t.show=${t.show} envKeys=${env.keys.map(k => s"$k(${System.identityHashCode(k)})").mkString(",")}")
                throw new StopInterpretation(
                  em"Unexpected result interpreting a nested splice: ${other.toString}", t.srcPos)
            if Interpreter.debugEnabled then
              Console.err.println(s"[resolveNestedSplices] expr.show=${expr.show} envKeys=${env.keys.map(k => s"$k(${System.identityHashCode(k)})").mkString(",")}")
            val exprImpl = resolve(interpretTree(expr), 8)
            // The same `Expr` can be spliced several times in one quote: give each use its own
            // copy of the definitions it contains (a shared `Bind`/`ValDef` symbol defined at
            // two places confuses later phases, e.g. PatternMatcher/LambdaLift).
            // An annotation's named argument (`@default(x, encoded = e)`, tapir's
            // `Apply(_, List(t1, t2))` on `Symbol#annotations`) spliced as a positional
            // argument: keeping the `NamedArg` makes the inline typer reorder it by name
            // against the enclosing call (`Tuple2.apply` has no parameter `encoded`).
            val spliced = exprImpl.tree match
              case NamedArg(_, arg) => arg
              case other => other
            transform(spliced.changeNonLocalOwners(ctx.owner))
          case _ => super.transform(t)
      }
      resolver.transform(tree)
  }
}
