// shadows compiler/src/dotty/tools/dotc/transform/Splicer.scala @ 9a713f75de2d460e51acd92f3abaa8f3e5a1e40d
package dotty.tools.dotc
package transform


import java.io.{PrintWriter, StringWriter}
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

import dotty.tools.dotc.util.{HostCompat, SrcPos}

import scala.reflect.ClassTag

import dotty.tools.dotc.quoted.PickledQuotes

import scala.quoted.Quotes
import scala.quoted.runtime.impl.*
import dotty.tools.dotc.core.NameKinds

/** Utility class to splice quoted expressions */
object Splicer {
  import tpd.*
  import Interpreter.*

  /** Interpreter for running a macro annotation: the same one used for splices (quotes, `Type.of`, ...). */
  private[dotc] def macroAnnotationInterpreter(pos: SrcPos)(using Context): Interpreter =
    new SpliceInterpreter(pos)

  /** The macro interpreter recurses natively: run it on a big stack (see `HostCompat`). */
  private[dotc] def onBigStack[T](body: => T): T = HostCompat.runWithBigStack(body)

  /** Splice the Tree for a Quoted expression. `${'{xyz}}` becomes `xyz`
   *  and for `$xyz` the tree of `xyz` is interpreted for which the
   *  resulting expression is returned as a `Tree`
   *
   *  `classLoader` is upstream's signature (`Inliner` passes it); the interpreter loads no classes.
   *
   *  See: `Staging`
   */
  def splice(tree: Tree, splicePos: SrcPos, spliceExpansionPos: SrcPos, classLoader: ClassLoader)(using Context): Tree = tree match {
    case Quote(quotedTree, Nil) => quotedTree
    case _ =>
      val owner = ctx.owner
      val macroOwner = newSymbol(owner, nme.MACROkw, Macro | Synthetic, defn.AnyType, coord = tree.span)
      try onBigStack {
        val sliceContext = SpliceScope.contextWithNewSpliceScope(splicePos.sourcePos).withOwner(macroOwner)
        inContext(sliceContext) {
          val interpreter = new SpliceInterpreter(splicePos)

          // Some parts of the macro are evaluated during the unpickling performed in quotedExprToTree
          val interpretedExpr = interpreter.interpret[Quotes => scala.quoted.Expr[Any]](tree)
          val rawInterpretedTree = interpretedExpr.fold(tree)(macroClosure => PickledQuotes.quotedExprToTree(macroClosure(QuotesImpl())))
          // Spliced trees need a span in the call site's source, or typer fails with
          // `position not set`. Literals unpickled from a dependency's TASTy may have none,
          // and nodes from the macro's retained source have offsets meaningless here (maybe
          // past the end of this file). Both get the call site's span, as the published
          // compiler's spliced trees do.
          val spliceSource = splicePos.sourcePos.source
          val interpretedTree = new tpd.TreeMap {
            override def transform(t: Tree)(using Context): Tree =
              val t1 = super.transform(t)
              // `EmptyTree`/`EmptyValDef` are shared immutable singletons
              // (no span to sensibly set, and `withSpan` on them asserts).
              if t1.isEmpty then t1
              else if !t1.span.exists then t1.withSpan(splicePos.span)
              else if t1.source != spliceSource then t1.cloneIn(spliceSource).withSpan(splicePos.span)
              else t1
          }.transform(rawInterpretedTree)

          checkEscapedVariables(interpretedTree, macroOwner)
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
        case dotty.tools.dotc.quoted.InterpretedThrow(value) =>
          val msg =
            em"""Failed to evaluate macro.
                |  ${causedByThrown(value)}
              """
          report.error(msg, spliceExpansionPos)
          ref(defn.Predef_undefined).withType(ErrorType(msg))
        // A macro that recurses too deeply: a StackOverflowError on the JVM, a RangeError on Scala.js. The
        // published compiler reports it at the splice too, where letting it through would end in "Stack overflow
        // in the compiler" (JVM) or the linked compiler's JavaScript frames.
        case ex: Throwable if ex.isInstanceOf[StackOverflowError] ||
            String.valueOf(ex.getMessage).contains("Maximum call stack size exceeded") =>
          val msg = em"""Failed to evaluate macro.
                        |  Caused by class java.lang.StackOverflowError: the macro recursed too deeply"""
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

  /** The cause line for an exception the macro threw. `InterpretedThrow` has a null `getMessage`; the
   *  message is in the value it wraps (an `InterpretedInstance` for a macro-defined exception class, a
   *  host `Throwable` for a JDK one).
   */
  private[transform] def causedByThrown(value: Object): String =
    val message = value match
      case t: Throwable if t.getMessage != null => t.getMessage
      case other => other.toString
    s"Caused by ${value.getClass}: $message"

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
  private class SpliceInterpreter(pos: SrcPos)(using Context) extends Interpreter(pos) {

    override protected  def interpretTree(tree: Tree)(implicit env: Env): Object = tree match {
      // Interpret level -1 quoted code `'{...}` (assumed without level 0 splices)
      case Apply(Select(Quote(body, _), nme.apply), _) =>
        val body1 = body match {
          case expr: Ident if expr.symbol.isAllOf(InlineByNameProxy) =>
            // inline proxy for by-name parameter
            expr.symbol.defTree.asInstanceOf[DefDef].rhs
          case tree: Inlined if tree.inlinedFromOuterScope => tree.expansion
          case _ => body
        }
        // Force all lazy trees of `body1` up front, as `PickledQuotes.unpickle` does:
        // forcing a TASTy-backed `.rhs` later, during the `TreeTypeMap` walk below, can
        // corrupt the TASTy reader's position (`MatchError` in `TreeUnpickler`).
        body1.foreachSubTree(identity)
        // Re-own the raw retained body and substitute type bindings before
        // `resolveNestedSplices`: rebuilding an application there re-typechecks it, which
        // fails on local symbols still owned by another run or typed by a bare type
        // parameter (`val x = $newBuilder; x.addOne(${...})`).
        //
        // Only type symbols are substituted here: `env` also maps term symbols
        // (`given Type[V]` parameters) to `Type`s, and substituting those would break
        // unevaluated nested splices that use them as values. The later substitution on
        // `body2` can be unfiltered.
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
        val body3 =
          if typeBindings.isEmpty then body2
          else
            val (from, to) = typeBindings.unzip
            new TreeTypeMap(typeMap = tp => resolveDependentType(tp.subst(from, to))).transform(body2)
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
        super.interpretTree(tree)
    }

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

    /** Replaces every `Splice(expr)` found anywhere within `tree` with the
     *  tree of the `Expr` it evaluates to -- `expr` is typically a
     *  `Quotes ?=> Expr[X]` closure (one fresh `QuotesImpl` per splice, same
     *  shape the compiler generates for a splice nested inside a locally
     *  quoted class/method body), but a splice needing no fresh `Quotes` at
     *  all interprets directly to an `ExprImpl` too. Recurses into the
     *  result in case it contains further nested splices.
     */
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
                throw new StopInterpretation(
                  em"Unexpected result interpreting a nested splice: ${other.toString}", t.srcPos)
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
