package dotty.tools.dotc
package quoted


import scala.collection.mutable
import scala.reflect.ClassTag

import java.io.{PrintWriter, StringWriter}
import java.lang.reflect.{InvocationTargetException, Method => JLRMethod}

import dotty.tools.dotc.ast.tpd
import dotty.tools.dotc.ast.TreeMapWithImplicits
import dotty.tools.dotc.core.Annotations.*
import dotty.tools.dotc.core.Constants.*
import dotty.tools.dotc.core.Contexts.*
import dotty.tools.dotc.core.Decorators.*
import dotty.tools.dotc.core.Denotations.staticRef
import dotty.tools.dotc.core.Flags.*
import dotty.tools.dotc.core.NameKinds.FlatName
import dotty.tools.dotc.core.Mode
import dotty.tools.dotc.core.Names.*
import dotty.tools.dotc.core.StdNames.*
import dotty.tools.dotc.core.Symbols.*
import dotty.tools.dotc.core.TypeErasure
import dotty.tools.dotc.core.Types.*
import dotty.tools.dotc.quoted.*
import dotty.tools.dotc.typer.ImportInfo.withRootImports
import dotty.tools.dotc.util.SrcPos
import dotty.tools.dotc.reporting.Message
import dotty.tools.dotc.core.CyclicReference

/** Tree interpreter for metaprogramming constructs.
 *
 *  ==own-implementation tasty-interpreter==
 *
 *  Upstream dotc evaluates the macro implementation's OWN logic by reflectively
 *  loading its already-compiled classfile and letting the JVM execute the real
 *  bytecode (`interpretedStaticMethodCall`/`interpretNew`/`loadModule` below used
 *  `classLoader.loadClass(...)` + `java.lang.reflect.Method.invoke`). Tree-walking
 *  here was only ever used to evaluate the small expressions that become that
 *  reflective call's *arguments* (nested quotes, literals, named-arg desugaring).
 *
 *  A JVM-free compiler can't do that: this toolchain is closed-world and cannot
 *  load a class that wasn't part of the build, and a user's macro implementation
 *  is, by definition, unknown until this very compilation run. So this version
 *  removes the reflective bottom-out entirely and instead *recursively
 *  interprets* the callee's own body from its typed tree (`Symbol.defTree`),
 *  walking arbitrarily deep into the macro's own call graph, with two kinds of
 *  escape hatch that involve no reflection:
 *
 *   - a small set of primitive/stdlib intrinsics (arithmetic, String,
 *     StringContext, collections) implemented natively in Scala below, and
 *   - the `scala.quoted`/`Quotes` API surface, which needs no reimplementation
 *     at all: since `QuotesImpl` and friends are ordinary classes statically
 *     linked into this very compiler binary, we just call them directly as
 *     normal, statically-typed Scala method calls (see `interpretQuotesApi`).
 *
 *  ==Cross-module bodies (macro impl in a separately-compiled dependency)==
 *  `Symbol.defTree` is only populated for symbols whose definition tree was
 *  "retained" (see `Symbol.retainsDefTree`). The `-Yretain-trees` flag this
 *  compiler is run with turns that on unconditionally -- and, it turns out,
 *  that applies just as much to a symbol lazily unpickled *from a dependency's
 *  .tasty* during THIS run as to same-run code: TASTy always pickles full
 *  method bodies (not just signatures), and with `-Yretain-trees` active,
 *  whatever gets unpickled this run keeps its tree attached regardless of
 *  which compilation originally produced it. Concretely: a macro compiled in
 *  one `dotc` invocation and used from a second one -- the normal
 *  separate-compilation shape real macros use -- interprets exactly like a
 *  same-run macro would, AS LONG AS BOTH invocations pass `-Yretain-trees`
 *  (the second one needs it to retain what it unpickles from the first's
 *  output just as much as the first needs it for its own definitions).
 *  Verified against `interpreter/test-fixtures/{i4515,i4515b,inline-varargs-1,
 *  tasty-getfile,i10863}`, all originally separate-compilation
 *  (`Macro_1.scala`/`Test_2.scala`-style) tests from upstream's own suite.
 *
 *  ==Known gaps==
 *  - Quote-TYPE patterns of any shape (`case '[t] =>`, `case '[List[t]] =>`,
 *    `case '[h *: tl] =>`, bounded `type t <: AnyVal`, ...) are supported: see
 *    `matchStructuralTypePattern` (subtype check with the pattern's type
 *    variables as GADT constraints, as `QuoteMatcher` does in stock dotc).
 *    Expr quote patterns (`case '{ ... } =>`, see `matchQuoteBody`/
 *    `matchQuoteBodyTree`, including lambda-shaped bodies) and general
 *    `UnApply` (case-class deconstruction, via either a curated extractor or
 *    the `callUserDefDef` fallback) are covered too. An unsupported pattern
 *    shape raises a clear `StopInterpretation`, never a silent wrong answer.
 *  - The `scala.quoted`/`Quotes` API surface is covered by hand as specific
 *    cases get exercised (see `interpretQuotesApi`), not exhaustively --
 *    expect to add more as more macro shapes are tried.
 *  - `Tree#show` (used for `.show` on a `TypeTree`/`Term`) is dotc's own
 *    default pretty-printer, not byte-for-byte identical to the specific
 *    `Printer[Tree]` real macros get by default (`reflect.Printer.TreeCode`)
 *    -- interpretation is correct, but rendered strings can differ in detail
 *    (see `interpreter/test-fixtures/i10863`, which resolves the right type
 *    but prints `List` instead of the expected fully-applied type-lambda
 *    signature).
 */
class Interpreter(pos: SrcPos, classLoader0: ClassLoader, session: Interpreter.Session = new Interpreter.Session)(using Context):

  /** State of mutable fields (`var`s) of `object`s: a `ModuleValue` carries no
   *  field store of its own (it is rebuilt on every access), so writes such as
   *  `MIO.timeoutDeadlineNanos = Long.MaxValue` are recorded here, keyed by
   *  module class and field name, and later reads consult it first.
   */
  private val moduleVars: mutable.Map[(Symbol, String), Object] = session.moduleVars

  import Interpreter.*
  import tpd.*

  // The `AbstractFileClassLoader` REPL-session branch upstream is dropped: the REPL module
  // isn't part of this reduced source set at all (see docs/findings.md's "frontend-only smoke
  // test" scoping), and `AbstractFileClassLoader`'s `ClassLoader#defineClass` needs a real JVM,
  // unsupported by this toolchain the same way `-Yreporter`'s `getConstructor` is (see
  // Driver.scala).
  val classLoader = classLoader0

  /** Local variable environment. Values are either raw host objects (for
   *  primitives/String/collections) or one of the internal wrapper types
   *  below (`ModuleValue`, `InterpretedInstance`).
   */
  type Env = Map[Symbol, Object]
  def emptyEnv: Env = Map.empty
  inline def env(using e: Env): e.type = e

  /** Memoizes `interpretStaticFieldAccess` per symbol, for the lifetime of
   *  this `Interpreter` instance (itself scoped to one macro expansion --
   *  see `Splicer`'s `new SpliceInterpreter` per splice). Real JVM `object`
   *  fields are computed exactly once (at module init) and every later read
   *  returns that SAME instance; without this cache, re-interpreting the
   *  field's RHS tree on every access instead built a FRESH value each
   *  time. Third-party library internals routinely rely on `eq` (physical
   *  identity) against a cached top-level `val` as a fast-path sentinel --
   *  e.g. cats-parse's `Parser.Impl.unmap0`/`unmap`, which compare a
   *  recursively-simplified sub-parser against `Parser.unit` via `eq` to
   *  detect "this already reduced to the always-succeeds parser". A fresh
   *  `Parser.unit` instance on each access made that `eq` check always
   *  false, so the "already unit" fast path was skipped and the un-reduced
   *  value flowed into a later match with no case for it -- a spurious
   *  `MatchError` several calls downstream, reached through http4s's
   *  `uri"..."` literal macro (which validates the literal via cats-parse's
   *  real parser-simplification machinery at macro-expansion time).
   */
  private val staticFieldCache = session.staticFieldCache

  /** Returns the result of interpreting the code in the tree.
   *  Return Some of the result or None if the result type is not consistent with the expected type.
   *  Throws a StopInterpretation if the tree could not be interpreted or a runtime exception occurred.
   */
  final def interpret[T](tree: Tree)(using ct: ClassTag[T]): Option[T] =
    interpretTree(tree)(using emptyEnv) match {
      case obj: T => Some(obj)
      case obj =>
        // TODO upgrade to a full type tag check or something similar
        report.error(em"Interpreted tree returned a result of an unexpected type. Expected ${ct.runtimeClass} but was ${obj.getClass}", pos)
        None
    }

  /** `new annot(..).transform(using quotes)(definition, companion)` for a macro
   *  annotation (`scala.annotation.MacroAnnotation`) whose class is interpreted
   *  from its retained tree rather than loaded reflectively. Returns the
   *  `List[Definition]` it produces.
   */
  final def callMacroAnnotation(annotTree: Tree, definition: Tree, companion: Option[Tree], quotes: scala.quoted.Quotes): List[Tree] =
    given Env = emptyEnv
    val instance = interpretTree(annotTree)
    val abstractTransform = defn.MacroAnnotationClass.info.member(termName("transform")).symbol
    val transform = instance match
      case inst: InterpretedInstance if inst.cls.isClass => abstractTransform.overridingSymbol(inst.cls.asClass).orElse(abstractTransform)
      case _ => abstractTransform
    resolveExternalDefTree(transform) match
      case ddef: DefDef if !ddef.rhs.isEmpty =>
        forceIterable(callUserDefDef(Some(instance), ddef, List(quotes, definition, companion), Nil)).toList.asInstanceOf[List[Tree]]
      case _ =>
        throw new StopInterpretation(em"Cannot interpret `transform` of macro annotation ${annotTree.show}: no retained body", pos)

  /** `main(args)` of a whole program (`scalino-dotc --interpret`, `ScalinoInterpret`): `mainMethod`
   *  is an object's `main` or the static one `@main` generates. A program exception escapes as
   *  itself, or as `InterpretedThrow` when it is an interpreted (user-defined) exception class.
   */
  final def runMain(mainMethod: Symbol, args: Array[String]): Unit =
    given Env = emptyEnv
    programMode = true
    InterpretedInstance.render = renderInstance
    resolveExternalDefTree(mainMethod) match
      case ddef: DefDef if !ddef.rhs.isEmpty =>
        val owner = mainMethod.owner
        val receiver = if owner.is(ModuleClass) then Some(interpretModuleAccess(owner.sourceModule)) else None
        callUserDefDef(receiver, ddef, List(args), Nil)
      case _ =>
        throw new StopInterpretation(em"no retained body for ${mainMethod.showLocated}", pos)

  /** Set by `runMain`/the REPL: a whole program runs, so `programRuntimeCall`'s stand-ins for the
   *  host runtime apply. */
  var programMode = false

  /** The interpreted `toString` of `inst` (`InterpretedInstance.render`). */
  final def renderInstance(inst: InterpretedInstance): String =
    val m = inst.cls.info.member(nme.toString_).suchThat(s => s.is(Method) && s.info.firstParamTypes.isEmpty).symbol
    val body =
      if m.exists && m.owner != defn.AnyClass && m.owner != defn.ObjectClass then resolveExternalDefTree(m)
      else EmptyTree
    val throwable = if inst.cls.derivesFrom(defn.ThrowableClass) then throwableCall(inst, "toString", Nil) else None
    throwable.map(String.valueOf).getOrElse:
      body match
        case ddef: DefDef if !ddef.rhs.isEmpty => String.valueOf(callUserDefDef(Some(inst), ddef, Nil)(using emptyEnv))
        case _ => s"${inst.cls.fullName}@${Integer.toHexString(System.identityHashCode(inst))}"

  /** `Throwable`'s methods on an interpreted exception (its message/cause come from the parent
   *  constructor call, see `bindSuperCtorFields`); None when the class overrides the method. */
  private def throwableCall(inst: InterpretedInstance, name: String, args: List[Object]): Option[Object] =
    val overridden =
      val m = inst.cls.info.member(name.toTermName).symbol
      m.exists && !m.owner.is(JavaDefined)
    if overridden then None
    else
      def message: Object =
        val m = inst.fields.getOrElse(ThrowableMessageField, null)
        if m == null then inst.fields.get(ThrowableCauseField).map(String.valueOf).orNull else m
      (name, args) match
        case ("getMessage" | "getLocalizedMessage", Nil) => Some(message)
        case ("getCause", Nil) => Some(inst.fields.getOrElse(ThrowableCauseField, null))
        case ("toString", Nil) =>
          val m = message
          Some(inst.cls.fullName.toString + (if m == null then "" else s": $m"))
        case ("initCause", c :: Nil) => inst.fields(ThrowableCauseField) = c; Some(inst)
        case ("getStackTrace", Nil) => Some(new Array[Object](0))
        case ("setStackTrace", _ :: Nil) | ("addSuppressed", _ :: Nil) => Some(interpretUnit())
        case ("fillInStackTrace", Nil) => Some(inst)
        case ("getSuppressed", Nil) => Some(new Array[Object](0))
        case ("printStackTrace", Nil) => System.err.println(inst.toString); Some(interpretUnit())
        case _ => None

  /** Calls into the parts of the Scala runtime whose bodies need the host (thread-locals, the
   *  process): `Console`'s streams are its `DynamicVariable`s, read on the host instead; `StdIn`
   *  reads the host's stdin; `sys.exit` ends the program (`ProgramExit`). Only in `programMode`.
   */
  private def programRuntimeCall(fn: Symbol, args: => List[Object]): Option[Object] =
    if !programMode then None
    else
      val owner = fn.owner.fullName.toString.stripSuffix("$")
      (owner, fn.name.toString) match
        case ("scala.Console", "out") => Some(Console.out)
        case ("scala.Console", "err") => Some(Console.err)
        case ("scala.Console", "in") => Some(Console.in)
        case ("scala.Console", "flush") => Console.flush(); Some(interpretUnit())
        case ("scala.io.StdIn", "readLine") if args.isEmpty => Some(scala.io.StdIn.readLine())
        case ("scala.io.StdIn", "readInt") => Some(Int.box(scala.io.StdIn.readInt()))
        case ("scala.io.StdIn", "readLong") => Some(Long.box(scala.io.StdIn.readLong()))
        case ("scala.io.StdIn", "readDouble") => Some(Double.box(scala.io.StdIn.readDouble()))
        case ("scala.io.StdIn", "readBoolean") => Some(Boolean.box(scala.io.StdIn.readBoolean()))
        case ("scala.io.StdIn", "readChar") => Some(Char.box(scala.io.StdIn.readChar()))
        case ("scala.sys.package", "exit") =>
          throw ProgramExit(args match { case (n: Integer) :: Nil => n.intValue; case _ => 0 })
        case ("java.lang.System", "exit") =>
          throw ProgramExit(args match { case (n: Integer) :: Nil => n.intValue; case _ => 0 })
        case _ => None

  /** Evaluates one top-level statement or expression (the REPL, `ScalinoRepl`): `this` of the
   *  enclosing wrapper object is bound to its module value.
   */
  final def evalStatement(tree: Tree, wrapper: Symbol): Object =
    programMode = true
    InterpretedInstance.render = renderInstance
    tree match
      // an object's `val`/`var`: initialised now, in statement order, and kept in the session
      case vdef: ValDef if !vdef.symbol.is(Lazy) => interpretStaticFieldAccess(vdef.symbol)
      case _: MemberDef | _: Import => interpretUnit()
      case _ =>
        val module = interpretModuleAccess(wrapper.sourceModule)(using emptyEnv)
        interpretTree(tree)(using bindThis(emptyEnv, wrapper, module))

  /** Returns the result of interpreting the code in the tree.
   *  Throws a StopInterpretation if the tree could not be interpreted or a runtime exception occurred.
   */
  protected def interpretTree(tree: Tree)(using Env): Object = {
    if debugEnabled then
      Console.err.println(s"[interp] ${tree.getClass.getSimpleName}: ${tree.show}")
    recentTrees(recentIdx & 127) = tree
    recentIdx += 1
    steps += 1
    if steps % 200000L == 0L && outerDiag then
      Console.err.println(s"[watchdog] t=${System.currentTimeMillis() % 1000000} steps=$steps depth=${defStack.size} frames: ${defStack.take(8).map(_.showLocated).mkString(" <- ")}\n   recent: ${(0 until 12).flatMap(i => Option(recentTrees((recentIdx - 1 - i) & 127))).map(t => t.getClass.getSimpleName + ":" + t.show.take(70).replace("\n", " ")).mkString(" | ")}")
    interpretTree0(tree)
  }

  /** Ring buffer of the last interpreted trees (diagnostics for stack overflows). */
  private val recentTrees = new Array[Tree](128)
  private var recentIdx = 0
  private var steps = 0L
  private var newCount = 0L
  private def interpretTree0(tree: Tree)(using Env): Object = tree match {
    case Literal(Constant(value)) =>
      interpretLiteral(value)

    case tree: Ident if tree.symbol.is(Inline, butNot = Method) =>
      tree.tpe.widenTermRefExpr match
        case ConstantType(c) => c.value.asInstanceOf[Object]
        case _ =>
          if env.contains(tree.symbol) then env(tree.symbol)
          else throw new StopInterpretation(em"${tree.symbol} could not be inlined", tree.srcPos)

    case tree: Ident if env.contains(tree.symbol) =>
      if debugEnabled && tree.symbol.name.toString == "x" then
        Console.err.println(s"[identLookup] sym=${tree.symbol} id=${System.identityHashCode(tree.symbol)} boundValueClass=${env(tree.symbol).getClass} owner=${tree.symbol.owner}")
      env(tree.symbol) match
        case v: InterpretedVar => v.value
        case v: LocalLazyVal => v.force()
        // A by-name parameter (`x: => B`): re-run its captured argument
        // expression on every reference (real by-name semantics -- no
        // caching, unlike a local `val`), not just once when the call was
        // built. See `ByNameArg`.
        case v: ByNameArg => v.force()
        // A bare `Ident` (no enclosing `Apply`) referencing a local `def`
        // only ever happens for a truly nullary def (`def foo = ...`, no
        // parameter list at all -- `def foo() = ...` requires explicit call
        // parens and would show up as `Apply(Ident(foo), Nil)`, handled by
        // the `Call`/`LocalDef` case below instead). Must invoke it, not
        // hand back the raw `LocalDef` closure wrapper as if it were the
        // value (e.g. `Iterator.slice`'s local `def adjustedBound = ...`
        // used bare as `adjustedBound min (until - lo)`).
        case v: LocalDef if v.ddef.termParamss.isEmpty =>
          // A `return` in a local def exits that def (not the enclosing method).
          try returnedValue(interpretTree(methodBody(v.ddef))(using v.closureEnv))
          catch case LabeledReturn(label, value) if label == v.ddef.symbol => value
        case v => v

    // `this` inside a method/constructor body we're interpreting: `env`
    // already binds the owning class symbol to the receiver (see
    // `callUserDefDef`/`interpretNew` below); a module's own `this` that
    // isn't currently bound (e.g. reached via a static call) falls back to
    // its `ModuleValue`, same as an explicit module access would produce.
    case tree: This =>
      if debugEnabled then
        Console.err.println(s"[interpThis] sym=${tree.symbol} id=${System.identityHashCode(tree.symbol)} envKeys=${env.keys.map(k => s"$k(${System.identityHashCode(k)})").mkString(",")}")
      env.get(tree.symbol) match
        case Some(v) => v
        case None if tree.symbol.is(Module) => ModuleValue(tree.symbol)
        // `reflectModule.this` (real Quotes.scala: `trait reflectModule {
        // self: reflect.type => ... }`, the self-type every `quotes.reflect`
        // member -- e.g. a real `TreeMap`'s own default `transformTerm`
        // body -- is declared against): unlike an ordinary module, there's
        // no single bound instance to look up in `env` here, since a
        // self-type reference isn't threaded through as a parameter/`this`
        // binding the way a real receiver is. But `QuotesImpl` carries no
        // state of its own beyond the ambient `Context` (`QuotesImpl.apply`
        // is a synonym for `new QuotesImpl`), so any freshly-built instance
        // is a semantically valid stand-in for "the current quotes.reflect
        // bundle" -- same story as `ExprImpl`/`TypeImpl` being built fresh
        // from a tree elsewhere in this file, just for the reflect-bundle
        // receiver itself instead of an expression/type value.
        case None if tree.symbol.name.toString == "reflectModule" =>
          scala.quoted.runtime.impl.QuotesImpl().asInstanceOf[Object]
        case None =>
          throw new StopInterpretation(
            em"""Unexpected tree could not be interpreted: ${tree.toString}
                |  (`this` of ${tree.symbol.showLocated} is not bound; bound classes: ${envKeys(env).filter(_.isClass).distinct.map(_.name.toString).toList.sorted.mkString(", ")})""",
            tree.srcPos)

    // `super.foo(...)`: the receiver value is just the same `this` --
    // `fn.symbol` for a super-qualified select is already resolved
    // *statically* to the specific parent/mixin's own method (dotc does
    // this at typer time, no vtable lookup), so `resolveExternalDefTree`
    // finds that exact non-overriding body directly; nothing here needs to
    // (or should) redo virtual dispatch by the receiver's concrete class.
    case Super(qual, _) => interpretTree(qual)

    case If(cond, thenp, elsep) =>
      if asBoolean(interpretTree(cond)) then interpretTree(thenp) else interpretTree(elsep)

    case WhileDo(cond, body) =>
      var returned: Object = null
      while returned == null && asBoolean(interpretTree(cond)) do
        interpretTree(body) match
          case r: ReturnValue => returned = r
          case _ =>
      if returned != null then returned else interpretUnit()

    case Try(expr, cases, finalizer) =>
      try
        try interpretTree(expr)
        // A `throw` interpreted below always throws `InterpretedThrow`
        // (its own interpreted value, e.g. an `InterpretedInstance`, isn't
        // a real `Throwable` `throw` could raise directly) -- match cases
        // against the *unwrapped* value, same as a real `catch` would see
        // the real exception object, not some wrapper around it.
        catch
          case InterpretedThrow(value) =>
            interpretCases(cases, value).getOrElse(throw InterpretedThrow(value))
          // `NonFatalInterpretedException` is `scala.util.control.NonFatal`
          // itself, which never matches `StopInterpretation` (a
          // `ControlThrowable`, see its own doc) -- so this genuinely only
          // ever sees a real exception from the program being interpreted,
          // never our own "give up, unsupported" signal.
          case NonFatalInterpretedException(ex) =>
            interpretCases(cases, ex).getOrElse(throw ex)
      finally
        if !finalizer.isEmpty then interpretTree(finalizer)

    case Labeled(bind, expr) =>
      try interpretTree(expr)
      catch case LabeledReturn(label, value) if label == bind.symbol => value

    case Return(expr, from) =>
      val value = if expr.isEmpty then interpretUnit() else interpretTree(expr)
      if safeReturns.contains(tree) then new ReturnValue(value)
      else throw LabeledReturn(from.symbol, value)

    case Match(selector, cases) =>
      val scrutinee = interpretTree(selector)
      // A real Scala `match` with no matching case throws `MatchError` at
      // runtime, same as the JVM would -- not an interpreter-giving-up
      // `StopInterpretation`. This matters beyond fidelity: `-Yretain-trees`
      // keeps the PRE-lowering tree, so a `{ case pat if guard => body }`
      // partial-function literal's `apply`/`applyOrElse` retains exactly
      // the cases the user wrote, with no synthetic catch-all -- the real
      // "unmatched -> false (isDefinedAt) / throw (apply)" split is a
      // LATER lowering phase this interpreter never sees. Throwing a real
      // `MatchError` here (instead of hard-stopping) lets that existing
      // machinery work as intended: e.g. `List#collect`'s real interpreted
      // body already expects a genuine `MatchError` from a non-matching
      // element (see the `"isDefinedAt"`/`"lift"` intrinsics' own `catch
      // case _: MatchError`). A raw `throw`, NOT wrapped in `InterpretedThrow`
      // (that wrapper exists only for values that ISN'T already a real
      // `Throwable`, e.g. a user-defined exception class interpreted as an
      // `InterpretedInstance` -- see its own doc) -- a `MatchError` already
      // is one, and every one of those existing `catch case _: MatchError`
      // sites (native Scala code in this very file) needs the genuine
      // exception type to actually match, not our wrapper's.
      interpretCases(cases, scrutinee).getOrElse {
        if debugEnabled then
          try Console.err.println(s"[unmatchedMatch] at ${tree.sourcePos} selector=${selector.show} cases=${cases.map(_.pat.show)} scrutinee=$scrutinee")
          catch case scala.util.control.NonFatal(e) => Console.err.println(s"[unmatchedMatch] (show failed: $e) scrutinee=$scrutinee")
        throw new MatchError(scrutinee)
      }

    case Assign(lhs, rhs) =>
      lhs match
        // A mutable local bound as an `InterpretedVar` in `env`.
        case _ if env.get(lhs.symbol).exists(_.isInstanceOf[InterpretedVar]) =>
          val newValue = interpretTree(rhs)
          env(lhs.symbol).asInstanceOf[InterpretedVar].value = newValue
          // A class-body `var` (of an anonymous/local class built by `interpretBlock`) is
          // ALSO mirrored into its instance's `fields`, which is what later member reads
          // (`this.x`) see -- keep that copy current too, or the write is invisible there.
          if lhs.symbol.owner.isClass then
            env.get(lhs.symbol.owner) match
              case Some(inst: InterpretedInstance) => inst.fields(lhs.symbol.name.toString) = newValue
              case _ => ()
          interpretUnit()
        // `this.field = ...` (or `obj.field = ...`): a real instance-field
        // mutation (e.g. `ArrayBuilder`'s own `elems`/`size`/`capacity`
        // bookkeeping) -- write straight into the `InterpretedInstance`'s
        // field store, memoization-cached reads (the class-body-`val`
        // fallback in `interpretInstanceCall`) included.
        case Select(qual, name) =>
          interpretTree(qual) match
            case inst: InterpretedInstance =>
              val rv = interpretTree(rhs)
              inst.fields(name.toString) = rv; interpretUnit()
            case ModuleValue(mcls) =>
              val rv = interpretTree(rhs)
              moduleVars((mcls, name.toString)) = rv; interpretUnit()
            // The write-side counterpart of `reflectiveFieldRead`: a REAL
            // host object's own uncurated method body mutating its OWN
            // private state (e.g. `ArrayBuffer#update`'s real
            // `mutationCount = mutationCount + 1` bookkeeping, reached
            // through cats-parse's own `DropRightIterator`, itself reached
            // through http4s's `uri"..."` literal macro) -- there's no
            // `.fields` map on a real object to write into, so without this
            // the assignment just crashes as an "unexpected tree". Write
            // the REAL field via reflection instead, when the receiver
            // actually has one.
            case recv if reflectiveFieldWrite(recv, lhs.symbol, interpretTree(rhs)) => interpretUnit()
            case _ => unexpectedTree(tree)
        // `fieldOfObject = ...` written unqualified inside the object's own body.
        case id: Ident if id.symbol.is(Mutable) && id.symbol.owner.is(ModuleClass) =>
          val rv = interpretTree(rhs)
          moduleVars((id.symbol.owner, id.symbol.name.toString)) = rv
          interpretUnit()
        // `field = ...` written unqualified inside an interpreted class's own body.
        case id: Ident if id.symbol.is(Mutable) && id.symbol.owner.isClass && env.get(id.symbol.owner).exists(_.isInstanceOf[InterpretedInstance]) =>
          val rv = interpretTree(rhs)
          env(id.symbol.owner).asInstanceOf[InterpretedInstance].fields(id.symbol.name.toString) = rv
          interpretUnit()
        case _ => unexpectedTree(tree)

    case Select(qual, name) if isPrimitiveOp(tree.symbol, qual.tpe) =>
      interpretPrimitiveOp(tree.symbol.name.toString, interpretTree(qual), Nil, qual.tpe.classSymbol)

    // TODO disallow interpreted method calls as arguments
    case Call(fn, args) =>
      // Read once: `Tree.symbol` recomputes the denotation of a `Select`.
      val fnSym = fn.symbol
      // Library TASTy is pickled before inlining: a call to an inline method whose body only
      // means something once inlined (a macro, an inline match, `summonInline`, `error`) is
      // expanded by the compiler's own inliner, as compiling that library did, and the
      // expansion interpreted. ducktape's `Debug.derived`, fansi's implicit `sourcecode.Name`.
      // Owned by the interpreted code that makes the call (library code), not by the macro's
      // call site: what is accessible there is (ducktape's `private[ducktape] given level`).
      if fnSym.is(Inline) && fnSym.is(Method) && expandsWhenInlined(fnSym) then
        val callOwner = defStack.headOption.getOrElse(fnSym)
        return interpretTree(dotty.tools.dotc.inlines.Inlines.inlineCall(tree)(using ctx.withOwner(callOwner)))
      val rawArgs = if args.isEmpty then Nil else if args.tail.isEmpty then args.head else args.flatten
      // `Call`'s own extractor discards any `TypeApply` type arguments
      // (`Call0`'s `case TypeApply(Call0(fn, argss), _) => Some((fn, argss))`)
      // -- walk the ORIGINAL tree (before that extraction) to recover them,
      // threaded through to `callUserDefDef` below so it can bind the
      // callee's own type-parameter symbols in `env`, the same way term
      // params already are. Needed for any polymorphic macro helper whose
      // OWN body later constructs a quote referencing its type parameter
      // directly (not through a `given Type[T]` value, which already
      // worked via `quotedTypeGivenValue`) -- e.g. `Predef.valueOf[T]`
      // inside upickle's derivation macro, which otherwise leaks the
      // unsubstituted `T` symbol into the spliced-in code and fails later
      // with "No singleton value available for T".
      // `callTypeArgs` reads the type arguments as WRITTEN at this call
      // site -- for a forwarding call (e.g. an `inline$foo` wrapper
      // calling the real `foo[T0, T](...)` using ITS OWN, already-bound,
      // type-parameter symbols as the syntax), that's a `TypeRef` to the
      // CALLER's type param, not yet the concrete type -- resolve it
      // through the current `env`'s own type bindings first (same
      // substitution `Splicer.scala`'s `TreeTypeMap` step applies when
      // constructing a quote), so what gets bound for the callee is
      // always the fully-concrete type, however many forwarding hops away
      // from the original call site with real type arguments.
      // Scanning the whole env for type bindings is O(env size): only do it for
      // a call that actually has type arguments to resolve.
      val rawTypeArgs = callTypeArgs(tree)
      val typeArgs =
        if rawTypeArgs.isEmpty then Nil
        else
          val typeBindings = env.iterator.collect { case (sym, tp: Type) => (sym, tp) }.toList
          val (from, to) = typeBindings.unzip
          rawTypeArgs.map(t => if typeBindings.isEmpty then t else t.subst(from, to)).map(resolveDependentType)
      if fnSym == defn.Predef_classOf then
        // `classOf[T]`: the real compiler never actually runs `Predef`'s own
        // body for this (`null.asInstanceOf[Class[T]]`) -- `ConstFold`
        // recognizes the call and const-folds it to `T` itself before this
        // tree would ever reach a backend. Falling through to the generic
        // dispatch below would instead interpret that literal body, handing
        // back a real `null` with `T` erased -- useless the moment a caller
        // (e.g. `scala.runtime.ClassValueCompat`'s JDK-feature probe) calls
        // a real method on the result. Same representation `classOf[T]`
        // already has everywhere else in this interpreter (see `isPrimitive`
        // below): the real dotc `Type`, not a loadable JVM `Class`.
        // Erased to the plain class type (`classOf[LinkedHashMap[?, ?]]` is
        // the class `LinkedHashMap`), so it compares `==` to what
        // `getClass` on an interpreted instance answers (`cls.typeRef`).
        typeArgs.head match
          case at: AppliedType if at.typeSymbol.isClass && at.typeSymbol != defn.ArrayClass => at.typeSymbol.typeRef
          case other => other
      else if fn.name == nme.asInstanceOf_ || fn.name == nme.asInstanceOfPM then
        // `$asInstanceOf$` (`asInstanceOfPM`): the synthetic cast the
        // pattern-matcher's own GADT/type-refinement inserts after a typed
        // pattern (`case x: Foo[t] => ... x used as Foo[t] ...`), same
        // "nothing to actually cast, values here are already erased
        // `Object`s" story as ordinary `.asInstanceOf`.
        interpretTree(fn.qualifier)
      else if fn.name == nme.isInstanceOf_ then
        // Previously always `true` ("best effort: we don't retain the type
        // argument through the `Call` extractor") -- but `typeArgs` above
        // (recovered from the ORIGINAL tree for exactly this kind of case,
        // see its own doc comment) already carries it, this just wasn't
        // wired up. An always-true `isInstanceOf` silently breaks any real
        // runtime type dispatch built on it -- e.g. cats-parse's own
        // `Parser.oneOf0`, which fast-paths via
        // `ps.forall(_.isInstanceOf[Parser[_]])` before treating `ps` as a
        // `List[Parser[A]]`; with this stubbed true, a `Parser0`-only
        // element (e.g. `Pure`, from `Parser.unit`) sailed through into
        // that `Parser`-typed fast path and later reached `Parser.Impl
        // .unmap` (which, unlike `unmap0`, has no case for `Pure`) -- a
        // spurious `MatchError` several calls downstream, reached through
        // http4s's `uri"..."` literal macro (which validates the literal
        // via cats-parse's real parser-simplification machinery at macro-
        // expansion time). Reuses `matchesRuntimeType`'s real ancestry
        // check -- same logic already relied on for typed pattern tests
        // (`case x: Foo => ...`), just invoked here as a plain boolean
        // instead of driving a match.
        val v = interpretTree(fn.qualifier)
        typeArgs.headOption match
          case Some(t) => Boolean.box(matchesRuntimeType(v, t))
          case None => Boolean.box(true) // no recovered type arg -- best effort
      // `&&`/`||` on `Boolean` are call-by-name on their right operand
      // (real signature: `def &&(that: => Boolean): Boolean`) specifically
      // so short-circuiting can skip it -- unlike every OTHER primitive op
      // below, evaluating it unconditionally isn't just wasted work, it can
      // outright crash: a guard like `x.isInstanceOf[Foo] && x.asInstanceOf
      // [Foo].bar` (or the equivalent compiler-generated shape behind a
      // `for case pat <- xs if guard` type-test) relies on the right side
      // never running once the left is already false. Must special-case
      // ahead of the generic `isPrimitiveOp` dispatch below, which hands
      // `evalNonErased` no `fn` and so always evaluates eagerly.
      else if (fn.name == nme.ZAND || fn.name == nme.ZOR) && isPrimitiveOp(fnSym, fn.qualifier.tpe) && rawArgs.size == 1 then
        val lhs = asBoolean(interpretTree(fn.qualifier))
        if fn.name == nme.ZAND then Boolean.box(lhs && asBoolean(interpretTree(rawArgs.head)))
        else Boolean.box(lhs || asBoolean(interpretTree(rawArgs.head)))
      else if isPrimitiveOp(fnSym, fn.qualifier.tpe) && args.nonEmpty then
        interpretPrimitiveOp(fnSym.name.toString, interpretTree(fn.qualifier), evalNonErased(rawArgs),
          fn.qualifier.tpe.classSymbol, fnSym.info.firstParamTypes.headOption.fold(NoSymbol)(_.classSymbol))
      else if fnSym == defn.throwMethod then
        val thrown = interpretTree(rawArgs.head)
        if debugEnabled then
          Console.err.println(s"[interpThrow] at ${tree.sourcePos} value=$thrown")
        throw InterpretedThrow(thrown)
      else if (fnSym.isConstructor)
        // `new Foo[T](...)`: the type arguments sit on the constructor's
        // `TypeApply`, not on the `New` node's own (bare class) type.
        interpretNew(fnSym, rawArgs, if typeArgs.nonEmpty && !fn.qualifier.tpe.isInstanceOf[AppliedType] && fnSym.owner.isClass && fnSym.owner.asClass.typeParams.size == typeArgs.size then AppliedType(fn.qualifier.tpe, typeArgs) else fn.qualifier.tpe)
      else if (fnSym.is(Module))
        // An `object` nested in a class/trait, reached through an instance
        // (`mio.unsafe`, `this.CrossQuotes`): its members may reference the
        // enclosing instance (`MIO.this`), so it has to be that instance's own
        // module, not a free-standing `ModuleValue`.
        fn match
          case Select(qual, _) if !fnSym.isStatic && fnSym.owner.isClass =>
            interpretTree(qual) match
              case inst: InterpretedInstance => nestedModuleInstance(inst, fnSym, fnSym.name.toString)
              // `object s` nested in a HOST `StringContext` (pattern `s"a$x"`):
              // its enclosing instance can't be bound, see `StringContextExtractor`.
              case sc: scala.StringContext if fnSym.name.toString == "s" => StringContextExtractor(sc)
              case _ => interpretModuleAccess(fnSym)
          case _ => interpretModuleAccess(fnSym)
      else if (fnSym.is(Method) && fnSym.isStatic) {
        interpretStaticCall(fnSym.owner, fnSym, rawArgs, typeArgs)
      }
      else if fnSym.isStatic then
        assert(args.isEmpty)
        interpretStaticFieldAccess(fnSym)
      else if (fn.qualifier.symbol.is(Module) && fn.qualifier.symbol.isStatic)
        if (fn.name == nme.asInstanceOfPM)
          interpretModuleAccess(fn.qualifier.symbol)
        else {
          // Real receiver (not just its class symbol) so a method inherited
          // from an external trait/superclass -- one whose *own* body
          // references `this` (e.g. `ClassValueCompat#get` calling
          // `instance.get(cls)`) -- has something to bind `this` to.
          // `interpretInstanceCall` already re-derives the collection-factory
          // fast path from a `ModuleValue` receiver, so ordinary calls like
          // `List.apply(...)` behave exactly as before.
          interpretInstanceCall(interpretModuleAccess(fn.qualifier.symbol), fnSym, rawArgs, fn.srcPos, typeArgs)
        }
      else if env.get(fnSym).exists(_.isInstanceOf[LocalDef]) then
        val LocalDef(ddef, closureEnv) = env(fnSym).asInstanceOf[LocalDef]: @unchecked
        val params = ddef.termParamss.flatten.map(_.symbol)
        // Bind the local def's own type parameters to the call site's
        // concrete type arguments too (as `callUserDefDef` does for a
        // member def): a quote built inside its body that names `T`
        // directly (jsoniter's local `genReadLeafClass[T: Type]`, called
        // with a pattern-bound `st`) otherwise keeps the raw type-param
        // symbol and the spliced code fails to typecheck against it.
        val withTypeParams = ddef.leadingTypeParams.map(_.symbol).zip(typeArgs).foldLeft(closureEnv)((e, pv) => e.updated(pv._1, pv._2))
        val callEnv = bindNonErased(params, rawArgs).foldLeft(withTypeParams)((e, pv) => e.updated(pv._1, pv._2))
        // A `return` in a local def exits that def (not the enclosing method).
        try returnedValue(interpretTree(methodBody(ddef))(using callEnv))
        catch case LabeledReturn(label, value) if label == ddef.symbol => value
      else if (env.contains(fnSym))
        // `fnSym` is a local `val`/parameter bound to an already-
        // interpreted function VALUE (not a real method symbol, so none of
        // the branches above applied) -- a bare reference (`rawArgs.isEmpty`,
        // e.g. passing the closure around as a value) just returns it
        // unapplied, same as always. But `Call`'s own extractor also
        // flattens a REAL, ARGUMENT-CARRYING call on such a value (e.g.
        // `readVal('x)` where `readVal: Quotes ?=> Expr[B] => Expr[Unit]` is
        // itself a local parameter, reached through jsoniter-scala's own
        // `genReadCollection`) down to this exact same `(fn, rawArgs)`
        // shape -- returning the raw closure UNAPPLIED there silently
        // dropped every argument, leaking the closure itself as if it were
        // the call's result. `resolveNestedSplices`'s own nested-splice
        // fuel loop (`Splicer.scala`) then "helpfully" kept re-applying
        // fresh dummy `QuotesImpl`s to whatever function value it got back
        // (its own doc comment: "keep feeding a fresh `QuotesImpl` while
        // the result is still an unapplied function") -- silently binding a
        // REAL value-typed parameter (like `readVal`'s own `Expr[B]` arg)
        // to a bogus `QuotesImpl` instead of the real argument, several
        // calls downstream of where this actually went wrong. Apply
        // `rawArgs` left-to-right instead whenever there are any.
        val v = env(fnSym)
        if rawArgs.isEmpty then v
        else
          // Apply one *param-list group* at a time (`args: List[List[Tree]]`,
          // still in scope from the outer `Call(fn, args)` match), not
          // `rawArgs` (`args.flatten`, which loses the grouping). Folding
          // over the FLATTENED list one arg at a time via `applyFn1` alone
          // is only correct if every original param list had exactly one
          // arg (true currying) -- but a real, common shape here is
          // `Quotes ?=> (A, B) => C` (e.g. jsoniter-scala's own `writeVal`/
          // `readVal` helper params), whose SECOND param list carries TWO
          // args at once. Folding that flattened would call `applyFn1` on
          // the already-real `Function2` result of the first (correct,
          // one-arg) application with just ONE of its two args, crashing
          // with "not a callable single-argument function" (confirmed via
          // `SCALINO_INTERP_DEBUG=1`: the value was a real `Function2`, not
          // `Function1`). Applying each ORIGINAL group as one call, with
          // the group's own arity, avoids that.
          // Each group's own type arguments (`f(using q)[t](a)`, `f` returning a polymorphic
          // function value) are what a polymorphic closure binds its type parameters to (see
          // `closureDef` below).
          val groupTargs = fnGroupTypeArgs(tree)
          val perGroup = if groupTargs.size == args.size then groupTargs else args.map(_ => Nil)
          args.lazyZip(perGroup).foldLeft(v) { case (acc, (argGroup, targs)) =>
            val groupValues = argGroup.map(interpretTree)
            currentTypeArgs = if targs.isEmpty then Nil else resolveCallTypeArgs(targs)
            applyFnGroup(acc, groupValues)
          }
      else if quotedTypeGivenValue(tree.symbol).isDefined then
        quotedTypeGivenValue(tree.symbol).get
      else if (tree.symbol.is(InlineProxy))
        interpretTree(tree.symbol.defTree.asInstanceOf[ValOrDefDef].rhs)
      else
        // General instance method call on a receiver we've already evaluated
        // (the case upstream never needed: it always had real bytecode to
        // fall back on for this). `fn.qualifier` being a `Super` node means
        // `interpretTree` on it just unwraps to the plain receiver value
        // (see the `Super` case above) -- the "don't virtually dispatch"
        // part of a super call has to be threaded through separately, via
        // `staticDispatch`, or it's lost entirely.
        val receiver = interpretTree(fn.qualifier)
        // A call through a structural refinement (`f.apply[T](x)` on a
        // `PolyFunction { def apply[...] }` value, whose member has no symbol
        // of its own): resolve the method by name on the receiver's class.
        val target =
          if fnSym.exists then fnSym
          else (receiver, fn) match
            case (inst: InterpretedInstance, sel: Select) =>
              val argCount = rawArgs.size
              val cands = inst.cls.info.member(sel.name).alternatives.map(_.symbol).filter(_.is(Method))
              cands.find(c => c.denot.paramSymss.flatten.count(_.isTerm) == argCount).orElse(cands.headOption).getOrElse(NoSymbol)
            case _ => NoSymbol
        receiver match
          // ... or on a polymorphic function value the interpreter built (a host closure, see
          // `closureDef` below): applied one group at a time, like a local function value.
          case _: (Function0[?] | Function1[?, ?] | Function2[?, ?, ?] | Function3[?, ?, ?, ?] | Function4[?, ?, ?, ?, ?])
              if !target.exists && (fn match { case Select(_, name) => name == nme.apply; case _ => false }) && !receiver.isInstanceOf[Iterable[?]] =>
            val groupTargs = fnGroupTypeArgs(tree)
            val perGroup = if groupTargs.size == args.size then groupTargs else args.map(_ => Nil)
            args.lazyZip(perGroup).foldLeft(receiver) { case (acc, (argGroup, targs)) =>
              val groupValues = argGroup.map(interpretTree)
              currentTypeArgs = if targs.isEmpty then Nil else resolveCallTypeArgs(targs)
              applyFnGroup(acc, groupValues)
            }
          case _ =>
            interpretInstanceCall(receiver, target, rawArgs, fn.srcPos, typeArgs, staticDispatch = fn.qualifier.isInstanceOf[Super])

    case closureDef((ddef @ DefDef(_, ValDefs(arg :: Nil) :: Nil, _, _))) =>
      new InterpretedFn1(ddef, arg.symbol, env)

    // A polymorphic function literal (`[X] => (v: Val) => ...`, borer's `renderEach` callback): a
    // closure whose method has a type-parameter clause. Its type parameters are bound when it is
    // applied, to the type arguments of that `apply[t](...)` call (`currentTypeArgs`, recorded
    // after the call's arguments were evaluated).
    case closureDef(ddef @ DefDef(_, (tparams @ (_: TypeDef) :: _) :: (params: List[ValDef @unchecked]) :: Nil, _, _)) =>
      val tsyms = tparams.map(_.symbol)
      val syms = params.map(_.symbol)
      val capturedEnv = env
      def withTypeArgs(): Env =
        val targs = currentTypeArgs
        if targs.size != tsyms.size then capturedEnv
        else tsyms.lazyZip(targs).foldLeft(capturedEnv)((e, st) => e.updated(st._1, st._2))
      syms.size match
        case 0 => () => interpretTree(ddef.rhs)(using withTypeArgs())
        case 1 => (a: AnyRef) => interpretTree(ddef.rhs)(using withTypeArgs().updated(syms(0), a))
        case 2 => (a: AnyRef, b: AnyRef) => interpretTree(ddef.rhs)(using withTypeArgs().updated(syms(0), a).updated(syms(1), b))
        case n => throw new StopInterpretation(em"Interpreter (own implementation): polymorphic closures of arity $n are not supported", ddef.srcPos)

    // General N-ary closures (e.g. the 3-arg `termHole` callback PickleQuotes
    // generates for a quote's nested splices: `(idx, holeArgs, quotes) => ...`).
    // Not executed now -- returned as a real Scala closure for the real
    // QuotesImpl.unpickleExprV2 to invoke later, same as upstream.
    case closureDef(ddef @ DefDef(_, (params: List[ValDef @unchecked]) :: Nil, _, _)) =>
      val syms = params.map(_.symbol)
      val capturedEnv = env
      syms.size match
        case 0 => () => interpretTree(ddef.rhs)(using capturedEnv)
        case 2 => (a: AnyRef, b: AnyRef) => interpretTree(ddef.rhs)(using capturedEnv.updated(syms(0), a).updated(syms(1), b))
        case 3 => (a: AnyRef, b: AnyRef, c: AnyRef) => interpretTree(ddef.rhs)(using capturedEnv.updated(syms(0), a).updated(syms(1), b).updated(syms(2), c))
        case 4 => (a: AnyRef, b: AnyRef, c: AnyRef, d: AnyRef) => interpretTree(ddef.rhs)(using capturedEnv.updated(syms(0), a).updated(syms(1), b).updated(syms(2), c).updated(syms(3), d))
        case 5 => (a: AnyRef, b: AnyRef, c: AnyRef, d: AnyRef, e: AnyRef) => interpretTree(ddef.rhs)(using capturedEnv.updated(syms(0), a).updated(syms(1), b).updated(syms(2), c).updated(syms(3), d).updated(syms(4), e))
        case 6 => (a: AnyRef, b: AnyRef, c: AnyRef, d: AnyRef, e: AnyRef, f: AnyRef) => interpretTree(ddef.rhs)(using capturedEnv.updated(syms(0), a).updated(syms(1), b).updated(syms(2), c).updated(syms(3), d).updated(syms(4), e).updated(syms(5), f))
        case 7 => (a: AnyRef, b: AnyRef, c: AnyRef, d: AnyRef, e: AnyRef, f: AnyRef, g: AnyRef) => interpretTree(ddef.rhs)(using capturedEnv.updated(syms(0), a).updated(syms(1), b).updated(syms(2), c).updated(syms(3), d).updated(syms(4), e).updated(syms(5), f).updated(syms(6), g))
        case 8 => (a: AnyRef, b: AnyRef, c: AnyRef, d: AnyRef, e: AnyRef, f: AnyRef, g: AnyRef, h: AnyRef) => interpretTree(ddef.rhs)(using capturedEnv.updated(syms(0), a).updated(syms(1), b).updated(syms(2), c).updated(syms(3), d).updated(syms(4), e).updated(syms(5), f).updated(syms(6), g).updated(syms(7), h))
        case n => throw new StopInterpretation(em"Interpreter (own implementation): closures of arity $n are not supported", ddef.srcPos)

    // Interpret `foo(j = x, i = y)` which it is expanded to
    // `val j$1 = x; val i$1 = y; foo(i = i$1, j = j$1)`
    case Block(stats, expr) => interpretBlock(stats, expr)
    case NamedArg(_, arg) => interpretTree(arg)

    case Inlined(_, bindings, expansion) => interpretBlock(bindings, expansion)

    case Typed(expr, _) =>
      interpretTree(expr)

    case SeqLiteral(elems, _) =>
      interpretVarargs(elems.map(e => interpretTree(e)))

    case _ =>
      unexpectedTree(tree)
  }

  private def asBoolean(o: Object): Boolean = o.asInstanceOf[Boolean]

  /** Recovers a call's own type arguments (e.g. `[T]` in `fn[T](args)`) by
   *  walking the ORIGINAL tree down through any wrapping `Apply`s to the
   *  innermost `TypeApply` -- `Call`'s own extractor (`Call0`) discards
   *  them entirely, only keeping `fn`/the term `args`. See `callUserDefDef`
   *  for why these need recovering at all.
   */
  /** The type arguments of each argument group of a call on a function value, outermost last:
   *  `f.apply(q).apply[t](a)` gives `List(Nil, List(t))`.
   */
  private def fnGroupTypeArgs(tree: Tree): List[List[Type]] = tree match
    case Apply(TypeApply(inner, targs), _) => fnGroupTypeArgs(inner) :+ targs.map(_.tpe)
    case Apply(fun, _) => fnGroupTypeArgs(fun) :+ Nil
    case Select(qual, nme.apply) => fnGroupTypeArgs(qual)
    case TypeApply(inner, _) => fnGroupTypeArgs(inner)
    case _ => Nil

  /** Call-site type arguments resolved through the current `env`'s type bindings (see `Call`). */
  private def resolveCallTypeArgs(rawTypeArgs: List[Type])(using env: Env): List[Type] =
    val typeBindings = env.iterator.collect { case (sym, tp: Type) => (sym, tp) }.toList
    val (from, to) = typeBindings.unzip
    rawTypeArgs.map(t => if typeBindings.isEmpty then t else t.subst(from, to)).map(resolveDependentType)

  private def callTypeArgs(tree: Tree): List[Type] = tree match
    case Apply(fun, _) => callTypeArgs(fun)
    case TypeApply(_, targs) => targs.map(_.tpe)
    case _ => Nil

  private def interpretArgs(argss: List[List[Tree]], fnType: Type)(using Env): List[Object] = {
    def interpretArgsGroup(args: List[Tree], argTypes: List[Type]): List[Object] =
      assert(args.size == argTypes.size)
      val view =
        for (arg, info) <- args.lazyZip(argTypes) yield
          info match
            case _: ExprType => () => interpretTree(arg) // by-name argument
            case _ => interpretTree(arg) // by-value argument
      view.toList

    fnType.dealias match
      case fnType: MethodType =>
        val argTypes = fnType.paramInfos
        assert(argss.head.size == argTypes.size)
        val nonErasedArgs = argss.head.lazyZip(fnType.paramErasureStatuses).collect { case (arg, false) => arg }.toList
        val nonErasedArgTypes = fnType.paramInfos.lazyZip(fnType.paramErasureStatuses).collect { case (arg, false) => arg }.toList
        assert(nonErasedArgs.size == nonErasedArgTypes.size)
        interpretArgsGroup(nonErasedArgs, nonErasedArgTypes) ::: interpretArgs(argss.tail, fnType.resType)
      case fnType: AppliedType if defn.isContextFunctionType(fnType) =>
        val argTypes :+ resType = fnType.args: @unchecked
        interpretArgsGroup(argss.head, argTypes) ::: interpretArgs(argss.tail, resType)
      case fnType: PolyType => interpretArgs(argss, fnType.resType)
      case fnType: ExprType => interpretArgs(argss, fnType.resType)
      case _ =>
        assert(argss.isEmpty)
        Nil
  }

  /** `captureFieldsOf`/`fields`: when this block is a class's primary
   *  constructor body, class-body `val`s compile down to plain statements
   *  here (same as a local `val`), but a *later* call into the resulting
   *  `InterpretedInstance` runs with a fresh `env` that doesn't have them --
   *  only the constructor's own formal params get stored as instance fields
   *  (see `interpretNew`). Mirroring that field-of-`fn.owner`
   *  statements into `fields` too lets later instance-method calls read
   *  them back via `InterpretedInstance.fields` the same way they already
   *  read constructor params.
   */
  private def interpretBlock(stats: List[Tree], expr: Tree, captureFieldsOf: Symbol = NoSymbol, fields: mutable.Map[String, Object] = null)(using Env) = {
    val localDefs = mutable.ListBuffer.empty[LocalDef]
    // The block's FINAL environment, for local `lazy val` initializers (which
    // may reference siblings defined after them); set once the fold is done.
    var lazyEnv: Option[Env] = None
    // A `return` statement (see `ReturnValue`): skip the rest of the block.
    var returned: Object = null
    val newEnv = stats.foldLeft(env)((accEnv, stat) => if returned != null then accEnv else stat match
      // A local `lazy val` (`lazy val sharedTypes = expensiveOrFailing()`): its
      // initializer runs on first read only, and only once -- evaluating it
      // here eagerly (as for a plain `val`) runs code, possibly throwing, that
      // the real program never reaches.
      case stat: ValDef if stat.symbol.is(Lazy) && !stat.symbol.owner.isClass && !stat.symbol.is(Mutable) =>
        accEnv.updated(stat.symbol, LocalLazyVal(() => interpretTree(stat.rhs)(using lazyEnv.getOrElse(accEnv))))
      case stat: ValDef =>
        val v = interpretTree(stat.rhs)(using accEnv)
        if fields != null && stat.symbol.owner == captureFieldsOf then
          fields.getOrElseUpdate(stat.symbol.name.toString, v)
        accEnv.updated(stat.symbol, if stat.symbol.is(Mutable) then InterpretedVar(v) else v)
      case stat: DefDef =>
        // Local def: recorded so calls to it later in the block invoke it
        // (see the `LocalDef` case in interpretTree's Call branch). Needs
        // its OWN binding inside its captured env immediately (self-
        // recursion works even if CALLED before this fold even finishes,
        // e.g. from a `val`'s own initializer later in the same block --
        // very much a real shape, e.g. `List#filter`'s real
        // `def noneIn(...) = ...; ...; val result = noneIn(this)`).
        // `closureEnv` gets pointed at the block's FINAL env further below
        // too, once every sibling def/val has been folded in, so mutual
        // recursion between SIBLING defs (not just self) also works for
        // any call happening once the whole block has run this far.
        val ld = LocalDef(stat, accEnv)
        val newAcc = accEnv.updated(stat.symbol, ld)
        localDefs += ld
        // Refresh EVERY sibling def registered so far too (not just this
        // new one) -- so a call to an EARLIER-defined sibling, reached
        // from a LATER stat's own initializer before this whole fold even
        // finishes (the `noneIn`-calls-`allIn` shape, `allIn` defined
        // after `noneIn` but both before the `val` that first calls
        // `noneIn`), already sees every def defined up to that point.
        localDefs.foreach(_.closureEnv = newAcc)
        newAcc
      case _: Import =>
        accEnv // purely a typer-time construct; no runtime effect
      case td: TypeDef =>
        // Remember its tree: when this block was copied (a quote body re-owned by the
        // splicer), the class symbol is fresh and has no `defTree` of its own.
        if td.rhs.isInstanceOf[Template] then localClassTrees(td.symbol) = td
        // A local class/anon-class definition (e.g. `List`'s own iterator:
        // `{ final class $anon extends AbstractIterator[A] { ... }; new
        // $anon() }`) -- nothing to *do* here, it's a declaration, not a
        // value. Its symbol's own `defTree` is already retained regardless
        // of `-Yretain-trees` (a local symbol's `owner.isTerm`, one of
        // `retainsDefTree`'s conditions), so the later `New(anonSym)` in
        // this same block finds its constructor/methods normally through
        // the usual `resolveExternalDefTree`/`interpretNewFromTree` path.
        accEnv
      case stat =>
        // Any other statement (If/Match/Apply/... used for its side effect,
        // result discarded) -- just interpret it in place.
        interpretTree(stat)(using accEnv) match
          case r: ReturnValue => returned = r
          case _ =>
        accEnv
    )
    // Every local `def` in this block can see every OTHER local def in the
    // same block too, regardless of textual order -- not just itself (a
    // def created above only had `accEnv` as of ITS OWN fold step, before
    // any LATER sibling def was even added yet, e.g. `noneIn` calling
    // `allIn` where `allIn` is defined AFTER it in the same block, real
    // stdlib `List#filter`'s own shape -- `env.get(fn.symbol)` for `allIn`
    // came up empty while interpreting `noneIn`'s body, silently falling
    // through the `Call` dispatch's LocalDef branch to its generic
    // "instance call on `fn.qualifier`" fallback, which then tried to
    // interpret a bare local call's nonexistent qualifier, `EmptyTree`).
    // Safe to backfill after the fact because a local def's body isn't
    // evaluated at definition time -- same reason plain Scala itself
    // allows this forward reference -- only once actually called, by
    // which point this whole block has run this far regardless.
    localDefs.foreach(_.closureEnv = newEnv)
    lazyEnv = Some(newEnv)
    if returned != null then returned else interpretTree(expr)(using newEnv)
  }

  /** `Tuple\d+`, without `String#matches` compiling a regex on every call. */
  private def isTupleName(n: String): Boolean =
    n.length > 5 && n.startsWith("Tuple") && allDigits(n, 5)

  /** `_\d+`. */
  private def isProductAccessorName(n: String): Boolean =
    n.length > 1 && n.charAt(0) == '_' && allDigits(n, 1)

  private def allDigits(n: String, from: Int): Boolean =
    var i = from
    while i < n.length && n.charAt(i) >= '0' && n.charAt(i) <= '9' do i += 1
    i == n.length

  /** Marker returned by `InterpretedFn1#applyIfMatched` for an unmatched input. */
  private val NoMatch: Object = new Object

  /** A 1-arg interpreted closure. When it is a `{ case ... }` partial-function
   *  literal (body is a top-level `Match`) `applyIfMatched` reports "no case
   *  matched" by returning `NoMatch` instead of throwing a `MatchError` --
   *  capturing a stack trace and unwinding per probed element made
   *  `lift`/`isDefinedAt`/`collect`/`applyOrElse` over interpreted partial
   *  functions a hot spot.
   */
  private final class InterpretedFn1(ddef: DefDef, arg: Symbol, env: Env) extends Function1[Object, Object]:
    def apply(x: Object): Object = interpretTree(ddef.rhs)(using env.updated(arg, x))
    def applyIfMatched(x: Object): Object =
      ddef.rhs match
        case Match(selector, cases) =>
          given Env = env.updated(arg, x)
          try
            interpretCases(cases, interpretTree(selector)) match
              case Some(v) => v
              case None => NoMatch
          catch case _: MatchError => NoMatch
        case _ =>
          try apply(x) catch case _: MatchError => NoMatch

  /** The value of a `return` in `safeReturns`, passed back up as an ordinary result: `Block`
   *  skips its remaining statements, `WhileDo` stops, `If`/`Match`/`Labeled`/... hand it on, and
   *  the call of its method unwraps it (`returnedValue`). Other `return`s still throw
   *  `LabeledReturn`, which natively unwinds every interpreter frame in between (`sizeCompare`'s
   *  `while (...) { if (...) return 1; ... }` is called thousands of times per derivation).
   */
  private final class ReturnValue(val value: Object)

  /** `return`s whose path up to the body of the method they return from has only nodes that
   *  hand a `ReturnValue` on: no call, closure, `val`, `try` or condition in between.
   */
  private val safeReturns = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap[Tree, java.lang.Boolean])
  private val scannedMethods = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap[DefDef, java.lang.Boolean])

  /** `ddef.rhs`, once its `safeReturns` are recorded. Its result must go through `returnedValue`. */
  private def methodBody(ddef: DefDef): Tree =
    if scannedMethods.add(ddef) then collectSafeReturns(ddef.rhs, ddef.symbol)
    ddef.rhs

  private def collectSafeReturns(tree: Tree, method: Symbol): Unit = tree match
    case Return(_, from) => if from.symbol == method then safeReturns.add(tree)
    case Block(stats, expr) =>
      stats.foreach {
        case _: MemberDef | _: Import =>
        case stat => collectSafeReturns(stat, method)
      }
      collectSafeReturns(expr, method)
    case If(_, thenp, elsep) =>
      collectSafeReturns(thenp, method)
      collectSafeReturns(elsep, method)
    case WhileDo(_, body) => collectSafeReturns(body, method)
    case Match(_, cases) => cases.foreach(c => collectSafeReturns(c.body, method))
    case Inlined(_, _, expansion) => collectSafeReturns(expansion, method)
    case Typed(expr, _) => collectSafeReturns(expr, method)
    case Labeled(_, expr) => collectSafeReturns(expr, method)
    case _ =>

  private def returnedValue(result: Object): Object = result match
    case r: ReturnValue => r.value
    case _ => result

  private def applyIfMatched(f: Function1[Object, Object], x: Object): Object = f match
    case f: InterpretedFn1 => f.applyIfMatched(x)
    case _ => try f(x) catch case _: MatchError => NoMatch

  private def interpretCases(cases: List[CaseDef], scrutinee: Object)(using Env): Option[Object] =
    cases.iterator.map(c => matchCase(c, scrutinee)).find(_.isDefined).flatten

  private def matchCase(c: CaseDef, scrutinee: Object)(using Env): Option[Object] =
    val r0 = matchPattern(c.pat, scrutinee)
    if debugMatchEnabled then
      Console.err.println(s"[matchCase] pat=${c.pat.show} matched=${r0.isDefined}")
    r0.flatMap { newEnv =>
      if c.guard.isEmpty || asBoolean(interpretTree(c.guard)(using newEnv))
      then Some(interpretTree(c.body)(using newEnv))
      else None
    }

  /** Best-effort structural pattern matcher: wildcards, binds, literals,
   *  typed-wildcard type tests, quote patterns (`matchQuoteBody`, including
   *  lambda-shaped bodies via `closureDef`), and `UnApply` -- either a
   *  curated well-known extractor, or (see `callUserDefDef` below) a
   *  general fallback that interprets the extractor's own retained
   *  `unapply`/`unapplySeq` body.
   */
  private def matchPattern(pat: Tree, scrutinee: Object, bindingSyms: Set[Symbol] = Set.empty)(using env: Env): Option[Env] = pat match
    case Ident(nme.WILDCARD) => Some(env)
    case Bind(_, body) => matchPattern(body, scrutinee, bindingSyms).map(_.updated(pat.symbol, scrutinee))
    case Literal(Constant(c)) => if c.asInstanceOf[AnyRef] == scrutinee then Some(env) else None
    // `xs*`/`_*`, the rest of a sequence pattern (the extractor hands the remaining elements over
    // as one `Seq`): matches whatever it is.
    case Ident(name) if name.toString == "_*" => Some(env)
    case Typed(Ident(nme.WILDCARD), tpt) if tpt.tpe.isRepeatedParam => Some(env)
    case Typed(Ident(nme.WILDCARD), tpt) =>
      if matchesRuntimeType(scrutinee, tpt.tpe) then Some(env) else None
    case Typed(inner, _) => matchPattern(inner, scrutinee, bindingSyms)
    case Alternative(pats) => pats.iterator.map(p => matchPattern(p, scrutinee, bindingSyms)).find(_.isDefined).flatten
    case QuotePattern(bindings, body, _) if body.isType =>
      // `case '[ft] =>`/`case '[type ft; ft] =>` (matching a `Type[?]`
      // scrutinee, pre-`QuotePatterns`-phase raw shape -- that phase
      // normally lowers this into a `TypeMatch.unapply` call, but
      // `-Yretain-trees` captures the tree before it runs). Two shapes:
      //  - a single binding whose own symbol *is* the whole pattern body (a
      //    bare type variable) always matches, binding it directly to the
      //    scrutinee type (our `Type[T]`/`TypeRepr` values are the same raw
      //    dotc `Type` either way);
      //  - anything else (`case '[List[t]] =>`, `case '[Int] =>`,
      //    `case '[(a, b)] =>`, ...) is matched like `QuoteMatcher.treeMatch`
      //    does at runtime in stock dotc: the scrutinee type must conform
      //    (`<:<`) to the pattern's shape, with the pattern's type variables
      //    registered as GADT constraints so the subtype check solves for
      //    them (see `matchStructuralTypePattern`).
      val rawScrutType = scrutinee match
        case ti: scala.quoted.runtime.impl.TypeImpl => ti.typeTree.tpe
        case t: Type => t
        case other =>
          throw new StopInterpretation(
            em"Interpreter (own implementation): type quote pattern matched against a non-type scrutinee ${other.getClass.getName}: ${pat.show}",
            pat.srcPos)
      bindings match
        case (b: Bind) :: Nil if body.symbol == b.symbol && isUnboundedTypeVar(b.symbol) =>
          // Normalize to a raw `Type` before binding: `scrutinee` can be
          // EITHER a bare `Type` (e.g. from `TypeRepr.of[X]`) or a
          // `TypeImpl` wrapper (`TypeReprMethods.asType`'s own return
          // value, `new TypeImpl(tpd.TypeTree(t), scope)`) depending on
          // which code path produced it -- "the same value either way" is
          // only true once unwrapped. Binding the wrapper unmodified used
          // to leave this pattern variable invisible to Splicer.scala's own
          // `env.iterator.collect { case (sym, tp: Type) => ... }` (a
          // `TypeImpl` isn't a `Type`), so a quote later built inside this
          // case's body (e.g. `'{ $lhs.asInstanceOf[t] }`) never got `t`
          // substituted for the concrete type, leaking the raw, unbound
          // pattern variable into the final spliced-in tree -- surfacing
          // downstream as a type mismatch against the wrong (unconstrained)
          // type.
          Some(env.updated(b.symbol, rawScrutType))
        case _ =>
          // With the type variables already bound replaced (`'[type lr; ParamConcat.Aux[l, r, lr]]`
          // under tapir's earlier `case '[l]`/`case '[r]`), as for term patterns.
          val holes = bindings.collect { case b: Bind => b.symbol }
          matchStructuralTypePattern(holes, boundPatternType(body.tpe, holes.toSet), rawScrutType)
            .map(solved => solved.foldLeft(env)((e, kv) => e.updated(kv._1, kv._2)))
    case QuotePattern(bindings, body, _) =>
      // `case '{ ... } =>` (matching an `Expr[?]` scrutinee structurally --
      // e.g. every custom string-interpolator macro's own
      // `case '{ StringContext(${Varargs(Exprs(parts))}: _*) } => ...`).
      // `body` is the pre-`QuotePatterns`-phase shape tree, already
      // containing real nested `UnApply`s (`Varargs.unapply`/`Exprs.unapply`/
      // etc, from `${pattern}` splice-patterns inside it) -- walk `body`
      // and the scrutinee's real tree in parallel, handing off to the
      // ordinary `matchPattern`/`UnApply` machinery at each `SplicePattern`.
      // `bindings`' own symbols (e.g. `h` in `'{ $head: Encoder[h] }`) are
      // threaded down as `bindingSyms` so a typed splice pattern (see
      // `matchQuoteBodyTree`'s `Typed` case) knows which type-refs in its
      // ascription are unification variables to solve for, vs. a concrete
      // type the scrutinee's real type must actually match.
      val bindingSyms = bindings.collect { case b: Bind => b.symbol }.toSet
      matchQuoteBody(body, scrutinee, bindingSyms)
    case (_: Ident | _: Select) if pat.symbol.exists && !pat.symbol.is(Method) =>
      // A stable-identifier pattern (e.g. `case scala.reflect.ClassTag.ObjectTYPE => ...`,
      // matching a `val` by equality, not deconstructing anything) --
      // just evaluate the referenced value and compare.
      val patValue = interpretTree(pat)
      val matches = (patValue, scrutinee) match
        // Two dotc `Type`s (e.g. `classOf[T]` stand-ins, primitive `TYPE`
        // constants): plain `==` is unreliable -- structurally-equivalent
        // types built via different prefix paths (e.g. root-relative
        // `ThisType` vs a symbol-based `TermRef` for the same `scala`
        // package) aren't always `==`, but dotc's own `=:=` (real "is this
        // the same type") handles that correctly.
        case (t1: dotty.tools.dotc.core.Types.Type @unchecked, t2: dotty.tools.dotc.core.Types.Type @unchecked) => t1 =:= t2
        case _ =>
          interpretedEquals(patValue, scrutinee)
      if matches then Some(env) else None
    case UnApply(fun, unapplyImplicits, patterns) =>
      if debugEnabled then
        Console.err.println(s"[matchPattern UnApply] fun.getClass=${fun.getClass.getSimpleName} fun.symbol=${fun.symbol} fun.symbol.owner=${fun.symbol.owner} fun=${fun.show}")
      // Not general case-class/quote-pattern deconstruction (still
      // unsupported) -- just the common `TypeTest`-style shape (`case
      // SomeTypeTest(x) => ...`). `fun.symbol` is useless for telling *which*
      // TypeTest this is -- it's always the abstract `TypeTest#unapply`
      // declaration, since that's the extractor's static type; the concrete
      // singleton (e.g. `ImplicitSearchSuccessTypeTest`) only shows up by
      // interpreting `fun`'s own qualifier expression.
      // `qual.symbol` (a plain source-level symbol lookup, no interpretation
      // needed) IS the concrete module -- unlike `fun.symbol` above, which
      // always resolves to the abstract `TypeTest#unapply` declaration
      // regardless of which concrete `TypeTest` singleton this is.
      // Each concrete extractor below returns the list of sub-values bound
      // against `patterns` (one value per pattern -- most TypeTests bind a
      // single value; `::`'s deconstruction binds head+tail, two).
      // The curated extractors below are keyed by NAME alone, so a user/library
      // extractor that happens to share one (chimney's `ChimneyType.Path.Select`
      // vs `quotes.reflect.Select`) would be mistaken for it: only take them for
      // `quotes.reflect`'s own members and the Scala standard library.
      def matchConcreteUnapply(qual: Tree): Option[Object => Option[List[Object]]] =
        val sym = qual.symbol
        val curatedOwner = !sym.exists || { val o = sym.maybeOwner; !o.exists || o.name.toString.stripSuffix("$") == "reflectModule" || fullNameOf(o).startsWith("scala.") || fullNameOf(sym).startsWith("scala.") || sym.maybeOwner.maybeOwner.name.toString == "scala" || fullNameOf(o) == "scala" || o.name.toString.endsWith("TypeTestModule") }
        if !curatedOwner then None else matchConcreteUnapply0(qual)
      def matchConcreteUnapply0(qual: Tree): Option[Object => Option[List[Object]]] =
          qual.symbol.name.toString.stripSuffix("$") match
            case "ImplicitSearchSuccessTypeTest" => Some {
              case t: Tree =>
                t.tpe match
                  case _: dotty.tools.dotc.typer.Implicits.SearchFailureType => None
                  case _ => Some(List(t))
              case _ => None
            }
            case "ImplicitSearchFailureTypeTest" => Some {
              case t: Tree =>
                t.tpe match
                  case _: dotty.tools.dotc.typer.Implicits.SearchFailureType => Some(List(t))
                  case _ => None
              case _ => None
            }
            case "$colon$colon" | "::" =>
              // `case head :: tail =>` on a `List` -- the one non-TypeTest,
              // genuine case-class deconstruction curated so far (needed by
              // some derivation macros' own pattern matches over `List`s
              // they build, e.g. constructor param clauses). A real host
              // `::` (built via `List(...)`/collection-factory intrinsics)
              // deconstructs directly; one built by INTERPRETING real
              // stdlib source (e.g. `List#collect`'s own retained body,
              // used by macros like porcupine's `sql"..."` that pattern-
              // match a macro-built `args.collect { case ... => ... }`
              // result against `case single :: Nil => ...`) comes back as
              // our own `InterpretedInstance` instead (`newStdlibCollection`
              // deliberately does NOT special-case `::` as a real host
              // object -- `ListBuffer`'s own real source mutates a cell's
              // `next` field directly, which only an `InterpretedInstance`
              // field store supports) -- read its `head`/`next` fields the
              // same shape a real `::`'s own fields have.
              Some {
                case l: ::[Object @unchecked] => Some(List(l.head, l.tail))
                case inst: InterpretedInstance if inst.cls.name.toString == "::" =>
                  Some(List(inst.fields("head"), inst.fields("next")))
                case _ => None
              }
            case "Some" =>
              // `case Some(x) =>` on a real `Option` -- same story as `::`.
              Some {
                case Some(v: Object @unchecked) => Some(List(v))
                case _ => None
              }
            case "Left" =>
              // `case Left(x) =>` on an `Either` -- same story as `::`: a
              // real host `Left` deconstructs directly, but one built by
              // INTERPRETING real stdlib source (e.g. a macro's own
              // `validate(s): Either[String, Expr[A]]` returning
              // `Left(err)`, constructed via `interpretNewFromTree`) comes
              // back as our own `InterpretedInstance` instead, its single
              // field named after the real case class's own field (`value`).
              Some {
                case Left(v: Object @unchecked) => Some(List(v))
                case inst: InterpretedInstance if inst.cls.name.toString == "Left" => Some(List(inst.fields("value")))
                case _ => None
              }
            case "Right" =>
              Some {
                case Right(v: Object @unchecked) => Some(List(v))
                case inst: InterpretedInstance if inst.cls.name.toString == "Right" => Some(List(inst.fields("value")))
                case _ => None
              }
            // `case DefDef(name, paramss, tpt, rhs) =>` (`quotes.reflect.DefDef`'s
            // own extractor): the scrutinee here is always a REAL `tpd.DefDef`
            // (e.g. one of a `ClassDefMethods.body`-returned class body's
            // members) -- deconstruct it directly off its own real fields,
            // matching the real `DefDef.unapply`'s exact shape/order.
            case "DefDef" => Some {
              case t: DefDef => Some(List(t.name.toString, t.paramss, t.tpt, if t.rhs.isEmpty then None else Some(t.rhs)))
              case _ => None
            }
            // `case TermParamClause(params)` / `case TypeParamClause(params)` (a library `TreeMap`
            // over a `DefDef`'s `paramss`): a clause IS its list of params; as real `QuotesImpl`'s
            // type tests, an empty clause is a term clause.
            case "TermParamClause" => Some {
              case l: List[?] if l.forall(_.isInstanceOf[ValDef]) => Some(List(l))
              case _ => None
            }
            case "TypeParamClause" => Some {
              case l: List[?] if l.nonEmpty && l.forall(_.isInstanceOf[TypeDef]) => Some(List(l))
              case _ => None
            }
            // `case Lambda(params, body)`: real `QuotesImpl`'s `Lambda.unapply`.
            case "Lambda" => Some {
              case b: Block =>
                val q = scala.quoted.runtime.impl.QuotesImpl().asInstanceOf[scala.quoted.runtime.impl.QuotesImpl]
                q.reflect.Lambda.unapply(b.asInstanceOf[q.reflect.Block]).map((params, body) => List(params, body))
              case _ => None
            }
            // `case ValDef(name, tpt, rhs) =>` (`quotes.reflect.ValDef`'s own
            // extractor) -- same story as `DefDef` just above.
            case "ValDef" => Some {
              case t: ValDef => Some(List(t.name.toString, t.tpt, if t.rhs.isEmpty then None else Some(t.rhs)))
              case _ => None
            }
            // `case AnnotatedType(underlying, annot) =>` (real
            // `QuotesImpl`: `(x.underlying.stripTypeVar, x.annot.tree)`) --
            // seen via dotc's OWN internal repeated-param/vararg-type
            // reification code inside macro splicing, not just user macros.
            case "AnnotatedType" => Some {
              case t: dotty.tools.dotc.core.Types.AnnotatedType => Some(List(t.underlying.stripTypeVar, t.annot.tree))
              case _ => None
            }
            case name2 if isTupleName(name2) =>
              // `case (a, b, ...) =>`/`case TupleN(a, b, ...) =>` -- the
              // compiler-generated `TupleN.unapply`. A real `TupleN` (e.g.
              // from `Tuple.fromArray` in the `apply` case below, or
              // built directly by user code) is a `Product`; extract its
              // fields positionally, generic over arity.
              Some {
                case p: Product => Some((0 until patterns.size).map(i => p.productElement(i).asInstanceOf[Object]).toList)
                case _ => None
              }
            case "List" | "Seq" | "IndexedSeq" =>
              // `case List(a, b, ...) =>`/`case Seq(a, b, ...) =>` -- fixed-arity
              // sequence pattern, matches iff the real sequence's length
              // equals the pattern count (`patterns` is captured from the
              // enclosing `UnApply`). Not `unapplySeq`'s general variable-arity
              // shape (a trailing `_*` capturing the remainder) -- only what's
              // actually been exercised so far.
              Some {
                case s: scala.collection.Seq[Object @unchecked] => if s.size == patterns.size then Some(s.toList) else None
                case _ => None
              }
            // `scala.quoted.Varargs.unapply`/`Exprs.unapply`: the two
            // extractors every custom string-interpolator macro's own
            // `case '{ StringContext(${Varargs(Exprs(parts))}: _*) } => ...`
            // is built from (see `matchQuoteBody` below, which supplies the
            // `Expr`/`Seq[Expr]` scrutinees these expect).
            case "Varargs" => Some {
              case e: scala.quoted.runtime.impl.ExprImpl =>
                stripInlined(e.tree) match
                  case SeqLiteral(elems, _) => Some(List(elems.map(t => new scala.quoted.runtime.impl.ExprImpl(t, e.scope))))
                  case Typed(SeqLiteral(elems, _), _) => Some(List(elems.map(t => new scala.quoted.runtime.impl.ExprImpl(t, e.scope))))
                  case _ => None
              case _ => None
            }
            case "Exprs" => Some {
              case exprs: scala.collection.Seq[Object @unchecked] =>
                val values = exprs.map {
                  case e: scala.quoted.runtime.impl.ExprImpl =>
                    stripInlined(e.tree) match
                      case Literal(Constant(v)) => Some(v.asInstanceOf[Object])
                      case _ => None
                  case _ => None
                }
                if values.forall(_.isDefined) then Some(List(values.map(_.get).toList)) else None
              case _ => None
            }
            // `quotes.reflect.{AppliedType,OrType,AndType,TypeBounds}`'s own
            // companion `unapply` (structural deconstruction, not a
            // `TypeTest`): the scrutinee already *is* a real dotc
            // `Types.AppliedType`/`OrType`/`AndType`/`TypeBounds` (our
            // `TypeRepr` values are real dotc `Type`s, not a wrapper), so
            // just pattern-match the real case class fields directly.
            case "AppliedType" => Some {
              case at: dotty.tools.dotc.core.Types.AppliedType => Some(List(at.tycon, at.args))
              case _ => None
            }
            case "OrType" => Some {
              case t: dotty.tools.dotc.core.Types.OrType => Some(List(t.tp1, t.tp2))
              case _ => None
            }
            case "AndType" => Some {
              case t: dotty.tools.dotc.core.Types.AndType => Some(List(t.tp1, t.tp2))
              case _ => None
            }
            case "TypeBounds" => Some {
              case t: dotty.tools.dotc.core.Types.TypeBounds => Some(List(t.lo, t.hi))
              case _ => None
            }
            // The remaining `quotes.reflect` TypeRepr-shape extractors, each
            // exactly `QuotesImpl`'s own `unapply` over the real dotc `Type`.
            case "ConstantType" => Some {
              case t: dotty.tools.dotc.core.Types.ConstantType => Some(List(t.value))
              case _ => None
            }
            case "TypeRef" => Some {
              case t: dotty.tools.dotc.core.Types.TypeRef => Some(List(t.prefix, t.name.toString))
              case _ => None
            }
            case "SuperType" => Some {
              case t: dotty.tools.dotc.core.Types.SuperType => Some(List(t.thistpe, t.supertpe))
              case _ => None
            }
            case "Refinement" => Some {
              case t: dotty.tools.dotc.core.Types.RefinedType => Some(List(t.parent, t.refinedName.toString, t.refinedInfo))
              case _ => None
            }
            case "MatchType" => Some {
              case t: dotty.tools.dotc.core.Types.MatchType => Some(List(t.bound, t.scrutinee, t.cases))
              case _ => None
            }
            case "ByNameType" => Some {
              case t: dotty.tools.dotc.core.Types.ExprType => Some(List(t.resType))
              case _ => None
            }
            case "ParamRef" => Some {
              case t: dotty.tools.dotc.core.Types.ParamRef => Some(List(t.binder, Int.box(t.paramNum)))
              case _ => None
            }
            case "ThisType" => Some {
              case t: dotty.tools.dotc.core.Types.ThisType => Some(List(t.tref))
              case _ => None
            }
            case "RecursiveThis" => Some {
              case t: dotty.tools.dotc.core.Types.RecThis => Some(List(t.binder))
              case _ => None
            }
            case "RecursiveType" => Some {
              case t: dotty.tools.dotc.core.Types.RecType => Some(List(t.underlying))
              case _ => None
            }
            case "MethodType" => Some {
              case t: dotty.tools.dotc.core.Types.MethodType => Some(List(t.paramNames.map(_.toString), t.paramInfos, t.resType))
              case _ => None
            }
            case "PolyType" => Some {
              case t: dotty.tools.dotc.core.Types.PolyType => Some(List(t.paramNames.map(_.toString), t.paramInfos, t.resType))
              case _ => None
            }
            case "TypeLambda" => Some {
              case t: dotty.tools.dotc.core.Types.HKTypeLambda => Some(List(t.paramNames.map(_.toString), t.paramInfos, t.resType))
              case _ => None
            }
            case "MatchCase" => Some {
              case t: dotty.tools.dotc.core.Types.AppliedType if t.tycon.isRef(defn.MatchCaseClass) => Some(t.args)
              case _ => None
            }
            case "NoPrefix" => Some {
              case t: dotty.tools.dotc.core.Types.NoPrefix.type => Some(Nil)
              case _ => None
            }
            case "FlexibleType" => Some {
              case t: dotty.tools.dotc.core.Types.FlexibleType => Some(List(t.hi))
              case _ => None
            }
            // Tree-shape extractors (`QuotesImpl`'s own `unapply`s over the
            // real `tpd` nodes).
            case "TypedOrTest" => Some {
              case t: Typed @unchecked => Some(List(t.expr, t.tpt))
              case _ => None
            }
            case "Wildcard" => Some {
              case t: Ident if t.name == nme.WILDCARD => Some(Nil)
              case _ => None
            }
            case "WildcardTypeTree" => Some {
              case t: Ident @unchecked if t.name == nme.WILDCARD && t.isType => Some(Nil)
              case _ => None
            }
            case "This" => Some {
              case t: This @unchecked => Some(List(if t.qual.isEmpty then None else Some(t.qual.name.toString)))
              case _ => None
            }
            case "Super" => Some {
              case t: Super @unchecked => Some(List(t.qual, if t.mix.isEmpty then None else Some(t.mix.name.toString)))
              case _ => None
            }
            case "TypeIdent" => Some {
              case t: Ident @unchecked if t.isType => Some(List(t.name.toString))
              case _ => None
            }
            case "TypeSelect" => Some {
              case t: Select @unchecked if t.isType => Some(List(t.qualifier, t.name.toString))
              case _ => None
            }
            case "TypeProjection" => Some {
              case t: Select @unchecked if t.isType => Some(List(t.qualifier, t.name.toString))
              case _ => None
            }
            case "Singleton" => Some {
              case t: SingletonTypeTree @unchecked => Some(List(t.ref))
              case _ => None
            }
            case "Refined" => Some {
              case t: RefinedTypeTree @unchecked => Some(List(t.tpt, t.refinements))
              case _ => None
            }
            case "Applied" => Some {
              case t: AppliedTypeTree @unchecked => Some(List(t.tpt, t.args))
              case _ => None
            }
            case "Annotated" => Some {
              case t: Annotated @unchecked => Some(List(t.arg, t.annot))
              case _ => None
            }
            case "ByName" => Some {
              case t: ByNameTypeTree @unchecked => Some(List(t.result))
              case _ => None
            }
            case "LambdaTypeTree" => Some {
              case t: LambdaTypeTree @unchecked => Some(List(t.tparams, t.body))
              case _ => None
            }
            case "TypeBind" => Some {
              case t: Bind @unchecked if t.isType => Some(List(t.name.toString, t.body))
              case _ => None
            }
            case "TypeBlock" => Some {
              case t: Block @unchecked if t.isType => Some(List(t.stats, t.expr))
              case _ => None
            }
            case "TypeBoundsTree" => Some {
              case t: TypeBoundsTree @unchecked => Some(List(t.lo, t.hi))
              case _ => None
            }
            case "TypeCaseDef" => Some {
              case t: CaseDef @unchecked if t.pat.isType => Some(List(t.pat, t.body))
              case _ => None
            }
            case "MatchTypeTree" => Some {
              case t: MatchTypeTree @unchecked => Some(List(if t.bound.isEmpty then None else Some(t.bound), t.selector, t.cases))
              case _ => None
            }
            case "Unapply" => Some {
              case t: UnApply @unchecked => Some(List(t.fun, t.implicits, t.patterns))
              case _ => None
            }
            case "Alternatives" => Some {
              case t: Alternative @unchecked => Some(List(t.trees))
              case _ => None
            }
            case "Import" => Some {
              case t: Import @unchecked => Some(List(t.expr, t.selectors))
              case _ => None
            }
            case "Export" => Some {
              case t: Export @unchecked => Some(List(t.expr, t.selectors))
              case _ => None
            }
            case "PackageClause" => Some {
              case t: PackageDef @unchecked => Some(List(t.pid, t.stats))
              case _ => None
            }
            case "TypeDef" => Some {
              case t: TypeDef @unchecked => Some(List(t.name.toString, t.rhs))
              case _ => None
            }
            case "ClassDef" => Some {
              case t: TypeDef @unchecked if t.isClassDef =>
                val rhs = t.rhs.asInstanceOf[Template]
                Some(List(t.name.toString, rhs.constr, rhs.parents, if rhs.self.isEmpty then None else Some(rhs.self), rhs.body))
              case _ => None
            }
            // `quotes.reflect.TermRef.unapply(x): (TypeRepr, String)` --
            // real dotc `TermRef.prefix`/`.name`, `.name` converted from
            // the real internal `Name` to the public API's plain `String`.
            case "TermRef" => Some {
              case t: dotty.tools.dotc.core.Types.TermRef => Some(List(t.prefix, t.name.toString))
              case _ => None
            }
            case "Repeated" =>
              // `Repeated = tpd.SeqLiteral` in `QuotesImpl` -- `elems: List[Term]`,
              // `elemtpt: TypeTree`.
              Some {
                case sl: SeqLiteral @unchecked => Some(List(sl.elems, sl.elemtpt))
                case _ => None
              }
            case "Typed" =>
              // `quotes.reflect.Typed` -- a real `tpd.Typed`: `expr: Term`, `tpt: TypeTree`.
              Some {
                case t: Typed @unchecked => Some(List(t.expr, t.tpt))
                case _ => None
              }
            case "Block" =>
              // `quotes.reflect.Block` -- a real `tpd.Block`: `stats: List[Statement]`, `expr: Term`.
              Some {
                case b: Block @unchecked => Some(List(b.stats, b.expr))
                case _ => None
              }
            case "Inlined" =>
              // `quotes.reflect.Inlined` -- a real `tpd.Inlined`: `call: Option[Tree]` (as real
              // `QuotesImpl`: `optional(x.call)`), `bindings: List[Definition]`, `body: Term`
              // (named `expansion` on the real tree).
              Some {
                case i: Inlined @unchecked => Some(List(if i.call.isEmpty then None else Some(i.call), i.bindings, i.expansion))
                case _ => None
              }
            // The rest of the common `quotes.reflect` tree-destructuring
            // extractors -- same story as `Repeated`/`Typed`/`Block`/`Inlined`
            // above (real dotc case classes, `matchConcreteUnapply` just
            // needs to know each one's field order to match the API name).
            case "Apply" => Some {
              case a: Apply @unchecked => Some(List(a.fun, a.args))
              case _ => None
            }
            case "TypeApply" => Some {
              case a: TypeApply @unchecked => Some(List(a.fun, a.args))
              case _ => None
            }
            case "Select" => Some {
              case s: Select @unchecked => Some(List(s.qualifier, s.name.toString))
              case _ => None
            }
            case "Ident" => Some {
              case i: Ident @unchecked => Some(List(i.name.toString))
              case _ => None
            }
            case "Literal" => Some {
              case l: Literal @unchecked => Some(List(l.const))
              case _ => None
            }
            case "Constant" => Some {
              case c: dotty.tools.dotc.core.Constants.Constant => Some(List(c.value.asInstanceOf[Object]))
              case _ => None
            }
            case "New" => Some {
              case n: New @unchecked => Some(List(n.tpt))
              case _ => None
            }
            case "NamedArg" => Some {
              case n: NamedArg @unchecked => Some(List(n.name.toString, n.arg))
              case _ => None
            }
            case "Assign" => Some {
              case a: Assign @unchecked => Some(List(a.lhs, a.rhs))
              case _ => None
            }
            case "If" => Some {
              case i: If @unchecked => Some(List(i.cond, i.thenp, i.elsep))
              case _ => None
            }
            case "Match" => Some {
              case m: Match @unchecked => Some(List(m.selector, m.cases))
              case _ => None
            }
            case "CaseDef" => Some {
              case c: CaseDef @unchecked => Some(List(c.pat, if c.guard.isEmpty then None else Some(c.guard), c.body))
              case _ => None
            }
            case "Bind" => Some {
              case b: Bind @unchecked => Some(List(b.name.toString, b.body))
              case _ => None
            }
            // `quotes.reflect.Inferred`'s own `TypeTest[Tree, Inferred]`
            // (real QuotesImpl, QuotesImpl.scala:1196-1200): any `TypeTree`
            // whose own type isn't `TypeBounds` -- used by the real default
            // `TreeMap#transformTypeTree`'s own `case Inferred() => tree`
            // (a nested `UnApply` pair: this type test wrapping the
            // nullary `Inferred.unapply` confirmation just below it).
            case "InferredTypeTest" => Some {
              case t: dotty.tools.dotc.ast.tpd.TypeTree if !t.tpe.isInstanceOf[TypeBounds] => Some(List(t))
              case _ => None
            }
            // `Inferred.unapply(x): true` -- a nullary confirming check
            // (the type test above already narrowed the shape), so it
            // always succeeds with no captured bindings of its own.
            case "Inferred" => Some {
              case _: Tree => Some(Nil)
              case _ => None
            }
            // `quotes.reflect.SummonFrom`'s own `TypeTest[Tree, SummonFrom]`
            // (real QuotesImpl, QuotesImpl.scala:992-995): a `Match` whose
            // selector is empty -- unlike ordinary `Match` (`MatchTypeTest`
            // above, which doesn't exclude this), so checked ahead of it.
            case "SummonFromTypeTest" => Some {
              case t: Match @unchecked if t.selector.isEmpty => Some(List(t))
              case _ => None
            }
            case "SummonFrom" => Some {
              case t: Match @unchecked => Some(List(t.cases))
              case _ => None
            }
            case "Return" => Some {
              case t: dotty.tools.dotc.ast.tpd.Return @unchecked => Some(List(t.expr, t.from.symbol))
              case _ => None
            }
            case "Try" => Some {
              case t: dotty.tools.dotc.ast.tpd.Try @unchecked =>
                Some(List(t.expr, t.cases, if t.finalizer.isEmpty then None else Some(t.finalizer)))
              case _ => None
            }
            case "While" => Some {
              case t: dotty.tools.dotc.ast.tpd.WhileDo @unchecked => Some(List(t.cond, t.body))
              case _ => None
            }
            // `quotes.reflect.Closure`'s own `TypeTest[Tree, Closure]` (real
            // QuotesImpl, QuotesImpl.scala:902-906): plain `isInstance`
            // against the real `tpd.Closure` class.
            case "ClosureTypeTest" => Some {
              case t: dotty.tools.dotc.ast.tpd.Closure @unchecked => Some(List(t))
              case _ => None
            }
            // `Closure.unapply(x): (Term, Option[TypeRepr])` (real
            // QuotesImpl, QuotesImpl.scala:913-914): `(x.meth, x.tpeOpt)`,
            // `tpeOpt` reading the closure's own optional target-type tree.
            case "Closure" => Some {
              case c: dotty.tools.dotc.ast.tpd.Closure @unchecked =>
                Some(List(c.meth, if c.tpt.isEmpty then None else Some(c.tpt.tpe)))
              case _ => None
            }
            // `quotes.reflect.Term`'s own `TypeTest[Tree, Term]` (real
            // QuotesImpl, QuotesImpl.scala:422-431): `Term = Tree` under the
            // hood, so this isn't really an `isInstance` check against some
            // narrower subclass (unlike the generic `TypeTest` fallback
            // below) -- real semantics faithfully ported, minus excluding
            // pattern-context trees (`PatternTree`), which a real macro's
            // own term-shaped scrutinee never actually is.
            // `quotes.reflect.{Boolean,Byte,...,String}Constant`: a `Constant`
            // is one dotc `Constants.Constant`, discriminated by `tag`; the
            // `...TypeTest` checks the tag, the extractor yields the value
            // (`ClassOfConstant`: the `Type`).
            case name if constantTypeTestTag(name).isDefined =>
              val tag = constantTypeTestTag(name).get
              Some {
                case c: dotty.tools.dotc.core.Constants.Constant if c.tag == tag => Some(List(c))
                case _ => None
              }
            case name if constantExtractorTag(name).isDefined =>
              val tag = constantExtractorTag(name).get
              Some {
                case c: dotty.tools.dotc.core.Constants.Constant if c.tag == tag =>
                  import dotty.tools.dotc.core.Constants.{ClazzTag, NullTag, UnitTag}
                  // `NullConstant()`/`UnitConstant()` extract nothing (a
                  // `Boolean`-returning `unapply`).
                  if tag == NullTag || tag == UnitTag then Some(Nil)
                  else Some(List(if tag == ClazzTag then c.typeValue else c.value.asInstanceOf[Object]))
                case _ => None
              }
            case "TermTypeTest" => Some {
              case t: SeqLiteral => Some(List(t))
              case t: Inlined => Some(List(t))
              case t: NamedArg => Some(List(t))
              case t: Typed => Some(List(t))
              case t: Tree => if t.isTerm then Some(List(t)) else None
              case _ => None
            }
            case name =>
              // Generic `TypeTest[TypeRepr, SomeDotcTypeSubclass]` shape:
              // matches iff the scrutinee's real runtime type (dotc's own
              // `Type` -- our `TypeRepr` values *are* real dotc `Type`
              // instances, not a wrapper) is an instance of the target
              // class. Covers most `quotes.reflect` type-shape TypeTests
              // without needing one hand-written case per name.
              if debugEnabled then
                Console.err.println(s"[genericTypeTest] name=$name resolved=${typeTestClass(name)}")
              typeTestClass(name).map(cls => (v: Object) =>
                val r = cls.isInstance(v)
                if debugEnabled then
                  Console.err.println(s"[genericTypeTest.check] name=$name cls=$cls v=$v vClass=${if v == null then "null" else v.getClass} result=$r")
                if r then Some(List(v)) else None).orElse(realTypeTest(name))
      // `scala.util.matching.Regex#unapplySeq(target)` (e.g. a macro's own
      // `value match { case SomeRegex(_*) => ... }`, used by ip4s's own
      // `Hostname.fromString`, needed by its `host"..."` literal macro):
      // unlike every other case above, the receiver here is an ARBITRARY
      // VALUE (a `val` holding a compiled `Regex`), not a well-known
      // singleton module -- so dispatch by the unapply METHOD's own
      // declaring class instead of by the receiver's symbol name (which
      // `matchConcreteUnapply` below keys off of, and would be unreliable
      // here: it'd depend on what the user happened to NAME their own
      // `val`). Real `Regex#unapplySeq` semantics: the WHOLE target must
      // match (anchored), returning its capture groups.
      def regexReceiver(sel: Tree, qual: Tree): Option[Object => Option[List[Object]]] =
        if sel.symbol.exists && sel.symbol.owner == requiredClass("scala.util.matching.Regex") then
          // A `"...".r` value built by INTERPRETING real stdlib source
          // (`interpretNewFromTree`, same interop gap as `::`/`Left`/
          // `Right` above) comes back as our own `InterpretedInstance`
          // instead of a real host `Regex` -- rebuild one from its own
          // `pattern` field (a real `java.util.regex.Pattern`, whose
          // `.toString` is exactly the source regex text) and `groupNames`.
          val asRegex: PartialFunction[Object, scala.util.matching.Regex] =
            case r: scala.util.matching.Regex => r
            case inst: InterpretedInstance if inst.cls.name.toString == "Regex" =>
              val groupNames = asObjectList(inst.fields("groupNames")).map(_.toString)
              new scala.util.matching.Regex(inst.fields("pattern").toString, groupNames*)
          val qualValue = interpretTree(qual)
          if debugEnabled then
            Console.err.println(s"[regexReceiver] qualValue.getClass=${if qualValue == null then "null" else qualValue.getClass} isDefinedAt asRegex=${asRegex.isDefinedAt(qualValue)}")
          qualValue match
            case asRegex(r) =>
              if debugEnabled then
                Console.err.println(s"[regexReceiver] real regex pattern=${r.pattern}")
              Some {
                case s: CharSequence =>
                  val res = r.unapplySeq(s)
                  if debugEnabled then
                    Console.err.println(s"[regexReceiver] unapplySeq(${s}) = $res")
                  res.map(_.asInstanceOf[List[Object]])
                case _ => None
              }
            case _ => None
        else None
      val regexUnapply: Option[Object => Option[List[Object]]] = fun match
        // `s"a$x.jar"` as a pattern: `StringContext(parts*).s.unapplySeq`.
        // `object s` is nested in the host `StringContext`, whose enclosing
        // instance (`parts`) an interpreted body can't bind.
        case Select(Select(scTree, _), name) if name.toString == "unapplySeq" && fun.symbol.exists && fun.symbol.owner.name.toString == "s$" && fun.symbol.owner.owner == defn.StringContextClass =>
          interpretTree(scTree) match
            case sc: scala.StringContext =>
              Some {
                case str: String => scala.StringContext.glob(sc.parts, str).map(_.toList.asInstanceOf[List[Object]])
                case _ => None
              }
            case _ => None
        case sel @ TypeApply(Select(qual, _), _) => regexReceiver(sel, qual)
        case sel @ Select(qual, _) => regexReceiver(sel, qual)
        case _ => None
      // Generic fallback for a user-defined `unapply`/`unapplySeq` that
      // ISN'T one of the well-known extractors curated above: interpret its
      // own retained body the same way any other macro helper method is
      // interpreted (`callUserDefDef`, the same call this UnApply's own
      // enclosing macro body itself is dispatched through), instead of
      // needing a hardcoded case per extractor name. Needed by macro
      // libraries that deconstruct their own tree shapes via custom
      // (often private) extractor objects rather than the well-known
      // `quotes.reflect`/stdlib ones above -- e.g. utest's own
      // `TestBuilder.Stats`/`Test`/`TestMethod`/`IsTest` (`scli test`, see
      // docs/findings.md). Returns one element per `patterns` slot the same
      // way the curated extractors above do, so it plugs into the exact
      // same size-matching/varargs logic below unchanged: a real arity>1
      // `unapply` returns its bindings as a `TupleN` (a `Product`), a
      // real arity-1 `unapply` returns the single bound value directly
      // (whether or not that value itself happens to also be a `Product`).
      // Peels `fun` down to its base `Select(qual, "unapply")`, collecting
      // every argument list applied along the way (in order). Needed
      // because a CURRIED `unapply` (e.g. `def unapply(using Quotes)(tree:
      // Tree): Option[...]`, the standard shape for a macro's own
      // `quotes`-taking extractor object) makes `fun` itself
      // `Apply(Select(qual, "unapply"), List(givenQuotesArg))`, not a bare
      // `Select`/`TypeApply(Select(...), _)` -- the scrutinee than binds
      // against the extractor's OWN LAST parameter list, applied
      // implicitly by the pattern match itself, on top of these.
      def qualAndLeadingArgs(t: Tree): Option[(Tree, List[Tree])] = t match
        case Apply(inner, args) => qualAndLeadingArgs(inner).map((q, prev) => (q, prev ::: args))
        case TypeApply(inner, _) => qualAndLeadingArgs(inner)
        case Select(qual, _) => Some((qual, Nil))
        case _ => None
      def bindExtracted(extracted: Object): Option[List[Object]] =
        if patterns.size > 1 then productElements(extracted, patterns.size)
        else Some(List(extracted))
      // For the identity-style (case-class) shape below, `extracted` IS the
      // whole scrutinee unchanged (`x`, not one of its fields) -- even a
      // SINGLE pattern (`case Void(p) =>`, `Void`'s one field being
      // `parser`) must still be read off `productElements`, never bound to
      // `extracted` itself the way `bindExtracted`'s single-pattern
      // fallback does for a genuine value-returning custom extractor. Using
      // `bindExtracted` here instead would bind `p` to the whole `Void`
      // instance, not its wrapped parser -- so a recursive consumer like
      // cats-parse's own `doesBacktrack`/`unmap0` (`case Void(p) =>
      // doesBacktrack(p)`) recurses on the SAME value forever (reached
      // through http4s's `uri"..."` literal macro).
      def bindIdentityExtracted(extracted: Object): Option[List[Object]] =
        if fun.symbol.name == nme.unapplySeq then caseClassSeqElements(extracted)
        else productElements(extracted, patterns.size)
      // A case class with a repeated last parameter (`case class TypeArgs(args: TypeRepr*)`,
      // monocle's Focus parser): its fields before the last, then the last one's elements, one per
      // pattern -- the rest as one `Seq` when the last pattern is `xs @ _*`.
      def isStarPattern(p: Tree): Boolean = p match
        case Typed(_, tpt) => tpt.tpe.isRepeatedParam
        case Bind(_, body) => isStarPattern(body)
        case _ => false
      def caseClassSeqElements(extracted: Object): Option[List[Object]] =
        extracted match
          case inst: InterpretedInstance if inst.cls.isClass =>
            val caseCls = inst.cls.asClass.baseClasses.find(_.is(Case)).getOrElse(inst.cls)
            val fields = caseCls.asClass.classDenot.paramAccessors.filter(_.is(CaseAccessor)).map(f => inst.fields(f.name.toString))
            if fields.isEmpty then None
            else
              val lead = fields.init
              val elems = asObjectList(fields.last) match
                case Nil => asArrayLike(fields.last)
                case l => l
              if patterns.nonEmpty && isStarPattern(patterns.last) then
                val fixed = patterns.size - 1 - lead.size
                if fixed >= 0 && elems.size >= fixed then Some(lead ++ elems.take(fixed) :+ elems.drop(fixed)) else None
              else if lead.size + elems.size == patterns.size then Some(lead ++ elems)
              else None
          case _ => productElements(extracted, patterns.size)
      def genericUserUnapply(t: Tree): Option[Object => Option[List[Object]]] =
        val unapplySym = fun.symbol
        if !unapplySym.exists then None
        else qualAndLeadingArgs(t).flatMap { case (qual, leadingArgTrees) =>
          // An abstract `unapply` (e.g. `Type.Either.unapply`, declared on a
          // module trait and implemented by the platform's own module):
          // dispatch on the evaluated qualifier, like any virtual call.
          val evaluatedQual = interpretTree(qual)
          val resolvedUnapply: Tree = resolveExternalDefTree(unapplySym) match
            case d: DefDef if d.rhs.isEmpty => implementationOf(evaluatedQual, unapplySym).getOrElse(d)
            case other => other
          resolvedUnapply match
            case ddef: DefDef if !ddef.rhs.isEmpty =>
              val receiver = evaluatedQual
              // Implicit/using args applied AFTER the scrutinee
              // (`unapply(tpe)(implicit ctx)`) are not part of `fun`: dotc
              // keeps them in `UnApply`'s own second field.
              val leadingArgs = leadingArgTrees.map(interpretTree)
              val trailingArgs = unapplyImplicits.map(interpretTree)
              // A plain case class with no user-defined `unapply` gets a
              // synthesized `def unapply(x: Foo): Foo = x` -- identity,
              // returning the SAME type as its own parameter, not
              // `Option[...]`/`Boolean` like a real custom extractor. Real
              // compiled code only ever calls this because the type system
              // already proved the scrutinee has this shape; WE call it
              // speculatively, trying each candidate case's own `unapply`
              // in turn regardless of the scrutinee's actual shape, so
              // that guarantee doesn't hold here -- the identity body would
              // otherwise "match" any scrutinee of any class, unchanged.
              // Check the scrutinee's own concrete class against the
              // declared parameter type ourselves first, same idea as
              // `matchesRuntimeType` above but precise for arbitrary
              // classes (not just the handful `matchesRuntimeType` special-
              // cases).
              val paramCls = ddef.termParamss.lastOption.flatMap(_.lastOption).map(_.tpt.tpe.classSymbol)
              val isIdentityUnapply = paramCls.exists(pc => pc.exists && pc == ddef.tpt.tpe.classSymbol)
              def concreteClassMatches(v: Object): Boolean = paramCls match
                case Some(pc) =>
                  val actual = receiverConcreteClass(v)
                  actual.exists && (actual == pc || (actual.isClass && actual.asClass.baseClasses.contains(pc)))
                case None => true
              // A name-based product extractor (ducktape's `def unapply(s: Structure): Structure`,
              // `Structure` a sealed trait with its own `def _1`): the declared result type's
              // `_1.._N`, not the fields of the runtime case class.
              val resCls = ddef.tpt.tpe.classSymbol
              val nameBasedSelectors: List[Symbol] =
                if !resCls.exists || !resCls.isClass || resCls.is(Case) || patterns.isEmpty then Nil
                else
                  val sels = (1 to patterns.size).toList.map(i => resCls.info.member(termName("_" + i)).symbol)
                  if sels.forall(sel => sel.exists && sel.owner == resCls) then sels else Nil
              def selectNameBased(res: Object): Option[List[Object]] =
                val values = nameBasedSelectors.map(sel => implementationOf(res, sel).map(d => callUserDefDef(Some(res), d, Nil)))
                if values.forall(_.isDefined) then Some(values.flatten) else None
              Some { (v: Object) =>
                if isIdentityUnapply then
                  if !concreteClassMatches(v) then None
                  else
                    val res = callUserDefDef(Some(receiver), ddef, leadingArgs ::: (v :: trailingArgs))
                    if nameBasedSelectors.nonEmpty then selectNameBased(res) else bindIdentityExtracted(res)
                else
                  callUserDefDef(Some(receiver), ddef, leadingArgs ::: (v :: trailingArgs)) match
                    case opt: Option[Object @unchecked] @unchecked =>
                      opt match
                        case Some(extracted) => bindExtracted(extracted)
                        case None => None
                    case _ => None
              }
            case _ => None
        }
      // The curated extractors above are matched by bare simple name only
      // (e.g. "Ident", meant for `quotes.reflect`'s own `Ident` tree type)
      // -- a real, unrelated user case class can share that name (e.g.
      // `cats.Eval`'s own private `case class Ident[A, B](ev: A <:< B)`,
      // reached through http4s's `uri"..."` literal macro). Each curated
      // handler is internally guarded by a real `isInstanceOf` check
      // against the ACTUAL host type it targets, so invoking a
      // name-matched-but-wrong-type handler safely yields `None` rather
      // than a false positive -- but that must fall through to
      // `genericUserUnapply` (the real case-class path) instead of ending
      // the search right there: `curatedUnapply.orElse(genericUserUnapply)`
      // at the "find a handler" level (the previous shape here) commits to
      // whichever is found FIRST by name and never tries the other, even
      // when invoking the first one fails -- THIS is that exact bug, not
      // just a hypothetical: cats' own private `case class Ident[A, B]
      // (ev: A <:< B)` (its `Eval` trampoline's continuation-stack ADT,
      // unrelated to `quotes.reflect.Ident`) hits the curated "Ident" case
      // above by bare name, whose own `case i: Ident @unchecked` correctly
      // fails closed (`None`) for cats' instance -- but since that `None`
      // came from INVOKING the found handler, not from failing to find one,
      // `.orElse(genericUserUnapply(fun))` below never runs, and the whole
      // `case Ident(ev) => ev(a)` pattern wrongly reports "doesn't match"
      // for a value that structurally IS one, crashing with a `MatchError`
      // several frames later (reached through http4s's `uri"..."` literal
      // macro, via cats' `Eval#value` trampoline). Fixed by composing BOTH
      // functions when both exist, trying the curated one first and
      // falling back to the generic case-class path on ITS OWN `None` --
      // not just when no curated handler exists at all by name.
      val curatedQualName: Option[String] = fun match
        case TypeApply(Select(qual, _), _) => Some(qual.symbol.name.toString.stripSuffix("$"))
        case Select(qual, _) => Some(qual.symbol.name.toString.stripSuffix("$"))
        case _ => None
      val curatedUnapply: Option[Object => Option[List[Object]]] = regexUnapply.orElse(fun match
        case TypeApply(Select(qual, _), _) => matchConcreteUnapply(qual) // e.g. generic `::.unapply[A]`
        case Select(qual, _) => matchConcreteUnapply(qual)
        case _ => None)
      // Only "Ident" is composed with the generic case-class fallback below
      // (not every curated name): composing ALL of them regressed several
      // OTHER, previously-working macros (upickle enum derivation, ip4s's
      // `port"..."`, several `derives ReadWriter` sites) when first tried
      // broadly here -- `genericUserUnapply`'s own speculative "try this
      // candidate's unapply regardless of the scrutinee's actual shape"
      // strategy (see its own doc) isn't safe to run as a blanket fallback
      // after EVERY curated handler's own `None`, only after the one
      // specific name (`"Ident"`) actually known to collide between
      // `quotes.reflect.Ident` and unrelated user/library case classes
      // (see the curated "Ident" case's own doc above).
      // `Exprs` too: its curated case only reads literals, and an element of another type
      // (scalatest's `Error(...)`, read with its own `FromExpr[Error]`) needs the library's
      // `Exprs.unapply`, which applies the macro's `FromExpr` to each element.
      val concreteUnapply: Option[Object => Option[List[Object]]] =
        if curatedQualName.contains("Ident") || curatedQualName.contains("Exprs") then
          (curatedUnapply, genericUserUnapply(fun)) match
            case (Some(curated), Some(generic)) => Some(v => curated(v).orElse(generic(v)))
            case (Some(curated), None) => Some(curated)
            case (None, generic) => generic
        else curatedUnapply.orElse(genericUserUnapply(fun))
      // A `TypeTest` the compiler synthesized (`using tt: TypeTest[Effect, B]`, ducktape's
      // `case Flag(tt(effect), ..)`) is a SAM closure here: run it.
      val samTypeTest: Option[Object => Option[List[Object]]] = fun match
        case Select(qual, nme.unapply) if fun.symbol.owner == defn.TypeTestClass && !qual.symbol.is(Module) =>
          interpretTree(qual) match
            case f: Function1[Object, Object] @unchecked if isBareFunctionValue(f) =>
              Some(v => f(v) match
                case Some(x) => Some(List(x.asInstanceOf[Object]))
                case _ => None)
            case _ => None
        case _ => None
      samTypeTest.orElse(concreteUnapply) match
        case Some(unapply) =>
          unapply(scrutinee) match
            case Some(extracted) if extracted.size == patterns.size =>
              patterns.zip(extracted).foldLeft(Option(env)) { (envOpt, pv) =>
                envOpt.flatMap(e => matchPattern(pv._1, pv._2, bindingSyms)(using e))
              }
            // One extracted value for several patterns: a tuple, untupled (`case Right(code, action)`
            // on a `Right[(Code, Action)]`, monocle's Focus parser), as `genericUserUnapply` does.
            case Some(single :: Nil) if patterns.size > 1 && productElements(single, patterns.size).isDefined =>
              patterns.zip(productElements(single, patterns.size).get).foldLeft(Option(env)) { (envOpt, pv) =>
                envOpt.flatMap(e => matchPattern(pv._1, pv._2, bindingSyms)(using e))
              }
            // `unapplySeq`'s own varargs/`_*` pattern shape (e.g.
            // `case SomeRegex(_*) =>`, matching a `Regex#unapplySeq`
            // result): a SINGLE pattern slot that binds the WHOLE
            // extracted list as one value, not one extracted element per
            // pattern position -- so a size mismatch here (any arity of
            // captured groups against exactly one pattern slot) means
            // "bind them all to that slot", not "no match".
            case Some(extracted) if patterns.size == 1 =>
              // This slot's own declared type is `scala.<repeated>[...]`
              // (a synthetic compiler marker for a varargs bind), NOT
              // `Seq[...]` itself -- routing it through plain `matchPattern`
              // would hit its general `Typed`/`matchesRuntimeType` case,
              // which checks the extracted value's runtime ancestry against
              // that marker type's own (unrelated) class and wrongly fails
              // a match that should always succeed here. Observed via
              // ip4s's own `Hostname.fromString`'s `case Pattern(_*) => ...`:
              // the regex genuinely matched (real `unapplySeq` returned
              // `Some(Nil)`), but the surrounding match still fell through
              // to `case _ => None` because of this. Unwrap `Typed`/`Bind`
              // directly instead: `_*` always matches (nothing to bind),
              // `xs @ _*` binds the whole extracted list to `xs`.
              def stripTyped(t: Tree): Tree = t match
                case Typed(inner, _) => stripTyped(inner)
                case _ => t
              stripTyped(patterns.head) match
                case Ident(nme.WILDCARD) => Some(env)
                case b @ Bind(_, body) =>
                  stripTyped(body) match
                    case Ident(nme.WILDCARD) => Some(env.updated(b.symbol, extracted))
                    case _ => matchPattern(patterns.head, extracted, bindingSyms)
                case _ => matchPattern(patterns.head, extracted, bindingSyms)
            case _ => None
        case None =>
          throw new StopInterpretation(
            em"Interpreter (own implementation) does not support this pattern shape yet: ${pat.show}", pat.srcPos)
    case _ =>
      throw new StopInterpretation(
        em"Interpreter (own implementation) does not support this pattern shape yet: ${pat.show}", pat.srcPos)

  /** Strips the `Inlined(EmptyTree, Nil, realTree)` wrapper every `ExprImpl`
   *  we construct puts around its tree (see the `Quote`-handling in
   *  `Splicer.scala`), to compare/match the real underlying tree.
   */
  private def stripInlined(t: Tree): Tree = t match
    case Inlined(_, Nil, expr) => stripInlined(expr)
    case _ => t

  /** Matches a term-level quote pattern's `body` (e.g. `StringContext(${Varargs(Exprs(parts))}: _*)`)
   *  against an `Expr[?]` scrutinee structurally. `body` is the
   *  pre-`QuotePatterns`-phase shape tree: ordinary term structure
   *  (`Apply`/`Select`/`Ident`/`Typed`) with real `SplicePattern` nodes
   *  wherever the source wrote `${pattern}` -- walk both trees in
   *  parallel, and at each `SplicePattern` hand off to the ordinary
   *  `matchPattern`/`UnApply` machinery (which already knows how to
   *  destructure `Varargs`/`Exprs`/etc, added above) using the
   *  corresponding scrutinee sub-tree (wrapped as a fresh `Expr`) as its
   *  scrutinee.
   */
  private def matchQuoteBody(pat: Tree, scrutinee: Object, bindingSyms: Set[Symbol])(using env: Env): Option[Env] =
    scrutinee match
      case e: scala.quoted.runtime.impl.ExprImpl => matchQuoteBodyTree(pat, stripInlined(e.tree), e.scope, bindingSyms)
      case _ => None

  private def matchQuoteBodyTree(pat: Tree, scrutTree: Tree, scope: scala.quoted.runtime.impl.Scope, bindingSyms: Set[Symbol], termAliases: Map[Symbol, Symbol] = Map.empty)(using env: Env): Option[Env] =
    if debugMatchEnabled then
      Console.err.println(s"[matchQuoteBodyTree] pat=${pat.getClass.getSimpleName}(${pat.show}) scrutTree=${scrutTree.getClass.getSimpleName}(${scrutTree.show})")
    (pat, scrutTree) match
    // An inline call's expansion without bindings is matched as the expansion, as the real quote
    // matcher does (ducktape's `Renamer.camelCase.toSnakeCase` eta-expanded: the lambda's body is
    // the `Inlined` expansion of the transparent inline method).
    case (_: Inlined, _) => matchQuoteBodyTree0(pat, scrutTree, scope, bindingSyms, termAliases)
    case (_, Inlined(_, Nil, expansion)) => matchQuoteBodyTree(pat, expansion, scope, bindingSyms, termAliases)
    // A type ascription on the scrutinee only (ducktape's `Case.modifySourceNames(..).typeSpecific[T]:
    // @nowarn(..)`) is looked through, as the real quote matcher does. Left in place, the `TypeApply`
    // case's symbol fallback took the `Typed` (whose symbol is the call's) for any same-method call.
    case (_: Typed | _: SplicePattern, _) => matchQuoteBodyTree0(pat, scrutTree, scope, bindingSyms, termAliases)
    case (_, Typed(expr, _)) => matchQuoteBodyTree(pat, expr, scope, bindingSyms, termAliases)
    case _ => matchQuoteBodyTree0(pat, scrutTree, scope, bindingSyms, termAliases)

  private def matchQuoteBodyTree0(pat: Tree, scrutTree: Tree, scope: scala.quoted.runtime.impl.Scope, bindingSyms: Set[Symbol], termAliases: Map[Symbol, Symbol])(using env: Env): Option[Env] =
    pat match
    case Block(Nil, patExpr) =>
      // A single-expression body written with braces (e.g. a lambda's
      // `{ ${out}: tpe2 }`, or any other quote-pattern sub-position written
      // the same way) types as a trivial `Block(Nil, expr)`, wrapping an
      // otherwise-ordinary shape (`SplicePattern`/`Apply`/... ) that the
      // cases below already know how to match -- strip it symmetrically
      // (the scrutinee side need not ALSO be brace-wrapped, e.g. a
      // single-statement lambda body vs. a multi-statement one that
      // happens to reduce to one real stat) before dispatching.
      val scrutExpr = scrutTree match { case Block(Nil, e) => e; case _ => scrutTree }
      matchQuoteBodyTree(patExpr, scrutExpr, scope, bindingSyms, termAliases)
    case closureDef(patDef) =>
      // `case '{ (in: String) => ... } =>` (a lambda quote pattern, e.g.
      // real `FromExpr`-adjacent macros matching an `Expr[A => B]` shape
      // directly, or typeclass-derivation macros pattern-matching a
      // user-supplied function literal) -- both pattern and scrutinee are
      // ordinary `(x1, ..., xn) => body` trees, which desugar to the same
      // `Block(List(DefDef(...)), Closure(...))` shape on both sides
      // (`closureDef` is dotc's own extractor for exactly this, already
      // used throughout the rest of this compiler). Only same-arity
      // lambdas can possibly match; each pattern param is aliased to its
      // corresponding scrutinee param (by POSITION, not by symbol, since
      // they're two independently-bound variables) so a body reference to
      // the pattern's own param (e.g. `case '{ (in: String) => foo(in) }`)
      // still matches the scrutinee's differently-named/differently-symbol'd
      // param instead of failing on a spurious symbol mismatch, the same
      // way the `Select`/leaf cases below already fall back to symbol
      // identity for a reference that isn't itself part of the pattern.
      scrutTree match
        case closureDef(scrutDef) if patDef.termParamss.map(_.size) == scrutDef.termParamss.map(_.size) =>
          val newAliases = termAliases ++ patDef.termParamss.flatten.map(_.symbol).zip(scrutDef.termParamss.flatten.map(_.symbol))
          matchQuoteBodyTree(patDef.rhs, scrutDef.rhs, scope, bindingSyms, newAliases)
        case _ => None
    // A higher-order pattern `$body(arg)` (ducktape's renamers: `case '{ (arg: Renamer) =>
    // ($body(arg): Renamer).toUpperCase }`) binds `body` to a lambda over the matched subtree,
    // `(arg) => <subtree>`, as the real quote matcher. The subtree may only refer to the
    // enclosing lambda parameters that are passed as arguments.
    case sp @ SplicePattern(subPat, Nil, args) if args.nonEmpty =>
      val scrutSyms = args.map(a => termAliases.getOrElse(a.symbol, a.symbol))
      val otherLocals = termAliases.values.toSet -- scrutSyms
      if scrutTree.existsSubTree(t => t.symbol.exists && otherLocals.contains(t.symbol)) then None
      else
        val patTpe = boundPatternType(sp.tpe, bindingSyms)
        val holes = bindingSyms.exists(sym => patTpe.existsPart { case tr: TypeRef => tr.symbol == sym; case _ => false })
        val resTpe = if holes then scrutTree.tpe.widenTermRefExpr else patTpe
        if !holes && !(scrutTree.tpe <:< resTpe) then None
        else
          val mtpe = MethodType(args.map(_.symbol.name.asTermName))(_ => scrutSyms.map(_.info.widenExpr), _ => resTpe)
          val q = scala.quoted.runtime.impl.QuotesImpl().asInstanceOf[scala.quoted.runtime.impl.QuotesImpl]
          val lambda = q.reflect.Lambda.apply(ctx.owner, mtpe, (meth, params) =>
            scrutTree.subst(scrutSyms, params.map(_.symbol)).changeNonLocalOwners(meth))
          matchPattern(subPat, new scala.quoted.runtime.impl.ExprImpl(lambda, scope), bindingSyms)
    case sp @ SplicePattern(subPat, _, _) =>
      // A splice pattern's own type ascription (e.g. the `Encoder[h]` in
      // `'{ $head: Encoder[h] }`) is NOT a separate `Typed` node anywhere in
      // this tree -- it surfaces purely as `sp.tpe` itself (already
      // "unwrapped" from `Expr[_]`, e.g. `Encoder[h]`/`Encoder[EmptyTuple]`/
      // `Encoder[ht *: t]` for porcupine's `sql"..."` macro), confirmed by
      // dumping the real retained tree (`SplicePattern` with no nested
      // `Typed`, just `Bind(head, Ident(WILDCARD))`, but `sp.tpe` carrying
      // the ascribed type). The previous implementation ignored `sp.tpe`
      // entirely, so every case in a multi-case typed-splice match always
      // took the FIRST alternative regardless of the scrutinee's real type
      // (and never bound `h`) -- exactly why porcupine's `sql"..."` fold
      // always took its base case and got stuck at a single-element tuple
      // type no matter how many `?` placeholders the query actually had.
      // Real macros use this to both type-test the scrutinee AND bind
      // pattern type variables (`h`) to whatever concrete type made the
      // test succeed -- `unifyPatternType` does that structurally, and `h`'s
      // binding is later read back via `quotedTypeGivenValue`.
      unifyPatternType(boundPatternType(sp.tpe, bindingSyms), scrutTree.tpe, bindingSyms).flatMap { solved =>
        matchPattern(subPat, new scala.quoted.runtime.impl.ExprImpl(scrutTree, scope), bindingSyms)(using solved.foldLeft(env)((e, kv) => e.updated(kv._1, kv._2)))
      }
    case Typed(patExpr, _) =>
      val scrutExpr = scrutTree match { case Typed(e, _) => e; case _ => scrutTree }
      matchQuoteBodyTree(patExpr, scrutExpr, scope, bindingSyms, termAliases)
    case New(patTpt) =>
      // `case '{ new StringContext(...) } =>` (real scala-library
      // `FromExpr[StringContext]`'s own pattern, `FromExpr.scala:143` --
      // used by essentially any macro accepting a `StringContext`-based
      // literal, e.g. http4s's own `uri"..."` via the `literally` library):
      // `New`'s OWN `.symbol` is always `NoSymbol` (only its `tpt` child
      // actually names a class), so falling through to the generic leaf
      // case below would compare two `NoSymbol`s and always fail --
      // recurse into `tpt` instead, whose real class symbol IS meaningful.
      scrutTree match
        case New(scrutTpt) => matchQuoteBodyTree(patTpt, scrutTpt, scope, bindingSyms, termAliases)
        case _ => None
    case Apply(patFn, patArgs) =>
      scrutTree match
        case Apply(scrutFn, scrutArgs) if patArgs.size == scrutArgs.size =>
          matchQuoteBodyTree(patFn, scrutFn, scope, bindingSyms, termAliases).flatMap { e1 =>
            patArgs.zip(scrutArgs).foldLeft(Option(e1)) { (eOpt, pv) =>
              eOpt.flatMap(e => matchQuoteBodyTree(pv._1, pv._2, scope, bindingSyms, termAliases)(using e))
            }
          }
        case _ => None
    // `f[t](...)` (zio-test's `SmartAssertionOps[t](${ something }: t).is[v](...)`): the function
    // and its qualifier, so the splices in it bind, and each type argument, which may bind one of
    // the pattern's type variables. A scrutinee of another shape is compared as a leaf, as before.
    case TypeApply(patFn, patTargs) =>
      scrutTree match
        case TypeApply(scrutFn, scrutTargs) if patTargs.size == scrutTargs.size =>
          matchQuoteBodyTree(patFn, scrutFn, scope, bindingSyms, termAliases).flatMap { e1 =>
            patTargs.lazyZip(scrutTargs).foldLeft(Option(e1)) { (eOpt, pv) =>
              eOpt.flatMap { e =>
                // A type argument keeps its singleton type (ducktape's `Case.const[MoreCases.Case4.type]`
                // binds `sourceSubtype` to `Case4.type`, not the enum).
                unifyPatternType(boundPatternType(pv._1.tpe, bindingSyms)(using e), pv._2.tpe, bindingSyms, topLevel = false)
                  .map(_.foldLeft(e)((acc, kv) => acc.updated(kv._1, kv._2)))
              }
            }
          }
        case _ => if pat.symbol.exists && matchesSymbol(pat.symbol, scrutTree.symbol, termAliases) then Some(env) else None
    case Select(patQual, patName) =>
      scrutTree match
        case Select(scrutQual, scrutName) if patName == scrutName => matchQuoteBodyTree(patQual, scrutQual, scope, bindingSyms, termAliases)
        // The scrutinee isn't ALSO a `Select` of the same shape (e.g. a
        // plain `Ident` instead, printed WITH a qualifier prefix purely for
        // disambiguation, not because it's really a multi-hop `Select`
        // tree) -- same underlying reference can gain or lose qualifier
        // hops (a package vs. its synthetic package-OBJECT accessor,
        // `import`-shortened idents, ...) independent of anything the
        // ORIGINAL source actually wrote differently on either side. Fall
        // back to whole-reference symbol identity (same as the leaf case
        // below) rather than failing outright on a structural mismatch
        // that doesn't reflect a real difference.
        case _ => if pat.symbol.exists && matchesSymbol(pat.symbol, scrutTree.symbol, termAliases) then Some(env) else None
    // A literal in the pattern (`($body(a): Int) + 1`): the same constant.
    case Literal(patConst) =>
      scrutTree match
        case Literal(scrutConst) if patConst == scrutConst => Some(env)
        case _ => None
    case _ =>
      // A leaf reference (e.g. `StringContext`'s own `Ident`/module select,
      // or a reference to one of an enclosing `closureDef` pattern's own
      // params -- see `termAliases` above): match by symbol identity (or by
      // alias, for a pattern-bound lambda param), not structurally.
      if pat.symbol.exists && matchesSymbol(pat.symbol, scrutTree.symbol, termAliases) then Some(env) else None

  /** A quote pattern's type with the enclosing interpreted method's (and class's) type parameters
   *  replaced by what they are bound to: the `T` of `case '{ $m: Mirror.ProductOf[T] }` in a
   *  `def derivedImpl[T: Type]` is the type being derived, not an abstract type no scrutinee
   *  conforms to (every `derives` of scala-yaml, circe). The pattern's own variables are replaced
   *  once solved, so a later occurrence is checked against the solution instead of re-solving it
   *  (`Option[t](${ x }: t)`: `t` is `Int`, not the literal type of `x`).
   */
  private def boundPatternType(tp: Type, bindingSyms: Set[Symbol])(using env: Env): Type =
    // A type parameter `env` leaves abstract (unbound, or bound to another type parameter it
    // doesn't bind: ducktape's `DeprecatedFallibleConfig.unapply[F[+x]: Type]`, called with the
    // class's own `F`) but a `Type[F]` evidence in scope knows.
    def unresolved(sym: Symbol): Boolean = env.get(sym) match
      case None => true
      case Some(t: TypeRef) => t.symbol.is(TypeParam) && !env.contains(t.symbol)
      case _ => false
    val open = mutable.Set.empty[Symbol]
    tp.foreachPart {
      case tr: TypeRef if tr.symbol.is(TypeParam) && !bindingSyms.contains(tr.symbol) && unresolved(tr.symbol) => open += tr.symbol
      case _ => ()
    }
    val evidence = if open.isEmpty then Nil else evidenceTypeBindings(open)
    // Most patterns mention no bound type parameter: don't scan `env` for them.
    if evidence.isEmpty && !tp.existsPart { case tr: TypeRef => !tr.symbol.isClass && env.contains(tr.symbol); case _ => false } then
      return resolveDependentType(tp)
    val fromEvidence = evidence.map(_._1).toSet
    val bindings = evidence ++ env.iterator.collect { case (sym, t: Type) if sym.isType && !fromEvidence.contains(sym) => (sym, t) }
    val substituted = if bindings.isEmpty then tp else tp.subst(bindings.map(_._1), bindings.map(_._2))
    resolveDependentType(substituted)

  private def matchesSymbol(patSym: Symbol, scrutSym: Symbol, termAliases: Map[Symbol, Symbol]): Boolean =
    patSym == scrutSym || termAliases.get(patSym).contains(scrutSym)

  /** A pattern type variable with no bounds beyond `Nothing <: t <: Any`
   *  (`case '[t] =>`): matches any scrutinee type. A bounded one
   *  (`case '[type t <: AnyVal; t] =>`) has to go through the real subtype
   *  check in `matchStructuralTypePattern`.
   */
  private def isUnboundedTypeVar(sym: Symbol)(using Context): Boolean =
    sym.info match
      case TypeBounds(lo, hi) => lo.isRef(defn.NothingClass) && hi.isRef(defn.AnyClass)
      case _ => false

  /** Structural quote-TYPE pattern (`case '[List[t]] =>`): mirrors what
   *  `QuoteMatcher.treeMatch` does for a lowered `TypeMatch.unapply` in stock
   *  dotc. The pattern's type variables (`holeSyms`, the quote pattern's
   *  `Bind` symbols) are registered as GADT constraints in a fresh context,
   *  the scrutinee must then conform to the pattern's type under that
   *  constraint, and each variable is approximated from what the subtype
   *  check inferred for it (its lower bound, or upper bound for a
   *  `fromAbove` variable). The fresh GADT state keeps the constraints from
   *  leaking into the ambient context.
   */
  private def matchStructuralTypePattern(holeSyms: List[Symbol], patType: Type, scrutType: Type)(using Context): Option[Map[Symbol, Type]] =
    val ctx1 = ctx.fresh.setFreshGADTBounds.addMode(Mode.GadtConstraintInference)
    if holeSyms.nonEmpty then ctx1.gadtState.addToConstraint(holeSyms)(using ctx1)
    inContext(ctx1) {
      val matches = scrutType.widenTermRefExpr <:< patType
      if debugMatchEnabled then
        Console.err.println(s"[matchStructuralTypePattern] patType=${patType.show} scrutType=${scrutType.show} holes=${holeSyms.mkString(",")} matches=$matches")
      if !matches then None
      else Some(holeSyms.map { sym =>
        val fromAbove = sym.hasAnnotation(defn.QuotedRuntimePatterns_fromAboveAnnot)
        val bounds = ctx1.gadt.fullBounds(sym)(using ctx1)
        val approx: Type = if bounds == null then sym.info.bounds.hi else if fromAbove then bounds.hi else bounds.lo
        sym -> approx
      }.toMap)
    }

  /** Structurally unifies a splice pattern's type ascription (e.g. `Encoder[h]`,
   *  `Encoder[EmptyTuple]`, `Encoder[ht *: t]`) against the scrutinee
   *  expression's own real, statically-known type, solving for `bindingSyms`
   *  (the enclosing quote pattern's type variables). Not general type
   *  unification -- only what real macros actually need here: a
   *  `TypeRef` directly naming a binding symbol always matches (binding it to
   *  the whole scrutinee type), an `AppliedType` requires the same type
   *  constructor (by `=:=`, real "is this the same type" -- see the `UnApply`
   *  case above for why plain `==` isn't enough) and equal arity with each
   *  argument unified pairwise, and anything else (a ground type, with no
   *  binding symbols to solve for -- e.g. `EmptyTuple`'s own singleton type)
   *  requires an exact `=:=` match against the scrutinee type. Returns the
   *  solved bindings (a symbol can appear more than once across the whole
   *  pattern -- e.g. repeated in a tuple -- so this returns the LAST
   *  solution found for each, not cross-checked for consistency; not
   *  currently needed by any pattern actually hit).
   */
  private def unifyPatternType(patType0: Type, scrutType0: Type, bindingSyms: Set[Symbol], topLevel: Boolean = true): Option[Map[Symbol, Type]] =
    val patType = patType0.dealias
    // Only the expression's own type is widened: a type argument keeps its singleton type
    // (skunk's `'{ $e: Encoder[t] }` on an `Encoder[ps.type]` binds `t` to `ps.type`).
    val scrutType = (if topLevel then scrutType0.widenTermRefExpr else scrutType0).dealias
    def isGround = !patType.existsPart { case tr: TypeRef => bindingSyms.contains(tr.symbol); case _ => false }
    val result = (patType, scrutType) match
      // An expression typed during typer can still have an uninstantiated type variable as its
      // type (ducktape's `Mode.FailFast.option.locally { .. }`: the context parameter is an `M`
      // whose lower bound is `Mode.FailFast[Option]`). It has no base types of its own: a plain
      // subtype check, as the real quote matcher's, which also records the pattern type as an
      // upper bound, so the spliced expression's members (`$ff.flatMap`) resolve.
      case (_, _: TypeVar | _: TypeParamRef) if isGround =>
        if scrutType <:< patType then Some(Map.empty) else None
      case (tr: TypeRef, _) if bindingSyms.contains(tr.symbol) =>
        Some(Map(tr.symbol -> scrutType))
      // A bound type variable intersected with a ground type (ducktape's
      // `type dest <: Iterable[destElem]; $f: Factory[destElem, dest]` on a
      // `Factory[destElem, destCollTpe]`, typed `Factory[.., dest & Vector[..]]`):
      // the scrutinee conforms to the ground side, and the variable is the scrutinee.
      case (AndType(tr: TypeRef, ground), _) if bindingSyms.contains(tr.symbol) && !ground.existsPart { case t: TypeRef => bindingSyms.contains(t.symbol); case _ => false } =>
        if scrutType <:< ground then Some(Map(tr.symbol -> scrutType)) else None
      case (AndType(ground, tr: TypeRef), _) if bindingSyms.contains(tr.symbol) && !ground.existsPart { case t: TypeRef => bindingSyms.contains(t.symbol); case _ => false } =>
        if scrutType <:< ground then Some(Map(tr.symbol -> scrutType)) else None
      // Only a class constructor has base types: an opaque or abstract one (`NamedTuple`,
      // ducktape's `Field.allMatching[a, b, source]` on a named-tuple source) takes the subtype
      // check below.
      case (pat: AppliedType, _) if pat.tycon.typeSymbol.isClass =>
        // The scrutinee's own type constructor need not be IDENTICAL to the
        // pattern's (e.g. porcupine's `Codec[String] <: Encoder[String]`,
        // matched against a pattern's `Encoder[t]`) -- `Type#baseType` finds
        // the scrutinee's type AS SEEN from the pattern's own type
        // constructor (properly variance/argument-substituted), the same
        // way an ordinary `case x: Encoder[t] =>` typed pattern works. Falls
        // through to `None` when the scrutinee doesn't derive from that
        // base at all (`baseType` answers `NoType`, which is not an
        // `AppliedType`).
        scrutType.baseType(pat.tycon.typeSymbol) match
          case st: AppliedType if st.args.size == pat.args.size =>
            pat.args.lazyZip(st.args).foldLeft(Option(Map.empty[Symbol, Type])) { (accOpt, pr) =>
              accOpt.flatMap(acc => unifyPatternType(pr._1, pr._2, bindingSyms, topLevel = false).map(acc ++ _))
            }
          case _ => None
      case _ =>
        // A ground pattern type (no binding symbols anywhere in it, e.g.
        // `String`/`EmptyTuple`): a real type-test, so the scrutinee's
        // (possibly more specific/singleton, e.g. a literal `("": String)`
        // seed) type only needs to CONFORM to it, not equal it exactly --
        // `=:=` rejected every literal/singleton-typed scrutinee outright
        // (breaking even the already-working `case '{ $acc: String } =>`).
        //
        // Anything else that still mentions a binding symbol (skunk's
        // `'{ $acc: Encoder[t & Tuple] }`: the argument is an `AndType`, not a
        // bare `TypeRef`) is not ground: `t` has to be solved by the subtype
        // check itself, as a GADT constraint.
        val holes = bindingSyms.filter(sym => patType.existsPart { case tr: TypeRef => tr.symbol == sym; case _ => false })
        if holes.isEmpty then
          if scrutType <:< patType then Some(Map.empty) else None
        else matchStructuralTypePattern(holes.toList, patType, scrutType)
    if debugMatchEnabled then
      Console.err.println(s"[unifyPatternType] patType=${patType.show} scrutType=${scrutType.show} bindingSyms=${bindingSyms.mkString(",")} result=$result")
    result

  private def constantTag(kind: String): Option[Int] =
    import dotty.tools.dotc.core.Constants.*
    kind match
      case "Boolean" => Some(BooleanTag)
      case "Byte" => Some(ByteTag)
      case "Short" => Some(ShortTag)
      case "Int" => Some(IntTag)
      case "Long" => Some(LongTag)
      case "Float" => Some(FloatTag)
      case "Double" => Some(DoubleTag)
      case "Char" => Some(CharTag)
      case "String" => Some(StringTag)
      case "ClassOf" => Some(ClazzTag)
      case "Null" => Some(NullTag)
      case "Unit" => Some(UnitTag)
      case _ => None

  /** `StringConstantTypeTest` -> `StringTag`. */
  private def constantTypeTestTag(name: String): Option[Int] =
    if name.endsWith("ConstantTypeTest") then constantTag(name.stripSuffix("ConstantTypeTest")) else None

  /** `StringConstant` (the `unapply` extractor) -> `StringTag`. */
  private def constantExtractorTag(name: String): Option[Int] =
    if name.endsWith("Constant") then constantTag(name.stripSuffix("Constant")) else None

  /** Fallback for every `quotes.reflect` `TypeTest` extractor with no
   *  dedicated case in `matchPattern`: the real `QuotesImpl` implementation
   *  (generated from the `given XTypeTest: TypeTest[A, B]` list in
   *  `Quotes.scala`), applied to the scrutinee as-is -- our trees/types are
   *  the very dotc values `QuotesImpl` itself works on.
   */
  private def realTypeTest(name: String)(using Context): Option[Object => Option[List[Object]]] =
    val q = scala.quoted.runtime.impl.QuotesImpl().asInstanceOf[scala.quoted.runtime.impl.QuotesImpl]
    name match
      case "PackageClauseTypeTest" => Some(v => q.reflect.PackageClauseTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "ImportTypeTest" => Some(v => q.reflect.ImportTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "ExportTypeTest" => Some(v => q.reflect.ExportTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "StatementTypeTest" => Some(v => q.reflect.StatementTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "DefinitionTypeTest" => Some(v => q.reflect.DefinitionTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "ClassDefTypeTest" => Some(v => q.reflect.ClassDefTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "ValOrDefDefTypeTest" => Some(v => q.reflect.ValOrDefDefTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "DefDefTypeTest" => Some(v => q.reflect.DefDefTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "ValDefTypeTest" => Some(v => q.reflect.ValDefTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "TypeDefTypeTest" => Some(v => q.reflect.TypeDefTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "TermTypeTest" => Some(v => q.reflect.TermTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "RefTypeTest" => Some(v => q.reflect.RefTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "IdentTypeTest" => Some(v => q.reflect.IdentTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "WildcardTypeTest" => Some(v => q.reflect.WildcardTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "SelectTypeTest" => Some(v => q.reflect.SelectTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "LiteralTypeTest" => Some(v => q.reflect.LiteralTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "ThisTypeTest" => Some(v => q.reflect.ThisTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "NewTypeTest" => Some(v => q.reflect.NewTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "NamedArgTypeTest" => Some(v => q.reflect.NamedArgTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "ApplyTypeTest" => Some(v => q.reflect.ApplyTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "TypeApplyTypeTest" => Some(v => q.reflect.TypeApplyTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "SuperTypeTest" => Some(v => q.reflect.SuperTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "TypedTypeTest" => Some(v => q.reflect.TypedTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "AssignTypeTest" => Some(v => q.reflect.AssignTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "BlockTypeTest" => Some(v => q.reflect.BlockTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "ClosureTypeTest" => Some(v => q.reflect.ClosureTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "IfTypeTest" => Some(v => q.reflect.IfTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "MatchTypeTest" => Some(v => q.reflect.MatchTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "SummonFromTypeTest" => Some(v => q.reflect.SummonFromTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "TryTypeTest" => Some(v => q.reflect.TryTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "ReturnTypeTest" => Some(v => q.reflect.ReturnTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "RepeatedTypeTest" => Some(v => q.reflect.RepeatedTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "InlinedTypeTest" => Some(v => q.reflect.InlinedTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "SelectOuterTypeTest" => Some(v => q.reflect.SelectOuterTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "WhileTypeTest" => Some(v => q.reflect.WhileTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "TypedOrTestTypeTest" => Some(v => q.reflect.TypedOrTestTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "TypeTreeTypeTest" => Some(v => q.reflect.TypeTreeTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "InferredTypeTest" => Some(v => q.reflect.InferredTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "TypeIdentTypeTest" => Some(v => q.reflect.TypeIdentTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "TypeSelectTypeTest" => Some(v => q.reflect.TypeSelectTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "TypeProjectionTypeTest" => Some(v => q.reflect.TypeProjectionTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "SingletonTypeTest" => Some(v => q.reflect.SingletonTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "RefinedTypeTest" => Some(v => q.reflect.RefinedTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "AppliedTypeTest" => Some(v => q.reflect.AppliedTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "AnnotatedTypeTest" => Some(v => q.reflect.AnnotatedTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "MatchTypeTreeTypeTest" => Some(v => q.reflect.MatchTypeTreeTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "ByNameTypeTest" => Some(v => q.reflect.ByNameTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "LambdaTypeTreeTypeTest" => Some(v => q.reflect.LambdaTypeTreeTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "TypeBindTypeTest" => Some(v => q.reflect.TypeBindTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "TypeBlockTypeTest" => Some(v => q.reflect.TypeBlockTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "TypeBoundsTreeTypeTest" => Some(v => q.reflect.TypeBoundsTreeTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "WildcardTypeTreeTypeTest" => Some(v => q.reflect.WildcardTypeTreeTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "CaseDefTypeTest" => Some(v => q.reflect.CaseDefTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "TypeCaseDefTypeTest" => Some(v => q.reflect.TypeCaseDefTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "BindTypeTest" => Some(v => q.reflect.BindTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "UnapplyTypeTest" => Some(v => q.reflect.UnapplyTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "AlternativesTypeTest" => Some(v => q.reflect.AlternativesTypeTest.unapply(v.asInstanceOf[q.reflect.Tree]).map(r => List(r.asInstanceOf[Object])))
      case "TermParamClauseTypeTest" => Some(v => q.reflect.TermParamClauseTypeTest.unapply(v.asInstanceOf[q.reflect.ParamClause]).map(r => List(r.asInstanceOf[Object])))
      case "TypeParamClauseTypeTest" => Some(v => q.reflect.TypeParamClauseTypeTest.unapply(v.asInstanceOf[q.reflect.ParamClause]).map(r => List(r.asInstanceOf[Object])))
      case "SimpleSelectorTypeTest" => Some(v => q.reflect.SimpleSelectorTypeTest.unapply(v.asInstanceOf[q.reflect.Selector]).map(r => List(r.asInstanceOf[Object])))
      case "RenameSelectorTypeTest" => Some(v => q.reflect.RenameSelectorTypeTest.unapply(v.asInstanceOf[q.reflect.Selector]).map(r => List(r.asInstanceOf[Object])))
      case "OmitSelectorTypeTest" => Some(v => q.reflect.OmitSelectorTypeTest.unapply(v.asInstanceOf[q.reflect.Selector]).map(r => List(r.asInstanceOf[Object])))
      case "GivenSelectorTypeTest" => Some(v => q.reflect.GivenSelectorTypeTest.unapply(v.asInstanceOf[q.reflect.Selector]).map(r => List(r.asInstanceOf[Object])))
      case "ConstantTypeTypeTest" => Some(v => q.reflect.ConstantTypeTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "NamedTypeTypeTest" => Some(v => q.reflect.NamedTypeTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "TermRefTypeTest" => Some(v => q.reflect.TermRefTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "TypeRefTypeTest" => Some(v => q.reflect.TypeRefTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "SuperTypeTypeTest" => Some(v => q.reflect.SuperTypeTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "RefinementTypeTest" => Some(v => q.reflect.RefinementTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "AppliedTypeTypeTest" => Some(v => q.reflect.AppliedTypeTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "AnnotatedTypeTypeTest" => Some(v => q.reflect.AnnotatedTypeTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "AndOrTypeTypeTest" => Some(v => q.reflect.AndOrTypeTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "AndTypeTypeTest" => Some(v => q.reflect.AndTypeTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "OrTypeTypeTest" => Some(v => q.reflect.OrTypeTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "MatchTypeTypeTest" => Some(v => q.reflect.MatchTypeTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "ByNameTypeTypeTest" => Some(v => q.reflect.ByNameTypeTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "ParamRefTypeTest" => Some(v => q.reflect.ParamRefTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "ThisTypeTypeTest" => Some(v => q.reflect.ThisTypeTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "RecursiveThisTypeTest" => Some(v => q.reflect.RecursiveThisTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "RecursiveTypeTypeTest" => Some(v => q.reflect.RecursiveTypeTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "LambdaTypeTypeTest" => Some(v => q.reflect.LambdaTypeTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "MethodOrPolyTypeTest" => Some(v => q.reflect.MethodOrPolyTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "MethodTypeTypeTest" => Some(v => q.reflect.MethodTypeTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "PolyTypeTypeTest" => Some(v => q.reflect.PolyTypeTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "TypeLambdaTypeTest" => Some(v => q.reflect.TypeLambdaTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "MatchCaseTypeTest" => Some(v => q.reflect.MatchCaseTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "TypeBoundsTypeTest" => Some(v => q.reflect.TypeBoundsTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "NoPrefixTypeTest" => Some(v => q.reflect.NoPrefixTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "FlexibleTypeTypeTest" => Some(v => q.reflect.FlexibleTypeTypeTest.unapply(v.asInstanceOf[q.reflect.TypeRepr]).map(r => List(r.asInstanceOf[Object])))
      case "BooleanConstantTypeTest" => Some(v => q.reflect.BooleanConstantTypeTest.unapply(v.asInstanceOf[q.reflect.Constant]).map(r => List(r.asInstanceOf[Object])))
      case "ByteConstantTypeTest" => Some(v => q.reflect.ByteConstantTypeTest.unapply(v.asInstanceOf[q.reflect.Constant]).map(r => List(r.asInstanceOf[Object])))
      case "ShortConstantTypeTest" => Some(v => q.reflect.ShortConstantTypeTest.unapply(v.asInstanceOf[q.reflect.Constant]).map(r => List(r.asInstanceOf[Object])))
      case "IntConstantTypeTest" => Some(v => q.reflect.IntConstantTypeTest.unapply(v.asInstanceOf[q.reflect.Constant]).map(r => List(r.asInstanceOf[Object])))
      case "LongConstantTypeTest" => Some(v => q.reflect.LongConstantTypeTest.unapply(v.asInstanceOf[q.reflect.Constant]).map(r => List(r.asInstanceOf[Object])))
      case "FloatConstantTypeTest" => Some(v => q.reflect.FloatConstantTypeTest.unapply(v.asInstanceOf[q.reflect.Constant]).map(r => List(r.asInstanceOf[Object])))
      case "DoubleConstantTypeTest" => Some(v => q.reflect.DoubleConstantTypeTest.unapply(v.asInstanceOf[q.reflect.Constant]).map(r => List(r.asInstanceOf[Object])))
      case "CharConstantTypeTest" => Some(v => q.reflect.CharConstantTypeTest.unapply(v.asInstanceOf[q.reflect.Constant]).map(r => List(r.asInstanceOf[Object])))
      case "StringConstantTypeTest" => Some(v => q.reflect.StringConstantTypeTest.unapply(v.asInstanceOf[q.reflect.Constant]).map(r => List(r.asInstanceOf[Object])))
      case "UnitConstantTypeTest" => Some(v => q.reflect.UnitConstantTypeTest.unapply(v.asInstanceOf[q.reflect.Constant]).map(r => List(r.asInstanceOf[Object])))
      case "NullConstantTypeTest" => Some(v => q.reflect.NullConstantTypeTest.unapply(v.asInstanceOf[q.reflect.Constant]).map(r => List(r.asInstanceOf[Object])))
      case "ClassOfConstantTypeTest" => Some(v => q.reflect.ClassOfConstantTypeTest.unapply(v.asInstanceOf[q.reflect.Constant]).map(r => List(r.asInstanceOf[Object])))
      case "ImplicitSearchSuccessTypeTest" => Some(v => q.reflect.ImplicitSearchSuccessTypeTest.unapply(v.asInstanceOf[q.reflect.ImplicitSearchResult]).map(r => List(r.asInstanceOf[Object])))
      case "ImplicitSearchFailureTypeTest" => Some(v => q.reflect.ImplicitSearchFailureTypeTest.unapply(v.asInstanceOf[q.reflect.ImplicitSearchResult]).map(r => List(r.asInstanceOf[Object])))
      case "DivergingImplicitTypeTest" => Some(v => q.reflect.DivergingImplicitTypeTest.unapply(v.asInstanceOf[q.reflect.ImplicitSearchResult]).map(r => List(r.asInstanceOf[Object])))
      case "NoMatchingImplicitsTypeTest" => Some(v => q.reflect.NoMatchingImplicitsTypeTest.unapply(v.asInstanceOf[q.reflect.ImplicitSearchResult]).map(r => List(r.asInstanceOf[Object])))
      case "AmbiguousImplicitsTypeTest" => Some(v => q.reflect.AmbiguousImplicitsTypeTest.unapply(v.asInstanceOf[q.reflect.ImplicitSearchResult]).map(r => List(r.asInstanceOf[Object])))
      case _ => None

  private def typeTestClass(name: String): Option[Class[?]] = name match
    case "ConstantTypeTypeTest" => Some(classOf[dotty.tools.dotc.core.Types.ConstantType])
    case "NamedTypeTypeTest" => Some(classOf[dotty.tools.dotc.core.Types.NamedType])
    case "TypeBoundsTypeTest" => Some(classOf[dotty.tools.dotc.core.Types.TypeBounds])
    case "AppliedTypeTypeTest" => Some(classOf[dotty.tools.dotc.core.Types.AppliedType])
    case "AndTypeTypeTest" => Some(classOf[dotty.tools.dotc.core.Types.AndType])
    case "OrTypeTypeTest" => Some(classOf[dotty.tools.dotc.core.Types.OrType])
    case "ThisTypeTypeTest" => Some(classOf[dotty.tools.dotc.core.Types.ThisType])
    case "TermRefTypeTest" => Some(classOf[dotty.tools.dotc.core.Types.TermRef])
    case "TypeRefTypeTest" => Some(classOf[dotty.tools.dotc.core.Types.TypeRef])
    case "MethodTypeTypeTest" => Some(classOf[dotty.tools.dotc.core.Types.MethodType])
    case "PolyTypeTypeTest" => Some(classOf[dotty.tools.dotc.core.Types.PolyType])
    case "TypeLambdaTypeTest" => Some(classOf[dotty.tools.dotc.core.Types.HKTypeLambda])
    // `quotes.reflect.Repeated` (a repeated/varargs argument's own tree
    // shape, e.g. `case Repeated(elems, _) =>` when a macro inspects a
    // `Term` directly rather than going through `Varargs`/`Exprs` on an
    // `Expr`) -- `Repeated` is a type alias for `tpd.SeqLiteral` in the
    // real `QuotesImpl`.
    case "RepeatedTypeTest" => Some(classOf[SeqLiteral])
    case "TypedTypeTest" => Some(classOf[Typed])
    case "BlockTypeTest" => Some(classOf[Block])
    case "InlinedTypeTest" => Some(classOf[Inlined])
    case "ApplyTypeTest" => Some(classOf[Apply])
    case "TypeApplyTypeTest" => Some(classOf[TypeApply])
    case "SelectTypeTest" => Some(classOf[Select])
    case "IdentTypeTest" => Some(classOf[Ident])
    case "LiteralTypeTest" => Some(classOf[Literal])
    case "ThisTypeTest" => Some(classOf[This])
    case "NewTypeTest" => Some(classOf[New])
    case "NamedArgTypeTest" => Some(classOf[NamedArg])
    case "SuperTypeTest" => Some(classOf[Super])
    case "AssignTypeTest" => Some(classOf[Assign])
    case "IfTypeTest" => Some(classOf[If])
    case "MatchTypeTest" => Some(classOf[Match])
    case "ReturnTypeTest" => Some(classOf[dotty.tools.dotc.ast.tpd.Return])
    case "TryTypeTest" => Some(classOf[dotty.tools.dotc.ast.tpd.Try])
    case "WhileTypeTest" => Some(classOf[dotty.tools.dotc.ast.tpd.WhileDo])
    case "CaseDefTypeTest" => Some(classOf[CaseDef])
    case "BindTypeTest" => Some(classOf[Bind])
    case "DefDefTypeTest" => Some(classOf[DefDef])
    case "ValDefTypeTest" => Some(classOf[ValDef])
    case "AnnotatedTypeTypeTest" => Some(classOf[dotty.tools.dotc.core.Types.AnnotatedType])
    case _ => None

  /** Real JVM "zero value" for a var's own static type, for `var x: T = _`/
   *  `compiletime.uninitialized` -- there's no real initializer tree to
   *  interpret, so this has to be synthesized instead. `null` is only
   *  correct for reference types; every primitive value type has its own
   *  scalar default (`0`/`0L`/`false`/...), which a blanket `null` silently
   *  violates the moment a primitive-typed var (not just a reference-typed
   *  one, e.g. `Array[T] = _`) uses `compiletime.uninitialized` -- its main
   *  use case, since it replaces `_` specifically to also cover value types
   *  `_` alone couldn't (a bare `_` initializer is invalid for a value
   *  type). Mirrors `matchesRuntimeType`'s own `cls ==` dispatch above.
   */
  private def defaultValueOf(tpe: Type)(using Context): Object =
    val cls = tpe.classSymbol
    if cls == defn.IntClass then Int.box(0)
    else if cls == defn.LongClass then java.lang.Long.valueOf(0L)
    else if cls == defn.BooleanClass then java.lang.Boolean.valueOf(false)
    else if cls == defn.DoubleClass then java.lang.Double.valueOf(0.0)
    else if cls == defn.FloatClass then java.lang.Float.valueOf(0.0f)
    else if cls == defn.CharClass then Character.valueOf(0.toChar)
    else if cls == defn.ByteClass then java.lang.Byte.valueOf(0.toByte)
    else if cls == defn.ShortClass then java.lang.Short.valueOf(0.toShort)
    else if cls == defn.UnitClass then interpretUnit()
    else null

  /** Real-host-object reflective field access (`Class#getDeclaredField` and
   *  friends, walking up through real superclasses, e.g. for `ArrayBuffer`'s
   *  own `size0`/`mutationCount`) is unsupported on this toolchain: Scala
   *  Native has no general reflection API, and even the *type*
   *  `java.lang.reflect.Field` doesn't link without a real JVM behind it --
   *  same posture as `-Yreporter`'s `getConstructor` (see Driver.scala).
   *  Unlike GraalVM native-image (which at least has a per-build
   *  registration escape hatch, worked around here historically by catching
   *  its `MissingReflectionRegistrationError` by class name), there is no
   *  registration mechanism to catch a failure from at all -- the call
   *  simply can't be made. Both callers already document their own graceful
   *  fallback ("no worse than before this existed") for when the field
   *  can't be found this way, so this always taking that path is safe, just
   *  strictly more conservative than the GraalVM build (which could
   *  actually find registered fields at runtime).
   */
  private def reflectiveFieldRead(receiver: Object, fn: Symbol)(using Context): Option[Object] = None

  /** Write-side counterpart of `reflectiveFieldRead` (see its own doc) --
   *  always fails on this toolchain, for the same reason.
   */
  private def reflectiveFieldWrite(receiver: Object, fn: Symbol, value: Object)(using Context): Boolean = false

  /** Whether `v` is one of our own interpreted plain-function values (a real
   *  host `scala.FunctionN` -- a Scala/Java lambda, or any other genuine
   *  `FunctionN` implementor), as opposed to a wrapped `InterpretedInstance`
   *  or some other real object. Used by `matchesRuntimeType`'s own fallback,
   *  see its doc for why.
   */
  private def isBareFunctionValue(v: Object): Boolean = v match
    // A real `Seq`/`Set`/`Map` IS a `Function1`, but a collection, not a bare closure.
    case _: scala.collection.Iterable[?] => false
    case _: Function0[?] | _: Function1[?, ?] | _: Function2[?, ?, ?] => true
    case _ => false

  /** Type variables known only through a local `given Type[f]`, as `(f, type)`, for the ones
   *  `tree` mentions: ducktape's `case WrapperType(w: WrapperType[f], '[u]) => given Type[f] =
   *  w.wrapper; Type.of[f[u]]` (`env` binds the given, not `f`). The real staging heals `f`
   *  with that given. */
  protected[dotc] def givenTypeBindings(tree: Tree)(using env: Env): List[(Symbol, Type)] =
    val mentioned = mutable.Set.empty[Symbol]
    tree.foreachSubTree(t => if t.tpe != null then t.tpe.foreachPart {
      case tr: TypeRef if tr.symbol.isType && !tr.symbol.isClass && !env.contains(tr.symbol) => mentioned += tr.symbol
      case _ => ()
    })
    evidenceTypeBindings(mentioned)

  /** The type variables among `mentioned` that `env` does not bind but a `Type[f]` evidence in
   *  scope does: a local `given Type[f]` (above), or the context bound of the enclosing class's
   *  own type parameter, a field of `this` (ducktape's `PossiblyFallible[F[+x]: Type]`, whose
   *  quote patterns mention `F`). */
  private def evidenceTypeBindings(mentioned: collection.Set[Symbol])(using env: Env): List[(Symbol, Type)] =
    val open = mentioned
    if open.isEmpty then Nil
    else
      def typeOf(v: Object): Option[Type] = (v match { case l: LocalLazyVal => l.force(); case o => o }) match
        case ti: scala.quoted.runtime.impl.TypeImpl => Some(ti.typeTree.tpe)
        // a `Type[F]` argument the call binding passed on as the bare type
        case t: Type => Some(t)
        case _ => None
      def evidenceFor(info: Type): Option[Symbol] = info.widenExpr.dealias match
        case AppliedType(tycon, (tr: TypeRef) :: Nil) if tycon.typeSymbol == defn.QuotedTypeClass && open.contains(tr.symbol) => Some(tr.symbol)
        case _ => None
      val fromGivens = env.iterator.flatMap {
        // a context bound's `evidence$N` is `implicit`, a `given Type[f]` local `given`
        case (sym, v) if sym.isTerm && sym.isOneOf(GivenOrImplicit) => evidenceFor(sym.info).flatMap(f => typeOf(v).map(f -> _))
        case _ => None
      }.toList
      val fromFields = open.toList.flatMap { f =>
        val cls = f.owner
        if !cls.isClass || fromGivens.exists(_._1 == f) then Nil
        else env.get(cls) match
          case Some(inst: InterpretedInstance) =>
            cls.asClass.paramAccessors.iterator
              .filter(a => a.isTerm && evidenceFor(a.info).contains(f))
              .flatMap(a => inst.fields.get(a.name.toString).flatMap(typeOf))
              .take(1).map(f -> _).toList
          case _ => Nil
      }
      fromGivens ++ fromFields

  /** A real object of the standard library or the JDK (`None`, a host collection, a box,
   *  a `String`), never one of the interpreter's own wrappers. */
  private def isStdlibHostValue(v: Object): Boolean =
    !v.isInstanceOf[InterpretedInstance] && {
      val n = v.getClass.getName
      n.startsWith("scala.") || n.startsWith("java.")
    }

  /** For a real host object `v` (not one of our own interpreted wrappers) and
   *  a concrete class `cls` of the standard library: whether `v`'s class is
   *  `cls` or a subclass, by walking the superclass chain by name. `None` when
   *  that can't be decided this way (traits, unknown classes, no reflection).
   */
  private def hostClassTest(v: Object, cls: Symbol)(using Context): Option[Boolean] =
    if v == null || !cls.exists || !cls.isClass || cls.is(Trait) || cls.is(JavaDefined) then None
    else if v.isInstanceOf[InterpretedInstance] || v.isInstanceOf[ModuleValue] then None
    else
      val target = flatClassName(cls)
      if !(target.startsWith("scala.") || target.startsWith("java.")) || target == "java.lang.Object" || target == "scala.Any" then None
      else
        try
          var c: Class[?] = v.getClass
          var found = false
          while c != null && !found do
            if c.getName == target then found = true
            else c = c.getSuperclass
          Some(found)
        catch case _: Throwable => None

  /** Stdlib/JDK traits a host value can be tested against with the interpreter's own
   *  `isInstanceOf` (no reflection on interfaces needed, so it holds natively too).
   */
  private val hostTraitTests: Map[String, Object => Boolean] = Map(
    "scala.collection.IterableOnce" -> (_.isInstanceOf[scala.collection.IterableOnce[?]]),
    "scala.collection.Iterator" -> (_.isInstanceOf[scala.collection.Iterator[?]]),
    "scala.collection.Iterable" -> (_.isInstanceOf[scala.collection.Iterable[?]]),
    "scala.collection.Seq" -> (_.isInstanceOf[scala.collection.Seq[?]]),
    "scala.collection.IndexedSeq" -> (_.isInstanceOf[scala.collection.IndexedSeq[?]]),
    "scala.collection.LinearSeq" -> (_.isInstanceOf[scala.collection.LinearSeq[?]]),
    "scala.collection.Map" -> (_.isInstanceOf[scala.collection.Map[?, ?]]),
    "scala.collection.Set" -> (_.isInstanceOf[scala.collection.Set[?]]),
    "scala.collection.SortedMap" -> (_.isInstanceOf[scala.collection.SortedMap[?, ?]]),
    "scala.collection.SortedSet" -> (_.isInstanceOf[scala.collection.SortedSet[?]]),
    "scala.collection.immutable.Iterable" -> (_.isInstanceOf[scala.collection.immutable.Iterable[?]]),
    "scala.collection.immutable.Seq" -> (_.isInstanceOf[scala.collection.immutable.Seq[?]]),
    "scala.collection.immutable.IndexedSeq" -> (_.isInstanceOf[scala.collection.immutable.IndexedSeq[?]]),
    "scala.collection.immutable.LinearSeq" -> (_.isInstanceOf[scala.collection.immutable.LinearSeq[?]]),
    "scala.collection.immutable.Map" -> (_.isInstanceOf[scala.collection.immutable.Map[?, ?]]),
    "scala.collection.immutable.Set" -> (_.isInstanceOf[scala.collection.immutable.Set[?]]),
    "scala.collection.mutable.Iterable" -> (_.isInstanceOf[scala.collection.mutable.Iterable[?]]),
    "scala.collection.mutable.Seq" -> (_.isInstanceOf[scala.collection.mutable.Seq[?]]),
    "scala.collection.mutable.IndexedSeq" -> (_.isInstanceOf[scala.collection.mutable.IndexedSeq[?]]),
    "scala.collection.mutable.Buffer" -> (_.isInstanceOf[scala.collection.mutable.Buffer[?]]),
    "scala.collection.mutable.Map" -> (_.isInstanceOf[scala.collection.mutable.Map[?, ?]]),
    "scala.collection.mutable.Set" -> (_.isInstanceOf[scala.collection.mutable.Set[?]]),
    "java.lang.CharSequence" -> (_.isInstanceOf[CharSequence]),
    "java.lang.Iterable" -> (_.isInstanceOf[java.lang.Iterable[?]]),
    "java.util.Collection" -> (_.isInstanceOf[java.util.Collection[?]]),
    "java.util.List" -> (_.isInstanceOf[java.util.List[?]]),
    "java.util.Map" -> (_.isInstanceOf[java.util.Map[?, ?]]),
  )

  /** `v` against `Array[T]` (`case xs: Array[AnyRef] =>`, `isInstanceOf[Array[Int]]`):
   *  a real host array, which is a JVM array here but a
   *  `scala.scalanative.runtime.XyzArray` when the interpreter itself runs as a
   *  native binary (never a `scala.Array` by name, so `hostClassTest`'s
   *  superclass walk always said no -- e.g. `ArrayOps#iterator`'s own
   *  `case xs: Array[AnyRef] => ...` threw a `MatchError` on a `String[]`).
   *  Decided by element kind: a primitive element type needs that primitive
   *  array, any reference element type needs an object array, anything else
   *  (`Any`, an abstract type) any array.
   */
  private def hostArrayTest(v: Object, tpe: Type)(using Context): Boolean =
    val cn = v.getClass.getName
    val vKind: Option[Char] =
      if v.getClass.isArray then
        if cn.length == 2 then Some(cn.charAt(1)) else Some('L') // "[I", "[Ljava.lang.String;"
      else if cn.startsWith("scala.scalanative.runtime.") && cn.endsWith("Array") then
        cn.stripPrefix("scala.scalanative.runtime.").stripSuffix("Array") match
          case "Boolean" => Some('Z')
          case "Char" => Some('C')
          case "Byte" => Some('B')
          case "Short" => Some('S')
          case "Int" => Some('I')
          case "Long" => Some('J')
          case "Float" => Some('F')
          case "Double" => Some('D')
          case "Object" => Some('L')
          case _ => None
      else None
    vKind match
      case None => false // not an array at all
      case Some(k) =>
        val elemCls = tpe.dealias.argInfos.headOption.map(_.classSymbol).getOrElse(NoSymbol)
        val elemKind: Option[Char] =
          if elemCls == defn.BooleanClass then Some('Z')
          else if elemCls == defn.CharClass then Some('C')
          else if elemCls == defn.ByteClass then Some('B')
          else if elemCls == defn.ShortClass then Some('S')
          else if elemCls == defn.IntClass then Some('I')
          else if elemCls == defn.LongClass then Some('J')
          else if elemCls == defn.FloatClass then Some('F')
          else if elemCls == defn.DoubleClass then Some('D')
          else if elemCls == defn.AnyClass || !elemCls.exists then None // any array
          else Some('L')
        elemKind.forall(_ == k)

  private def matchesRuntimeType(v: Object, tpe: Type): Boolean = tpe.dealias match
    // `case cfg: (Static[F] | Dynamic) =>` (ducktape's `PlanConfigurer`): each side on its own.
    // `classSymbol` of the union is the sides' common parent class, which every case matches.
    case OrType(l, r) => matchesRuntimeType(v, l) || matchesRuntimeType(v, r)
    case AndType(l, r) => matchesRuntimeType(v, l) && matchesRuntimeType(v, r)
    case _ => matchesRuntimeType0(v, tpe)

  private def matchesRuntimeType0(v: Object, tpe: Type): Boolean =
    val cls = tpe.classSymbol
    // `null` is an instance of nothing (`x.isInstanceOf[T]`, `case _: T`).
    if v == null then false else
    if cls == defn.IntClass then v.isInstanceOf[Integer]
    else if cls == defn.LongClass then v.isInstanceOf[java.lang.Long]
    else if cls == defn.BooleanClass then v.isInstanceOf[java.lang.Boolean]
    else if cls == defn.StringClass then v.isInstanceOf[String]
    else if cls == defn.ArrayClass then hostArrayTest(v, tpe)
    else
      // For anything else, check real ancestry whenever `v`'s own concrete
      // class is one we can actually name (an `InterpretedInstance`/etc,
      // via the same lookup virtual dispatch already uses) -- otherwise
      // fall back to the old lenient "true" (a wrong positive there only
      // widens matching, doesn't crash). Skipping this for a nameable class
      // is NOT safe: e.g. cats-parse's own `Parser0#unmap0`, matching
      // `case p1: Parser[Any] => unmap(p1)`, wrongly took a `Not` value
      // down that branch under the old always-true fallback -- `Not`
      // extends `Parser0`, not the stricter `Parser`, and `unmap` (unlike
      // `unmap0`) has no case for `Not` at all, so this surfaced as a
      // spurious `MatchError` several calls downstream, reached through
      // http4s's `uri"..."` literal macro (which validates the literal via
      // cats-parse's real parser-simplification machinery at macro-
      // expansion time).
      val actual = receiverConcreteClass(v)
      val result =
        if actual.exists && cls.exists && cls.isClass then
          actual == cls || (actual.isClass && actual.asClass.baseClasses.contains(cls))
        // A bare closure (one of our own interpreted `FunctionN` values,
        // never itself constructed via `interpretNew` -- any REAL wrapped
        // instance of a richer type would already have `actual.exists` and
        // take the branch above) can never ALSO be an instance of some
        // other, non-function class -- but hits this same lenient fallback
        // otherwise, since `receiverConcreteClass` doesn't recognize a raw
        // closure either. That wrongly matters for the common real Scala
        // idiom `f match { case wrapped: SomeWrapper[..] => ...; case _ =>
        // Wrap(f) }` (an unchecked cast testing "is this plain function
        // value ALREADY the wrapped type"): e.g. cats' own
        // `AndThen.apply`/`#andThen`, `case ref: AndThen[A, B] @unchecked
        // => ref` -- under the old blanket fallback this always matched a
        // plain closure too, skipping the real `Single(f, 0)` wrapping a
        // fresh `AndThen` needs. The unwrapped closure then got stored
        // directly where a real `Single`/`Concat` was expected (e.g.
        // `Concat`'s own `left`/`right` fields), and `AndThen#runLoop`'s
        // later exhaustive match over those two cases threw a spurious
        // `MatchError` -- reached, several calls further, through http4s's
        // `uri"..."` literal macro.
        else if !defn.isFunctionClass(cls) && isBareFunctionValue(v) then false
        // `v` itself a genuine dotc-internal `Type`/`Tree` (never one of our
        // own `InterpretedInstance`/`ModuleValue`/collection representations,
        // or `receiverConcreteClass` above would already have recognized
        // it) flowing through INTERPRETED macro code that inspects
        // `quotes.reflect` values with a plain type-ascription pattern
        // (`case tref: TypeRef => ...`, NOT a named-symbol `X.unapply(v)`
        // extractor call -- that shape already goes through the correct,
        // real-`isInstance`-based `typeTestClass` dispatch elsewhere in
        // this file). This hits the SAME lenient fallback as any other
        // unrecognized real host object, but here it matters: e.g. upickle's
        // own `getSingletonImpl` (used by its `derives ReadWriter` on any
        // `enum`), `TypeRepr.of[T] match { case tref: TypeRef => ...;
        // case v => '{valueOf[T]} }` -- for an enum CASE's own singleton
        // type, the real scrutinee is a `TermRef`, which should fail the
        // `TypeRef` test and fall to the second, correct branch. Under the
        // old blanket-true fallback it always matched the FIRST branch
        // instead, building `Checker.Val` from the wrong companion-module
        // reference -- silently wrong for every case except whichever one
        // this coincidentally still lined up for, surfacing as a spurious
        // `MatchError` several calls downstream inside upickle's own
        // `TaggedWriter.write0`. Reuses the same real-class lookup table
        // (`typeTestClass`) already trusted for the extractor-call shape,
        // just keyed by the plain class name instead of its `XyzTypeTest`
        // given-instance name; falls through to the old lenient default for
        // any dotc-internal shape not in that table.
        else if (v.isInstanceOf[dotty.tools.dotc.core.Types.Type] || v.isInstanceOf[dotty.tools.dotc.ast.Trees.Tree[?]])
          && typeTestClass(cls.name.toString + "TypeTest").isDefined then
          typeTestClass(cls.name.toString + "TypeTest").get.isInstance(v)
        // A real stdlib/JDK host object tested against a concrete (non-trait)
        // class: its own superclass chain decides, by name. The blanket `true`
        // below made `Iterator#ConcatIterator.merge`'s `current.isInstanceOf[
        // ConcatIterator]` hold for every host iterator, recursing forever.
        else if hostClassTest(v, cls).isDefined then hostClassTest(v, cls).get
        // A REAL host exception (raised by an intrinsic/the JVM) can never be an
        // instance of a class DEFINED by the macro's own library: `catch case
        // e: MioTimeoutException` must not swallow, say, a `ClassCastException`
        // (hearth would then report any failure as "Macro timed out").
        else if v.isInstanceOf[Throwable] && !v.isInstanceOf[InterpretedInstance] && cls.exists && cls.isClass && !cls.is(Trait) && !flatClassName(cls).startsWith("java.") && !flatClassName(cls).startsWith("scala.") then false
        // Likewise a real stdlib/JDK host value (`None`, a host collection, a box) is never an
        // instance of a class or trait the macro's library defines: ducktape's
        // `FallibilityRefiner.run(plan) match { case p: Plan[..] => ..; case None => .. }`
        // took the `Plan` branch with `None`.
        else if isStdlibHostValue(v) && cls.exists && cls.isClass && !flatClassName(cls).startsWith("java.") && !flatClassName(cls).startsWith("scala.") then false
        // A host value against a stdlib collection trait: `IterableOnceOps#foldLeft`'s
        // `case seq: IndexedSeq[A] => foldl(seq, ..)` on a host `Iterator` (pprint's TPrint)
        // then called `length` on it.
        else if isStdlibHostValue(v) && hostTraitTests.contains(flatClassName(cls)) then hostTraitTests(flatClassName(cls))(v)
        else true
      if debugEnabled then
        Console.err.println(s"[matchesRuntimeType] v.getClass=${if v == null then "null" else v.getClass} tpe=${tpe.show} cls=$cls cls.exists=${cls.exists} cls.isClass=${cls.isClass} actual=$actual actual.exists=${actual.exists} baseClasses=${if actual.exists && actual.isClass then actual.asClass.baseClasses else Nil} result=$result")
      result

  /** `a == b` where `a` is an interpreted instance of a class declaring its OWN
   *  `equals` (a plain class like chimney's `Path`, with `override def equals`):
   *  `InterpretedInstance#equals` can't run interpreted code, so dispatch to it here.
   *  Anything else falls back to host `==`.
   */
  private def interpretedEquals(a: Object, b: Object)(using Env): Boolean = a match
    case inst: InterpretedInstance if !inst.cls.is(Case) && inst.cls.isClass =>
      val eqSym = inst.cls.asClass.baseClasses.iterator
        .takeWhile(c => c != defn.ObjectClass && c != defn.AnyClass)
        .flatMap(_.info.decls.lookupAll(nme.equals_).filter(sym => sym.is(Method) && !sym.is(Deferred) && !sym.is(Synthetic)))
        .nextOption()
      eqSym.map(resolveExternalDefTree) match
        case Some(ddef: DefDef) if !ddef.rhs.isEmpty => asBoolean(callUserDefDef(Some(a), ddef, List(b)))
        case _ => a == b
    case _ => a == b

  private def interpretLiteral(value: Any): Object =
    value.asInstanceOf[Object]

  private def interpretVarargs(args: List[Object]): Object =
    args.toSeq

  private def interpretUnit(): Object = ().asInstanceOf[Object]

  // ---------------------------------------------------------------------
  // Replacement for the reflective bottom-out. No java.lang.reflect anywhere
  // below: everything is either a direct static Scala call (for the
  // `scala.quoted`/compiler-internal API, since it's already linked into
  // this very binary) or a recursive interpretation of the callee's own
  // retained tree.
  // ---------------------------------------------------------------------

  /** Some formal parameter slots (erased evidence, given markers the typer
   *  already resolved away) show up in the actual argument trees as literal
   *  `EmptyTree`, not merely absent. Interpreting `EmptyTree` always fails, so
   *  it must be paired against its formal parameter and dropped -- not just
   *  filtered independently, since intrinsics that pattern-match args by
   *  position (`args.head`, `args(1)`, ...) need the survivors to stay in
   *  their original relative order, which a plain `filterNot` also preserves.
   */
  private def bindNonErased(params: List[Symbol], rawArgs: List[Tree])(using Env): List[(Symbol, Object)] =
    if params.size == rawArgs.size then
      params.zip(rawArgs).collect { case (p, t) if !t.isEmpty => (p, interpretTree(t)) }
    else
      // Shouldn't normally happen (dotc emits one arg slot per formal param),
      // but fall back to positional truncation rather than crash outright.
      params.zip(rawArgs.filterNot(_.isEmpty)).map((p, t) => (p, interpretTree(t)))

  /** `fn`'s formal parameter types, flattened across every curried
   *  parameter list in declaration order -- matches `rawArgs.flatten`'s own
   *  order (see the `Call` extractor), so zipping the two together lines
   *  each argument up with the formal parameter it's actually filling in,
   *  regardless of which curried group either came from.
   */
  private def flattenParamInfos(tp: Type)(using Context): List[Type] = tp.stripPoly match
    case tp: MethodType => tp.paramInfos ::: flattenParamInfos(tp.resType)
    case _ => Nil

  /** Interprets `rawArgs`, deferring any that fill a by-name (`=> B`)
   *  formal parameter of `fn` -- see `ByNameArg`. `fn` is optional (e.g.
   *  primitive ops have no by-name params to worry about); when its
   *  parameter shape can't be lined up with `rawArgs` 1:1 (varargs, a
   *  symbol that isn't a real method, etc), every argument is interpreted
   *  eagerly, same as before this distinction existed -- correct for
   *  everything but the (rare) by-name case that eager evaluation gets
   *  wrong, so it's the safe fallback.
   */
  private def evalNonErased(rawArgs: List[Tree], fn: Symbol = NoSymbol)(using Env): List[Object] =
    val args = rawArgs.filterNot(_.isEmpty)
    val paramInfos = if fn.exists then flattenParamInfos(fn.info) else Nil
    if paramInfos.size == args.size then
      // In argument order, as `lazyZip(...).map` did, without its wrappers.
      val buf = mutable.ListBuffer.empty[Object]
      var as = args
      var ps = paramInfos
      while as.nonEmpty do
        val arg = as.head
        buf += (ps.head.dealias match
          case _: ExprType => ByNameArg(() => interpretTree(arg))
          case _ => interpretTree(arg))
        as = as.tail
        ps = ps.tail
      buf.toList
    else args.map(interpretTree)

  private def interpretStaticCall(moduleClass: Symbol, fn: Symbol, rawArgs: List[Tree], typeArgs: List[Type] = Nil)(using Env): Object =
    lazy val args = evalNonErased(rawArgs, fn)
    var intrinsic = programRuntimeCall(fn, args)
    if intrinsic.isEmpty then intrinsic = hostLibraryOverride(fn, args)
    if intrinsic.isEmpty then intrinsic = interpretCollectionFactory(moduleClass, fn, args)
    if intrinsic.isEmpty then intrinsic = interpretBoxingIntrinsic(fn, args)
    if intrinsic.isEmpty then intrinsic = interpretJavaReflectionIntrinsic(fn, args)
    if intrinsic.isEmpty then intrinsic = hostResourceStatic(fn, args)
    if intrinsic.isEmpty then intrinsic = interpretQuotesApi(None, fn, args)
    if intrinsic.isEmpty then intrinsic = interpretHearthServiceLoader(fn, args)
    if intrinsic.isEmpty then intrinsic = wellKnownSingleton(fn)
    if intrinsic.isDefined then intrinsic.get else {
      resolveExternalDefTree(fn) match
        // `moduleClass` (not `None`) as the receiver: a top-level object's
        // own method can still reference `this` internally (e.g. to call a
        // sibling method or read a field), even though nothing *external*
        // needed an instance to reach it (that's what "static" means here).
        case ddef: DefDef if !ddef.rhs.isEmpty => callUserDefDef(Some(ModuleValue(moduleClass)), ddef, args, typeArgs)
        case _ => notInterpretable(fn)
    }

  /** Library methods whose bodies need what scalino-dotc's own runtime lacks, answered on the host
   *  with the same result.
   *
   *  - utest's `StringUtilHelpers.stripScalaCorePrefixes` (its `assert` macro shortens every traced
   *    value's type name with it): its regex starts with a negative lookbehind, `(?<!\.)`, which
   *    Scala Native's RE2-based `java.util.regex` rejects. Same regex without it, and a match that
   *    starts right after a `.` skipped the way the lookbehind skips it.
   */
  private def hostLibraryOverride(fn: Symbol, args: => List[Object]): Option[Object] =
    if fn.name.toString == "stripScalaCorePrefixes" && fullNameOf(fn.owner).stripSuffix("$") == "utest.asserts.StringUtilHelpers" then
      args match
        case (s: String) :: Nil =>
          val m = java.util.regex.Pattern.compile("""(scala|java\.lang)(\.\w+)*\.(\w+)""").matcher(s)
          val sb = new java.lang.StringBuilder
          var pos = 0
          var from = 0
          while from <= s.length && m.find(from) do
            if m.start > 0 && s.charAt(m.start - 1) == '.' then from = m.start + 1
            else
              sb.append(s, pos, m.start).append(m.group(3))
              pos = m.end
              from = m.end
          Some(sb.append(s, pos, s.length).toString)
        case _ => None
    else None

  /** `Vector(...)`/`Set(...)`/`Seq(...)`/etc: `fn.owner` is useless here
   *  (always the abstract `IterableFactory`/`SeqFactory` trait, since the
   *  call site's static type is that trait, not the concrete companion) --
   *  unlike everywhere else in this file, the concrete object is only
   *  available as `moduleClass` (the actual qualifier's module, threaded in
   *  from `interpretTree0`'s Call dispatch but otherwise unused here).
   */
  /** `moduleClass.name` alone (a bare simple name like "Map"/"List") is
   *  ambiguous with any unrelated user/library case class sharing that
   *  name -- e.g. cats-parse's own `Parser.Impl.Map[A, B]` (a parser
   *  combinator wrapper, `(parser, fn)`, nothing to do with
   *  `scala.collection.Map`), reached through http4s's `uri"..."` literal
   *  macro. Confirms the module is a genuine stdlib collection companion by
   *  real ancestry (the marker trait each real companion actually extends)
   *  before `interpretCollectionFactory`'s name-based dispatch below ever
   *  runs -- a name collision otherwise gets treated as a real
   *  `Map`/`List`/etc constructor call, corrupting its (unrelated) actual
   *  arguments.
   */
  private def isStdlibCollectionCompanion(moduleClass: Symbol)(using Context): Boolean =
    // Ancestry, not name: `List`/`Vector`/`Seq`/`IndexedSeq`/`Set` companions
    // all derive from `IterableFactory` (`Set`'s directly; the others via
    // the narrower `SeqFactory`, itself an `IterableFactory` -- there's no
    // separate `SetFactory` trait), `Map`'s from `MapFactory`. Checking
    // ancestry alone (no name pre-filter) ALSO covers the abstract factory
    // trait itself as `moduleClass` (not a concrete companion) -- e.g.
    // `Map#collect`'s real default building its result via the generic
    // `IterableFactory` trait directly, not any concrete companion (see
    // `newBuilder`'s own matching case below) -- a real, exercised case a
    // name-based check alone would otherwise also wrongly reject.
    // `moduleClass` isn't always a real class symbol despite the name --
    // e.g. `IterableFactory.this.from(elems)` (`List#from`'s own generic
    // default, called via the abstract trait `this`) carries a plain
    // aliasing `val List` here (`clsIsClass = false`), not `List`'s actual
    // module class; `derivesFrom` on that alone is meaningless. Resolve to
    // the real underlying class first.
    val cls =
      if moduleClass.isClass then moduleClass
      else if moduleClass.is(Module) then moduleClass.moduleClass
      else moduleClass.info.classSymbol
    cls.exists && (
      cls.derivesFrom(iterableFactoryClass) ||
      cls.derivesFrom(mapFactoryClass) ||
      arrayCompanionClasses.contains(cls)
    )

  // Looked up by name once per Interpreter rather than on every collection call.
  private lazy val iterableFactoryClass: Symbol = requiredClass("scala.collection.IterableFactory")
  private lazy val mapFactoryClass: Symbol = requiredClass("scala.collection.MapFactory")
  private lazy val arrayCompanionClasses: List[Symbol] = List(
    requiredModule("scala.Array").moduleClass,
    requiredModule("scala.collection.immutable.ArraySeq").moduleClass,
    requiredModule("scala.collection.mutable.ArraySeq").moduleClass)

  private def interpretCollectionFactory(moduleClass: Symbol, fn: Symbol, args: => List[Object])(using Env): Option[Object] =
    if !isStdlibCollectionCompanion(moduleClass) then None
    else interpretCollectionFactory0(moduleClass, fn, args)

  private def interpretCollectionFactory0(moduleClass: Symbol, fn: Symbol, args: => List[Object])(using Env): Option[Object] =
    // `Array.apply[T](xs: T*)(ct: ClassTag[T])` has a SECOND, implicit
    // param list -- unlike `List`/`Vector`/`Seq`/`Set`/`Map#apply`, none of
    // which take a `ClassTag` -- so its own `args` here is `[elemsSeq,
    // classTagInstance]`, not just `[elemsSeq]`. The single-element-only
    // match below used to miss this, falling through to `case other =>
    // other` and returning the whole 2-element `args` list itself as
    // `elems` -- silently building a bogus 2-element array out of the
    // varargs Seq and the ClassTag instance instead of unwrapping the real
    // (often much longer) varargs Seq as the leading element. Matched by
    // jsoniter-scala-core's own `JsonWriter.escapedChars: Array[Byte]`, a
    // 128-element `Array(...)` literal that came back as a bogus 2-element
    // array, crashing an in-bounds `escapedChars(ch.toInt)` lookup with a
    // real `ArrayIndexOutOfBoundsException` at runtime.
    def elems: scala.collection.Seq[Object] = args match
      case (s: scala.collection.Seq[Object] @unchecked) :: Nil => s
      case (s: scala.collection.Seq[Object] @unchecked) :: _ => s
      // `Array.apply(x: Int, xs: Int*)` (the primitive overloads): the first element apart
      case first :: (rest: scala.collection.Seq[Object] @unchecked) :: _
          if fn.info.firstParamTypes.lengthCompare(2) == 0 && fn.info.firstParamTypes(1).isRepeatedParam =>
        first +: rest
      case other => other
    def buildFrom(name: String, source: scala.collection.Seq[Object]): Option[Object] =
      name.stripSuffix("$") match
        case "List" => Some(source.toList)
        case "Vector" => Some(source.toVector)
        case "Seq" | "IndexedSeq" => Some(source.toSeq)
        case "Set" if fullNameOf(moduleClass).startsWith("scala.collection.mutable.") => Some(mutable.Set.from(source))
        case "Set" => Some(source.toSet)
        case "Map" if fullNameOf(moduleClass).startsWith("scala.collection.mutable.") => Some(mutable.Map.from(source.map(_.asInstanceOf[(Object, Object)])))
        case "Map" => Some(source.map(_.asInstanceOf[(Object, Object)]).toMap)
        case "ListMap" => Some(scala.collection.immutable.ListMap.from(source.map(asObjectPair)))
        case "VectorMap" => Some(scala.collection.immutable.VectorMap.from(source.map(asObjectPair)))
        case "Array" => Some(source.toArray)
        case "ArraySeq" =>
          if fullNameOf(moduleClass).startsWith("scala.collection.mutable.") then Some(scala.collection.mutable.ArraySeq.make(source.toArray))
          else Some(scala.collection.immutable.ArraySeq.unsafeWrapArray(source.toArray))
        case _ => None
    // `moduleClass.name` alone can't tell `scala.collection.mutable.Map`/
    // `Set` apart from their `immutable` namesakes (same simple name) --
    // `showFullName` IS reliable for a non-root path like this (see
    // `newStdlibCollection`'s own note on why it ISN'T for root types).
    // Matters beyond fidelity: returning an immutable `Map.empty` for
    // `mutable.Map.empty` (e.g. `groupBy`'s own real accumulator) hands
    // back something that crashes the moment real code calls a mutation
    // method (`addOne`/`+=`) on it, since it isn't actually `Growable`.
    val isMutableModule = fullNameOf(moduleClass).startsWith("scala.collection.mutable.")
    (moduleClass.name.toString.stripSuffix("$"), fn.name.toString) match
      case ("List", "apply") => Some(elems.toList)
      case ("List", "empty") => Some(Nil)
      case ("Vector", "apply") => Some(elems.toVector)
      case ("Vector", "empty") => Some(Vector.empty[Object])
      case ("Seq" | "IndexedSeq", "apply") => Some(elems.toSeq)
      case ("Seq" | "IndexedSeq", "empty") => Some(Seq.empty[Object])
      case ("Set", "empty") if isMutableModule => Some(mutable.Set.empty[Object])
      case ("Set", "apply") if isMutableModule => Some(mutable.Set.from(elems))
      case ("Set", "apply") => Some(elems.toSet)
      case ("Set", "empty") => Some(Set.empty[Object])
      case ("Map", "empty") if isMutableModule => Some(mutable.Map.empty[Object, Object])
      case ("Map", "apply") if isMutableModule => Some(mutable.Map.from(elems.map(asObjectPair)))
      case ("Map", "apply") => Some(elems.map(asObjectPair).toMap)
      case ("Map", "empty") => Some(Map.empty[Object, Object])
      case ("ListMap", "apply") => Some(scala.collection.immutable.ListMap.from(elems.map(asObjectPair)))
      case ("ListMap", "empty") => Some(scala.collection.immutable.ListMap.empty[Object, Object])
      // A host `VectorMap` too (ducktape's `Debug` keeps fields in one): interpreting its own
      // source reached `MapOps#get` on its underlying map, which has no route.
      case ("VectorMap", "apply") => Some(scala.collection.immutable.VectorMap.from(elems.map(asObjectPair)))
      case ("VectorMap", "empty") => Some(scala.collection.immutable.VectorMap.empty[Object, Object])
      // `Array.copyOf`/`Array.copy`, reached via `ArrayOps#toIndexedSeq`: the
      // real bodies go through `ClassTag#newArray`/`getComponentType` and
      // produced an array of `()`.
      case ("Array", "copyAs") =>
        args match
          case (a: Array[Object] @unchecked) :: (len: Integer) :: _ => Some(java.util.Arrays.copyOf(a, len))
          case _ => None
      case ("Array", "copyOf") =>
        args match
          case (a: Array[Object] @unchecked) :: (len: Integer) :: _ => Some(java.util.Arrays.copyOf(a, len))
          case _ => None
      case ("Array", "copy") =>
        args match
          case (src: Object) :: (sp: Integer) :: (dst: Object) :: (dp: Integer) :: (len: Integer) :: Nil =>
            System.arraycopy(src, sp, dst, dp, len); Some(().asInstanceOf[Object])
          case _ => None
      case ("ArraySeq", "apply") => buildFrom("ArraySeq", elems)
      // `ArrayOps#toSeq`/`toIndexedSeq`: wrapping a host array must give a REAL
      // `ArraySeq`, not an interpreted instance (whose `map`/`iterator` then
      // misbehave -- seen as `()` elements flowing into `StringConstant`).
      case ("ArraySeq", "unsafeWrapArray" | "make") =>
        args match
          case (a: Array[Object] @unchecked) :: _ =>
            Some(if isMutableModule then scala.collection.mutable.ArraySeq.make(a) else scala.collection.immutable.ArraySeq.unsafeWrapArray(a))
          case _ => None
      case ("Array", "apply") => Some(elems.toArray)
      case (name, "from") =>
        // `List.from(xs)`/`Vector.from(xs)`/etc: `xs` can be a real host
        // `Seq`/`Option`, a `::`/`Nil` chain built by INTERPRETING real
        // stdlib source (same interop gap as the `"::"` `UnApply` case in
        // `matchPattern`), or a lazy view ALSO built by interpretation
        // (e.g. `View.Collect`/`View.ZipAll`, from `.collect`/`.zipAll` --
        // observed via upickle's own derivation macro and porcupine's
        // `sql"..."` respectively) -- `forceIterable` materializes any of
        // these into a real `Seq` uniformly (this call site exists at all
        // because `IterableFactory#from` calls that reach here have
        // already failed to resolve to their receiver's own concrete
        // override -- see `forceIterable`'s own doc for why draining
        // in-place, rather than fixing that override resolution, is this
        // interpreter's chosen workaround).
        args match
          case v :: Nil => buildFrom(name, forceIterable(v))
          // `Array.from(xs)(using ClassTag)`
          case v :: _ if arrayFactoryNames.contains(name.stripSuffix("$")) => buildFrom(name, forceIterable(v))
          case _ => None
      case _ => None

  /** `Nil`/`None`: in the `scala` package, referenced as plain vals (not
   *  `Module`-flagged symbols, so the generic `fn.symbol.is(Module)` case in
   *  `interpretTree0` doesn't catch them) whose forwarder body lives in
   *  scala-library bytecode with no retained defTree. Common enough as bare
   *  values in ordinary macro code (`Nil.::(x)`, matching on `None`, ...) to
   *  special-case directly as the real host singletons, rather than an inert
   *  `ModuleValue` marker that breaks any real list/option operation on it.
   */
  private def wellKnownSingleton(fn: Symbol): Option[Object] =
    fn.name.toString match
      case "Nil" => Some(Nil)
      case "None" => Some(None)
      // `scala.runtime.Statics.pfMarker`: the sentinel `PartialFunction`'s
      // real `applyOrElse(x, default)` compiles to compares its result
      // against, to tell "fell through to `default`" apart from "matched
      // and genuinely produced this same value" -- a real Java/Scala
      // runtime class with no retained Scala source, but a plain static
      // field on a class already linked into this very compiler binary.
      case "pfMarker" if fn.owner.name.toString.stripSuffix("$") == "Statics" => Some(scala.runtime.Statics.pfMarker)
      // `Predef.$conforms`/`<:<.refl`: an implicit `A <:< A` evidence value,
      // never actually invoked as a function in practice -- a real identity
      // closure stands in fine for the rare case something does call it.
      case "$conforms" => Some((x: Object) => x)
      // `List`/`Vector`/`Map`/`Set`/`Seq`/`Array` as *values* resolve to the
      // `scala` package object's own `val List = ...` re-export aliases
      // (confirmed by the error naming "value List in package scala", not
      // "object List"), not the real module symbol directly -- so they
      // never reach the ordinary module-access path at all, and their own
      // defTree (a package-object val forwarder) isn't retained either.
      // The actual `.apply(...)`/`.newBuilder` calls dispatch on that
      // *method*'s owner (the real object), not this receiver value, so any
      // placeholder is fine here.
      case "List" | "Vector" | "Map" | "Set" | "Seq" | "Array" => Some(ModuleValue(fn))
      case _ => None

  /** `Int.box`/`Int.unbox` and friends: compiler-generated calls with no
   *  retained source at all (they're synthesized, not really library code).
   *  Our values are already boxed `Object`s uniformly, so these are no-ops.
   */
  private def interpretBoxingIntrinsic(fn: Symbol, args: => List[Object]): Option[Object] =
    val ownerName = fn.owner.name.toString.stripSuffix("$")
    val isBoxCompanion = boxCompanionNames.contains(ownerName)
    if isBoxCompanion && (fn.name.toString.startsWith("box") || fn.name.toString.startsWith("unbox")) then args.headOption
    else None

  /** `java.lang.reflect.Array.newInstance(componentType, len)`: real
   *  JDK-native reflection, no Scala source -- and it wouldn't work for real
   *  even if we called it directly, since `componentType` here is our own
   *  `classOf[T]` stand-in (a dotc `Type`, not a loadable `Class`, since `T`
   *  may be a macro-generated type with no bytecode yet). Every actual use
   *  in this interpreter just wants a fresh generic array of the given
   *  length, so build a real `Array[Object]` ourselves instead.
   */
  private def interpretJavaReflectionIntrinsic(fn: Symbol, args: => List[Object])(using Env): Option[Object] =
    if fn.name.toString == "newInstance" && fn.owner.showFullName == "java.lang.reflect.Array" then
      args match
        case _ :: (len: Integer) :: Nil => Some(new Array[Object](len))
        case _ => None
    // `Runtime.getRuntime` (hearth's `JDKVersion` probes `Runtime.version()`
    // reflectively, see `invokeReflectedApi`).
    else if fn.name.toString == "getRuntime" && fn.owner.name.toString.stripSuffix("$") == "Runtime" && fn.owner.is(JavaDefined) && args.isEmpty then
      Some(java.lang.Runtime.getRuntime)
    else if fn.name.toString == "copyOf" && fn.owner.showFullName == "java.util.Arrays" then
      args match
        case (a: Array[Object] @unchecked) :: (len: Integer) :: Nil => Some(java.util.Arrays.copyOf(a, len))
        case _ => None
    // `java.util.Arrays.sort(array)`: real JDK-native in-place sort, no
    // Scala source ever -- e.g. cats-parse's own `Parser.charIn` sorts a
    // `Array[Char]` before building its lookup bitset (reached through
    // http4s's `uri"..."` literal macro).
    else if fn.name.toString == "wrap" && fn.owner.name.toString.stripSuffix("$") == "CharBuffer" && fn.owner.is(JavaDefined) then
      args match
        case (cs: CharSequence) :: Nil => Some(java.nio.CharBuffer.wrap(cs))
        case _ => None
    else if fn.name.toString == "wrap" && fn.owner.name.toString.stripSuffix("$") == "ByteBuffer" && fn.owner.is(JavaDefined) then
      args match
        case (a: Array[Byte]) :: Nil => Some(java.nio.ByteBuffer.wrap(a))
        case _ => None
    // `Charset.forName("US-ASCII")` (scodec's `asciiBytes"..."`): a real, host charset.
    else if fn.name.toString == "forName" && fn.owner.name.toString.stripSuffix("$") == "Charset" && fn.owner.is(JavaDefined) then
      args match
        case (name: String) :: Nil => Some(java.nio.charset.Charset.forName(name))
        case _ => None
    else if fn.name.toString == "sort" && fn.owner.showFullName == "java.util.Arrays" then
      args match
        case (a: Array[Char] @unchecked) :: Nil => java.util.Arrays.sort(a); Some(().asInstanceOf[Object])
        case (a: Array[Int] @unchecked) :: Nil => java.util.Arrays.sort(a); Some(().asInstanceOf[Object])
        case (a: Array[Long] @unchecked) :: Nil => java.util.Arrays.sort(a); Some(().asInstanceOf[Object])
        case (a: Array[Object] @unchecked) :: Nil => java.util.Arrays.sort(a.asInstanceOf[Array[AnyRef]]); Some(().asInstanceOf[Object])
        case (a: Array[Object] @unchecked) :: cmp :: Nil if !cmp.isInstanceOf[Integer] =>
          java.util.Arrays.sort(a, asComparator(cmp)); Some(().asInstanceOf[Object])
        case (a: Array[Object] @unchecked) :: (from: Integer) :: (to: Integer) :: Nil =>
          java.util.Arrays.sort(a, from, to); Some(().asInstanceOf[Object])
        case (a: Array[Object] @unchecked) :: (from: Integer) :: (to: Integer) :: cmp :: Nil =>
          java.util.Arrays.sort(a, from, to, asComparator(cmp)); Some(().asInstanceOf[Object])
        case _ => None
    else if fn.name.toString == "copyOfRange" && fn.owner.showFullName == "java.util.Arrays" then
      args match
        case (a: Array[Object] @unchecked) :: (from: Integer) :: (to: Integer) :: Nil => Some(java.util.Arrays.copyOfRange(a, from, to))
        case _ => None
    else if fn.name.toString == "fill" && fn.owner.showFullName == "java.util.Arrays" then
      args match
        case (a: Array[Object] @unchecked) :: v :: Nil => java.util.Arrays.fill(a, v); Some(().asInstanceOf[Object])
        case _ => None
    // `java.time.Instant.now()`/`Duration.between` and `System.nanoTime`/
    // `currentTimeMillis`: real JDK-native clocks (chimney times each
    // derivation for its diagnostics output).
    else if fn.owner.is(JavaDefined) && fn.owner.name.toString.stripSuffix("$") == "Instant" && fn.name.toString == "now" then
      Some(FakeInstant(System.nanoTime()))
    else if fn.owner.is(JavaDefined) && fn.owner.name.toString.stripSuffix("$") == "Duration" && fn.name.toString == "between" then
      args match
        case (a: FakeInstant) :: (b: FakeInstant) :: Nil => Some(FakeDuration(b.nanos - a.nanos))
        case _ => None
    else if fn.owner.is(JavaDefined) && fn.owner.name.toString.stripSuffix("$") == "System" && fn.name.toString == "nanoTime" then
      Some(java.lang.Long.valueOf(System.nanoTime()))
    else if fn.owner.is(JavaDefined) && fn.owner.name.toString.stripSuffix("$") == "System" && fn.name.toString == "currentTimeMillis" then
      Some(java.lang.Long.valueOf(System.currentTimeMillis()))
    // ducktape's error messages join lines with it
    else if fn.owner.is(JavaDefined) && fn.owner.name.toString.stripSuffix("$") == "System" && fn.name.toString == "lineSeparator" then
      Some(System.lineSeparator())
    // `String.join(sep, parts*)` / `String.join(sep, iterable)` (ducktape's error messages)
    else if fn.owner.is(JavaDefined) && fn.owner.name.toString.stripSuffix("$") == "String" && fn.name.toString == "join" then
      args match
        case (sep: CharSequence) :: (it: java.lang.Iterable[?]) :: Nil =>
          val b = new java.util.StringJoiner(sep)
          it.forEach(x => b.add(String.valueOf(x)))
          Some(b.toString)
        case (sep: CharSequence) :: (parts: scala.collection.Iterable[?]) :: Nil => Some(parts.mkString(sep.toString))
        case (sep: CharSequence) :: (parts: Array[?]) :: Nil => Some(parts.mkString(sep.toString))
        case _ => None
    // `sys.addShutdownHook(...)` (hearth's `TerminationObserver` registers one
    // to notice Ctrl+C): the interpreted macro never outlives the compiler
    // process, so a hook can never fire for it -- nothing to register.
    else if fn.name.toString == "addShutdownHook" && (fn.owner.name.toString.stripSuffix("$").startsWith("sys") || fn.owner.name.toString.stripSuffix("$") == "package" || fn.owner.name.toString.stripSuffix("$") == "ShutdownHookThread") then
      Some(null)
    else if fn.owner.is(JavaDefined) && fn.owner.name.toString.stripSuffix("$") == "Thread" && fn.name.toString == "interrupted" then
      Some(java.lang.Boolean.valueOf(Thread.interrupted()))
    // `java.lang.Boolean.valueOf`/`parseBoolean`/`toString`: real JDK statics
    // with no retained source (reached through hearth's/chimney's flag
    // parsing).
    else if fn.owner.is(JavaDefined) && fn.owner.name.toString.stripSuffix("$") == "Boolean" then
      (fn.name.toString, args) match
        case ("valueOf", (b: java.lang.Boolean) :: Nil) => Some(b)
        case ("valueOf" | "parseBoolean", (s: String) :: Nil) => Some(java.lang.Boolean.valueOf(s))
        case ("toString", (b: java.lang.Boolean) :: Nil) => Some(java.lang.Boolean.toString(b))
        case _ => None
    // `scala.runtime.Statics.releaseFence()`: a real JVM memory-fence
    // intrinsic (safe publication for concurrent readers) -- meaningless,
    // and a no-op, for this single-threaded, compile-time interpreter.
    else if fn.name.toString == "releaseFence" && fn.owner.showFullName == "scala.runtime.Statics" then
      Some(().asInstanceOf[Object])
    // `java.lang.Character.digit(ch, radix)`: real JDK-native static
    // method (no Scala/retained source, ever) -- used by e.g. ip4s's own
    // `port"..."`/`host"..."` literal-validation macros parsing digits by
    // hand at macro-expansion time.
    else if fn.name.toString == "digit" && fn.owner.name.toString.stripSuffix("$") == "Character" && fn.owner.is(JavaDefined) then
      args match
        case (ch: Character) :: (radix: Integer) :: Nil => Some(Int.box(Character.digit(ch, radix)))
        case _ => None
    // `java.lang.System.arraycopy`: a real JVM intrinsic, no Scala/retained
    // source ever -- used by e.g. array-backed collection builders
    // (`ArrayBuilder`'s own resize) when grown via real interpreted source.
    else if fn.name.toString == "arraycopy" && fn.owner.name.toString.stripSuffix("$") == "System" && fn.owner.is(JavaDefined) then
      args match
        case (src: AnyRef) :: (srcPos: Integer) :: (dest: AnyRef) :: (destPos: Integer) :: (length: Integer) :: Nil =>
          System.arraycopy(src, srcPos, dest, destPos, length)
          Some(().asInstanceOf[Object])
        case _ => None
    // `java.lang.System.getProperty`/`getenv`: real JVM-native statics, no
    // Scala source ever -- `scala.sys.SystemProperties`'s own real
    // (interpreted) source calls `getProperty` directly (e.g. munit's own
    // `MacroCompat`'s `sys.props("user.dir")`, used to relativize a
    // reported test-failure path).
    else if fn.name.toString == "getProperty" && fn.owner.name.toString.stripSuffix("$") == "System" && fn.owner.is(JavaDefined) then
      args match
        case (key: String) :: Nil => Some(System.getProperty(key))
        case (key: String) :: (default: String) :: Nil => Some(System.getProperty(key, default))
        case _ => None
    else if fn.name.toString == "getenv" && fn.owner.name.toString.stripSuffix("$") == "System" && fn.owner.is(JavaDefined) then
      args match
        case (key: String) :: Nil => Some(System.getenv(key))
        case Nil => Some(System.getenv())
        case _ => None
    // `java.lang.Character`'s static classification/case-mapping methods
    // (jsoniter-scala's name mappers -- snake_case, kebab-case, ... --
    // walk the field name char by char at macro-expansion time).
    else if fn.owner.is(JavaDefined) && fn.owner.name.toString.stripSuffix("$") == "Character" then
      (fn.name.toString, args) match
        case ("isLowerCase", (c: Character) :: Nil) => Some(Boolean.box(Character.isLowerCase(c.charValue)))
        case ("isUpperCase", (c: Character) :: Nil) => Some(Boolean.box(Character.isUpperCase(c.charValue)))
        case ("isDigit", (c: Character) :: Nil) => Some(Boolean.box(Character.isDigit(c.charValue)))
        case ("isLetter", (c: Character) :: Nil) => Some(Boolean.box(Character.isLetter(c.charValue)))
        case ("isLetterOrDigit", (c: Character) :: Nil) => Some(Boolean.box(Character.isLetterOrDigit(c.charValue)))
        case ("isWhitespace", (c: Character) :: Nil) => Some(Boolean.box(Character.isWhitespace(c.charValue)))
        case ("isSpaceChar", (c: Character) :: Nil) => Some(Boolean.box(Character.isSpaceChar(c.charValue)))
        case ("isAlphabetic", (c: Integer) :: Nil) => Some(Boolean.box(Character.isAlphabetic(c.intValue)))
        case ("isJavaIdentifierStart", (c: Character) :: Nil) => Some(Boolean.box(Character.isJavaIdentifierStart(c.charValue)))
        case ("isJavaIdentifierPart", (c: Character) :: Nil) => Some(Boolean.box(Character.isJavaIdentifierPart(c.charValue)))
        case ("toLowerCase", (c: Character) :: Nil) => Some(Character.valueOf(Character.toLowerCase(c.charValue)))
        case ("toUpperCase", (c: Character) :: Nil) => Some(Character.valueOf(Character.toUpperCase(c.charValue)))
        case ("toLowerCase", (c: Integer) :: Nil) => Some(Int.box(Character.toLowerCase(c.intValue)))
        case ("toUpperCase", (c: Integer) :: Nil) => Some(Int.box(Character.toUpperCase(c.intValue)))
        case ("toString", (c: Character) :: Nil) => Some(Character.toString(c.charValue))
        case ("valueOf", (c: Character) :: Nil) => Some(c)
        case ("getNumericValue", (c: Character) :: Nil) => Some(Int.box(Character.digit(c.charValue, 36)))
        case ("forDigit", (d: Integer) :: (r: Integer) :: Nil) => Some(Character.valueOf(Character.forDigit(d, r)))
        case ("compare", (a: Character) :: (b: Character) :: Nil) => Some(Int.box(Character.compare(a.charValue, b.charValue)))
        case ("isHighSurrogate", (c: Character) :: Nil) => Some(Boolean.box(Character.isHighSurrogate(c.charValue)))
        case ("isLowSurrogate", (c: Character) :: Nil) => Some(Boolean.box(Character.isLowSurrogate(c.charValue)))
        case _ => None
    // `java.lang.Math`/`StrictMath`: host natives, by name and the overload's declared parameter types.
    else if fn.owner.is(JavaDefined) && (fn.owner.name.toString.stripSuffix("$") == "Math" || fn.owner.name.toString.stripSuffix("$") == "StrictMath") then
      HostValueCalls.math(fn.name.toString, fn.info.paramInfoss.flatten.map(_.typeSymbol.name.toString), args)
    // A handful of common `java.lang.{Integer,Long}` real JDK-native
    // static parsing methods -- no Scala source ever, but exercised by
    // e.g. ip4s's own literal-validation macros hand-parsing numbers at
    // macro-expansion time.
    else if fn.owner.is(JavaDefined) && integerLongNames.contains(fn.owner.name.toString.stripSuffix("$")) then
      // A `Long` static can receive an `Integer`-boxed argument (a widened
      // Int literal/expression): widen the numeric operands the Long
      // overloads take (never a radix, which stays an Int).
      val numArgs =
        if fn.owner.name.toString.stripSuffix("$") != "Long" then args
        else fn.name.toString match
          case "compare" | "max" | "min" | "sum" => args.map { case i: Integer => java.lang.Long.valueOf(i.longValue); case o => o }
          case "parseLong" | "valueOf" => args
          case _ => args match
            case (i: Integer) :: rest => java.lang.Long.valueOf(i.longValue) :: rest
            case other => other
      (fn.owner.name.toString.stripSuffix("$"), fn.name.toString, numArgs) match
        case ("Integer", "parseInt", (s: String) :: Nil) => Some(Int.box(Integer.parseInt(s)))
        case ("Integer", "parseInt", (s: String) :: (radix: Integer) :: Nil) => Some(Int.box(Integer.parseInt(s, radix)))
        case ("Integer", "compare", (x: Integer) :: (y: Integer) :: Nil) => Some(Int.box(Integer.compare(x, y)))
        case ("Integer", "divideUnsigned", (x: Integer) :: (y: Integer) :: Nil) => Some(Int.box(Integer.divideUnsigned(x, y)))
        case ("Integer", "remainderUnsigned", (x: Integer) :: (y: Integer) :: Nil) => Some(Int.box(Integer.remainderUnsigned(x, y)))
        case ("Integer", "toUnsignedLong", (x: Integer) :: Nil) => Some(java.lang.Long.valueOf(Integer.toUnsignedLong(x)))
        case ("Integer", "numberOfLeadingZeros", (x: Integer) :: Nil) => Some(Int.box(Integer.numberOfLeadingZeros(x)))
        case ("Integer", "numberOfTrailingZeros", (x: Integer) :: Nil) => Some(Int.box(Integer.numberOfTrailingZeros(x)))
        case ("Integer", "bitCount", (x: Integer) :: Nil) => Some(Int.box(Integer.bitCount(x)))
        case ("Integer", "rotateLeft", (x: Integer) :: (d: Integer) :: Nil) => Some(Int.box(Integer.rotateLeft(x, d)))
        case ("Integer", "rotateRight", (x: Integer) :: (d: Integer) :: Nil) => Some(Int.box(Integer.rotateRight(x, d)))
        case ("Integer", "highestOneBit", (x: Integer) :: Nil) => Some(Int.box(Integer.highestOneBit(x)))
        case ("Integer", "lowestOneBit", (x: Integer) :: Nil) => Some(Int.box(Integer.lowestOneBit(x)))
        case ("Integer", "signum", (x: Integer) :: Nil) => Some(Int.box(Integer.signum(x)))
        case ("Integer", "reverse", (x: Integer) :: Nil) => Some(Int.box(Integer.reverse(x)))
        case ("Integer", "toString", (x: Integer) :: Nil) => Some(Integer.toString(x))
        case ("Integer", "toString", (x: Integer) :: (r: Integer) :: Nil) => Some(Integer.toString(x, r))
        case ("Integer", "toHexString", (x: Integer) :: Nil) => Some(Integer.toHexString(x))
        case ("Integer", "toBinaryString", (x: Integer) :: Nil) => Some(Integer.toBinaryString(x))
        case ("Integer", "valueOf", (x: Integer) :: Nil) => Some(x)
        case ("Integer", "valueOf", (x: String) :: Nil) => Some(Int.box(Integer.parseInt(x)))
        case ("Integer", "hashCode", (x: Integer) :: Nil) => Some(Int.box(x.intValue))
        case ("Integer", "max", (x: Integer) :: (y: Integer) :: Nil) => Some(Int.box(Integer.max(x, y)))
        case ("Integer", "min", (x: Integer) :: (y: Integer) :: Nil) => Some(Int.box(Integer.min(x, y)))
        case ("Integer", "sum", (x: Integer) :: (y: Integer) :: Nil) => Some(Int.box(Integer.sum(x, y)))
        case ("Long", "highestOneBit", (x: java.lang.Long) :: Nil) => Some(java.lang.Long.valueOf(java.lang.Long.highestOneBit(x)))
        case ("Long", "lowestOneBit", (x: java.lang.Long) :: Nil) => Some(java.lang.Long.valueOf(java.lang.Long.lowestOneBit(x)))
        case ("Long", "numberOfLeadingZeros", (x: java.lang.Long) :: Nil) => Some(Int.box(java.lang.Long.numberOfLeadingZeros(x)))
        case ("Long", "numberOfTrailingZeros", (x: java.lang.Long) :: Nil) => Some(Int.box(java.lang.Long.numberOfTrailingZeros(x)))
        case ("Long", "bitCount", (x: java.lang.Long) :: Nil) => Some(Int.box(java.lang.Long.bitCount(x)))
        case ("Long", "signum", (x: java.lang.Long) :: Nil) => Some(Int.box(java.lang.Long.signum(x)))
        case ("Long", "toString", (x: java.lang.Long) :: Nil) => Some(java.lang.Long.toString(x))
        case ("Long", "toHexString", (x: java.lang.Long) :: Nil) => Some(java.lang.Long.toHexString(x))
        case ("Long", "valueOf", (x: java.lang.Long) :: Nil) => Some(x)
        case ("Long", "max", (x: java.lang.Long) :: (y: java.lang.Long) :: Nil) => Some(java.lang.Long.valueOf(java.lang.Long.max(x, y)))
        case ("Long", "min", (x: java.lang.Long) :: (y: java.lang.Long) :: Nil) => Some(java.lang.Long.valueOf(java.lang.Long.min(x, y)))
        case ("Long", "parseLong", (s: String) :: Nil) => Some(java.lang.Long.valueOf(java.lang.Long.parseLong(s)))
        case ("Long", "parseLong", (s: String) :: (radix: Integer) :: Nil) => Some(java.lang.Long.valueOf(java.lang.Long.parseLong(s, radix)))
        case ("Long", "compare", (x: java.lang.Long) :: (y: java.lang.Long) :: Nil) => Some(Int.box(java.lang.Long.compare(x, y)))
        case (o, n, as) =>
          throw new StopInterpretation(em"Interpreter (own implementation): java.lang.$o.$n has no intrinsic for argument classes ${as.map(a => if a == null then "null" else a.getClass.getName).mkString(", ")}", pos)
    // `java.util.regex.Pattern.compile`/`.quote`: real JDK-native statics
    // (no Scala source ever) -- `scala.util.matching.Regex`'s own
    // (real, interpreted) constructor calls `Pattern.compile` directly, and
    // `Regex.quote` forwards to `Pattern.quote`.
    else if fn.owner.name.toString.stripSuffix("$") == "Pattern" && fn.owner.is(JavaDefined) then
      (fn.name.toString, args) match
        case ("compile", (s: String) :: Nil) => Some(java.util.regex.Pattern.compile(s))
        case ("compile", (s: String) :: (flags: Integer) :: Nil) => Some(java.util.regex.Pattern.compile(s, flags))
        case ("quote", (s: String) :: Nil) => Some(java.util.regex.Pattern.quote(s))
        case ("matches", (re: String) :: (s: CharSequence @unchecked) :: Nil) => Some(Boolean.box(java.util.regex.Pattern.matches(re, s)))
        case _ => None
    else None

  private def interpretInstanceCall(receiver: Object, fn: Symbol, rawArgs: List[Tree], srcPos: SrcPos, typeArgs: List[Type] = Nil, staticDispatch: Boolean = false)(using Env): Object =
    if !fn.exists then
      throw new StopInterpretation(
        em"""Interpreter (own implementation): call on ${if receiver == null then "null" else receiver.getClass.getName} (${receiver match
              case i: InterpretedInstance => i.cls.showLocated
              case ModuleValue(c) => c.showLocated
              case _ => ""}) resolves to no symbol (arguments: ${rawArgs.map(_.show).mkString(", ")})""",
        srcPos)
    lazy val args = evalNonErased(rawArgs, fn)
    val collectionFactory = receiver match
      case ModuleValue(cls) => programRuntimeCall(fn, args).orElse(interpretCollectionFactory(cls, fn, args))
      case _ => None
    val concreteCls = receiverConcreteClass(receiver)
    // `fn` is whatever symbol the call site's *static* type resolved to
    // (e.g. `SeqOps#isEmpty`, a concrete trait default) -- not necessarily
    // the receiver's own most-derived override (e.g. `View.ZipAll` overrides
    // `isEmpty` concretely with `sc1.isEmpty && sc2.isEmpty`, never calling
    // into `SeqOps`'s generic `lengthCompare`-based default at all).
    // `resolveExternalDefTree(fn)` alone has no notion of the runtime
    // receiver, so without this it always runs `fn`'s own body -- silently
    // wrong (not just unsupported) whenever a more-derived class overrides
    // it. Real virtual dispatch: prefer whatever overrides `fn` in the
    // receiver's real concrete class, same as ordinary JVM method dispatch;
    // `orElse(fn)` covers the (common) case where `fn` already *is* the
    // most-derived declaration, where `overridingSymbol` correctly finds
    // nothing.
    // `concreteCls.exists` alone isn't enough -- `receiverConcreteClass`'s
    // `ModuleValue(moduleClass) => moduleClass` case can hand back a
    // non-class symbol in the wild (e.g. `interpretModuleAccess`'s
    // `ModuleValue(fn.owner)`, whenever `fn`'s owner isn't itself a
    // module/class), and `.asClass` throws a `ClassCastException` on
    // anything that isn't (crashed a real run of examples/macro-hello).
    // `staticDispatch` (set only for a `super.foo(...)` call site): `fn` is
    // ALREADY the statically-resolved non-overriding target dotc's typer
    // picked -- redoing virtual dispatch on the receiver's concrete class
    // here would just re-discover its own most-derived override, defeating
    // the entire purpose of `super` and, whenever that override's own body
    // calls back into this same `super.foo(...)`, looping forever (a real
    // crash seen via `List#partition`'s `super.partition(p)` re-resolving
    // straight back to `List#partition` itself instead of `SeqOps`'s
    // generic default).
    val dispatchFn0 = if staticDispatch then fn else if concreteCls.exists && concreteCls.isClass then overridingOrSelf(fn, concreteCls.asClass) else fn
    // An abstract `def` implemented by a `val` of some superclass (`protected
    // def XMacroSettings` in `trait Definitions`, `protected val
    // XMacroSettings` in `DefinitionsPlatform`): `overridingSymbol` doesn't
    // see through the def/val difference, so look the `val` up by name.
    val dispatchFn =
      if dispatchFn0 == fn && !staticDispatch && fn.is(Deferred) && fn.isTerm && concreteCls.exists && concreteCls.isClass then
        concreteValOrSelf(fn, concreteCls.asClass)
      else dispatchFn0
    // The nested `object` implementing `fn`, when `fn` is a plain (non-method)
    // member -- either `dispatchFn` itself, or, when `overridingSymbol` didn't
    // see through the abstract `val Foo: FooModule` declaration `fn` names, an
    // `object Foo` declared in a more-derived class of the receiver.
    lazy val moduleImpl: Symbol =
      if dispatchFn.is(Module) then dispatchFn
      else if fn.isTerm && !fn.is(Method) && concreteCls.exists && concreteCls.isClass then
        moduleMemberOf(fn, concreteCls.asClass)
      else NoSymbol
    args // force before recording the call's type arguments (evaluating args may itself make calls)
    currentTypeArgs = typeArgs
    // The intrinsic tables, in order. Tested one by one rather than chained with `orElse`, which
    // allocates a closure per step on every interpreted call.
    var intrinsic = collectionFactory
    if intrinsic.isEmpty then intrinsic = interpretQuotesApi(Some(receiver), fn, args)
    if intrinsic.isEmpty then intrinsic = interpretHearthServiceLoader(fn, args)
    if intrinsic.isEmpty then intrinsic = interpretStdlibIntrinsic(receiver, fn, args)
    if intrinsic.isEmpty then intrinsic = hostValueCall(receiver, fn, args)
    if intrinsic.isDefined then intrinsic.get else {
      resolveExternalDefTree(dispatchFn) match
        case ddef: DefDef if !ddef.rhs.isEmpty => callUserDefDef(Some(receiver), ddef, args, typeArgs)
        // A nested `object` member, reached through the `val` it compiles to
        // (typically overriding an abstract `val Foo: FooModule` declared in
        // a parent trait, e.g. hearth's `object CrossQuotes extends
        // CrossQuotesModule` inside `EnvironmentsScala3`, read as
        // `ChimneyExprs.this.CrossQuotes`): the module `val` has no rhs, so
        // the generic `ValDef` case below would answer `null`. Instantiate
        // the module class once per receiver (running its own constructor
        // body, which may set state such as `currentCtx = quotes`) with the
        // receiver as the enclosing instance, and memoize it as a field.
        case vdef: ValDef if moduleImpl.exists && receiver.isInstanceOf[InterpretedInstance] =>
          nestedModuleInstance(receiver.asInstanceOf[InterpretedInstance], moduleImpl, fn.name.toString)
        case vdef: ValDef =>
          // A class-body `val`/`var` (private mutable-state fields
          // derivation macros keep across calls, e.g. a memoization map, or
          // `ArrayBuilder`'s own `elems`/`size`): its own `ValDef` carries
          // the real initializer -- unlike a constructor param, this is
          // NEVER inside the (often empty/synthetic) primary constructor
          // body, so it isn't caught by `interpretNew`. Run the initializer
          // once, with `this` bound to the receiver, and memoize it as an
          // instance field so later reads (and any mutation via the field's
          // own methods, e.g. a mutable Map, or a direct `this.x = ...`
          // assignment) see the same object.
          // An empty `rhs` is `var x: T = _` (uninitialized) -- dotc erases
          // the real zero-value to a backend detail, so there's no tree to
          // interpret; `null` is correct for the reference types this
          // shows up for in practice (e.g. `Array[T] = _`).
          // `var x: T = _` (uninitialized): dotc represents the placeholder
          // rhs as a literal `Ident(nme.WILDCARD)`, not `EmptyTree` --
          // either way there's no real initializer to interpret.
          // `var x: T = compiletime.uninitialized` (the 3.x replacement for
          // `_`): normally the real `UninitializedDefs` MiniPhase rewrites
          // this RHS to the same `Ident(WILDCARD)` placeholder above, before
          // erasure ever sees it -- but `-Yretain-trees` captures trees from
          // an earlier point in the pipeline, so the tree this interpreter
          // walks still has the ORIGINAL `compiletime.uninitialized` call.
          // Left unrecognized, that call gets genuinely interpreted -- its
          // real body is `throw new NotImplementedError(...)` (a
          // `@compileTimeOnly` marker method, never meant to actually run),
          // wrongly blowing up field reads that are supposed to just see
          // `null`/zero-value. Recognize the same symbol `UninitializedDefs`
          // itself checks for.
          val uninitialized = vdef.rhs.isEmpty || (vdef.rhs match {
            case Ident(nme.WILDCARD) => true
            case rhs: RefTree => rhs.symbol == defn.Compiletime_uninitialized
            case _ => false
          })
          receiver match
            case inst: InterpretedInstance =>
              if debugEnabled then
                Console.err.println(s"[valRead] fn=${fn.showLocated} dispatchFn=${dispatchFn.showLocated} cls=${inst.cls} fieldKeys=${inst.fields.keys.mkString(",")} uninit=$uninitialized hasField=${inst.fields.contains(fn.name.toString)} fieldVal=${inst.fields.get(fn.name.toString).map(v => if v == null then "null" else v.getClass.getName)}")
              // `inst.outerEnv` (captured when this instance was
              // constructed, e.g. an anonymous class body's free lexical
              // references like `flatMap`'s own pattern-bound `c` in `new
              // Eval.FlatMap[B] { val start = c.thunk }`), NOT the ambient
              // `env` here (whatever unrelated call chain happens to be
              // reading this field right NOW, often long after
              // construction, e.g. reached through http4s's `uri"..."`
              // literal macro validating via a real, interpreted
              // `cats.Eval` trampoline) -- same reasoning `callUserDefDef`
              // already uses `inst.outerEnv` for method bodies for.
              inst.fields.getOrElseUpdate(fn.name.toString, if uninitialized then defaultValueOf(fn.info) else interpretTree(vdef.rhs)(using bindThis(inst.outerEnv, fn.owner, inst)))
            // A value class's (`extends AnyVal`) own primary-constructor
            // param accessor (e.g. `RichInt#self`): such an instance is
            // never wrapped in an `InterpretedInstance` (it's represented
            // directly as its erased underlying value, same as the real
            // JVM does), so "reading the field" is just the receiver
            // itself -- not `null`, which the general uninitialized-var
            // fallback below would otherwise wrongly return (there's no
            // real initializer tree here either way, so nothing
            // distinguishes the two cases except this check).
            case _ if uninitialized && fn.is(ParamAccessor) && fn.owner.derivesFrom(defn.AnyValClass) =>
              receiver
            case ModuleValue(mcls) if fn.is(Mutable) || vdef.symbol.is(Mutable) =>
              moduleVars.getOrElseUpdate((mcls, fn.name.toString),
                if uninitialized then defaultValueOf(fn.info) else interpretTree(vdef.rhs)(using bindThis(env, fn.owner, receiver)))
            case _ =>
              // No `.fields` to memoize into (e.g. a `ModuleValue` receiver)
              // -- re-runs the initializer per access, which is wasteful but
              // still correct for a once-per-macro-expansion interpreter
              // PROVIDED there's no real mutable state to go stale. That
              // proviso fails when `receiver` is a genuine REAL host object
              // (not one of our own interpreted representations) whose class
              // actually declares this field: e.g. `ArrayBuffer`'s own
              // `size0`, mutated by a real host `+=` whenever this
              // interpreter's own curated `addOne` intrinsic runs (see
              // `interpretPrimitiveOp`'s `Growable` case) -- but `size0`'s
              // own GETTER has no curated intrinsic, so reading it falls
              // through to here, and blindly replaying its ORIGINAL
              // initializer (`initialSize`, frozen at construction) would
              // hide every real mutation since. Reached through cats-parse's
              // own `DropRightIterator#init`/`next` (itself reached through
              // http4s's `uri"..."` literal macro), whose later
              // `buf.update(...)` then saw a permanently-empty `size0` and
              // threw a spurious `IndexOutOfBoundsException`. Prefer the
              // REAL live field via reflection whenever the receiver
              // actually has one; only fall back to tree-replay when it
              // doesn't (e.g. the field is erased/inlined away, or the
              // receiver is one of our own synthetic representations).
              reflectiveFieldRead(receiver, fn).getOrElse(
                if uninitialized then defaultValueOf(fn.info) else interpretTree(vdef.rhs)(using bindThis(env, fn.owner, receiver)))
        case _ =>
          // A constructor-parameter accessor (e.g. a `(using Quotes)` clause):
          // no retained DefDef body, but `interpretNew` already stashed the
          // argument under the parameter's name when the instance was built.
          receiver match
            case inst: InterpretedInstance if inst.fields.contains(fn.name.toString) =>
              inst.fields(fn.name.toString)
            case _ =>
              // `fn` resolved to an ABSTRACT declaration (e.g. a trait
              // method, since the call is statically typed against the
              // trait, or `protected def computeValue` overridden by an
              // anonymous `object cache extends ClassValueCompat[...]`)
              // rather than the concrete override the receiver's own class
              // actually runs -- look up the real implementation by name on
              // the concrete class and use *its* defTree instead (ordinary
              // virtual dispatch, which `Symbol.defTree` alone doesn't do).
              if concreteCls.exists && concreteCls.isClass then
                superAccessorTarget(fn, concreteCls) match
                  case Some(target) =>
                    resolveExternalDefTree(target) match
                      case ddef: DefDef if !ddef.rhs.isEmpty => callUserDefDef(Some(receiver), ddef, args)
                      case _ => notInterpretable(fn)
                  case None =>
                    // `overridingSymbol` (not a raw `.member(name)` lookup):
                    // that alone throws on an overloaded name (e.g.
                    // `sizeCompare(Int)` vs `sizeCompare(Iterable[?])` --
                    // `.symbol` on a multi-alternative denotation is ambiguous)
                    // and a plain signature-equality check is *also* wrong for
                    // a covariant-return override (e.g. `ClassValueCompat`'s
                    // abstract `computeValue(cls): T` erases `T` to `Object`,
                    // but a concrete `cache$` extending
                    // `ClassValueCompat[WeakReference[...]]` overrides it with
                    // a real, narrower, DIFFERENT-signature return type) --
                    // `overridingSymbol` is dotc's own override-matching
                    // logic, handling both correctly.
                    val overriding = fn.overridingSymbol(concreteCls.asClass)
                    // `overridingSymbol` only finds a symbol that actually
                    // *overrides* `fn` -- if nothing overrides it (the
                    // inherited default, e.g. `LinearSeqOps#iterator`'s own
                    // concrete body, already *is* the most-derived
                    // implementation, with no further override anywhere in
                    // `concreteCls`'s hierarchy), it returns `NoSymbol`
                    // even though a perfectly good real implementation
                    // exists. Fall back to scanning every same-name,
                    // same-signature alternative visible from
                    // `concreteCls` and using whichever one actually has a
                    // retained/unpicklable body.
                    // Walk `concreteCls`'s own linearization (already
                    // most-derived-first) instead of an unordered
                    // `.member(name).alternatives` scan: picking a
                    // same-signature same-name symbol from the *wrong*
                    // spot in the hierarchy risks landing back on (or
                    // past) `fn` itself, whose own body calls right back
                    // into this same virtual dispatch -- infinite
                    // recursion. Only each base class's *own* declarations
                    // (`.decls`, not `.member`, which would re-include
                    // inherited ones) are considered at each step.
                    val concrete =
                      if overriding.exists then overriding
                      else
                        // Only classes strictly more derived than `fn.owner`
                        // (i.e. before it in `concreteCls`'s already
                        // most-derived-first linearization) -- landing on
                        // `fn.owner` itself or anything past it would just
                        // re-find `fn` (or something whose own body calls
                        // back into it), the infinite-recursion risk noted
                        // above.
                        val moreDerived = concreteCls.asClass.baseClasses.takeWhile(_ != fn.owner)
                        def scan(matchSignature: Boolean) = moreDerived.iterator
                          .flatMap(_.info.decls.toList)
                          .filter(s => s.is(Method) && s.name == fn.name && (!matchSignature || s.signature == fn.signature))
                          // A body-less `DefDef` (an abstract redeclaration, e.g.
                          // `ReusableBuilder#result` between `ImmutableBuilder`'s
                          // real one and `Builder`'s) is NOT an implementation:
                          // picking it dead-ends in `notInterpretable`, while the
                          // same-name-only second scan would have found the real one.
                          .find(s => resolveExternalDefTree(s) match
                            case d: DefDef => !d.rhs.isEmpty
                            case t => !t.isEmpty)
                        // Exact signature match first; a same-name-only
                        // fallback second (last resort) -- an F-bounded
                        // generic method (e.g. `IterableOps#fromSpecific`,
                        // parameterized over `CC[_] <: IterableOps[...]`)
                        // can have a genuinely-overriding concrete
                        // implementation (`IterableFactoryDefaults#
                        // fromSpecific`) whose `Signature` doesn't compare
                        // `==` to the abstract declaration's outside a full
                        // compilation pass (mixin type-parameter
                        // instantiation isn't being resolved the same way
                        // here), even though `overridingSymbol` and a
                        // same-signature scan both correctly handle the
                        // *simpler* covariant-return case above.
                        scan(matchSignature = true).orElse(scan(matchSignature = false)).getOrElse(NoSymbol)
                    if debugEnabled || outerDiag then
                      Console.err.println(s"[abstractDispatch] receiver=${receiver.getClass.getSimpleName} fn=${fn.showLocated} concreteCls=$concreteCls overriding=$overriding concrete=$concrete concreteTree=${resolveExternalDefTree(concrete).getClass.getSimpleName} baseClasses=${concreteCls.asClass.baseClasses}")
                    resolveExternalDefTree(concrete) match
                      case ddef: DefDef if !ddef.rhs.isEmpty => callUserDefDef(Some(receiver), ddef, args)
                      case _ => notInterpretable(fn)
              else notInterpretable(fn)
    }

  /** Takes already-evaluated `args` (never raw argument `Tree`s to
   *  re-interpret) -- callers always already have these on hand (to try
   *  matching an intrinsic first), and re-interpreting the raw trees here on
   *  top of that would evaluate every argument expression *twice*, silently
   *  corrupting any call whose argument has a side effect (e.g. consuming an
   *  `Iterator`, incrementing a `var`) by running that side effect twice.
   */
  /** Names of the interpreted defs currently executing, innermost first
   *  (only for diagnostics: "Unexpected tree" errors list the top frames).
   */
  private var defStack: List[Symbol] = Nil
  /** The interpreted call stack (innermost first) where the first `StopInterpretation` was raised. */
  var stopStack: List[Symbol] = Nil
  /** The last exception that unwound an interpreted call, and the interpreted stack it was thrown
   *  from (innermost first): the stack trace of an uncaught program exception. */
  var lastThrown: Throwable | Null = null
  var lastThrowStack: List[Symbol] = Nil
  private var reportedStackOverflow = false
  /** Type arguments of the instance call being dispatched (read by `interpretQuotesApi`). */
  private var currentTypeArgs: List[Type] = Nil

  private def callUserDefDef(receiver: Option[Object], ddef: DefDef, args: List[Object], typeArgs: List[Type] = Nil)(using Env): Object =
    val saved = defStack
    defStack = ddef.symbol :: saved
    val savedWindow = debugWindow
    if debugFn != null && ddef.symbol.name.toString == debugFn then debugWindow = true
    try callUserDefDef0(receiver, ddef, args, typeArgs)
    catch
      case e: StopInterpretation =>
        if stopStack.isEmpty then stopStack = defStack
        throw e
      case e: Throwable if !e.isInstanceOf[scala.util.control.ControlThrowable] && !e.isInstanceOf[LabeledReturn] =>
        if e ne lastThrown then
          lastThrown = e
          lastThrowStack = defStack
        throw e
      case so: StackOverflowError =>
        if !reportedStackOverflow then
          reportedStackOverflow = true
          Console.err.println(s"[stackOverflow] interpreted call depth=${defStack.size}; innermost frames: ${defStack.take(30).map(_.showLocated).mkString("\n   ")}")
          val lastTrees = (0 until 40).flatMap(i => Option(recentTrees((recentIdx - 1 - i) & 127))).map(t => s"${t.getClass.getSimpleName} @${t.srcPos.line + 1}: ${t.show.take(110).replace("\n", " ")}")
          Console.err.println(s"[stackOverflow] last interpreted trees:\n   ${lastTrees.mkString("\n   ")}")
        throw so
    finally
      defStack = saved
      debugWindow = savedWindow

  private def callUserDefDef0(receiver: Option[Object], ddef: DefDef, args: List[Object], typeArgs: List[Type] = Nil)(using Env): Object =
    val params = ddef.termParamss.flatten.map(_.symbol)
    // An `InterpretedInstance` receiver's captured `outerEnv` (not
    // `emptyEnv`) as the base: a non-static inner class's method may still
    // reference its enclosing instance's `this` (`bindThis`'s
    // base-class-folding alone doesn't cover lexical outer-class nesting).
    val base = receiver match
      case Some(inst: InterpretedInstance) => inst.outerEnv
      // A `ModuleValue` for an `object` nested inside a CLASS (not a
      // top-level/static one) has no instance of its own to carry the
      // enclosing instance's `this`, but its members still reference it
      // (e.g. the synthetic companion `apply` of a case class nested in
      // `JsonCodecMakerInstance`, whose `new Inner(..)` needs
      // `JsonCodecMakerInstance.this` as the new instance's outer). The
      // module is only ever reached from code running inside that
      // enclosing instance, so the ambient env still binds it: carry over
      // just those enclosing-class bindings.
      case Some(ModuleValue(cls)) if cls.exists && !cls.isStatic =>
        var acc = emptyEnv
        var c = cls.owner.enclosingClass
        while c.exists && !c.is(Package) do
          summon[Env].get(c).foreach(v => acc = bindThis(acc, c, v))
          c = c.owner.enclosingClass
        acc
      case _ => emptyEnv
    // Bind the callee's OWN type-parameter symbols to the concrete argument
    // `Type`s too (same shape as term params just below) -- needed so a
    // later quote constructed inside this method's own body that refers to
    // its type parameter DIRECTLY (not through a `given Type[T]` VALUE,
    // already handled by `quotedTypeGivenValue`) gets it substituted by
    // `Splicer.scala`'s `TreeTypeMap` step, instead of leaking the raw,
    // unsubstituted type-parameter symbol into the spliced-in code (e.g.
    // `Predef.valueOf[T]` inside upickle's own derivation macro).
    val withTypeParams = ddef.leadingTypeParams.map(_.symbol).zip(typeArgs).foldLeft(base)((e, pv) => e.updated(pv._1, pv._2))
    val withParams = params.zip(args).foldLeft(withTypeParams)((e, pv) => e.updated(pv._1, pv._2))
    val withThis = receiver match
      case Some(r) if ddef.symbol.owner.exists => bindThis(withParams, ddef.symbol.owner, r)
      case _ => withParams
    // A bare `return expr` directly inside this method's own body (not
    // nested in a local lambda) targets `ddef.symbol` itself -- unlike a
    // `while`/labeled-block early exit, there's no explicit `Labeled` tree
    // node wrapping the body to catch it (that wrapping is a later-phase
    // lowering detail, not present in this pre-lowering retained tree), so
    // the method's own call frame has to be the catch point.
    try returnedValue(interpretTree(methodBody(ddef))(using withThis))
    catch case LabeledReturn(label, value) if label == ddef.symbol => value

  /** Binds `this` for `owner`'s body -- and, if `value` is one of our own
   *  `InterpretedInstance`s, for every base class/trait of its concrete
   *  class too (not just `owner` itself). Needed because a method's own
   *  `this` may be referenced under the name of an outer *mixed-in* trait
   *  (e.g. `ClassValueCompat.this.instance` inside `scala.reflect.ClassTag`'s
   *  cache, where the concrete instance being built is some anonymous
   *  subclass) -- `Symbol.defTree`-based interpretation has no bytecode
   *  vtable to resolve that through, only the symbol actually written at
   *  the reference site, so every ancestor needs to map back to the same
   *  instance for `This` lookups to succeed.
   */
  private def bindThis(env: Env, owner: Symbol, value: Object)(using Context): Env =
    val cls = value match
      case inst: InterpretedInstance => inst.cls
      case ModuleValue(moduleClass) => moduleClass
      // A real native collection standing in as `this` (e.g. a genuine
      // `scala.collection.immutable.List` interpreting one of `SeqOps`'s
      // own inherited default methods): reuse the same runtime-class-to-
      // symbol mapping `interpretInstanceCall` already relies on for
      // dispatch, so an ancestor-trait self-reference inside that method's
      // body (`SeqOps.this.foo` from code actually declared in a sibling/
      // subtype trait) resolves to this same receiver instead of hitting
      // `unexpectedTree` for a `This` nothing here ever bound.
      case _ => receiverConcreteClass(value)
    val withOwner = env.updated(owner, value)
    if debugEnabled then
      Console.err.println(s"[bindThis] owner=$owner value.getClass=${value.getClass} cls=$cls clsExists=${cls.exists} clsIsClass=${cls.exists && cls.isClass} baseClasses=${if cls.exists && cls.isClass then cls.asClass.baseClasses else Nil}")
    if cls.exists && cls.isClass then
      // Fill in gaps only -- never clobber a base-class key `env` already
      // carries (from `callUserDefDef`'s `inst.outerEnv` base). A self-type
      // alias (`self =>`) inside some trait `T`'s own method is recorded as
      // an ordinary `This(T)` reference; a closure built *inside* that
      // method (e.g. `Iterator#zipAll`'s `new AbstractIterator{...}`) can
      // itself extend the very same `T` (`AbstractIterator extends
      // Iterator`), so `T` ends up in *both* the anon class's own
      // `baseClasses` *and* its captured `outerEnv` (holding the ORIGINAL
      // `self` receiver, e.g. the iterator `zipAll` was called on) -- both
      // legitimately keyed by the exact same `Symbol`, since it's the same
      // trait referenced via two different lexical paths, not two symbols.
      // Blindly overwriting here silently redirects `self.hasNext` back
      // onto the anon instance itself, an infinite `hasNext`-calls-itself
      // loop (a real crash observed via `View.ZipAll`'s `iterator`).
      // `outerEnv`'s capture reflects the actually-intended lexical target,
      // so it wins; this class's own identity only fills keys nothing
      // outer already claimed.
      //
      // Recorded lazily (`ThisEnv`) rather than as one entry per base class: the eager fold
      // was an immutable-map update per base class on every interpreted call.
      val withThis: Env = withOwner match
        case e: ThisEnv => new ThisEnv(e.m, (cls, value) :: e.thisBinds)
        case e => new ThisEnv(e, (cls, value) :: Nil)
      // Also the type parameters of its parents: `object D extends TableDispatch[Op]` runs
      // `TableDispatch`'s own methods, whose quotes mention `T` -- which must read as `Op`.
      // An argument that mentions a type parameter (`new Deriver[Encoder, T, q.type] { ... }` inside
      // borer's `def encoder[T: Type]`) is read in the environment the instance was created in.
      val inherited = inheritedTypeParamBindings(cls)
      if inherited.isEmpty then withThis
      else
        def resolve(env0: Env): List[(Symbol, Type)] =
          lazy val typeBinds = env0.iterator.collect { case (sym, t: Type) if sym.isType => (sym, t) }.toList
          inherited.flatMap { (param, arg, concrete) =>
            if concrete then (param, arg) :: Nil
            else
              // What it is bound to may itself mention a type parameter of the code being
              // compiled (`deriveCodec[Good[T]]` in a `given [T]`): kept as it is.
              val arg1 = if typeBinds.isEmpty then arg else arg.subst(typeBinds.map(_._1), typeBinds.map(_._2))
              if arg1 eq arg then Nil else (param, arg1) :: Nil
          }
        // Resolved once per instance, in the environment it was created in (every call on it
        // passes here; hearth makes many such anonymous instances).
        val bindings = value match
          case inst: InterpretedInstance =>
            val cached = inst.inheritedTypeBindings
            if cached != null then cached
            else
              val r = resolve(inst.outerEnv)
              inst.inheritedTypeBindings = r
              r
          case _ => resolve(withOwner)
        bindings.foldLeft(withThis)((e, b) => if e.contains(b._1) then e else e.updated(b._1, b._2))
    else withOwner

  /** Thrown for every `Class.forName` probe (e.g. `ClassValueCompat`'s feature test); only its
   *  type is ever looked at, so skip filling in the host stack trace.
   */
  private def classNotFound(name: String): ClassNotFoundException =
    new ClassNotFoundException(name) with scala.util.control.NoStackTrace

  /** Every key `env` answers: for a `ThisEnv` that includes the base classes of its bound
   *  receivers, which its `iterator` leaves out. Copying an env key by key must use this, or the
   *  copy loses those `this` bindings (`Type.Ctor1.Bounded`'s outer `TypeConstructors.this`).
   */
  private def envKeys(env: Env)(using Context): Iterator[Symbol] = env match
    case t: ThisEnv => t.m.keysIterator ++ t.thisBinds.iterator.flatMap(_._1.asClass.baseClasses)
    case _ => env.keysIterator

  /** An `Env` that also answers `this` lookups for every base class of the receivers bound by
   *  `bindThis`, without one entry per base class. `thisBinds` holds `(class, receiver)`, newest
   *  first. Lookups give the same answer as the eager fill-gaps-only fold this replaces: an
   *  entry of `m` wins (bound before the receiver, or explicitly after it), else the OLDEST
   *  receiver whose class derives from the key.
   */
  private final class ThisEnv(val m: Map[Symbol, Object], val thisBinds: List[(Symbol, Object)])
      extends scala.collection.immutable.AbstractMap[Symbol, Object]:
    def get(key: Symbol): Option[Object] =
      val v = m.get(key)
      if v.isDefined || !key.isClass then v
      else
        var found: Option[Object] = None
        var bs = thisBinds
        while bs.nonEmpty do
          if bs.head._1.derivesFrom(key) then found = Some(bs.head._2)
          bs = bs.tail
        found
    def iterator: Iterator[(Symbol, Object)] = m.iterator
    def updated[V1 >: Object](key: Symbol, value: V1): Map[Symbol, V1] =
      new ThisEnv(m.updated(key, value.asInstanceOf[Object]), thisBinds)
    def removed(key: Symbol): Map[Symbol, Object] = new ThisEnv(m.removed(key), thisBinds)

  private val inheritedTypeParamCache = mutable.Map.empty[Symbol, List[(Symbol, Type, Boolean)]]

  /** The symbols of `allMembers` of `s`'s this-type (or named type), memoized for this
   *  macro expansion: `Symbol.methodMember(name)`, `fieldMembers` etc. each scan them, and a
   *  derivation calls them once per field.
   */
  private val allMemberSymbolsCache = mutable.HashMap.empty[Symbol, List[Symbol]]

  /** `showFullName`, memoized for this macro expansion: the pattern matcher and the collection
   *  intrinsics test owner names on every extractor call and `new`.
   */
  private val fullNameCache = mutable.HashMap.empty[Symbol, String]
  private def fullNameOf(s: Symbol)(using Context): String =
    fullNameCache.getOrElseUpdate(s, s.showFullName)

  /** `fn.overridingSymbol(cls).orElse(fn)` per `(fn, receiver class)`, for this macro
   *  expansion: virtual dispatch of every interpreted instance call.
   */
  private val overridingCache = mutable.HashMap.empty[(Symbol, Symbol), Symbol]
  private def overridingOrSelf(fn: Symbol, cls: ClassSymbol)(using Context): Symbol =
    overridingCache.getOrElseUpdate((fn, cls), fn.overridingSymbol(cls).orElse(fn))

  /** For an abstract `fn` with no override: the concrete non-method member of the same name in a
   *  base class of `cls` other than `fn`'s owner (a `val` implementing a `def`), else `fn`. Per
   *  `(fn, receiver class)` for this macro expansion, like `overridingOrSelf`: the scope scan ran
   *  on every call of an abstract method.
   */
  private val concreteValCache = mutable.HashMap.empty[(Symbol, Symbol), Symbol]

  /** The first `object` member named like `fn` in a base class of `cls`, or `NoSymbol`; per
   *  `(fn, receiver class)` for this macro expansion (read on every field access).
   */
  private val moduleMemberCache = mutable.HashMap.empty[(Symbol, Symbol), Symbol]
  private def moduleMemberOf(fn: Symbol, cls: ClassSymbol)(using Context): Symbol =
    moduleMemberCache.getOrElseUpdate((fn, cls),
      cls.baseClasses.iterator
        .flatMap(_.info.decls.lookupAll(fn.name).filter(_.isTerm))
        .find(_.is(Module)).getOrElse(NoSymbol))
  private def concreteValOrSelf(fn: Symbol, cls: ClassSymbol)(using Context): Symbol =
    concreteValCache.getOrElseUpdate((fn, cls),
      cls.baseClasses.iterator
        .filter(_ != fn.owner)
        .flatMap(_.info.decls.lookupAll(fn.name).filter(c => c.isTerm && !c.is(Deferred) && !c.is(Method)))
        .nextOption().getOrElse(fn))
  private def allMemberSymbols(s: Symbol)(using Context): List[Symbol] =
    allMemberSymbolsCache.getOrElseUpdate(s,
      // A symbol from the classpath has the same members in every expansion of this run (on ape,
      // every `derives ReadWriter` scans `upickle.default`), so those are shared across expansions.
      if s.isDefinedInCurrentRun then allMemberSymbols0(s)
      else Interpreter.classpathMembers(s, allMemberSymbols0(s)))
  private def allMemberSymbols0(s: Symbol)(using Context): List[Symbol] =
    val prefix = if s.isClass then s.asClass.thisType else s.denot.namedType
    prefix.allMembers.iterator.map(_.symbol).toList

  /** `(parent type parameter, its argument, whether the argument is concrete)` for `cls`'s
   *  parents, e.g. `T -> Op` for `class C extends TableDispatch[Op]`. An argument that mentions a
   *  type parameter (of an enclosing method, for an anonymous class) is resolved per instance.
   */
  private def inheritedTypeParamBindings(cls: Symbol)(using Context): List[(Symbol, Type, Boolean)] =
    inheritedTypeParamCache.getOrElseUpdate(cls,
      cls.asClass.baseClasses.tail.flatMap { base =>
        if !base.isClass || base.asClass.typeParams.isEmpty then Nil
        else
          cls.typeRef.baseType(base) match
            case AppliedType(_, args) if args.size == base.asClass.typeParams.size =>
              base.asClass.typeParams.zip(args).collect {
                case (param, arg) if !arg.isInstanceOf[TypeBounds] => (param: Symbol, arg, !arg.existsPart(_.typeSymbol.isTypeParam))
              }
            case _ => Nil
      })

  /** A handful of mutable stdlib collection classes constructed directly as
   *  real host objects instead of via `interpretNew`'s tree-walking (their
   *  own constructors/methods are library bytecode with no retained defTree
   *  -- a genuine cross-module gap, not something any amount of interpreter
   *  logic can recover, see docs/findings.md). Derivation macros commonly
   *  keep memoization state in exactly this shape (e.g. jsoniter-scala's
   *  `JsonCodecMaker`), so real objects here (paired with the `mutable.Map`
   *  intrinsics in `interpretStdlibIntrinsic`) let that state actually work
   *  instead of being an inert marker.
   */
  private def newStdlibCollection(fn: Symbol, rawArgs: List[Tree])(using Env): Option[Object] =
    // `showFullName` elides the "scala." prefix depending on the current
    // printing context (root-import simplification) -- unreliable for
    // string matching, so check well-known root types by symbol identity
    // instead (`fn.owner.showFullName` is still fine for non-root types
    // like the `scala.collection.mutable.*` ones below, which aren't
    // subject to the same simplification).
    // `java.util.Random`/`java.security.SecureRandom`: real host objects, as their javalib bodies
    // read the OS's entropy natively (circe's `json"..."` literal draws its placeholders from one).
    val ownerName = if fn.owner.is(JavaDefined) then fn.owner.fullName.toString else ""
    if ownerName == "java.security.SecureRandom" || ownerName == "java.util.Random" then
      val args = rawArgs.map(interpretTree)
      (ownerName, args) match
        case ("java.security.SecureRandom", Nil) => Some(new java.security.SecureRandom())
        case ("java.util.Random", Nil) => Some(new java.util.Random())
        case ("java.util.Random", (seed: java.lang.Long) :: Nil) => Some(new java.util.Random(seed.longValue))
        case _ => None
    else if fn.owner == defn.SomeClass then
      rawArgs.filterNot(_.isEmpty) match
        case v :: Nil => Some(Some(interpretTree(v)))
        case _ => None
    else if fn.owner == defn.StringClass then
      val elem = fn.info.firstParamTypes.headOption.flatMap(_.dealias.argInfos.headOption).map(_.typeSymbol.name.toString).getOrElse("")
      HostValueCalls.newString(rawArgs.filterNot(_.isEmpty).map(interpretTree), elem)
    // `Tuple2`/`Tuple3`/etc (a tuple literal like `(a, b)`, or `Predef`'s
    // `ArrowAssoc#->` -- itself just `(self, y)`): built as a REAL host
    // tuple via `scala.Tuple.fromArray` (genuinely general over any arity,
    // no 22-case match needed) rather than our own `InterpretedInstance`,
    // since plenty of real code downstream expects an actual `scala.Tuple2`
    // -- e.g. `cats.data.NonEmptyList.one[(Char, Char)](start -> end)`
    // (reached through http4s's `uri"..."` literal macro) is later read
    // back via a real `.asInstanceOf[(Object, Object)]`, which an
    // `InterpretedInstance` can't satisfy.
    else if isTupleName(fn.owner.name.toString) && fn.owner.derivesFrom(defn.ProductClass) then
      Some(scala.Tuple.fromArray(rawArgs.filterNot(_.isEmpty).map(interpretTree).toArray))
    // NOT `::` (deliberately not special-cased): `ListBuffer`'s own real
    // source mutates a `::` cell's `next` field directly after construction
    // (`last0.next = last1`, an internal list-building trick) -- a real
    // host `::` has no accessible setter for that private field, but our
    // own `InterpretedInstance` field store (via `interpretNewFromTree`,
    // the default here) supports exactly this. `asObjectList` below
    // converts such instances to a real `List[Object]` wherever downstream
    // code (ours or interpreted) needs one structurally.
    // `java.lang.ref.WeakReference`: a real JDK-native class (no Scala
    // source, no TASTy, ever) -- but its actual runtime semantics (a real
    // GC-aware weak reference) work fine as-is on this toolchain too, so
    // just build the real host object instead of interpreting a
    // nonexistent constructor body.
    // `new ZipFile(path)` (Dumbo's `ResourceFilePath.fromResourcesDir`, listing a jar's resources): see `HostResourceCalls`.
    else if fn.owner.name.toString == "ZipFile" && fn.owner.is(JavaDefined) then
      HostResourceCalls.newInstance(fn.owner.fullName.toString, rawArgs.filterNot(_.isEmpty).map(interpretTree))
    else if fn.owner.name.toString == "WeakReference" && fn.owner.is(JavaDefined) then
      rawArgs.filterNot(_.isEmpty) match
        case v :: Nil => Some(new java.lang.ref.WeakReference(interpretTree(v)))
        case _ => None
    // `java.util.BitSet`: a real JDK-native class, no retained Scala source
    // -- its real runtime behavior works fine as-is, same story as
    // `WeakReference` above. Seen via cats-parse's own `Parser.charIn`
    // building a lookup bitset (reached through http4s's `uri"..."`
    // literal macro).
    else if fn.owner.name.toString == "BitSet" && fn.owner.is(JavaDefined) then
      rawArgs.filterNot(_.isEmpty).map(interpretTree) match
        case Nil => Some(new java.util.BitSet())
        case (n: Integer) :: Nil => Some(new java.util.BitSet(n))
        case _ => None
    // A real `java.lang.*Exception` (e.g. a macro's own "this should be
    // unreachable" `throw new UnsupportedOperationException(...)`
    // fallback): real JDK classes, no retained Scala source ever, but their
    // real runtime behavior (a genuine `Throwable`, message included) works
    // fine as-is under `InterpretedThrow`/`NonFatalInterpretedException`
    // handling, same story as `WeakReference` above. Curated by name as
    // specific ones get exercised, not exhaustive over every JDK exception.
    else if fn.owner.is(JavaDefined) && fn.owner.derivesFrom(defn.ThrowableClass) then
      val argValues = rawArgs.filterNot(_.isEmpty).map(interpretTree)
      val messageArg: Option[String] = argValues.collectFirst { case m: String => m }
      val causeArg: Option[Throwable] = argValues.collectFirst { case c: Throwable => c }
      def m: String | Null = messageArg.orNull
      val made: Option[Throwable] = fn.owner.name.toString match
        case "UnsupportedOperationException" => Some(new UnsupportedOperationException(m))
        case "IllegalArgumentException" => Some(new IllegalArgumentException(m))
        case "IllegalStateException" => Some(new IllegalStateException(m))
        case "NoSuchElementException" => Some(new NoSuchElementException(m))
        case "RuntimeException" => Some(new RuntimeException(m))
        // Seen via cats-parse's own `DropRightIterator` (a real, genuinely-
        // thrown-in-normal-control-flow exception, not just an "unreachable"
        // fallback), reached through http4s's `uri"..."` literal macro.
        case "IndexOutOfBoundsException" => Some(new IndexOutOfBoundsException(m))
        // Whole programs (`ScalinoInterpret`) throw the common rest of `java.lang`/`java.util`/`java.io` too.
        case "Exception" => Some(new Exception(m))
        case "Throwable" => Some(new Throwable(m))
        case "Error" => Some(new Error(m))
        case "AssertionError" => Some(new AssertionError(m))
        case "NullPointerException" => Some(new NullPointerException(m))
        case "ArithmeticException" => Some(new ArithmeticException(m))
        case "ClassCastException" => Some(new ClassCastException(m))
        case "NumberFormatException" => Some(new NumberFormatException(m))
        case "ArrayIndexOutOfBoundsException" => Some(new ArrayIndexOutOfBoundsException(m))
        case "StringIndexOutOfBoundsException" => Some(new StringIndexOutOfBoundsException(m))
        case "NegativeArraySizeException" => Some(new NegativeArraySizeException(m))
        case "ConcurrentModificationException" => Some(new java.util.ConcurrentModificationException(m))
        case "InterruptedException" => Some(new InterruptedException(m))
        case "IOException" => Some(new java.io.IOException(m))
        case "UncheckedIOException" => causeArg.collect { case c: java.io.IOException => new java.io.UncheckedIOException(m, c) }
        case "FileNotFoundException" => Some(new java.io.FileNotFoundException(m))
        case "EOFException" => Some(new java.io.EOFException(m))
        case "StackOverflowError" => Some(new StackOverflowError(m))
        case "OutOfMemoryError" => Some(new OutOfMemoryError(m))
        case _ => None
      made.map { e =>
        causeArg.foreach(c => if e.getCause == null then e.initCause(c))
        e
      }
    // `java.lang.StringBuilder`: a real JDK class, no retained Scala source
    // -- checked by `JavaDefined` (like `WeakReference` above), BEFORE the
    // bare-name `"StringBuilder"` case below (which builds a
    // `scala.collection.mutable.StringBuilder` instead): both share the
    // same simple name (`scala.StringBuilder` is a root package-object
    // alias for the mutable one), so bare-name matching alone can't tell
    // them apart. Needed by `scala.util.matching.Regex`'s own
    // `Replacement` trait (`private val sb = new java.lang.StringBuilder`,
    // used by `replaceAllIn`/`replaceSomeIn`) -- building the wrong
    // (Scala) one here would make the real `java.util.regex.Matcher#
    // appendReplacement`/`appendTail` calls just below fail to find a
    // matching overload.
    else if fn.owner.name.toString == "StringBuilder" && fn.owner.is(JavaDefined) then
      rawArgs.filterNot(_.isEmpty).map(interpretTree) match
        case Nil => Some(new java.lang.StringBuilder())
        case (n: Integer) :: Nil => Some(new java.lang.StringBuilder(n))
        case (s: String) :: Nil => Some(new java.lang.StringBuilder(s))
        case _ => None
    // `java.util.WeakHashMap`/`java.util.HashMap`: real JDK classes, no
    // retained Scala source -- same story as `BitSet` above. Seen via
    // hearth's `loader.scala` (per-classloader `ServiceLoader` caches),
    // reached through every Scala 3 chimney 2.x derivation.
    else if fn.owner.is(JavaDefined) && javaMapClassNames.contains(fn.owner.name.toString) then
      def mk(n: Option[Int]): java.util.Map[Object, Object] = (fn.owner.name.toString, n) match
        case ("WeakHashMap", None) => new java.util.WeakHashMap[Object, Object]()
        case ("WeakHashMap", Some(c)) => new java.util.WeakHashMap[Object, Object](c)
        case ("HashMap", None) => new java.util.HashMap[Object, Object]()
        case ("HashMap", Some(c)) => new java.util.HashMap[Object, Object](c)
        case ("IdentityHashMap", None) => new java.util.IdentityHashMap[Object, Object]()
        case ("IdentityHashMap", Some(c)) => new java.util.IdentityHashMap[Object, Object](c)
        case ("LinkedHashMap", None) => new java.util.LinkedHashMap[Object, Object]()
        case ("LinkedHashMap", Some(c)) => new java.util.LinkedHashMap[Object, Object](c)
        case (_, None) => new java.util.concurrent.ConcurrentHashMap[Object, Object]()
        case (_, Some(c)) => new java.util.concurrent.ConcurrentHashMap[Object, Object](c)
      rawArgs.filterNot(_.isEmpty).map(interpretTree) match
        case Nil => Some(mk(None))
        case (n: Integer) :: Nil => Some(mk(Some(n)))
        case _ => None
    // `java.util.concurrent.atomic.*`: real JDK classes, used by hearth's
    // micro-fp (`MIO`, `Log`, `MLocal`, `DirectStyle`) for counters/flags.
    else if fn.owner.is(JavaDefined) && atomicClassNames.contains(fn.owner.name.toString) then
      val initial = rawArgs.filterNot(_.isEmpty).map(interpretTree)
      (fn.owner.name.toString, initial) match
        case ("AtomicLong", Nil) => Some(new java.util.concurrent.atomic.AtomicLong())
        case ("AtomicLong", (n: java.lang.Number) :: Nil) => Some(new java.util.concurrent.atomic.AtomicLong(n.longValue))
        case ("AtomicInteger", Nil) => Some(new java.util.concurrent.atomic.AtomicInteger())
        case ("AtomicInteger", (n: java.lang.Number) :: Nil) => Some(new java.util.concurrent.atomic.AtomicInteger(n.intValue))
        case ("AtomicBoolean", Nil) => Some(new java.util.concurrent.atomic.AtomicBoolean())
        case ("AtomicBoolean", (v: java.lang.Boolean) :: Nil) => Some(new java.util.concurrent.atomic.AtomicBoolean(v))
        case ("AtomicReference", Nil) => Some(new java.util.concurrent.atomic.AtomicReference[Object]())
        case ("AtomicReference", v :: Nil) => Some(new java.util.concurrent.atomic.AtomicReference[Object](v))
        case _ => None
    else fullNameOf(fn.owner) match
      case "scala.collection.mutable.HashMap" | "scala.collection.mutable.Map" =>
        Some(mutable.HashMap.empty[Object, Object])
      case "scala.collection.mutable.ArrayBuffer" | "scala.collection.mutable.Buffer" =>
        Some(mutable.ArrayBuffer.empty[Object])
      // NOT `ListBuffer` (removed): its own real methods mutate private
      // fields (`first`/`last0`/`len`) directly via `this.field = ...`,
      // which only works on an `InterpretedInstance` (our own field store),
      // not a real host object -- building it via ordinary
      // `interpretNewFromTree` instead lets that assignment (see `Assign`'s
      // `InterpretedInstance` case) actually work.
      case "scala.collection.mutable.HashSet" | "scala.collection.mutable.Set" =>
        Some(mutable.HashSet.empty[Object])
      case _ if fn.owner.name.toString == "StringBuilder" =>
        // `StringBuilder` (e.g. derivation macros building a rendered
        // name/error message piece by piece): no retained constructor body
        // (`showFullName`-based matching, used by the other cases above,
        // doesn't fire here -- checked by symbol identity's plain name
        // instead, same as `WeakReference` below) -- build the real host
        // object directly, same story as `ArrayBuffer`.
        rawArgs.filterNot(_.isEmpty).map(interpretTree) match
          case Nil => Some(new mutable.StringBuilder())
          case (n: Integer) :: Nil => Some(new mutable.StringBuilder(n))
          case (s: String) :: Nil => Some(new mutable.StringBuilder(s))
          case (n: Integer) :: (s: String) :: Nil => Some(new mutable.StringBuilder(n, s))
          case _ => None
      case _ => None

  private def interpretNew(fn: Symbol, rawArgs: List[Tree], newType: Type = NoType)(using Env): Object =
    newCount += 1
    if newCount % 50000L == 0L && outerDiag then
      Console.err.println(s"[newWatchdog] news=$newCount cls=${fn.owner.showLocated} type=${newType.show.take(80)} depth=${defStack.size} frames=${defStack.take(6).map(_.showLocated).mkString(" <- ")}")
    if debugEnabled then
      val dt = fn.owner.primaryConstructor.defTree
      Console.err.println(s"[interpretNew] cls=${fn.owner} ctorDefTreeEmpty=${dt.isEmpty} ctorDefTreeClass=${dt.getClass.getSimpleName} rawArgs=${rawArgs.map(t => s"${t.getClass.getSimpleName}(isEmpty=${t.isEmpty})")}")
    // `new Array[T](len)`: `Array` is compiler-magic (erasure/the backend
    // turns it into a real JVM `newarray`/`anewarray` instruction, never
    // real bytecode with an actual constructor), so it has no retained
    // constructor body for `interpretNewFromTree`'s generic path to find --
    // which built an inert `InterpretedInstance` instead (observed via
    // jsoniter-scala's own `Array#map`-built `reqMasks`, whose later
    // `.update`/`.apply` calls on that fake "array" silently misbehaved
    // instead of storing/reading real elements). Every element here is
    // already a boxed `Object` uniformly, so a real `Array[Object]`
    // (default-initialized to `null`, same as any reference-typed array)
    // is the right runtime representation regardless of `T`.
    if fn.owner == defn.ArrayClass then
      rawArgs.filterNot(_.isEmpty) match
        case len :: Nil =>
          val arr = new Array[Object](interpretTree(len).asInstanceOf[Integer])
          // A primitive-element array (`new Array[Long](n)`) starts zeroed, not
          // null: reading an untouched slot must give `0L`/`false`/..., not a
          // null that later blows up in an unboxing intrinsic.
          val elemDefault = newType.dealias.argInfos.headOption.map(defaultValueOf).orNull
          if elemDefault != null then java.util.Arrays.fill(arr, elemDefault)
          arr
        case _ => newStdlibCollection(fn, rawArgs).getOrElse(interpretNewFromTree(fn, rawArgs, newType))
    else newStdlibCollection(fn, rawArgs).getOrElse(interpretNewFromTree(fn, rawArgs, newType))

  /** Resolves path-dependent type arguments of the form `p.Underlying`, where
   *  `p` is an interpreted value in `env` (e.g. chimney's `path =>
   *  f(using path.Underlying)` over an existential): such a type has no
   *  meaning outside this run, so it is replaced by the real `Type` that
   *  `p`'s same-named term member (`val Underlying: Type[Underlying]`) holds.
   */
  private[dotc] def resolveDependentType(t: Type)(using Env): Type =
    val map = new dotty.tools.dotc.core.Types.TypeMap:
      def apply(tp: Type): Type = tp match
        case tr: TypeRef if tr.prefix.isInstanceOf[TermRef] && env.contains(tr.prefix.asInstanceOf[TermRef].symbol) =>
          env(tr.prefix.asInstanceOf[TermRef].symbol) match
            case inst: InterpretedInstance =>
              val sym = inst.cls.info.member(tr.name.toTermName).symbol
              if sym.exists then
                interpretInstanceCall(inst, sym, Nil, pos) match
                  case ti: scala.quoted.runtime.impl.TypeImpl => ti.typeTree.tpe
                  case resolved: Type => resolved
                  case _ => tp
              else tp
            // A `given Type[T]` evidence (`evidence$1.Underlying`, what staging heals a
            // context-bound `T` into) is a real `TypeImpl`, or the raw `Type` itself.
            case ti: scala.quoted.runtime.impl.TypeImpl if tr.name == tpnme.Underlying => ti.typeTree.tpe
            case rawType: Type if tr.name == tpnme.Underlying => rawType
            case _ => tp
        case _ => mapOver(tp)
    map(t)

  /** For `new Foo[T1, T2](...)`, binds `Foo`'s own type parameters to the
   *  (fully resolved) type arguments, so later method calls on the instance
   *  that mention them -- notably in a quote, e.g. hearth's
   *  `TransformerDslBodies[W[_, _, _, _]]` building `Type[W[From, To, O, F]]`
   *  -- substitute the concrete type, like a method's own type parameters.
   */
  private def bindClassTypeParams(env0: Env, cls: Symbol, newType: Type)(using Env): Env =
    newType.dealias match
      case at: AppliedType if cls.isClass && at.tycon.typeSymbol == cls && cls.asClass.typeParams.size == at.args.size =>
        val bindings = env.iterator.collect { case (sym, tp: Type) if sym.isType => (sym, tp) }.toList
        cls.asClass.typeParams.zip(at.args).foldLeft(env0) {
          case (e, (_, _: TypeBounds)) => e
          case (e, (param, arg)) =>
            val arg1 = if bindings.isEmpty then arg else arg.subst(bindings.map(_._1), bindings.map(_._2))
            e.updated(param, resolveDependentType(arg1))
        }
      case _ => env0

  /** For `new qual.Inner(...)` of a non-static class, binds `Inner`'s owning
   *  class to the instance `qual` evaluates to (the outer instance), on top
   *  of the ambient `env`: the ambient env only covers whoever happens to be
   *  running the `new`, which isn't the outer instance when `qual` is e.g. a
   *  nested module (`new Type.Cache[F]` run from elsewhere in the macro).
   */
  private def withOuterInstance(env0: Env, cls: Symbol, newType: Type)(using Env): Env =
    def prefixValue(tp: Type): Option[Object] = tp match
      case ThisType(tref) => env0.get(tref.symbol)
      // A local value/parameter in scope (`ctx` in `ctx.Type.Ctor1.Bounded`).
      case tr: TermRef if tr.symbol.exists && !tr.symbol.is(Module) && env0.contains(tr.symbol) => env0.get(tr.symbol)
      case tr: TermRef if tr.symbol.is(Module) =>
        if tr.symbol.isStatic then Some(interpretModuleAccess(tr.symbol))
        else prefixValue(tr.prefix) match
          case Some(inst: InterpretedInstance) => Some(nestedModuleInstance(inst, tr.symbol, tr.symbol.name.toString))
          case _ => None
      // A stable member `val`/`object`/accessor of an instance (e.g. the
      // abstract `val Type: TypeModule` of `trait Types`, implemented by a
      // nested object): read it off its qualifier's instance like any member.
      case tr: TermRef if tr.symbol.exists && !tr.symbol.isStatic =>
        prefixValue(tr.prefix) match
          case Some(p: InterpretedInstance) => Some(interpretInstanceCall(p, tr.symbol, Nil, pos))
          case _ => None
      case _ => None
    (newType.dealias match
      case at: AppliedType => at.tycon.dealias
      case other => other) match
      case tr: TypeRef if tr.symbol == cls && cls.owner.isClass =>
        prefixValue(tr.prefix) match
          case Some(outer) =>
            val bound = bindThis(env0, cls.owner, outer)
            // The outer instance's own enclosing instances (`Type.Ctor1.Bounded` ->
            // `Ctor1` -> `Type` -> `TypeConstructors.this`) are visible too.
            outer match
              case i: InterpretedInstance =>
                val outerEnv = i.outerEnv
                envKeys(outerEnv).foldLeft(bound)((e, k) => if e.contains(k) then e else e.updated(k, outerEnv(k)))
              case _ => bound
          case None =>
            if !env0.contains(cls.owner) && outerDiag then Console.err.println(s"[outerDiag] cls=$cls prefix=${tr.prefix} prefixClass=${tr.prefix.getClass.getSimpleName}")
            env0
      case other =>
        if !env0.contains(cls.owner) && outerDiag then Console.err.println(s"[outerDiag] cls=$cls newType=$newType other=${other.getClass.getSimpleName}")
        env0

  private def interpretNewFromTree(fn0: Symbol, rawArgs: List[Tree], newType: Type = NoType, existing: InterpretedInstance = null)(using Env): Object =
    // A JDK constructor stands for the same-signature constructor of the
    // javalib class implementing it (which may be that class's primary one).
    val fn = if fn0.is(JavaDefined) then javalibOverlay.map(_.treeFor(fn0)).filter(!_.isEmpty).fold(fn0)(_.symbol) else fn0
    // A secondary/auxiliary constructor (`def this(...) = this(...)`,
    // e.g. `scala.util.matching.Regex`'s own `def this(regex: String,
    // groupNames: String*) = this(Pattern.compile(regex), groupNames*)`):
    // real JVM semantics, this does NOT build a second object -- it just
    // continues initializing the same one the delegated ctor call builds.
    // Unlike the primary-constructor case below (whose params double as
    // the instance's own fields), this constructor's OWN params (e.g.
    // `regex: String`) generally do NOT correspond to any real field, so
    // there's no sensible "build a shell instance, bind these as its
    // fields" here at all -- bind ITS OWN params from `rawArgs` (the actual
    // call-site arguments) and just interpret its body, almost always a
    // single delegating `this(...)` call. That's an ordinary
    // constructor-`Call` (dispatches straight back into `interpretNew`/
    // this same function, recursively, for whichever constructor it
    // delegates to), so its evaluated arguments (e.g. a real
    // `Pattern.compile(regex)` call, not the raw string) are exactly what
    // finally reaches the primary constructor -- unlike unconditionally
    // jumping straight to `fn.owner.primaryConstructor` (the previous,
    // buggy behavior), which skipped this delegation entirely and bound
    // `rawArgs` positionally against the PRIMARY constructor's own
    // differently-shaped params instead (e.g. leaving `Regex#pattern`
    // holding the raw source STRING, not a compiled `Pattern`).
    if !fn.isPrimaryConstructor then
      resolveExternalDefTree(fn) match
        case ddef: DefDef if !ddef.rhs.isEmpty =>
          val params = ddef.termParamss.flatten.map(_.symbol)
          val withParams = bindNonErased(params, rawArgs).foldLeft(env)((e, pv) => e.updated(pv._1, pv._2))
          // The body is `Block(delegatingThisCall :: rest, ())` -- a
          // constructor's body is `Unit`-typed at the language level (it
          // mutates `this`, never "returns" the delegated-to instance), so
          // ordinary `Block` evaluation would interpret the delegating call
          // only for its (discarded) side effect and yield `()`, losing the
          // actual constructed instance entirely. Interpret the delegating
          // call specially instead, keep ITS result as the real instance
          // (same object identity the delegated-to constructor built), and
          // run any statements after it (rare for a trivial forwarding aux
          // constructor, but not disallowed) against that instance's `this`.
          ddef.rhs match
            case Block((delegate @ Call(callee, _)) :: rest, expr) if callee.symbol.isConstructor =>
              val instance = interpretTree(delegate)(using withParams)
              // a block, not statement by statement: the body may declare locals
              // (`val hi = ...` in javalib's `BigInteger(sign, lVal)`)
              interpretBlock(rest, expr)(using bindThis(withParams, fn.owner, instance))
              instance
            case _ => notInterpretable(fn)
        case _ => notInterpretable(fn)
    else resolveExternalDefTree(fn.owner.primaryConstructor) match
      case ddef: DefDef =>
        // Build the instance by running the constructor body with a fresh
        // field-store, then binding `this` to it for any later calls.
        // Captures the *ambient* env at construction time so a non-static
        // inner class's later method calls can still see its enclosing
        // instance's `this` bindings (`bindThis` alone only covers real
        // inheritance/mixin, not lexical outer-class nesting).
        // A genuinely static class (top-level, or nested in an `object` --
        // no outer instance pointer at the JVM level either) has no real
        // lexically-enclosing `this` to capture at all: threading the full
        // ambient env into it anyway (below) doesn't just do nothing, it
        // actively leaks whatever unrelated `This` bindings happen to be
        // live at ITS construction site (e.g. some other class's own
        // ancestor-trait binding from a sibling computation) into this
        // instance's outer/construction env, where `bindThis`'s "fill gaps
        // only" fold then mistakes that leftover binding for this
        // instance's own and never corrects it -- a real crash seen via
        // `ArraySeq.ofRef` inheriting a stale `SeqOps.this` left over from
        // an unrelated `List` computation. Only genuinely non-static
        // (lexically instance-nested) classes get the ambient env.
        val outerEnv = bindClassTypeParams(if fn.owner.isStatic then emptyEnv else withOuterInstance(env, fn.owner, newType), fn.owner, newType)
        // An anonymous subclass (`new Dispatch[T] { ... }`, `Dispatch` an inner class of
        // trait `SingleDispatch`): the enclosing instance its PARENT needs
        // (`SingleDispatch.this`) is named by the parent constructor call's own prefix.
        val outerEnvForParent =
          if !fn.owner.isAnonymousClass then outerEnv
          else
            moduleSuperCtorCall(fn.owner) match
              case Some(parentCall) =>
                val callTree = parentCall match { case Block(_, e) => e; case other => other }
                callTree match
                  case Call(superFn, _) if superFn.symbol.isConstructor && !superFn.symbol.owner.isStatic =>
                    superFn.filterSubTrees(_.isInstanceOf[New]).headOption match
                      case Some(New(tpt)) => withOuterInstance(outerEnv, superFn.symbol.owner, tpt.tpe)
                      case _ => outerEnv
                  case _ => outerEnv
              case None => outerEnv
        val instance = if existing != null then existing else InterpretedInstance(fn.owner, outerEnvForParent)
        // All clauses, not just the first: `rawArgs` (from `Call`'s
        // extractor) is already flattened across every parameter clause,
        // including trailing `(using ...)` ones, so the formal-param list
        // must match that shape or later clauses get silently dropped by
        // `bindNonErased`'s size-mismatch fallback.
        val params = ddef.termParamss.flatten.map(_.symbol)
        if debugEnabled then
          Console.err.println(s"[interpretNew] params=$params ddef.rhs=${ddef.rhs.show}")
        val bound = bindNonErased(params, rawArgs)
        // Start from the *ambient* env (not `emptyEnv`) only for a genuinely
        // non-static inner class (e.g. `ClassValueCompat`'s private
        // `FallbackClassValue`), which needs its enclosing instance's
        // `this` bindings threaded through to resolve an outer
        // `self`/`ClassValueCompat.this`. A static class -- see `outerEnv`
        // above -- gets a fresh env instead, so its own constructor body
        // can't see (and `bindThis`'s gap-filling fold can't be blocked by)
        // whatever unrelated bindings happened to be ambient at its call site.
        val withParams = bindThis(bound.foldLeft(outerEnvForParent)((e, pv) => e.updated(pv._1, pv._2)), fn.owner, instance)
        if !ddef.rhs.isEmpty then
          ddef.rhs match
            // Class-body `val`s (private state the class keeps across later
            // method calls, e.g. a derivation macro's memoization maps) get
            // captured into `instance.fields` as they're bound -- see
            // `interpretBlock`.
            case Block(stats, expr) => interpretBlock(stats, expr, fn.owner, instance.fields)(using withParams)
            case other => interpretTree(other)(using withParams) // else: trivial constructor, nothing to run
        // NOTE: a fix was attempted here for a superclass constructor call
        // carrying its own real arguments (e.g. `new Eval.Defer[A](() =>
        // a) {}`, whose `thunk` field's real value lives in the PARENT
        // constructor call, in `Template.parents` -- `-Yretain-trees`
        // doesn't put it in THIS class's own primary constructor body at
        // all). It had to be reverted: searching every constructed
        // object's enclosing top-level unit for a matching superclass call
        // (`localSuperCtorCall`, since removed) turned out to run for far
        // more constructions than intended -- essentially any `new
        // SomeClass(...)` where `SomeClass` extends anything with its own
        // constructor args, which is most of them -- and broke unrelated,
        // previously-working macro derivations (observed: upickle's own
        // `ReadWriter` derivation regressed to "Unexpected tree could not
        // be interpreted: This(Ident(Exclusive))"). Left as a known gap
        // rather than re-attempted broadly.
        // Common case: a case class's constructor params double as fields.
        bound.foreach((p, v) => instance.fields.getOrElseUpdate(p.name.toString, v))
        // `new Foo(args) { ... }` (anonymous-subclass instantiation, e.g.
        // cats' own `Eval.defer`: `new Eval.Defer[A](() => a) {}`): desugars
        // to a synthetic `$anon` class whose OWN primary constructor takes
        // NO value params at all -- the real args (`() => a`, meant for
        // `Defer`'s `thunk` field) live in the SUPERCLASS constructor call
        // instead, in `$anon`'s own `Template.parents` (`-Yretain-trees`
        // never puts them in `$anon`'s own trivial ctor body -- same gap
        // `moduleSuperCtorCall` above works around for `object Foo extends
        // Bar(args)`, reused here for a `$anon` class instead of a module
        // class). Narrowly scoped to anonymous classes ONLY: a plain named
        // class always has its own real ctor body already handling this
        // correctly via `bound` above. A previous, broader attempt here (for
        // *every* `new SomeClass(args)`, not just anonymous ones) regressed
        // unrelated, already-working derivations (upickle's `ReadWriter`,
        // see the reverted-fix note above) and was reverted; restricting to
        // `isAnonymousClass` can't touch those, since a named class's
        // instantiation never reaches this branch at all.
        // Also a NAMED class with a superclass (anywhere up its superclass
        // chain) exposing constructor-param fields (`class TransformerMacros(q:
        // Quotes) extends PlatformBridge(q)`, `class PlatformBridge(q) extends
        // MacroCommonsScala3(using q)`, `MacroCommonsScala3(using val quotes:
        // Quotes)`): the ancestor's `quotes` accessor would otherwise read
        // back `null`, as nothing ever runs the parent constructor calls.
        // Gated on such a field actually existing (a plain parent whose ctor
        // args are private/local is never read back, and is exactly the broad
        // case that regressed upickle, see above), and `getOrElseUpdate`
        // below never overrides a field already bound.
        val ancestorExposesParamFields =
          !fn.owner.isAnonymousClass && fn.owner.isClass &&
            fn.owner.asClass.baseClasses.tail.exists { ps =>
              ps.isClass && !ps.is(Trait) && !ps.is(JavaDefined) && ps != defn.ObjectClass && ps != defn.AnyClass &&
                // `evidence$N` (a context bound's `ClassTag`/`Type`, e.g.
                // hearth's `MacroExtension[Macro: ClassTag]`) is private too,
                // but later read back by the parent's own methods.
                ps.asClass.paramAccessors.exists(a => a.isTerm && a.is(ParamAccessor) && (!a.isAllOf(PrivateLocal) || a.name.toString.startsWith("evidence$")))
            }
        // Runs one class's superclass-constructor call (found in its own
        // `Template.parents`) and stashes the evaluated args under the
        // parent's param names, then does the same for the parent itself.
        def bindSuperCtorFields(cls: Symbol, env0: Env, depth: Int): Unit =
          val superCall = moduleSuperCtorCall(cls)
          if debugEnabled then
            Console.err.println(s"[anonSuperCtor] cls=$cls superCall=${superCall.map(_.show)}")
          superCall.foreach { parent =>
            val (leadingStats, callTree) = parent match
              case Block(stats, expr) => (stats, expr)
              case other => (Nil, other)
            leadingStats.foreach(interpretTree(_)(using env0))
            callTree match
              case Call(superFn, superArgss) if superFn.symbol.isConstructor =>
                // `paramSymss` includes the class's own type-parameter list
                // too (e.g. `[A]` on `Defer[A]`'s constructor) -- `superArgss`
                // (from `Call`, whose `TypeApply` case discards type args
                // entirely, see `Call0`) only ever has TERM argument lists,
                // so keep only the term param symbols to line the two up.
                val superParams = superFn.symbol.denot.paramSymss.flatten.filter(_.isTerm)
                val superRawArgs = superArgss.flatten
                val superBound = bindNonErased(superParams, superRawArgs)(using env0)
                if debugEnabled then
                  Console.err.println(s"[anonSuperCtor] superParams=$superParams superRawArgs=$superRawArgs superBound=$superBound")
                superBound.foreach((p, v) => instance.fields.getOrElseUpdate(p.name.toString, v))
                val parentCls = superFn.symbol.owner
                // A JDK exception class as the parent (`class E(m: String) extends Exception(m)`):
                // its message and cause, for `throwableCall`.
                if parentCls.is(JavaDefined) && parentCls.derivesFrom(defn.ThrowableClass) then
                  superBound.map(_._2).foreach {
                    case m: String => instance.fields.getOrElseUpdate(ThrowableMessageField, m)
                    case c: Throwable => instance.fields.getOrElseUpdate(ThrowableCauseField, c)
                    case c: InterpretedInstance if c.cls.derivesFrom(defn.ThrowableClass) => instance.fields.getOrElseUpdate(ThrowableCauseField, c)
                    case _ =>
                  }
                if depth < 16 && (ancestorExposesParamFields || programMode) then
                  if parentCls.isClass && !parentCls.is(JavaDefined) && parentCls != defn.ObjectClass then
                    bindSuperCtorFields(parentCls, superBound.foldLeft(env0)((e, pv) => e.updated(pv._1, pv._2)), depth + 1)
              case _ =>
                if debugEnabled then
                  Console.err.println(s"[anonSuperCtor] callTree did not match Call-with-constructor: ${callTree.getClass} ${callTree.show}")
          }
        // A whole program (`programMode`) runs every parent constructor call: there is no macro
        // derivation to keep the narrower behaviour for.
        if fn.owner.isAnonymousClass || ancestorExposesParamFields || programMode then
          bindSuperCtorFields(fn.owner, withParams, 0)
        instance
      case _ if rawArgs.forall(_.isEmpty) =>
        // No retained constructor body and nothing to bind anyway (typeclass
        // "evidence" instances like `new PrimitiveFromExpr[T]()`): the value
        // itself is inert as far as our intrinsics are concerned (none of
        // them inspect a FromExpr/ToExpr instance's identity, only the real
        // Quotes/Expr values passed alongside it) -- see docs/findings.md.
        ModuleValue(fn.owner)
      case _ => notInterpretable(fn)

  /** Finds the `Template` for class `target` inside `-Yretain-trees`'s
   *  whole-compilation-unit `rootTree` (shared/cached per source file, not
   *  per symbol -- `rootTree` on any symbol from the same file returns the
   *  same tree, so callers must search it for the symbol they want).
   *
   *  Recurses into method/val bodies (`Block`s, `DefDef`/`ValDef` rhs'es),
   *  not just nested class-body members -- needed to find `target` when
   *  it's a synthetic anonymous class declared LOCALLY inside some
   *  method's body (e.g. cats' own `Eval.defer`: `new Eval.Defer[A](() =>
   *  a) {}` desugars to a local `final class $anon() extends
   *  Eval.Defer[A](...) {}` inside `defer`'s own method body, not a
   *  class-body member anywhere) -- the original, member-only traversal
   *  here always returned `None` for those (confirmed via
   *  `SCALINO_INTERP_DEBUG`: every anonymous-class super-ctor lookup came back
   *  empty across a real macro-heavy test run). Anonymous-class callers
   *  gate this by `isAnonymousClass` first (see `interpretNewFromTree`),
   *  so this broader traversal only ever runs for that narrow case, not
   *  for every construction (the previous, reverted broader fix here --
   *  see `interpretNewFromTree`'s own note -- ran unconditionally instead).
   */
  private def findTemplate(tree: Tree, target: Symbol): Option[Template] = tree match
    case PackageDef(_, stats) => stats.iterator.map(findTemplate(_, target)).collectFirst { case Some(t) => t }
    case td: TypeDef if td.symbol == target =>
      td.rhs match
        case t: Template => Some(t)
        case _ => None
    case td: TypeDef =>
      td.rhs match
        case t: Template => findTemplate(t, target)
        case _ => None
    case t: Template =>
      t.body.iterator.map(findTemplate(_, target)).collectFirst { case Some(x) => x }
    case vd: ValOrDefDef => findTemplate(vd.rhs, target)
    case Block(stats, expr) => (stats.iterator ++ Iterator.single(expr)).map(findTemplate(_, target)).collectFirst { case Some(t) => t }
    // Anywhere else in an expression: a match case, an `if`, an argument (skunk's
    // `case pat(s) => Right(new Identifier(s) {})`).
    case _ =>
      tree.filterSubTrees { case td: TypeDef => td.symbol == target; case _ => false } match
        case (td: TypeDef) :: _ => td.rhs match
          case t: Template => Some(t)
          case _ => None
        case _ => None

  /** `object Foo extends Foo(a, b, ...)` (a common "default instance"
   *  pattern for config-like case classes, e.g. jsoniter-scala's
   *  `CodecMakerConfig`): the real field values live in this super
   *  constructor call, in the module class's own `Template.parents` -- NOT
   *  in `Symbol.defTree` for the module, its module class, or even its
   *  primary constructor (all empty; `-Yretain-trees` doesn't populate
   *  `defTree` for a class's template/parents, only for method/val bodies).
   *  `ClassSymbol#rootTree` is the one accessor that still exposes it.
   */
  /** A parent that's a constructor call, possibly `Block`-wrapped (when its
   *  args need helper locals computed first, e.g. an implicit conversion
   *  applied to one of them -- jsoniter-scala's `CodecMakerConfig` default
   *  instance has exactly this shape). Excludes a bare `java.lang.Object`
   *  super call: essentially *every* class's `parents.head` is one (the
   *  implicit default superclass whenever nothing else is extended, e.g.
   *  `object View extends IterableFactory[View]`, whose only *class* parent
   *  is `Object`), and it carries no data worth special-casing -- if it were
   *  matched here, `moduleSuperCtorCall` would interpret it as the module's
   *  own value, discarding the module's real identity for a bare `new
   *  Object()` (observed: broke `View.from(...)` dispatch, since the
   *  receiver silently became an empty `Object` instead of `ModuleValue(View)`).
   */
  private def constructorCallParent(t: Tree)(using Context): Boolean = t match
    case Block(_, expr) => constructorCallParent(expr)
    case Call(fn, _) => fn.symbol.isConstructor && fn.symbol.owner != defn.ObjectClass
    case _ => false

  /** `moduleSuperCtorCall` per class, for this macro expansion: it searches the whole
   *  compilation-unit tree of the top-level class, on every `new` and module access.
   */
  private val moduleSuperCtorCallCache = mutable.HashMap.empty[Symbol, Option[Tree]]

  private def moduleSuperCtorCall(moduleClass: Symbol)(using Context): Option[Tree] =
    moduleSuperCtorCallCache.getOrElseUpdate(moduleClass, moduleSuperCtorCall0(moduleClass))

  private def moduleSuperCtorCall0(moduleClass: Symbol)(using Context): Option[Tree] =
    // `ClassSymbol#rootTree` only ever returns a real tree for a TOP-LEVEL
    // class (its own doc comment says so outright; a `TreeProvider` is only
    // ever wired up for those during TASTy loading) -- for a synthetic LOCAL
    // anonymous class (declared inside some method body, e.g. cats' own
    // `Eval.defer`: `new Eval.Defer[A](() => a) {}`) it's unconditionally
    // `EmptyTree`, confirmed via `SCALINO_INTERP_DEBUG` (every anonymous-class
    // lookup came back `root.isEmpty=true`, so `findTemplate` never even
    // got a tree to search). `topLevelClass` walks up to the nearest real
    // top-level class/module (here, `object Eval`) instead, whose OWN
    // `rootTree` genuinely is populated -- `findTemplate`'s own `Block`/
    // `ValOrDefDef` recursion (see its doc) then finds the local class's
    // `TypeDef` inside that. A no-op for the original module-class use case
    // (already top-level, so `topLevelClass` returns the same symbol).
    val root = moduleClass.topLevelClass.asClass.rootTree
    if debugEnabled then
      Console.err.println(s"[moduleSuperCtorCall] cls=$moduleClass topLevelClass=${moduleClass.topLevelClass} root.isEmpty=${root.isEmpty} root.getClass=${root.getClass.getSimpleName}")
    if root.isEmpty then None
    else
      val found = findTemplate(root, moduleClass)
      if debugEnabled then
        Console.err.println(s"[moduleSuperCtorCall] findTemplate found=${found.isDefined}")
      found.flatMap(_.parents.find(constructorCallParent))

  /** Generalizes the `CodecMakerConfig`/`moduleSuperCtorCall` trick above to
   *  *any* def/val: `Symbol.defTree` is only ever populated for symbols
   *  compiled in the current run (see `Symbols.scala`'s `retainsDefTree`) --
   *  it is NEVER filled in by cross-module TASTy unpickling, no matter what
   *  flags the *dependency* was compiled with. But ordinary TASTy already
   *  pickles full method/val bodies regardless of `-Yretain-trees`, and
   *  `ClassfileLoader`/`TastyLoader` (`SymbolLoaders.scala`) wire a lazy
   *  `TreeProvider` onto every top-level class/module loaded from the
   *  classpath whenever *this* run passes `-Yretain-trees` (or
   *  `-from-tasty`) -- `mayLoadTreesFromTasty` -- independent of the
   *  dependency's own compile flags. So for any external symbol we can walk
   *  up to its enclosing top-level class, force that unpickling via
   *  `rootTreeContaining`, and search the whole compilation-unit tree for
   *  the matching member -- no need to special-case a growing list of
   *  individual stdlib/dependency methods one at a time.
   */
  /** A reference to a synthesized `given Type[X]` evidence for a quote
   *  type-pattern's bound type variable (e.g. `ft$given1` in
   *  `genNullValue[ft](...)(ft$given1, x$6)`, from `case '[ft] => ...`):
   *  the `QuotePatterns` phase (which would normally synthesize this val's
   *  real body) hasn't run yet on this retained tree, so its own
   *  `defTree`/`InlineProxy` fallback has nothing to interpret. But a
   *  `Type[X]` instance and a raw `TypeRepr` are the same value in this
   *  interpreter's model (see `TypeReprMethods`/`TreeMethods.asType`), and
   *  `X`'s own symbol is already bound (to that same raw `Type`) by the
   *  `QuotePattern` match above -- so just look that binding up again by
   *  `X`'s symbol instead of needing a real initializer tree at all.
   */
  private def quotedTypeGivenValue(sym: Symbol)(using Env): Option[Object] =
    sym.info match
      case AppliedType(tycon, (arg: Type) :: Nil) if tycon.typeSymbol == defn.QuotedTypeClass =>
        env.get(arg.typeSymbol)
      case _ => None

  /** `Trait$$super$method` (e.g. `scala$collection$SeqOps$$super$sizeCompare`):
   *  the JVM-level accessor Scala's own compiler generates for a qualified
   *  `super[Trait].method(...)` call, since trait super-calls need explicit
   *  disambiguation at the bytecode level. It's compiler-synthesized (no
   *  retained source, ever) but always means the same thing: whatever
   *  `method` implementation the class linearization would reach by
   *  looking *past* `Trait` -- exactly `SymDenotation#superSymbolIn`.
   *  Using ordinary virtual dispatch (`overridingSymbol`) here instead
   *  would find the *same* override the super-call exists to skip past,
   *  causing infinite recursion the first time such an override calls its
   *  own super-accessor.
   */
  /** The receiver's real dotc class symbol, for virtual dispatch (choosing
   *  the most-derived override of a statically-resolved `fn`) -- covers our
   *  own `InterpretedInstance`/`ModuleValue` wrappers directly, and a fixed,
   *  small set of real stdlib collection types a macro's interpreted code
   *  may build directly as real host objects (via `interpretCollectionFactory`
   *  or a real library method like `SeqOps#zipAll` returning a real
   *  `View.ZipAll`). `isInstanceOf` against this fixed set is a compile-time
   *  type test against classes this file already statically depends on --
   *  not reflection (no `getClass`, no name-based lookup).
   */
  private def receiverConcreteClass(receiver: Object)(using Context): Symbol = receiver match
    case inst: InterpretedInstance => inst.cls
    case ModuleValue(moduleClass) => moduleClass
    case _: List[Object @unchecked] => defn.ListClass
    case _: Vector[Object @unchecked] => requiredClass("scala.collection.immutable.Vector")
    case _: mutable.ArrayBuffer[Object @unchecked] => requiredClass("scala.collection.mutable.ArrayBuffer")
    case _: mutable.HashSet[Object @unchecked] => requiredClass("scala.collection.mutable.HashSet")
    case _: scala.collection.immutable.Set[Object @unchecked] => requiredClass("scala.collection.immutable.Set")
    case _: scala.collection.immutable.VectorMap[Object @unchecked, Object @unchecked] => requiredClass("scala.collection.immutable.VectorMap")
    case _: scala.collection.immutable.ListMap[Object @unchecked, Object @unchecked] => requiredClass("scala.collection.immutable.ListMap")
    case _: scala.collection.immutable.Map[Object @unchecked, Object @unchecked] => requiredClass("scala.collection.immutable.Map")
    case _: mutable.Map[Object @unchecked, Object @unchecked] => requiredClass("scala.collection.mutable.Map")
    case _: scala.collection.immutable.Seq[Object @unchecked] => defn.SeqClass
    case _ => NoSymbol

  /** Extracts `arity` sub-values from a value known to have that many
   *  fields/elements -- a real host `Product` (e.g. a real tuple, or any
   *  other genuine Scala tuple/case-class value already flowing through as
   *  a real object) reads off its own `productElement`s directly; one of
   *  our own `InterpretedInstance`s (a user case class built via
   *  `interpretNewFromTree`, which does NOT implement the real
   *  `scala.Product` interface) reads its case-accessor fields in declared
   *  order instead (same lookup the `InterpretedInstance` `productElement`
   *  intrinsic, below, already uses). Shared between `matchPattern`'s
   *  generic case-class `UnApply` support and any other real-tuple-shaped
   *  extraction (e.g. `Map(k -> v, ...)` construction).
   */
  private def productElements(v: Object, arity: Int)(using Context): Option[List[Object]] = v match
    case p: Product if p.productArity == arity =>
      Some((0 until arity).map(i => p.productElement(i).asInstanceOf[Object]).toList)
    // The case class may be a base class: `given Context.Total(...)` (ducktape) is an object
    // extending the case class `Total`, matched with `case Context.Total(_, _)`.
    case inst: InterpretedInstance if inst.cls.isClass =>
      val caseCls = inst.cls.asClass.baseClasses.find(_.is(Case)).getOrElse(inst.cls)
      val caseFields = caseCls.asClass.classDenot.paramAccessors.filter(_.is(CaseAccessor))
      // A field the instance doesn't hold under the case class's name: not that shape.
      if caseFields.size != arity then None
      else
        val values = caseFields.map(f => inst.fields.get(f.name.toString))
        if values.forall(_.isDefined) then Some(values.map(_.get)) else None
    case _ => None

  /** A `(k, v)` pair, tolerating a `k -> v` built as our own
   *  `InterpretedInstance` instead of a real `scala.Tuple2` (see
   *  `productElements`) -- used wherever real stdlib source (interpreted,
   *  not a JDK-native leaf) hands back a "pair" that a JDK-native/host
   *  collection-building intrinsic then needs as a real tuple, e.g.
   *  `Map(...)`'s own construction below. Falls back to the original
   *  direct cast (same crash it always would have) if the value is
   *  genuinely neither shape.
   */
  private def asObjectPair(v: Object)(using Context): (Object, Object) =
    productElements(v, 2) match
      case Some(List(a, b)) => (a, b)
      case _ => v.asInstanceOf[(Object, Object)]

  private def superAccessorTarget(fn: Symbol, concreteCls: Symbol)(using Context): Option[Symbol] =
    val marker = "$$super$"
    val nameStr = fn.name.toString
    if !nameStr.contains(marker) then None
    else
      val realName = nameStr.substring(nameStr.lastIndexOf(marker) + marker.length).toTermName
      val ownerMember = fn.owner.info.member(realName).suchThat(m => m.is(Method) && m.signature == fn.signature).symbol
      // `superSymbolIn`'s own precondition ("`this.owner` is in the base
      // class sequence of `base`") isn't always true here -- when it isn't,
      // its `dropWhile(owner != _)` silently consumes the *whole* list
      // instead of finding it, and the following `.tail` throws on the
      // empty result. Check it explicitly and fall back (to the ordinary
      // `overridingSymbol`/linearization-scan path in the caller) instead
      // of crashing.
      if !ownerMember.exists || !concreteCls.asClass.baseClasses.contains(ownerMember.owner) then None
      else
        val target = ownerMember.superSymbolIn(concreteCls.asClass)
        if target.exists then Some(target) else None

  /** Converts an interpreted list value to a real `List[Object]`, whether
   *  it's already a real host `Seq` (e.g. built via `List(...)`, which goes
   *  through `interpretCollectionFactory`) or a chain of `InterpretedInstance`
   *  `::` cells (built via direct cons syntax, deliberately NOT a real host
   *  object -- see `newStdlibCollection`, `ListBuffer` mutates a cell's
   *  `next` field directly). Needed wherever downstream code (ours, e.g.
   *  `ApplyModule.apply`, or interpreted library code) structurally expects
   *  a real `List`.
   */
  /** A varargs/array argument value as a `List` (host `Array`, `Seq`). */
  private def asArrayLike(v: Object): List[Object] = v match
    case a: Array[Object] @unchecked => a.toList
    case s: scala.collection.Seq[Object @unchecked] => s.toList
    case other if other != null && other.getClass.isArray => (0 until java.lang.reflect.Array.getLength(other)).map(java.lang.reflect.Array.get(other, _)).toList
    case _ => Nil

  private def asObjectList(v: Object): List[Object] = v match
    case s: scala.collection.Seq[Object @unchecked] => s.toList
    case inst: InterpretedInstance if inst.cls.name.toString == "::" =>
      inst.fields("head") :: asObjectList(inst.fields("next"))
    case _ => Nil

  /** Whether calls to inline method `sym` have to be inlined to mean anything: a macro, or a body
   *  with an inline match or `if`, or a `scala.compiletime` operation. Other inline methods
   *  (`Option.getOrElse`) run as ordinary methods.
   */
  private def expandsWhenInlined(sym: Symbol): Boolean =
    expandsWhenInlinedCache.getOrElseUpdate(sym,
      sym.is(Macro) || (resolveExternalDefTree(sym) match
        case ddef: DefDef if !ddef.rhs.isEmpty =>
          ddef.rhs.existsSubTree {
            case _: dotty.tools.dotc.ast.Trees.InlineMatch[?] | _: dotty.tools.dotc.ast.Trees.InlineIf[?] => true
            case t: (Apply | TypeApply | Ident | Select) =>
              val s = t.symbol
              s.exists && s.maybeOwner.exists && s.maybeOwner.fullName.toString == "scala.compiletime.package$package"
            case _ => false
          }
        case _ => false))
  private val expandsWhenInlinedCache = mutable.HashMap.empty[Symbol, Boolean]

  /** A `List[Tree]` argument of a reflect API call, as a real list of trees (see `asObjectList`). */
  private def treeList(v: Object): List[Tree] = asObjectList(v).asInstanceOf[List[Tree]]

  /** Materializes anything that behaves like a collection into a real host
   *  `Seq[Object]` -- needed wherever downstream code (ours, e.g.
   *  `IterableFactory#from`, or interpreted library code) structurally
   *  needs one. Real host `Seq`/`Option` and a `::`/`Nil` chain built by
   *  interpretation (`asObjectList`'s own cases) are immediate; anything
   *  else is assumed to be an `InterpretedInstance` for a lazy view built
   *  by interpreting real stdlib source (e.g. `View.Collect`/`View.ZipAll`,
   *  from `.collect`/`.zipAll` -- observed via upickle's own derivation
   *  macro and porcupine's `sql"..."` respectively): drained via its own
   *  real `iterator`/`hasNext`/`next` methods, called through this same
   *  interpreter (real retained source, just not something host Scala can
   *  iterate directly since the receiver isn't a real collection object).
   *  This whole method exists as a workaround for call sites (like
   *  `IterableFactory#from`, see `interpretCollectionFactory`) where `fn`'s
   *  own override resolution fails to find the receiver's concrete
   *  implementation and falls back to an abstract, uninterpretable
   *  declaration -- draining in place here sidesteps needing to fix that
   *  resolution generally.
   */
  private def forceIterable(v: Object)(using Env): scala.collection.Seq[Object] = v match
    case s: scala.collection.Seq[Object @unchecked] => s
    case o: Option[Object @unchecked] => o.toSeq
    // Any other real host collection/iterator (`Set`, `Map`, `Iterator`, `View`, ...).
    case it: IterableOnce[Object @unchecked] => it.iterator.toList
    case inst: InterpretedInstance if inst.cls.name.toString == "::" => asObjectList(inst)
    case inst: InterpretedInstance =>
      val iteratorSym = requiredClass("scala.collection.Iterable").requiredMethod("iterator")
      val hasNextSym = requiredClass("scala.collection.Iterator").requiredMethod(nme.hasNext)
      val nextSym = requiredClass("scala.collection.Iterator").requiredMethod(nme.next)
      val it = interpretInstanceCall(inst, iteratorSym, Nil, pos)
      val buf = mutable.ListBuffer.empty[Object]
      while asBoolean(interpretInstanceCall(it, hasNextSym, Nil, pos)) do
        buf += interpretInstanceCall(it, nextSym, Nil, pos)
      buf.toList
    case _ => Nil

  /** The TASTy name table (`DottyUnpickler#mightContain`) only indexes plain
   *  `SimpleName`s -- a *derived* name (`NameKinds`' prefix/suffix-tagged
   *  wrappers: `inline$foo` inline accessors, `foo$default$1` default
   *  getters, `super$foo` superaccessors, ...) is stored as its own table
   *  entry kind, never as a flattened literal string, so `rootTreeContaining`
   *  called with the *displayed* name (`sym.name.toString`, which DOES
   *  include the `inline$`/`$default$N`/etc decoration) always misses --
   *  `mightContain` binary-searches an array of only-ever-`SimpleName`
   *  strings and a derived name's `toString` was never one of the entries
   *  put there. Unwrapping to the innermost real `SimpleName` (what the
   *  pickler actually indexed) makes the pre-filter hint match again; the
   *  actual lookup below (`findDefTree`) still matches by exact symbol
   *  identity, so this only fixes the *hint*, not correctness of the result.
   */
  private def rootTreeSearchName(name: Name): String = name match
    case n: SimpleName => n.toString
    case n: DerivedName => rootTreeSearchName(n.underlying)
    case n: TypeName => rootTreeSearchName(n.toTermName)
    case _ => name.toString

  /** Local classes met while interpreting blocks, by (possibly re-owned) class symbol. */
  private val localClassTrees = mutable.Map.empty[Symbol, TypeDef]

  /** Bodies of JDK classes from scala-native's javalib TASTy, see `JavalibOverlay`. */
  private lazy val javalibOverlay: Option[JavalibOverlay] = JavalibOverlay.fromSettings()

  /** `String` and boxed-primitive receivers: see `HostValueCalls`. */
  private def hostValueCall(receiver: Object, fn: Symbol, args: List[Object]): Option[Object] =
    receiver match
      case s: String => HostValueCalls.string(s, fn.name.toString, args)
      case r: java.util.Random => HostValueCalls.random(r, fn.name.toString, args)
      // A static Java method reached with its module as the receiver (see `interpretJavaReflectionIntrinsic`'s call site).
      case _: ModuleValue => hostResourceStatic(fn, args)
      case _ =>
        val r = if args.isEmpty then HostValueCalls.numericConversion(receiver, fn.name.toString) else None
        if r.isDefined then r else HostResourceCalls.instance(receiver, fn.name.toString, args)

  /** The macro class loader's stand-in (see `HostResourceCalls`). */
  private lazy val classpathLoader = HostResourceCalls.ClasspathLoader(ctx.settings.classpath.value)

  private def hostResourceStatic(fn: Symbol, args: List[Object]): Option[Object] =
    if fn.owner.is(JavaDefined) then
      val owner = fn.owner.fullName.toString.stripSuffix("$")
      if owner == "java.util.ResourceBundle" && fn.name.toString == "getBundle" then
        args.headOption.collect { case baseName: String => HostResourceCalls.bundle(classpathLoader, baseName) }.flatten
      else HostResourceCalls.static(owner, fn.name.toString, args)
    else None

  /** An interpreted instance of a javalib class whose `toString` has a real body. */
  private def hasJavalibToString(receiver: Object)(using Context): Boolean = receiver match
    case inst: InterpretedInstance if javalibOverlay.exists(_.isShadow(inst.cls)) =>
      val m = inst.cls.info.member(nme.toString_).suchThat(_.is(Method)).symbol
      m.exists && m.owner != defn.ObjectClass && !resolveExternalDefTree(m).isEmpty
    case _ => false

  private def resolveExternalDefTree(sym: Symbol)(using Context): Tree =
    if !sym.defTree.isEmpty then sym.defTree
    else if javalibOverlay.exists(o => o.isShadow(sym) || (sym.is(JavaDefined) && !o.treeFor(sym).isEmpty)) then
      val t = javalibOverlay.get.treeFor(sym)
      t
    else if sym.maybeOwner.exists && localClassTrees.contains(sym.owner) && findDefTree(localClassTrees(sym.owner), sym).isDefined then
      findDefTree(localClassTrees(sym.owner), sym).get
    else
      val top = sym.topLevelClass
      if top.exists && top.isClass then
        val root = top.asClass.rootTreeContaining(rootTreeSearchName(sym.name))
        if root.isEmpty then tpd.EmptyTree
        else findDefTree(root, sym).getOrElse(tpd.EmptyTree)
      else tpd.EmptyTree

  /** Searches a whole-compilation-unit tree (from `rootTreeContaining`) for
   *  the `DefDef`/`ValDef` defining `target`, descending through packages,
   *  nested classes/objects (`Template.constr` for the primary constructor,
   *  then `Template.body` for everything else), and blocks.
   */
  private def findDefTree(tree: Tree, target: Symbol): Option[Tree] = tree match
    case (_: DefDef | _: ValDef) if tree.symbol == target => Some(tree)
    case PackageDef(_, stats) => stats.iterator.map(findDefTree(_, target)).collectFirst { case Some(t) => t }
    case td: TypeDef =>
      td.rhs match
        case t: Template =>
          if t.constr.symbol == target then Some(t.constr)
          else t.body.iterator.map(findDefTree(_, target)).collectFirst { case Some(t) => t }
        case _ => None
    case Block(stats, expr) => (stats :+ expr).iterator.map(findDefTree(_, target)).collectFirst { case Some(t) => t }
    case _ => None

  private def interpretModuleAccess(fn: Symbol)(using env: Env): Object =
    wellKnownSingleton(fn).getOrElse {
      moduleSuperCtorCall(fn.moduleClass) match
        // Reuse ordinary expression interpretation (Block-of-locals, then a
        // `new` call) rather than re-extracting args by hand -- it already
        // knows how to bind the block's locals and run the constructor call.
        //
        // NOTE: this builds a SEPARATE instance of the superclass itself,
        // not one bound as `fn.moduleClass`'s own `this` -- so a `self`-style
        // alias the superclass captures (e.g. `scala.runtime
        // .ClassValueCompat`'s own `self =>`) resolves to that throwaway
        // instance, not this module, and virtual dispatch on it (e.g.
        // `computeValue`) won't find this module's own override. A more
        // correct fix was tried (running the superclass constructor against
        // an `InterpretedInstance` bound as `fn.moduleClass` itself) but had
        // to be reverted: it made EVERY module access whose class extends
        // some superclass with real constructor args return a real
        // `InterpretedInstance` instead of `ModuleValue` -- a far bigger
        // blast radius than intended, which broke unrelated, previously-
        // working macro derivations (observed: upickle's own `ReadWriter`
        // derivation regressed to a `StackOverflowError`). Left as a known
        // gap rather than re-attempted broadly EXCEPT for this one, curated,
        // well-known JDK-compat shim class (not user code, so no unrelated
        // module can be affected): a module extending `ClassValueCompat`
        // directly (e.g. `scala.reflect.ClassTag`'s own private `cache`
        // object) genuinely NEEDS its virtual `computeValue` override
        // reachable -- there's no other correct behavior here at all, since
        // `computeValue` is abstract on `ClassValueCompat` itself and only
        // ever gets a real body from a module like this overriding it
        // (reached through http4s's `uri"..."` literal macro's own
        // `ClassTag`-caching call chain). Scoped by the super-called class
        // itself (not by `fn.moduleClass`'s name/shape), so it can't
        // silently start matching some unrelated module.
        case Some(parentTree)
            if (parentTree match { case Block(_, e) => e; case t => t }) match {
              case Call(superFn, _) => superFn.symbol.isConstructor && superFn.symbol.owner == requiredClass("scala.runtime.ClassValueCompat")
              case _ => false
            } =>
          val instance = InterpretedInstance(fn.moduleClass, env)
          val withThis = bindThis(env, fn.moduleClass, instance)
          val (leadingStats, callTree) = parentTree match
            case Block(stats, expr) => (stats, expr)
            case other => (Nil, other)
          leadingStats.foreach(interpretTree(_)(using withThis))
          callTree match
            case Call(superFn, superArgss) =>
              val superParams = superFn.symbol.denot.paramSymss.flatten.filter(_.isTerm)
              val superRawArgs = superArgss.flatten
              bindNonErased(superParams, superRawArgs)(using withThis)
                .foreach((p, v) => instance.fields.getOrElseUpdate(p.name.toString, v))
            case _ =>
          instance
        // An object extending an ABSTRACT class with no constructor arguments
        // (`case object BeanAware extends TransformedNamesComparison`): the
        // parent's instance carries nothing the module needs, and handing it
        // back as the module's value would lose the object's own members
        // (every call would then dispatch on the abstract parent).
        case Some(parentTree)
            if (parentTree match { case Block(Nil, e) => e; case t => t }) match
              case Call(superFn, superArgss) =>
                superFn.symbol.isConstructor && superFn.symbol.owner.is(Abstract) && superArgss.flatten.forall(_.isEmpty)
              case _ => false =>
          ModuleValue(fn.moduleClass)
        // An object implementing an abstract member of its parent (fansi's `object Color extends
        // ColorCategory(...) { val all = ... }`, read by `ColorCategory`'s own `lookupAttrTable`):
        // the parent's separate instance would answer `null` for it. Build one instance of the
        // module class itself, memoized for this expansion, running the parent constructor calls.
        case Some(_) if implementsParentDeferred(fn.moduleClass) =>
          val modCls = fn.moduleClass.asClass
          moduleInstances.get(modCls) match
            case Some(inst) => inst
            case None =>
              val created = InterpretedInstance(modCls, emptyEnv)
              moduleInstances(modCls) = created
              try interpretNewFromTree(modCls.primaryConstructor, Nil, modCls.typeRef, created)(using emptyEnv)
              catch
                case t: Throwable =>
                  moduleInstances.remove(modCls)
                  throw t
              created
        case Some(parentTree) => interpretTree(parentTree)
        case None => ModuleValue(fn.moduleClass)
    }

  /** Module instances built by `interpretModuleAccess`, for this macro expansion. */
  private val moduleInstances = mutable.HashMap.empty[Symbol, InterpretedInstance]

  /** Whether the module class declares a member overriding an abstract member of a parent class. */
  private def implementsParentDeferred(moduleClass: Symbol)(using Context): Boolean =
    moduleClass.isClass && moduleClass.info.decls.exists { d =>
      d.isTerm && !d.isConstructor && d.allOverriddenSymbols.exists(o => o.is(Deferred) && !o.owner.is(Trait))
    }

  /** `java.lang.Byte.TYPE`/etc: real JDK-native `Class<Byte>` constants for
   *  the primitive types (used by reflection-driven code, e.g.
   *  `ArrayBuilder`'s dispatch on `tag.runtimeClass`) -- no Scala source,
   *  ever. Represented as the matching dotc primitive `Type`, the same
   *  convention `classOf[T]`/`Class#isPrimitive` already use here, so `==`
   *  comparisons against a real `ClassTag#runtimeClass` (also a `Type`)
   *  just work.
   */
  private def javaPrimitiveTypeConstant(sym: Symbol)(using Context): Option[Object] =
    if sym.name.toString != "TYPE" then None
    else
      sym.owner match
        case o if o == defn.BoxedByteModule.moduleClass => Some(defn.ByteType)
        case o if o == defn.BoxedShortModule.moduleClass => Some(defn.ShortType)
        case o if o == defn.BoxedCharModule.moduleClass => Some(defn.CharType)
        case o if o == defn.BoxedIntModule.moduleClass => Some(defn.IntType)
        case o if o == defn.BoxedLongModule.moduleClass => Some(defn.LongType)
        case o if o == defn.BoxedFloatModule.moduleClass => Some(defn.FloatType)
        case o if o == defn.BoxedDoubleModule.moduleClass => Some(defn.DoubleType)
        case o if o == defn.BoxedBooleanModule.moduleClass => Some(defn.BooleanType)
        case o if o == defn.BoxedUnitModule.moduleClass => Some(defn.UnitType)
        case _ => None

  /** `java.lang.{Integer,Long,...}.{MIN_VALUE,MAX_VALUE}`: real JDK-native
   *  static constants, no Scala source ever -- e.g. ip4s's own literal
   *  macros (`port"..."`, hand-parsing digits) bounds-check against
   *  `Integer.MIN_VALUE`/`MAX_VALUE` directly.
   */
  private def javaBoxedConstant(sym: Symbol)(using Context): Option[Object] =
    val ownerName = sym.owner.name.toString.stripSuffix("$")
    if !sym.owner.is(JavaDefined) then None
    else (ownerName, sym.name.toString) match
      case ("Integer", "MIN_VALUE") => Some(Int.box(Integer.MIN_VALUE))
      case ("Integer", "MAX_VALUE") => Some(Int.box(Integer.MAX_VALUE))
      case ("Long", "MIN_VALUE") => Some(java.lang.Long.valueOf(java.lang.Long.MIN_VALUE))
      case ("Long", "MAX_VALUE") => Some(java.lang.Long.valueOf(java.lang.Long.MAX_VALUE))
      case ("Byte", "MIN_VALUE") => Some(java.lang.Byte.valueOf(java.lang.Byte.MIN_VALUE))
      case ("Byte", "MAX_VALUE") => Some(java.lang.Byte.valueOf(java.lang.Byte.MAX_VALUE))
      case ("Short", "MIN_VALUE") => Some(java.lang.Short.valueOf(java.lang.Short.MIN_VALUE))
      case ("Short", "MAX_VALUE") => Some(java.lang.Short.valueOf(java.lang.Short.MAX_VALUE))
      case ("Character", "MIN_RADIX") => Some(Int.box(Character.MIN_RADIX))
      case ("Character", "MAX_RADIX") => Some(Int.box(Character.MAX_RADIX))
      case ("Character", "MIN_VALUE") => Some(Char.box(Character.MIN_VALUE))
      case ("Character", "MAX_VALUE") => Some(Char.box(Character.MAX_VALUE))
      case _ => None

  private def interpretStaticFieldAccess(sym: Symbol)(using Context): Object =
    // A `var` of an `object`: its current value lives in `moduleVars` (shared
    // with `Assign`), seeded from the initializer on first read.
    if sym.is(Mutable) && sym.owner.is(ModuleClass) then
      val r = moduleVars.getOrElseUpdate((sym.owner, sym.name.toString),
        resolveExternalDefTree(sym) match
          case vdef: ValDef if !vdef.rhs.isEmpty => interpretTree(vdef.rhs)(using emptyEnv)
          case _ => defaultValueOf(sym.info))
      r
    else
    staticFieldCache.getOrElseUpdate(sym,
      wellKnownSingleton(sym).orElse(javaPrimitiveTypeConstant(sym)).orElse(javaBoxedConstant(sym)).orElse(javaStaticFieldConstant(sym)).getOrElse {
        resolveExternalDefTree(sym) match
          case vdef: ValDef => interpretTree(vdef.rhs)(using emptyEnv)
          case _ => notInterpretable(sym)
      })

  /** A handful of common real JDK `public static final` fields -- no Scala
   *  source ever, so `resolveExternalDefTree` can never find a body -- read
   *  by evaluating the real Java field directly, same story as
   *  `interpretJavaReflectionIntrinsic`'s static methods just below.
   *  Curated by name as specific ones get exercised, not exhaustive.
   */
  private def javaStaticFieldConstant(sym: Symbol): Option[Object] =
    if sym.owner.is(JavaDefined) then
      sym.owner.name.toString.stripSuffix("$") match
        case "StandardCharsets" =>
          sym.name.toString match
            case "UTF_8" => Some(java.nio.charset.StandardCharsets.UTF_8)
            case "US_ASCII" => Some(java.nio.charset.StandardCharsets.US_ASCII)
            case "ISO_8859_1" => Some(java.nio.charset.StandardCharsets.ISO_8859_1)
            case "UTF_16" => Some(java.nio.charset.StandardCharsets.UTF_16)
            case "UTF_16BE" => Some(java.nio.charset.StandardCharsets.UTF_16BE)
            case "UTF_16LE" => Some(java.nio.charset.StandardCharsets.UTF_16LE)
            case _ => None
        case "Character" =>
          // `Character.MIN_VALUE`/`MAX_VALUE` -- e.g. cats-parse's own
          // `Parser.Impl.CharsRange(Char.MinValue, Char.MaxValue)` fast-path
          // check (reached through http4s's `uri"..."` literal macro).
          sym.name.toString match
            case "MIN_VALUE" => Some(Character.valueOf(Character.MIN_VALUE))
            case "MAX_VALUE" => Some(Character.valueOf(Character.MAX_VALUE))
            case _ => None
        case "Math" | "StrictMath" =>
          sym.name.toString match
            case "PI" => Some(java.lang.Double.valueOf(Math.PI))
            case "E" => Some(java.lang.Double.valueOf(Math.E))
            case _ => None
        case "MathContext" =>
          // `java.math.MathContext`'s preset constants (jsoniter-scala's
          // `BigDecimal` precision handling reads `DECIMAL128`).
          sym.name.toString match
            case "DECIMAL32" => Some(java.math.MathContext.DECIMAL32)
            case "DECIMAL64" => Some(java.math.MathContext.DECIMAL64)
            case "DECIMAL128" => Some(java.math.MathContext.DECIMAL128)
            case "UNLIMITED" => Some(java.math.MathContext.UNLIMITED)
            case _ => None
        case "RoundingMode" =>
          sym.name.toString match
            case "UP" => Some(java.math.RoundingMode.UP)
            case "DOWN" => Some(java.math.RoundingMode.DOWN)
            case "CEILING" => Some(java.math.RoundingMode.CEILING)
            case "FLOOR" => Some(java.math.RoundingMode.FLOOR)
            case "HALF_UP" => Some(java.math.RoundingMode.HALF_UP)
            case "HALF_DOWN" => Some(java.math.RoundingMode.HALF_DOWN)
            case "HALF_EVEN" => Some(java.math.RoundingMode.HALF_EVEN)
            case "UNNECESSARY" => Some(java.math.RoundingMode.UNNECESSARY)
            case _ => None
        // `java.util.concurrent.TimeUnit.MINUTES` & co: real JDK enum
        // constants (chimney's per-derivation timeout).
        case "TimeUnit" if sym.is(JavaDefined) =>
          sym.name.toString match
            case "NANOSECONDS" => Some(java.util.concurrent.TimeUnit.NANOSECONDS)
            case "MICROSECONDS" => Some(java.util.concurrent.TimeUnit.MICROSECONDS)
            case "MILLISECONDS" => Some(java.util.concurrent.TimeUnit.MILLISECONDS)
            case "SECONDS" => Some(java.util.concurrent.TimeUnit.SECONDS)
            case "MINUTES" => Some(java.util.concurrent.TimeUnit.MINUTES)
            case "HOURS" => Some(java.util.concurrent.TimeUnit.HOURS)
            case "DAYS" => Some(java.util.concurrent.TimeUnit.DAYS)
            case _ => None
        case "File" =>
          // `java.io.File.separator`/`.separatorChar`/`.pathSeparator`/
          // `.pathSeparatorChar` -- real JDK-native platform-dependent
          // constants (munit's own `MacroCompat`'s `workingDirectory`
          // computation reads `File.separator` directly at macro-expansion
          // time).
          sym.name.toString match
            case "separator" => Some(java.io.File.separator)
            case "separatorChar" => Some(Character.valueOf(java.io.File.separatorChar))
            case "pathSeparator" => Some(java.io.File.pathSeparator)
            case "pathSeparatorChar" => Some(Character.valueOf(java.io.File.pathSeparatorChar))
            case _ => None
        case "System" =>
          // `System.out`/`System.err` field access alone (this doesn't yet
          // make method calls on the resulting real `PrintStream` work --
          // `println`/`print`/etc on it still hit their own separate "no
          // built-in intrinsic exists for it", unlike most other real host
          // objects elsewhere in this file -- that's a bigger, not-yet-done
          // follow-up). Still real and worth having on its own: without even
          // this, a macro that reads `System.err`/`System.out` at all (not
          // necessarily to call a method on it -- e.g. passing it on to
          // something else) hits "no built-in intrinsic exists for it" on
          // the FIELD ACCESS ALONE -- and since that's a hard
          // `StopInterpretation`, not a warning, the enclosing macro call
          // fails entirely; if that failure happens to be for an
          // `Expr[Boolean]` feeding an `inline if`, the caller sees a much
          // more confusing cascading error ("Cannot reduce `inline if`
          // because its condition is not a constant value: ??? :Boolean")
          // that doesn't even mention `System.err` at all. Found while
          // trying to add `System.err.println`-based compile-time tracing
          // to a real macro to debug the upickle enum-writer bug (see
          // docs/findings.md) -- the tracing attempt itself hit this gap.
          sym.name.toString match
            case "out" => Some(System.out)
            case "err" => Some(System.err)
            case _ => None
        case _ => None
    else None

  private def notInterpretable(sym: Symbol): Nothing =
    val hint =
      if sym.isDefinedInCurrentRun || !sym.defTree.isEmpty then ""
      else if sym.is(JavaDefined) then
        // JDK classes have no TASTy of their own: their bodies come from
        // javalib's (`JavalibOverlay`), except the host-native `java.lang` core.
        if javalibOverlay.isEmpty then " (a JDK method: its body is only available through javalib-tasty.jar, which is not on the classpath)"
        else " (a JDK method that javalib's TASTy does not define, or a host-native `java.lang` class such as String/boxes/Math whose methods are handled by `HostValueCalls`)"
      else " (its definition tree is not retained -- likely defined in a separately-compiled dependency; " +
           "this own-implementation interpreter does not yet unpickle cross-module TASTy bodies, see docs/findings.md)"
    throw new StopInterpretation(
      em"Interpreter (own implementation) does not support calling ${sym.showLocated}: no built-in intrinsic exists for it$hint",
      pos)

  // ---------------------------------------------------------------------
  // scala.quoted / Quotes API: called DIRECTLY as real, statically-typed
  // Scala method calls. This is not reflection -- QuotesImpl, ExprImpl,
  // TypeImpl etc. are ordinary classes on this compiler's own classpath, so
  // the toolchain already sees and links every call site below at build time.
  // ---------------------------------------------------------------------

  private def interpretQuotesApi(receiver: Option[Object], fn: Symbol, args: List[Object]): Option[Object] =
    import scala.quoted.runtime.impl.{ExprImpl, QuotesImpl, SpliceScope}
    import dotty.tools.dotc.ast.tpd.{Literal => TpdLiteral}

    def findQuotes(candidates: List[Object]): Option[QuotesImpl] =
      (receiver.toList ::: candidates).collectFirst { case q: QuotesImpl => q }

    val owner = ownerNames(fn.owner)
    val ownerName = owner.name
    val ownerStripped = owner.stripped
    // A call can only reach a case below if its name is one of the literals the cases test, or its
    // owner is one of those the name-binding cases (`case n if ownerName == ...`) are limited to;
    // every other call (most calls of user and library code) goes straight to the fallthrough
    // instead of failing ~230 string tests first.
    if !quotesApiNames.contains(fn.name.toString) && !owner.mayBind then
      return quotesApiFallthrough(fn, args)
    val curated: Option[Object] = fn.name.toString match
      case "reflect" if fn.owner == defn.QuotesClass =>
        // `Quotes#reflect` is implemented by returning the Quotes instance
        // itself (QuotesImpl mixes in the reflect module directly).
        receiver

      // `quotes.reflect.report.error(msg)`/`.errorAndAbort(msg)`/
      // `.warning(msg)`: a real, ordinary macro control-flow tool (not
      // just an edge case -- validating literal macros like ip4s's own
      // `port"..."`/`host"..."` report a real compile-time error this way
      // whenever the literal is invalid). Reported via dotc's own real
      // `report` (the same one that will render `${...}`'s "-- Error:
      // ..." block) using this splice's own call-site position -- accurate
      // enough (a real per-argument position isn't threaded through this
      // deep) -- and, for the two abort variants, actually stops
      // expansion the same way an uncaught interpretation error would.
      // `throwError` is the deprecated `errorAndAbort`. The overloads taking an `Expr` or a
      // `Position` report there.
      case ("error" | "errorAndAbort" | "throwError" | "warning" | "info") if ownerName == "reportModule" =>
        val msg = args.collectFirst { case s: String => s }.getOrElse("")
        val at: dotty.tools.dotc.util.SrcPos = args.collectFirst {
          case p: dotty.tools.dotc.util.SourcePosition if p.exists => p
          case e: ExprImpl if e.tree.sourcePos.exists => e.tree.sourcePos
        }.getOrElse(pos)
        fn.name.toString match
          case "info" => report.echo(msg, at)
          case "warning" => report.warning(msg, at)
          case "error" => report.error(msg, at)
          case _ =>
            report.error(msg, at)
            throw new StopInterpretation(em"$msg", at)
        Some(().asInstanceOf[Object])

      case "of" if ownerName == "TypeTreeModule" =>
        // TypeTreeModule#of[T](using Type[T]): TypeTree = tp.typeTree (real
        // QuotesImpl source, QuotesImpl.scala:1157) -- the Type[T] evidence
        // is a real TypeImpl we already hold.
        import scala.quoted.runtime.impl.TypeImpl
        // The `Type[T]` evidence is sometimes the raw dotc `Type` itself
        // (bound by a call path that never wrapped it) -- same value.
        args.collectFirst { case t: TypeImpl => t.typeTree; case t: Type => tpd.TypeTree(t) }.orElse(currentTypeArgs.headOption.map(tpd.TypeTree(_)))

      // `TypeRepr.typeConstructorOf(classOf[X])`: the interpreter's `classOf[X]` is
      // the dotc `Type` itself, whose constructor is its class's `typeRef`.
      case "typeConstructorOf" if ownerName == "TypeReprModule" =>
        args match
          case (t: Type) :: Nil =>
            val cs = t.dealias.classSymbol
            Some(if cs.exists && cs.isClass then cs.typeRef else t)
          case (c: Class[?]) :: Nil =>
            val sym = requiredClass(c.getName)
            if sym.exists then Some(sym.typeRef) else None
          case _ => None
      case "of" if ownerName == "TypeReprModule" =>
        // TypeReprModule#of[T](using Type[T]): TypeRepr = tp.typeTree.tpe
        // (real QuotesImpl source, QuotesImpl.scala:1816-1817) -- same
        // Type[T]-evidence-as-TypeImpl story as TypeTreeModule#of above.
        import scala.quoted.runtime.impl.TypeImpl
        args.collectFirst { case t: TypeImpl => t.typeTree.tpe; case t: Type => t }.orElse(currentTypeArgs.headOption)

      case "current" if ownerName == "SourceFileModule" =>
        // SourceFileModule#current = ctx.compilationUnit.source (real source,
        // QuotesImpl.scala:3274-3279).
        Some(ctx.compilationUnit.source)

      case "jpath" =>
        // `SourceFileMethods#jpath(self)`: self (the SourceFile) arrives as
        // an explicit arg, same extension-method desugaring as valueOrAbort.
        (receiver.toList ::: args).collectFirst { case sf: dotty.tools.dotc.util.SourceFile => sf.file.jpath }

      case "getJPath" if (receiver.toList ::: args).exists(_.isInstanceOf[dotty.tools.dotc.util.SourceFile]) =>
        // `SourceFileMethods#getJPath(self)` (real QuotesImpl,
        // QuotesImpl.scala:3391): `jpath`'s non-deprecated, `Option`-typed
        // replacement -- `None` for a virtual file with no real filesystem
        // path (`self.file.jpath` itself is allowed to be `null` there).
        (receiver.toList ::: args).collectFirst { case sf: dotty.tools.dotc.util.SourceFile => Option(sf.file.jpath) }

      case "name" if (receiver.toList ::: args).exists(_.isInstanceOf[dotty.tools.dotc.util.SourceFile]) =>
        (receiver.toList ::: args).collectFirst { case sf: dotty.tools.dotc.util.SourceFile => sf.name }

      case "path" if (receiver.toList ::: args).exists(_.isInstanceOf[dotty.tools.dotc.util.SourceFile]) =>
        (receiver.toList ::: args).collectFirst { case sf: dotty.tools.dotc.util.SourceFile => sf.path }

      case "getFileName" if (receiver.toList ::: args).exists(_.isInstanceOf[java.nio.file.Path]) =>
        (receiver.toList ::: args).collectFirst { case p: java.nio.file.Path => p.getFileName }

      case "toString" if (receiver.toList ::: args).exists(_.isInstanceOf[java.nio.file.Path]) =>
        (receiver.toList ::: args).collectFirst { case p: java.nio.file.Path => p.toString }

      // `quotes.reflect.Printer.TreeCode`/`TypeReprShortCode`/... (hearth and
      // other macros pick a specific printer for `show`): the real
      // `QuotesImpl` printer objects, passed through as opaque values.
      case n if ownerName == "PrinterModule" && args.isEmpty => reflectPrinter(n)

      // `X.show(using printer)` with an explicit printer: run it for real.
      case "show" if args.size == 2 && isReflectPrinter(args(1)) && ownerName != "Quotes" =>
        Some(showWithPrinter(args.head, args(1)))

      case "show" if (receiver.toList ::: args).exists(_.isInstanceOf[Tree]) =>
        // `TreeMethods#show(self)`: same story, `self` is an explicit arg,
        // not this call's receiver. dotc's own `Tree#show` (this compiler's
        // normal pretty-printer) is what QuotesImpl's real TreeMethods#show
        // renders through anyway.
        // With the default printer, `Printer.TreeCode` (QuotesImpl's `given TreePrinter`), not
        // dotc's own `Tree#show`: macros put these strings in generated code and messages.
        (receiver.toList ::: args).collectFirst { case t: Tree => showWithPrinter(t, reflectPrinter("TreeCode").get).asInstanceOf[Object] }

      case "show" if (receiver.toList ::: args).exists(_.isInstanceOf[scala.quoted.runtime.impl.ExprImpl]) =>
        // `Expr#show(self)` -- unlike every other `XMethods` extension bag,
        // `Expr`'s own extensions (`show`/`matches`/`valueOrAbort`/...) are
        // declared directly inside `trait Quotes` itself (real Quotes.scala:
        // "Extension methods for `Expr[T]`"), so `fn.owner` here is
        // `Quotes`, not a separate marker trait -- can't dispatch by owner
        // name the way everything else does, only by an `ExprImpl` actually
        // showing up in the args. Real QuotesImpl (QuotesImpl.scala:51-53):
        // `reflect.Printer.TreeCode.show(reflect.asTerm(self))`, i.e. just
        // the wrapped tree's own real `.show` -- same as `TreeMethods#show`
        // just above.
        (receiver.toList ::: args).collectFirst { case e: scala.quoted.runtime.impl.ExprImpl => showWithPrinter(e.tree, reflectPrinter("TreeCode").get).asInstanceOf[Object] }

      case name if ownerName == "reflectModule" && args.isEmpty =>
        // Any zero-arg accessor directly under `quotes.reflect` (the
        // `XMethods` extension-bag givens, and the `TypeTree`/`SourceFile`/...
        // companion-module accessors): treated as an opaque marker carrying
        // the real QuotesImpl forward. What matters is that the NEXT call
        // made on it is separately special-cased below with the real,
        // directly-called implementation -- this case only avoids treating
        // plain module navigation as "unsupported".
        receiver

      case "unpickleExprV2" =>
        // The compiler's own PickleQuotes phase already lowers every `'{ ... }`
        // into exactly this call, embedding the quoted tree as pickled TASTy
        // and any nested splices as a `termHole` callback. QuotesImpl already
        // implements this for real (it's how upstream dotc does it too, once
        // past the reflective-macro-impl-invocation step this file replaces) --
        // call it directly.
        receiver.collect { case q: QuotesImpl => q }.map { q =>
          val pickled = args(0).asInstanceOf[String | List[String]]
          val types = args(1).asInstanceOf[Seq[scala.quoted.Type[?]] | Null]
          val termHole = args(2).asInstanceOf[(Null | ((Int, Seq[scala.quoted.Type[?] | scala.quoted.Expr[Any]], scala.quoted.Quotes) => scala.quoted.Expr[?]))]
          q.unpickleExprV2(pickled, types, termHole).asInstanceOf[Object]
        }

      case "unpickleTypeV2" =>
        receiver.collect { case q: QuotesImpl => q }.map { q =>
          val pickled = args(0).asInstanceOf[String | List[String]]
          val types = args(1).asInstanceOf[Seq[scala.quoted.Type[?]] | Null]
          val res = q.unpickleTypeV2(pickled, types)
          if outerDiag then
            Console.err.println(s"[unpickleTypeDiag] types=${if types == null then "null" else types.map(t => t match { case ti: scala.quoted.runtime.impl.TypeImpl => ti.typeTree.tpe.show; case o => String.valueOf(o) }).mkString("[", "; ", "]")} result=${res match { case ti: scala.quoted.runtime.impl.TypeImpl => ti.typeTree.tpe.show; case o => String.valueOf(o) }}")
          res.asInstanceOf[Object]
        }

      case "apply" if fn.owner == defn.QuotedExprClass.companionModule.moduleClass =>
        // scala.quoted.Expr.apply(x)(using ToExpr[T])(using Quotes) -- for the
        // primitive/String cases (the ones with a real, direct Quotes.reflect
        // encoding), build the literal directly instead of interpreting the
        // library's ToExpr given instance (which lives in a dependency jar,
        // see the cross-module limitation in the class doc).
        for
          q <- findQuotes(args)
          value <- args.headOption
          lit <- literalConstant(value, args.collectFirst { case i: InterpretedInstance if i.cls.name.toString.endsWith("ToExpr") => i.cls.name.toString }.getOrElse(""))
        yield
          given Context = summonCtx(q)
          // `pos` (this whole macro expansion's call site): a literal built
          // here has no source of its own, but a spliced-in tree needs
          // *some* real span, not `NoSpan` -- otherwise a later assertion
          // (`position not set for ...`) fails once this literal ends up
          // nested inside a larger result (e.g. a folded `Expr[String]`
          // built up across several `Expr(...)` calls, observed via
          // porcupine's `sql"..."` macro).
          new ExprImpl(TpdLiteral(lit).withSpan(pos.span), SpliceScope.getCurrent)

      case "asExprOf" | "isExprOf" if fn.owner.derivesFrom(defn.QuotedExprClass) || fn.owner == defn.QuotesClass =>
        // `expr.asExprOf[X]`/`expr.isExprOf[X]` (desugars to a call ON the
        // `Quotes` instance, the real `Expr` passed as an explicit
        // argument -- same story as `valueOrAbort` below, so check both
        // `receiver` and `args`): our values are already
        // erased `Object`s regardless of `X` -- same "nothing to actually
        // check/cast" story as ordinary `.asInstanceOf`/`.isInstanceOf`
        // (best effort: a wrong positive on `isExprOf` only widens
        // matching, doesn't crash).
        (receiver.toList ::: args).collectFirst { case e: ExprImpl => if fn.name.toString == "isExprOf" then Boolean.box(true) else e }
      // `quotes.reflect.Tree#asExprOf[X]` (`TreeMethods`, a DIFFERENT
      // extension from `Expr#asExprOf` above): `self` (the `Tree`) is
      // passed as an explicit argument, same "desugars to a call ON the
      // `Quotes` instance" story as `valueOrAbort` below -- the receiver
      // here is the `QuotesImpl`, not the tree.
      case "asExprOf" if ownerName == "TreeMethods" =>
        (receiver.toList ::: args).collectFirst { case t: Tree => new ExprImpl(t, SpliceScope.getCurrent) }
      case "valueOrAbort" | "value" if fn.owner.derivesFrom(defn.QuotedExprClass) || fn.owner == defn.QuotesClass =>
        // Desugars to a call ON the Quotes instance, with the actual Expr[T]
        // passed as an explicit argument (`quotes.valueOrAbort(x, fromExpr)`),
        // not as this call's receiver -- look in both places to be safe.
        (receiver.toList ::: args).collectFirst { case e: ExprImpl => e }.map { e =>
          stripToLiteral(e.tree) match
            case Some(v) =>
              if fn.name.toString == "value" then Some(v).asInstanceOf[Object] else v
            case None if fn.name.toString == "value" => None
            case None =>
              throw new StopInterpretation(
                em"Interpreter (own implementation): valueOrAbort only supports literal constants, got: ${e.tree.show}", pos)
        }

      // -----------------------------------------------------------------
      // `quotes.reflect.TypeRepr`/`Symbol`/`Flags` -- extension methods (the
      // "self" value arrives as this call's first explicit argument, same
      // desugaring story as `valueOrAbort` above) and their companion
      // modules' static constructors, mirroring real QuotesImpl.scala
      // (TypeReprMethods ~L1840, SymbolMethods ~L2868, FlagsMethods ~L3237,
      // object Symbol ~L2665, object Flags ~L3160) one case at a time.
      // -----------------------------------------------------------------

      // The default printer, `Printer.TypeReprCode` (fully qualified, as QuotesImpl's `given
      // TypeReprPrinter`; the given itself reaches here as an opaque marker).
      case "show" if ownerName == "TypeReprMethods" =>
        args.headOption.collect { case t: Type => showWithPrinter(t, reflectPrinter("TypeReprCode").get) }
      case "dealias" if ownerName == "TypeReprMethods" =>
        args.headOption.collect { case t: Type => t.dealias }
      case "widen" if ownerName == "TypeReprMethods" =>
        args.headOption.collect { case t: Type => t.widen }
      case "isSingleton" if ownerName == "TypeReprMethods" =>
        args.headOption.collect { case t: Type => Boolean.box(t.isSingleton) }
      case "simplified" if ownerName == "TypeReprMethods" =>
        args.headOption.collect { case t: Type => t.simplified }
      case "classSymbol" if ownerName == "TypeReprMethods" =>
        args.headOption.collect { case t: Type =>
          if debugEnabled then
            Console.err.println(s"[classSymbol] t=${t.show} tId=${System.identityHashCode(t)} tClass=${t.getClass} classSymbol=${t.classSymbol} exists=${t.classSymbol.exists}")
          if t.classSymbol.exists then Some(t.classSymbol) else None
        }
      case "typeSymbol" if ownerName == "TypeReprMethods" =>
        args.headOption.collect { case t: Type => t.typeSymbol }
      case "termSymbol" if ownerName == "TypeReprMethods" =>
        args.headOption.collect { case t: Type => t.termSymbol }
      case "baseClasses" if ownerName == "TypeReprMethods" =>
        args.headOption.collect { case t: Type => t.baseClasses }
      case "typeArgs" if ownerName == "TypeReprMethods" =>
        args.headOption.collect { case t: Type =>
          def targsOf(t: Type): List[Type] = t match
            case AppliedType(_, targs) => targs
            case AnnotatedType(parent, _) => targsOf(parent)
            case FlexibleType(underlying, _) => targsOf(underlying)
            case _ => Nil
          targsOf(t)
        }
      case "appliedTo" if ownerName == "TypeReprMethods" =>
        args match
          case (t: Type) :: (targ: Type) :: Nil => Some(t.appliedTo(targ))
          case (t: Type) :: (targs: List[Type] @unchecked) :: Nil => Some(t.appliedTo(targs))
          case _ => None
      case "substituteTypes" if ownerName == "TypeReprMethods" =>
        args match
          case (t: Type) :: (from: List[Symbol] @unchecked) :: (to: List[Type] @unchecked) :: Nil => Some(t.subst(from, to))
          case _ => None
      case ("=:=" | "<:<") if ownerName == "TypeReprMethods" =>
        args match
          case (t: Type) :: (that: Type) :: Nil =>
            Some(Boolean.box(if fn.name.toString == "=:=" then t =:= that else t <:< that))
          case _ => None
      case "memberType" if ownerName == "TypeReprMethods" =>
        args match
          case (t: Type) :: (member: Symbol) :: Nil =>
            val memberInfo = if t.typeSymbol.isClass then member.info.substThis(t.classSymbol.asClass, t) else member.info
            Some(memberInfo.asSeenFrom(t, member.owner))
          case _ => None
      // Remaining `TypeReprMethods` members, same definitions as `QuotesImpl`.
      case "baseType" if ownerName == "TypeReprMethods" =>
        args match
          case (t: Type) :: (cls: Symbol) :: Nil => Some(t.baseType(cls))
          case _ => None
      case "widenByName" if ownerName == "TypeReprMethods" =>
        args.headOption.collect { case t: Type => t.widenExpr }
      case "widenTermRefByName" if ownerName == "TypeReprMethods" =>
        args.headOption.collect { case t: Type =>
          t.widenTermRefExpr match
            case dotty.tools.dotc.core.Types.ClassInfo(prefix, sym, _, _, _) => prefix.select(sym)
            case other => other
        }
      case "dealiasKeepOpaques" if ownerName == "TypeReprMethods" =>
        args.headOption.collect { case t: Type => t.dealiasKeepOpaques }
      case "isFunctionType" if ownerName == "TypeReprMethods" =>
        args.headOption.collect { case t: Type => Boolean.box(defn.isFunctionNType(t)) }
      case "isContextFunctionType" if ownerName == "TypeReprMethods" =>
        args.headOption.collect { case t: Type => Boolean.box(defn.isContextFunctionType(t)) }
      case "isErasedFunctionType" if ownerName == "TypeReprMethods" =>
        args.headOption.collect { case t: Type =>
          Boolean.box(t match
            case defn.PolyFunctionOf(mt) =>
              mt match
                case mt: MethodType => mt.hasErasedParams
                case pt: PolyType => pt.resType match
                  case m: MethodType => m.hasErasedParams
                  case _ => false
                case _ => false
            case _ => false)
        }
      case "isDependentFunctionType" if ownerName == "TypeReprMethods" =>
        args.headOption.collect { case t: Type =>
          val noRefinement = t.dropDependentRefinement
          Boolean.box(noRefinement != t && defn.isNonRefinedFunction(noRefinement))
        }
      case "isTupleN" if ownerName == "TypeReprMethods" =>
        args.headOption.collect { case t: Type => Boolean.box(defn.isTupleNType(t)) }
      case "select" if ownerName == "TypeReprMethods" =>
        args match
          case (t: Type) :: (sym: Symbol) :: Nil => Some(t.select(sym))
          case _ => None
      case "seal" if ownerName == "TypeReprMethods" =>
        args.headOption.collect { case t: Type => new scala.quoted.runtime.impl.TypeImpl(tpd.TypeTree(t), SpliceScope.getCurrent) }
      case "derivesFrom" if ownerName == "TypeReprMethods" =>
        args match
          case (t: Type) :: (cls: Symbol) :: Nil => Some(Boolean.box(t.derivesFrom(cls)))
          case _ => None
      case "asType" if ownerName == "TypeReprMethods" =>
        import scala.quoted.runtime.impl.TypeImpl
        args.headOption.collect { case t: Type => new TypeImpl(tpd.TypeTree(t), SpliceScope.getCurrent) }

      case "name" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => s.name.toString }
      case "fullName" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => s.denot.fullName.toString }
      case "flags" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => s.flags.asInstanceOf[Object] }
      case "pos" if ownerName == "SymbolMethods" =>
        // Real QuotesImpl (QuotesImpl.scala:2964-2972): `None` for a
        // nonexistent symbol or one truly outside any source, else its own
        // `sourcePos` or (as with `TreeMethods#pos` above) a zero-span
        // fallback in its source file.
        args.headOption.collect { case s: Symbol =>
          if !s.exists then None
          else
            val symPos = s.sourcePos
            if symPos.exists then Some(symPos)
            else if s.source.exists then Some(s.source.atSpan(dotty.tools.dotc.util.Spans.Span(0)))
            else None
        }
      case "exists" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => Boolean.box(s != NoSymbol) }
      case "isNoSymbol" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => Boolean.box(s == NoSymbol) }
      case "companionModule" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol =>
          val cm = s.denot.companionModule
          if debugEnabled then
            Console.err.println(s"[companionModule] s=$s id=${System.identityHashCode(s)} cm=$cm cmId=${System.identityHashCode(cm)}")
          cm
        }
      case "companionClass" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => s.denot.companionClass }
      case "children" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => s.denot.children }
      case "caseFields" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol =>
          if !s.isClass then Nil else s.asClass.classDenot.paramAccessors.filter(_.is(CaseAccessor))
        }
      case "paramSymss" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => s.denot.paramSymss }
      case "primaryConstructor" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => s.primaryConstructor }
      case ("fieldMembers" | "memberFields") if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol =>
          allMemberSymbols(s).filter(sym => sym.isTerm && !sym.is(Method))
        }
      case "methodMember" if ownerName == "SymbolMethods" =>
        // "Get named non-private methods declared or inherited" -- unlike
        // `declaredMethod` (declared directly on this symbol only, via
        // `.decls`), this also finds methods inherited from a superclass
        // (`.allMembers`, same lookup `fieldMembers`/`memberFields` above
        // already use for the non-method equivalent).
        args match
          case (s: Symbol) :: (name: String) :: Nil =>
            Some(allMemberSymbols(s).filter(sym =>
              sym.isTerm && sym.is(Method) && !sym.isConstructor && !sym.is(Private) && sym.name.toString == name))
          case _ => None
      case ("methodMembers" | "memberMethods") if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol =>
          allMemberSymbols(s).filter(sym =>
            sym.isTerm && sym.is(Method) && !sym.isConstructor && !sym.is(Private))
        }
      case "declaredMethod" if ownerName == "SymbolMethods" =>
        args match
          case (s: Symbol) :: (name: String) :: Nil =>
            Some(s.denot.typeRef.decls.iterator.filter(sym =>
              sym.isTerm && sym.is(Method) && !sym.isConstructor && sym.name.toString == name).toList)
          case _ => None
      case "isDefDef" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => Boolean.box(s.is(Method)) }
      case "isClassConstructor" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => Boolean.box(s.denot.isClassConstructor) }
      case "isTypeDef" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => Boolean.box(s.isType && !s.isClass && !s.is(Case)) }
      case "isClassDef" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => Boolean.box(s.isClass) }
      case "isAliasType" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => Boolean.box(s.denot.isAliasType) }
      case "typeRef" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => s.denot.typeRef }
      case "termRef" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => s.denot.termRef }
      case "isTypeParam" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => Boolean.box(s.isTypeParam) }
      case "isType" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => Boolean.box(s.isType) }
      case "isTerm" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => Boolean.box(s.isTerm) }
      case "paramVariance" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => s.paramVariance.asInstanceOf[Object] }
      case "signature" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => s.signature }
      case "moduleClass" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => s.denot.moduleClass }
      case "declarations" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol => s.denot.typeRef.info.decls.toList }
      // `Symbol#tree`, as the real quotes reflection: the retained tree, or one
      // synthesized from the symbol's info when `defTree` is empty. A class of
      // the current run has no `defTree` yet while a transparent macro expands
      // during typer (shapeless3's `TypeAnnotations` reading the annotated
      // parents of a sum's children).
      case "tree" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol =>
          if s.exists && !s.is(Package) then dotty.tools.dotc.quoted.reflect.FromSymbol.definitionFromSym(s) else s.defTree
        }
      case "annotations" if ownerName == "SymbolMethods" =>
        args.headOption.collect { case s: Symbol =>
          s.denot.annotations.flatMap {
            case _: dotty.tools.dotc.core.Annotations.BodyAnnotation => Nil
            case annot => annot.tree :: Nil
          }
        }
      case "hasAnnotation" if ownerName == "SymbolMethods" =>
        args match
          case (s: Symbol) :: (annotSym: Symbol) :: Nil => Some(Boolean.box(s.denot.hasAnnotation(annotSym)))
          case _ => None
      case "getAnnotation" if ownerName == "SymbolMethods" =>
        args match
          case (s: Symbol) :: (annotSym: Symbol) :: Nil => Some(s.denot.getAnnotation(annotSym).map(_.tree))
          case _ => None

      // Every other `SymbolMethods` extension: delegated to the real
      // `QuotesImpl` (same dotc `Symbol`/`Type` values either way, so no
      // reimplementation needed -- see `interpretSymbolMethodsExtra`).
      case n if ownerName == "SymbolMethods" => interpretSymbolMethodsExtra(n, args)

      case "is" if ownerName == "FlagsMethods" =>
        args match
          case self :: that :: Nil => Some(Boolean.box(self.asInstanceOf[FlagSet].isAllOf(that.asInstanceOf[FlagSet])))
          case _ => None
      case "|" if ownerName == "FlagsMethods" =>
        args match
          case self :: that :: Nil => Some((self.asInstanceOf[FlagSet] | that.asInstanceOf[FlagSet]).asInstanceOf[Object])
          case _ => None
      case "&" if ownerName == "FlagsMethods" =>
        args match
          case self :: that :: Nil => Some((self.asInstanceOf[FlagSet] & that.asInstanceOf[FlagSet]).asInstanceOf[Object])
          case _ => None
      case name if ownerName == "FlagsModule" =>
        Some(flagConstant(name).asInstanceOf[Object])

      case "requiredClass" if ownerName == "SymbolModule" =>
        args match { case (path: String) :: Nil => Some(requiredClass(path)); case _ => None }
      case "requiredModule" if ownerName == "SymbolModule" =>
        args match { case (path: String) :: Nil => Some(requiredModule(path)); case _ => None }
      case "requiredMethod" if ownerName == "SymbolModule" =>
        args match { case (path: String) :: Nil => Some(requiredMethod(path)); case _ => None }
      case "spliceOwner" if ownerName == "SymbolModule" =>
        if debugEnabled then
          Console.err.println(s"[spliceOwner] ctx.owner=${ctx.owner} id=${System.identityHashCode(ctx.owner)}")
        Some(ctx.owner)
      case "noSymbol" if ownerName == "SymbolModule" =>
        Some(NoSymbol)
      case "newVal" if ownerName == "SymbolModule" =>
        args match
          case (owner: Symbol) :: (name: String) :: (tpe: Type) :: flags :: (privateWithin: Symbol) :: Nil =>
            val pw = if privateWithin.isTerm then NoSymbol else privateWithin
            val newSym = newSymbol(owner, name.toTermName, flags.asInstanceOf[FlagSet], tpe, pw)
            if debugEnabled then
              Console.err.println(s"[newVal] owner=$owner ownerId=${System.identityHashCode(owner)} name=$name tpe=${tpe.show} newSym=$newSym newSymId=${System.identityHashCode(newSym)} newSym.owner=${newSym.owner} newSym.owner.id=${System.identityHashCode(newSym.owner)}")
            Some(newSym)
          case _ => None
      case "newMethod" if ownerName == "SymbolModule" =>
        args match
          case (owner: Symbol) :: (name: String) :: (tpe: Type) :: Nil =>
            Some(newSymbol(owner, name.toTermName, Method, tpe, NoSymbol))
          case (owner: Symbol) :: (name: String) :: (tpe: Type) :: flags :: (privateWithin: Symbol) :: Nil =>
            val pw = if privateWithin.isTerm then NoSymbol else privateWithin
            Some(newSymbol(owner, name.toTermName, flags.asInstanceOf[FlagSet] | Method, tpe, pw))
          case _ => None
      case "newBind" if ownerName == "SymbolModule" =>
        args match
          case (owner: Symbol) :: (name: String) :: flags :: (tpe: Type) :: Nil =>
            Some(newSymbol(owner, name.toTermName, flags.asInstanceOf[FlagSet] | Case, tpe))
          case _ => None

      // -----------------------------------------------------------------
      // `quotes.reflect` tree-builder companions -- thin, direct wrappers
      // over the real `tpd` constructors (mirroring QuotesImpl.scala's own
      // ValDef/Select/Block/New/... modules), used by derivation macros to
      // synthesize the code they splice back into the program being
      // compiled. No position wrapping (`withDefaultPos` is private to
      // QuotesImpl) -- trees get a synthetic/inherited span instead of a
      // precise one, which doesn't affect what they compile to.
      // -----------------------------------------------------------------

      case "apply" if ownerName == "ValDefModule" =>
        args match
          case (sym: Symbol) :: rhs :: Nil =>
            val rhsTree = rhs match { case Some(t: Tree) => t; case _ => tpd.EmptyTree }
            Some(tpd.ValDef(sym.asTerm, rhsTree))
          case _ => None
      case "apply" if ownerName == "SelectModule" =>
        args match
          case (qual: Tree) :: (sym: Symbol) :: Nil => Some(tpd.Select(qual, TermRef(qual.tpe, sym)))
          case _ => None
      case "unique" if ownerName == "SelectModule" =>
        args match
          case (qual: Tree) :: (name: String) :: Nil => Some(tpd.Select(qual, name.toTermName))
          case _ => None
      // `Select.overloaded(qualifier, name, targs, args[, returnType])`:
      // real `QuotesImpl` just forwards to dotc's own `tpd.applyOverloaded`
      // (real overload resolution), so do the same here instead of
      // reimplementing it.
      case "overloaded" if ownerName == "SelectModule" =>
        args match
          case (qual: Tree) :: (name: String) :: (targs: List[Type @unchecked]) :: (as: List[Tree @unchecked]) :: Nil =>
            Some(tpd.applyOverloaded(qual, name.toTermName, as, targs, WildcardType))
          case (qual: Tree) :: (name: String) :: (targs: List[Type @unchecked]) :: (as: List[Tree @unchecked]) :: (retTpe: Type @unchecked) :: Nil =>
            Some(tpd.applyOverloaded(qual, name.toTermName, as, targs, retTpe))
          case _ => None
      case "apply" if ownerName == "BlockModule" =>
        args match
          // `stats` (e.g. jsoniter-scala's own `Block(defs.toList, codecDef)`,
          // `defs` a real interpreted `ListBuffer[Statement]`) can arrive as
          // our own `::`-chain `InterpretedInstance` rather than a real host
          // `List` -- same `asObjectList` conversion `ApplyModule.apply`
          // above already applies to its own `args` list.
          case (stats: Object) :: (expr: Tree) :: Nil => Some(tpd.Block(asObjectList(stats).asInstanceOf[List[Tree]], expr))
          case _ => None
      // `Repeated.apply(elems, elemtpt)`: real `QuotesImpl` just constructs
      // a `tpd.SeqLiteral` directly (`type Repeated = tpd.SeqLiteral`).
      case "apply" if ownerName == "RepeatedModule" =>
        args match
          case (elems: List[Tree @unchecked]) :: (elemtpt: Tree) :: Nil => Some(tpd.SeqLiteral(elems, elemtpt))
          case _ => None
      case "apply" if ownerName == "NewModule" =>
        args match
          case (tpt: Tree) :: Nil => Some(tpd.New(tpt))
          case _ => None
      case "apply" if ownerName == "RefModule" =>
        args.headOption.collect { case s: Symbol => tpd.ref(s) }
      case "apply" if ownerName == "IdentModule" =>
        // `quotes.reflect.Ident.apply(tmref: TermRef): Term` -- takes the
        // already-built `TermRef`, not a bare `Symbol` (that's `Ref.apply`,
        // which also picks Ident-or-package-qualified-Select automatically;
        // this always builds a bare `Ident`).
        args.headOption.collect { case t: NamedType => tpd.Ident(t) }
      case "term" if ownerName == "RefModule" =>
        args.headOption.collect { case t: NamedType => tpd.ref(t) }
      // `TupleN.apply(...)` (real scala-library case classes, e.g. built by
      // macros pairing up a symbol with computed metadata) -- no retained
      // body, but a `TupleN` is just its N fields, constructible directly.
      case "apply" if isTupleName(ownerStripped) =>
        Some(Tuple.fromArray(args.toArray))
      // NOT `Some.apply(x)` (deliberately not special-cased): with
      // dist/lib/scalalib-retained.jar on the classpath, `Option.scala`'s
      // own compiler-generated `Some.apply` has a real retained body
      // `resolveExternalDefTree` can run directly.
      case "apply" if ownerName == "ApplyModule" =>
        args match
          case (fun: Tree) :: as :: Nil => Some(tpd.Apply(fun, asObjectList(as).asInstanceOf[List[Tree]]))
          case _ => None
      case "apply" if ownerName == "TypeApplyModule" =>
        args match
          case (fun: Tree) :: as :: Nil => Some(tpd.TypeApply(fun, asObjectList(as).asInstanceOf[List[Tree]]))
          case _ => None
      case "apply" if ownerName == "TypedModule" =>
        args match
          case (expr: Tree) :: (tpt: Tree) :: Nil => Some(tpd.Typed(expr, tpt))
          case _ => None
      case "apply" if ownerName == "LiteralModule" =>
        args match
          // A bare `tpd.Literal` has no children to derive a span from
          // (unlike `Apply`/`If`/etc, whose smart constructors union their
          // sub-trees' spans) -- `NoSpan` by default, which later fails a
          // "position not set" assertion once this literal ends up spliced
          // somewhere inside the macro's final result (`pos`, this whole
          // expansion's call site, is the best span available here).
          case (const: Constant) :: Nil => Some(tpd.Literal(const).withSpan(pos.span))
          case _ => None
      case "apply" if ownerName == "IfModule" =>
        args match
          case (cond: Tree) :: (thenp: Tree) :: (elsep: Tree) :: Nil => Some(tpd.If(cond, thenp, elsep))
          case _ => None
      case "apply" if ownerName == "MatchModule" =>
        args match
          case (selector: Tree) :: (cases: List[CaseDef @unchecked]) :: Nil => Some(tpd.Match(selector, cases))
          case _ => None
      case "apply" if ownerName == "CaseDefModule" =>
        args match
          case (pattern: Tree) :: guard :: (rhs: Tree) :: Nil =>
            val g = guard match { case Some(t: Tree) => t; case _ => tpd.EmptyTree }
            Some(tpd.CaseDef(pattern, g, rhs))
          case _ => None
      case "apply" if ownerName == "BindModule" =>
        args match
          case (sym: Symbol) :: (pattern: Tree) :: Nil => Some(tpd.Bind(sym, pattern))
          case _ => None
      case "apply" if ownerName == "AssignModule" =>
        args match
          case (lhs: Tree) :: (rhs: Tree) :: Nil => Some(tpd.Assign(lhs, rhs))
          case _ => None
      case "apply" if ownerName == "InferredModule" =>
        // Another childless leaf (see `LiteralModule` above).
        args match
          case (tpe: Type) :: Nil => Some(tpd.TypeTree(tpe).withSpan(pos.span))
          case _ => None
      case "apply" if ownerName == "WildcardModule" =>
        Some(dotty.tools.dotc.ast.untpd.Ident(nme.WILDCARD).withType(defn.AnyType).withSpan(pos.span))
      case "apply" if ownerName == "IntConstantModule" =>
        args match { case (v: Integer) :: Nil => Some(Constant(v.intValue)); case _ => None }
      case "apply" if ownerName == "BooleanConstantModule" =>
        args match { case (v: java.lang.Boolean) :: Nil => Some(Constant(v.booleanValue)); case _ => None }
      case "apply" if ownerName == "StringConstantModule" =>
        args match { case (v: String) :: Nil => Some(Constant(v)); case other => None }
      case "apply" if ownerName == "ByteConstantModule" =>
        args match { case (v: java.lang.Byte) :: Nil => Some(Constant(v.byteValue)); case _ => None }
      case "apply" if ownerName == "ShortConstantModule" =>
        args match { case (v: java.lang.Short) :: Nil => Some(Constant(v.shortValue)); case _ => None }
      case "apply" if ownerName == "LongConstantModule" =>
        args match { case (v: java.lang.Long) :: Nil => Some(Constant(v.longValue)); case _ => None }
      case "apply" if ownerName == "FloatConstantModule" =>
        args match { case (v: java.lang.Float) :: Nil => Some(Constant(v.floatValue)); case _ => None }
      case "apply" if ownerName == "DoubleConstantModule" =>
        args match { case (v: java.lang.Double) :: Nil => Some(Constant(v.doubleValue)); case _ => None }
      case "apply" if ownerName == "CharConstantModule" =>
        args match { case (v: java.lang.Character) :: Nil => Some(Constant(v.charValue)); case _ => None }
      case "apply" if ownerName == "UnitConstantModule" =>
        Some(Constant(()))
      case "apply" if ownerName == "ClassOfConstantModule" =>
        args match { case (v: Type) :: Nil => Some(Constant(v)); case _ => None }
      case "apply" if ownerName == "NullConstantModule" =>
        Some(Constant(null))
      case "apply" if ownerName == "DefDefModule" =>
        args match
          case (sym: Symbol) :: rhsFn :: Nil =>
            val f = rhsFn.asInstanceOf[Object => Object]
            Some(tpd.DefDef(sym.asTerm, (prefss: List[List[Tree]]) =>
              f(prefss) match
                case Some(t: Tree) => t
                case _ => tpd.EmptyTree
            ))
          case _ => None

      // -----------------------------------------------------------------
      // Generic `Tree`/`Term` accessors (TreeMethods/TermMethods): reading
      // back or further building on trees the macro just constructed.
      // -----------------------------------------------------------------

      case "symbol" if ownerName == "TreeMethods" =>
        args.headOption.collect { case t: Tree => t.symbol }
      case "pos" if ownerName == "TreeMethods" =>
        // Real QuotesImpl (QuotesImpl.scala:103-108): the tree's own
        // `sourcePos` when it has one, else a synthetic zero-span position
        // in its source file (macros never see a tree with no source at all).
        args.headOption.collect { case t: Tree =>
          val treePos = t.sourcePos
          if treePos.exists then treePos else t.source.atSpan(dotty.tools.dotc.util.Spans.Span(0))
        }
      case "asExpr" if ownerName == "TreeMethods" =>
        args.headOption.collect { case t: Tree => new ExprImpl(t, SpliceScope.getCurrent) }
      case "asExprOf" if ownerName == "TreeMethods" =>
        args.headOption.collect { case t: Tree => new ExprImpl(t, SpliceScope.getCurrent) }
      case "changeOwner" if ownerName == "TreeMethods" =>
        args match
          case (t: Tree) :: (newOwner: Symbol) :: Nil => Some(tpd.TreeOps(t).changeNonLocalOwners(newOwner))
          case _ => None
      // `ClassDefMethods`: a `ClassDef` is a `TypeDef` whose `rhs` is its
      // `Template` (see `FromSymbol.classDef`/real `QuotesImpl`) -- reading
      // straight off that `Template`, same as the real implementation does.
      case "body" if ownerName == "ClassDefMethods" =>
        args.headOption.collect { case t: TypeDef => t.rhs.asInstanceOf[Template].body }
      case "constructor" if ownerName == "ClassDefMethods" =>
        args.headOption.collect { case t: TypeDef => t.rhs.asInstanceOf[Template].constr }
      case "parents" if ownerName == "ClassDefMethods" =>
        args.headOption.collect { case t: TypeDef => t.rhs.asInstanceOf[Template].parents }
      case "name" if ownerName == "DefinitionMethods" =>
        args.headOption.collect { case m: dotty.tools.dotc.ast.tpd.MemberDef => m.name.toString }
      case "tpt" if ownerName == "ValDefMethods" =>
        args.headOption.collect { case v: ValDef => v.tpt }
      case "rhs" if ownerName == "ValDefMethods" =>
        args.headOption.collect { case v: ValDef => if v.rhs.isEmpty then None else Some(v.rhs) }
      case "returnTpt" if ownerName == "DefDefMethods" =>
        args.headOption.collect { case d: DefDef => d.tpt }
      case "rhs" if ownerName == "DefDefMethods" =>
        args.headOption.collect { case d: DefDef => if d.rhs.isEmpty then None else Some(d.rhs) }
      case "paramss" if ownerName == "DefDefMethods" =>
        args.headOption.collect { case d: DefDef => d.paramss }
      case "termParamss" if ownerName == "DefDefMethods" =>
        args.headOption.collect { case d: DefDef => d.termParamss }
      case "leadingTypeParams" if ownerName == "DefDefMethods" =>
        args.headOption.collect { case d: DefDef => d.leadingTypeParams }
      case "trailingParamss" if ownerName == "DefDefMethods" =>
        args.headOption.collect { case d: DefDef => d.trailingParamss }
      // `ParamClauseMethods#params`: a `ParamClause` already IS its
      // `List[ValDef] | List[TypeDef]` (see real `QuotesImpl`).
      case "params" if ownerName == "ParamClauseMethods" =>
        args.headOption.collect { case l: List[?] => l }
      // `TermParamClauseMethods`: flag queries on the clause's first param,
      // mirroring real `QuotesImpl` (an empty clause has none of them set).
      case "isGiven" if ownerName == "TermParamClauseMethods" =>
        args.headOption.collect { case l: List[?] => l.headOption.exists { case v: ValDef => v.symbol.is(Given); case _ => false }.asInstanceOf[Object] }
      case "isImplicit" if ownerName == "TermParamClauseMethods" =>
        args.headOption.collect { case l: List[?] => l.headOption.exists { case v: ValDef => v.symbol.is(Implicit); case _ => false }.asInstanceOf[Object] }
      case "hasErasedArgs" if ownerName == "TermParamClauseMethods" =>
        args.headOption.collect { case l: List[?] => l.exists { case v: ValDef => v.symbol.is(Erased); case _ => false }.asInstanceOf[Object] }
      case "erasedArgs" if ownerName == "TermParamClauseMethods" =>
        args.headOption.collect { case l: List[?] => l.map { case v: ValDef => v.symbol.is(Erased); case _ => false } }
      case "select" if ownerName == "TermMethods" =>
        args match
          case (self: Tree) :: (sym: Symbol) :: Nil => Some(tpd.Select(self, TermRef(self.tpe, sym)))
          case _ => None
      case "appliedTo" if ownerName == "TermMethods" =>
        args match
          case (self: Tree) :: (arg: Tree) :: Nil => Some(tpd.Apply(self, List(arg)))
          case _ => None
      case "appliedToArgs" if ownerName == "TermMethods" =>
        args match
          case (self: Tree) :: as :: Nil => Some(tpd.Apply(self, asObjectList(as).asInstanceOf[List[Tree]]))
          case _ => None
      case "appliedToArgss" if ownerName == "TermMethods" =>
        args match
          case (self: Tree) :: argss :: Nil =>
            Some(asObjectList(argss).foldLeft(self)((fn0, as) => tpd.Apply(fn0, asObjectList(as).asInstanceOf[List[Tree]])))
          case _ => None
      case "appliedToNone" if ownerName == "TermMethods" =>
        args.headOption.collect { case self: Tree => tpd.Apply(self, Nil) }
      case "appliedToType" if ownerName == "TermMethods" =>
        args match
          case (self: Tree) :: (targ: Type) :: Nil => Some(tpd.TypeApply(self, List(tpd.TypeTree(targ))))
          case _ => None
      case "appliedToTypes" if ownerName == "TermMethods" =>
        args match
          case (self: Tree) :: (targs: List[Type @unchecked]) :: Nil =>
            if targs.isEmpty then Some(self) else Some(tpd.TypeApply(self, targs.map(tpd.TypeTree(_))))
          case _ => None
      case "tpe" if ownerName == "TermMethods" =>
        args.headOption.collect { case t: Tree => t.tpe.widenSkolem }
      // `LambdaTypeMethods` (`MethodType`/`PolyType`/`TypeLambda`), as real `QuotesImpl`.
      case "paramNames" if ownerName == "LambdaTypeMethods" =>
        args.headOption.collect { case l: LambdaType => l.paramNames.map(_.toString) }
      case "paramTypes" if ownerName == "LambdaTypeMethods" =>
        args.headOption.collect { case l: LambdaType => l.paramInfos }
      case "resType" if ownerName == "LambdaTypeMethods" =>
        args.headOption.collect { case l: LambdaType => l.resType }
      case "param" if lambdaTypeMethodsOwners.contains(ownerName) =>
        args match
          case (l: LambdaType) :: (i: Integer) :: Nil => Some(l.paramRefs(i))
          case _ => None
      case "isImplicit" if ownerName == "MethodTypeMethods" =>
        args.headOption.collect { case m: MethodType => Boolean.box(m.isImplicitMethod) }
      case "isErased" if ownerName == "MethodTypeMethods" =>
        args.headOption.collect { case m: MethodType => Boolean.box(m.hasErasedParams) }
      case "value" if ownerName == "ConstantMethods" =>
        args.headOption.collect { case c: Constant => c.value.asInstanceOf[Object] }
      case "translucentSuperType" if ownerName == "TypeRefMethods" =>
        args.headOption.collect { case t: TypeRef => t.translucentSuperType }
      case "tpe" if ownerName == "TypeTreeMethods" =>
        args.headOption.collect { case t: Tree => t.tpe }
      case "underlyingArgument" if ownerName == "TermMethods" =>
        // Real QuotesImpl (QuotesImpl.scala:463): `new tpd.TreeOps(self).underlyingArgument`,
        // a plain real dotc method -- called directly like `changeOwner` above.
        args.headOption.collect { case t: Tree => tpd.TreeOps(t).underlyingArgument }
      case "underlying" if ownerName == "TermMethods" =>
        args.headOption.collect { case t: Tree => tpd.TreeOps(t).underlying }

      case "asTerm" if ownerName == "reflectModule" =>
        args.headOption.collect { case e: ExprImpl => e.tree }

      case "search" if ownerName == "ImplicitsModule" =>
        args match
          case (t: Type) :: Nil =>
            // As the real `Implicits.search`: no uninstantiated type variable left in the tree
            // (ducktape's summoned `Factory` was `Vector.iterableFactory[A]`, rejected by -Xcheck-macros).
            val tree = ctx.typer.inferImplicitArg(t, pos.span)
            dotty.tools.dotc.typer.Inferencing.fullyDefinedType(tree.tpe, "", tree)
            Some(tree)
          case _ => None
      case "searchIgnoring" if ownerName == "ImplicitsModule" =>
        args match
          case (t: Type) :: ignored :: Nil =>
            val tree = ctx.typer.inferImplicitArg(t, pos.span, asObjectList(ignored).collect { case s: Symbol => s }.toSet)
            dotty.tools.dotc.typer.Inferencing.fullyDefinedType(tree.tpe, "", tree)
            Some(tree)
          case _ => None
      // Plain accessors of the typed-tree `*Methods` extension traits
      // (`quotes.reflect.Apply(...)`.fun, `Block`.statements, ...): the
      // `self` tree is the first (and only receiver) argument, the answer is
      // the matching field of the underlying dotc `tpd` node (what
      // `QuotesImpl` itself returns).
      case name if ownerName.endsWith("Methods") && treeAccessor(ownerName, name, args).isDefined =>
        treeAccessor(ownerName, name, args)
      case "tree" if ownerName == "ImplicitSearchSuccessMethods" =>
        args.headOption.collect { case t: Tree => t }
      case "explanation" if ownerName == "ImplicitSearchFailureMethods" =>
        args.headOption.collect { case t: Tree => t.tpe.asInstanceOf[dotty.tools.dotc.typer.Implicits.SearchFailureType].explanation }

      case name if ownerName == "defnModule" =>
        defnConstant(name).orElse(defnMethod(name, args))

      // The outermost inline call site, as QuotesImpl answers: `pos` is the
      // splice's own position, inside the inline method that holds it (munit's
      // `implicit inline def generate: Location = ${ locationImpl() }` gave
      // MacroCompat.scala:16 for every test). A macro annotation runs without
      // a MacroExpansion context; it keeps the splice position.
      case "ofMacroExpansion" if ownerName == "PositionModule" =>
        Some(MacroExpansion.position.getOrElse(pos.sourcePos))

      // `PositionMethods`: `Position` (`quotes.reflect.Position`) is a real
      // dotc `SourcePosition` under the hood -- these are its own plain real
      // members (real QuotesImpl, QuotesImpl.scala:3363-3373), called
      // directly the same way `TreeMethods#pos` above is. Needed by
      // munit/utest's own `Location`/`Clue`/source-echoing macros, which is
      // where this real-world gap was found (see docs/findings.md).
      case "start" if ownerName == "PositionMethods" =>
        args.headOption.collect { case p: dotty.tools.dotc.util.SourcePosition => Int.box(p.start) }
      case "end" if ownerName == "PositionMethods" =>
        args.headOption.collect { case p: dotty.tools.dotc.util.SourcePosition => Int.box(p.end) }
      case "sourceFile" if ownerName == "PositionMethods" =>
        args.headOption.collect { case p: dotty.tools.dotc.util.SourcePosition => p.source }
      case "startLine" if ownerName == "PositionMethods" =>
        args.headOption.collect { case p: dotty.tools.dotc.util.SourcePosition => Int.box(p.startLine) }
      case "endLine" if ownerName == "PositionMethods" =>
        args.headOption.collect { case p: dotty.tools.dotc.util.SourcePosition => Int.box(p.endLine) }
      case "startColumn" if ownerName == "PositionMethods" =>
        args.headOption.collect { case p: dotty.tools.dotc.util.SourcePosition => Int.box(p.startColumn) }
      case "endColumn" if ownerName == "PositionMethods" =>
        args.headOption.collect { case p: dotty.tools.dotc.util.SourcePosition => Int.box(p.endColumn) }
      case "sourceCode" if ownerName == "PositionMethods" =>
        args.headOption.collect { case p: dotty.tools.dotc.util.SourcePosition =>
          val contents = p.source.content()
          if contents.length < p.end then None
          else Some(new String(contents, p.start, p.end - p.start))
        }

      // `scala.StringContext` (real Java/Scala library, not part of Quotes
      // at all) -- macros build interpolated diagnostic strings (like
      // `report.info(s"...")`) via its ordinary, cross-module (no retained
      // body) `apply` method (`.s(...)` is an instance call, handled in
      // `interpretStdlibIntrinsic` instead).
      case "apply" if ownerStripped == "StringContext" =>
        val parts = args match { case (s: scala.collection.Seq[Object] @unchecked) :: Nil => s; case other => other }
        Some(scala.StringContext(parts.map(_.toString).toSeq*))
      case "newBuilder" if ownerStripped == "Set" =>
        Some(scala.collection.immutable.Set.newBuilder[Object])
      // `Set#map`/`filter`/... on a real host `HashSet` rebuild through its OWN
      // companion's `newBuilder` (`iterableFactory`); left to the generic path
      // that walks `HashSet.newBuilder`/`HashSetBuilder#result`, the result is a
      // hybrid interpreted `HashSet` whose `iterator`/`toList`/`contains` run
      // against a half-built trie (reports the right `size`, iterates as empty).
      // A 5+-element `Set` takes this path (`Set1`..`Set4` rebuild via
      // `Set.newBuilder` above) -- e.g. `blocks.map(_.toList).toList` in a macro.
      case "newBuilder" if ownerStripped == "HashSet" && fn.owner.fullName.toString.startsWith("scala.collection.immutable.") =>
        Some(scala.collection.immutable.HashSet.newBuilder[Object])
      case "newBuilder" if ownerStripped == "List" =>
        Some(List.newBuilder[Object])
      // `newBuilder` dispatched via the genuinely ABSTRACT `IterableFactory`
      // trait itself, not a concrete companion -- e.g. `Map#collect`'s real
      // default falls back to `Iterable`'s own generic factory for a
      // transformation that doesn't preserve Map shape, and our own
      // `"iterableFactory"` resolution (see `interpretStdlibIntrinsic`)
      // doesn't special-case every possible receiver shape that can lead
      // here. Nothing downstream cares which concrete sequence a builder
      // like this produces, only that it collects elements in order -- a
      // plain `List` builder is a safe, general default (same choice the
      // concrete `List`/`Set` cases just above already hardcode).
      case "newBuilder" if ownerName == "IterableFactory" =>
        Some(List.newBuilder[Object])
      case "apply" if ownerStripped == "List" =>
        val elems = args match { case (s: scala.collection.Seq[Object] @unchecked) :: Nil => s; case other => other }
        Some(elems.toList)
      case "empty" if ownerStripped == "List" =>
        Some(Nil)
      // `java.lang.Boolean.getBoolean`/etc: real JDK-native methods with no
      // Scala/dotc-compiled source at all (unlike everything else this
      // dispatcher handles) -- there's no tree of any kind to interpret, so
      // just run the real JDK method directly, the same way `Math` below does.
      case "getBoolean" if fn.owner == defn.BoxedBooleanModule.moduleClass =>
        args match
          case List(s: String) => Some(Boolean.box(java.lang.Boolean.parseBoolean(System.getProperty(s))))
          case _ => None
      // `java.lang.Class.forName(name[, initialize, loader])`: real
      // JDK-native reflection, and genuinely unanswerable here -- this
      // interpreter has no real classloading story at all (see `classOf[T]`
      // above: macro-time types aren't loadable classes, and this compiler
      // itself never dynamically loads arbitrary classes by name either,
      // see docs/findings.md "Blocker 2"). The only real caller observed is
      // `scala.runtime.ClassValueCompat`'s JDK-version feature probe
      // (`Class.forName("java.lang.ClassValue", ...)` guarded by its own
      // `catch case _: ClassNotFoundException`), where "not found" is
      // always a sound, if pessimistic, answer -- it just selects that
      // class's own plain `WeakHashMap`-backed fallback implementation.
      case "forName" if ownerStripped == "Class" && fn.owner.is(JavaDefined) =>
        val name = args.headOption.collect { case s: String => s }.getOrElse("")
        // Exception: a Scala standard-library module class (`scala.Some$`,
        // ...), which jsoniter-scala's compile-time config evaluator
        // (`NameMapper`'s JVM-reflection path, e.g. for
        // `withDiscriminatorFieldName(Some("type"))`) looks up by name to
        // call `apply` on. Those are already loaded in this very process.
        if name.startsWith("scala.") && name.endsWith("$") then
          try Some(dotty.tools.dotc.util.HostCompat.classForName(name))
          catch case _: ClassNotFoundException | _: LinkageError => throw classNotFound(name)
        else throw classNotFound(name)
      case name if ownerStripped == "Math" =>
        args.map {
          case i: Integer => i.intValue
          case l: java.lang.Long => l.longValue
          case d: java.lang.Double => d.doubleValue
          case f: java.lang.Float => f.floatValue
        } match
          case List(a: Int, b: Int) if name == "max" => Some(Int.box(math.max(a, b)))
          case List(a: Int, b: Int) if name == "min" => Some(Int.box(math.min(a, b)))
          case List(a: Long, b: Long) if name == "max" => Some(java.lang.Long.valueOf(math.max(a, b)))
          case List(a: Long, b: Long) if name == "min" => Some(java.lang.Long.valueOf(math.min(a, b)))
          case List(a: Double) if name == "abs" => Some(java.lang.Double.valueOf(math.abs(a)))
          case List(a: Int) if name == "abs" => Some(Int.box(math.abs(a)))
          case _ => None

      // `Predef`'s implicit `RichInt`/`RichLong`/etc wrapper conversions
      // (`0.until(n)` desugars to `intWrapper(0).until(n)`): identity is
      // enough since our `Int`/`Long` values are already boxed and the
      // actual range-building ops are separate intrinsics on that same
      // boxed value (see `interpretStdlibIntrinsic`).
      case ("intWrapper" | "longWrapper" | "byteWrapper" | "shortWrapper" | "charWrapper" | "doubleWrapper" | "floatWrapper") =>
        args.headOption

      case "apply" if ownerName == "TypeBoundsModule" =>
        args match
          case (lo: Type) :: (hi: Type) :: Nil => Some(TypeBounds(lo, hi))
          case _ => None
      case "empty" if ownerName == "TypeBoundsModule" =>
        Some(TypeBounds.empty)
      case "upper" if ownerName == "TypeBoundsModule" =>
        args.headOption.collect { case hi: Type => TypeBounds.upper(hi) }
      case "lower" if ownerName == "TypeBoundsModule" =>
        args.headOption.collect { case lo: Type => TypeBounds.lower(lo) }
      case "low" if ownerName == "TypeBoundsMethods" =>
        args.headOption.collect { case b: TypeBounds => b.lo.stripLazyRef }
      case "hi" if ownerName == "TypeBoundsMethods" =>
        args.headOption.collect { case b: TypeBounds => b.hi.stripLazyRef }

      // `TermModule#betaReduce(term)`: real QuotesImpl (QuotesImpl.scala:
      // 434-449) reduces `((x1, ..., xn) => body)(v1, ..., vn)`-shaped
      // applications via dotc's own REAL `dotty.tools.dotc.transform.
      // BetaReduce` utility -- called directly, same as any other
      // dotc-internal API this file already calls straight (not part of
      // the Quotes stub surface at all, a genuine compiler-internal
      // transform living in this same binary). Needed by macro libraries
      // that build a lambda application via `Expr.betaReduce` rather than
      // relying on the backend to inline it later (e.g. utest's own
      // `Tracer.traceOneWithCode`/`Tracer.apply`, `scli test`, see
      // docs/findings.md).
      case "betaReduce" if ownerName == "TermModule" =>
        args.headOption.collect { case t: Tree =>
          val reduced = new tpd.TreeMap {
            override def transform(tree: Tree)(using Context): Tree = tree match
              case tpd.Block(Nil, _) | tpd.Inlined(_, Nil, _) => super.transform(tree)
              case tpd.Apply(sel @ tpd.Select(expr, nme), args2) =>
                val t2 = tpd.cpy.Apply(tree)(tpd.cpy.Select(sel)(transform(expr), nme), args2)
                dotty.tools.dotc.transform.BetaReduce(t2).withSpan(tree.span)
              case tpd.Apply(ta @ tpd.TypeApply(sel @ tpd.Select(expr: Apply, nme), tpts), args2) =>
                val t2 = tpd.cpy.Apply(tree)(tpd.cpy.TypeApply(ta)(tpd.cpy.Select(sel)(transform(expr), nme), tpts), args2)
                dotty.tools.dotc.transform.BetaReduce(t2).withSpan(tree.span)
              case _ => dotty.tools.dotc.transform.BetaReduce(tree).withSpan(tree.span)
          }.transform(t)
          if reduced == t then None else Some(reduced)
        }

      case "apply" if ownerName == "MethodTypeModule" =>
        args match
          case (paramNames: List[String @unchecked]) :: (paramInfosExp: Function1[Object, Object] @unchecked) :: (resultTypeExp: Function1[Object, Object] @unchecked) :: Nil =>
            Some(MethodType(paramNames.map(_.toTermName))(
              mt => paramInfosExp(mt.asInstanceOf[Object]).asInstanceOf[List[Type]],
              mt => resultTypeExp(mt.asInstanceOf[Object]).asInstanceOf[Type]))
          case _ => None

      // `quotes.reflect.XxxModule#copy(original)(...)`: real QuotesImpl
      // implements essentially all of these as a thin `tpd.cpy.Xxx(original)(...)`
      // (dotc's own tree-copier, preserving span/type from `original` while
      // substituting the given children) -- needed by the real default
      // `TreeMap#transformTerm`/etc (`Quotes.scala`'s own library source,
      // itself real interpretable Scala, calling BACK into these `copy`
      // module methods for every tree shape it doesn't special-case), which
      // any macro's own `new TreeMap { override def transformXxx = ... }`
      // (calling `super.transformXxx` for every shape it doesn't override
      // itself) exercises broadly -- e.g. utest's own `Tracer.tracingMap`
      // (`scli test`, see docs/findings.md). Curated over the common TERM
      // shapes as exercised; `TypeTree`-shape copies
      // (`TypeSelect`/`Annotated`/etc) aren't covered yet.
      case "copy" if ownerName == "SelectModule" =>
        args match
          case (original: Tree) :: (qual: Tree) :: (name: String) :: Nil => Some(tpd.cpy.Select(original)(qual, name.toTermName))
          case _ => None
      case "copy" if ownerName == "IdentModule" =>
        args match
          case (original: Tree) :: (name: String) :: Nil => Some(tpd.cpy.Ident(original)(name.toTermName))
          case _ => None
      case "copy" if ownerName == "SuperModule" =>
        args match
          case (original: Tree) :: (qual: Tree) :: (mixOpt: Option[String @unchecked]) :: Nil =>
            Some(tpd.cpy.Super(original)(qual, mixOpt.map(x => dotty.tools.dotc.ast.untpd.Ident(x.toTypeName)).getOrElse(dotty.tools.dotc.ast.untpd.EmptyTypeIdent)))
          case _ => None
      // The list arguments may be lists built by interpreted code (a library `TreeMap`'s
      // `mapConserve`), hence `treeList`, as in `ApplyModule.apply`.
      case "copy" if ownerName == "ApplyModule" =>
        args match
          case (original: Tree) :: (fn2: Tree) :: as :: Nil => Some(tpd.cpy.Apply(original)(fn2, treeList(as)))
          case _ => None
      case "copy" if ownerName == "TypeApplyModule" =>
        args match
          case (original: Tree) :: (fn2: Tree) :: as :: Nil => Some(tpd.cpy.TypeApply(original)(fn2, treeList(as)))
          case _ => None
      case "copy" if ownerName == "LiteralModule" =>
        args match
          case (original: Tree) :: (c: dotty.tools.dotc.core.Constants.Constant) :: Nil => Some(tpd.cpy.Literal(original)(c))
          case _ => None
      case "copy" if ownerName == "NewModule" =>
        args match
          case (original: Tree) :: (tpt: Tree) :: Nil => Some(tpd.cpy.New(original)(tpt))
          case _ => None
      case "copy" if ownerName == "TypedModule" || ownerName == "TypedOrTestModule" =>
        args match
          case (original: Tree) :: (expr: Tree) :: (tpt: Tree) :: Nil => Some(tpd.cpy.Typed(original)(expr, tpt))
          case _ => None
      case "copy" if ownerName == "NamedArgModule" =>
        args match
          case (original: Tree) :: (name: String) :: (arg: Tree) :: Nil => Some(tpd.cpy.NamedArg(original)(name.toTermName, arg))
          case _ => None
      case "copy" if ownerName == "AssignModule" =>
        args match
          case (original: Tree) :: (lhs: Tree) :: (rhs: Tree) :: Nil => Some(tpd.cpy.Assign(original)(lhs, rhs))
          case _ => None
      case "copy" if ownerName == "BlockModule" =>
        args match
          case (original: Tree) :: (stats: List[Tree @unchecked]) :: (expr: Tree) :: Nil => Some(tpd.cpy.Block(original)(stats, expr))
          case _ => None
      case "copy" if ownerName == "IfModule" =>
        args match
          case (original: Tree) :: (cond: Tree) :: (thenp: Tree) :: (elsep: Tree) :: Nil => Some(tpd.cpy.If(original)(cond, thenp, elsep))
          case _ => None
      case "copy" if ownerName == "MatchModule" =>
        args match
          case (original: Tree) :: (sel: Tree) :: (cases: List[CaseDef @unchecked]) :: Nil => Some(tpd.cpy.Match(original)(sel, cases))
          case _ => None
      case "copy" if ownerName == "ClosureModule" =>
        args match
          case (original: Tree) :: (meth: Tree) :: (tpeOpt: Option[Type @unchecked]) :: Nil =>
            Some(tpd.cpy.Closure(original)(Nil, meth, tpeOpt.map(tpd.TypeTree(_)).getOrElse(tpd.EmptyTree)))
          case _ => None
      case "copy" if ownerName == "SummonFromModule" =>
        args match
          case (original: Tree) :: (cases: List[CaseDef @unchecked]) :: Nil => Some(tpd.cpy.Match(original)(tpd.EmptyTree, cases))
          case _ => None
      case "copy" if ownerName == "ReturnModule" =>
        args match
          case (original: Tree) :: (expr: Tree) :: (from: Symbol) :: Nil => Some(tpd.cpy.Return(original)(expr, tpd.ref(from)))
          case _ => None
      case "copy" if ownerName == "TryModule" =>
        args match
          case (original: Tree) :: (expr: Tree) :: (cases: List[CaseDef @unchecked]) :: (finalizerOpt: Option[Tree @unchecked]) :: Nil =>
            Some(tpd.cpy.Try(original)(expr, cases, finalizerOpt.getOrElse(tpd.EmptyTree)))
          case _ => None
      case "copy" if ownerName == "WhileModule" =>
        args match
          case (original: Tree) :: (cond: Tree) :: (body: Tree) :: Nil => Some(tpd.cpy.WhileDo(original)(cond, body))
          case _ => None
      case "copy" if ownerName == "RepeatedModule" =>
        args match
          case (original: Tree) :: (elems: List[Tree @unchecked]) :: (elemtpt: Tree) :: Nil => Some(tpd.cpy.SeqLiteral(original)(elems, elemtpt))
          case _ => None
      case "copy" if ownerName == "CaseDefModule" =>
        args match
          case (original: Tree) :: (pat: Tree) :: (guardOpt: Option[Tree @unchecked]) :: (rhs: Tree) :: Nil =>
            Some(tpd.cpy.CaseDef(original)(pat, guardOpt.getOrElse(tpd.EmptyTree), rhs))
          case _ => None
      case "copy" if ownerName == "ValDefModule" =>
        args match
          case (original: Tree) :: (name: String) :: (tpt: Tree) :: (rhsOpt: Option[Tree @unchecked]) :: Nil =>
            Some(tpd.cpy.ValDef(original)(name.toTermName, tpt, rhsOpt.getOrElse(tpd.EmptyTree)))
          case _ => None
      case "copy" if ownerName == "ClassDefModule" =>
        // As real `QuotesImpl`: keep the original `TypeDef`, swap the `Template`'s parts.
        args match
          case (original: Tree) :: (name: String) :: (constr: Tree) :: (parents: List[Tree @unchecked]) :: (selfOpt: Option[Tree @unchecked]) :: (body: List[Tree @unchecked]) :: Nil =>
            original match
              case dotty.tools.dotc.ast.Trees.TypeDef(_, originalImpl: tpd.Template) =>
                Some(tpd.cpy.TypeDef(original)(name.toTypeName, tpd.cpy.Template(originalImpl)(constr.asInstanceOf[tpd.DefDef], parents, Nil, selfOpt.getOrElse(tpd.EmptyValDef).asInstanceOf[tpd.ValDef], body)))
              case _ => None
          case _ => None
      case "copy" if ownerName == "DefDefModule" =>
        args match
          case (original: Tree) :: (name: String) :: (paramss: List[Tree @unchecked]) :: (tpt: Tree) :: (rhsOpt: Option[Tree @unchecked]) :: Nil =>
            Some(tpd.cpy.DefDef(original)(name.toTermName, paramss.asInstanceOf[List[tpd.ParamClause]], tpt, rhsOpt.getOrElse(tpd.EmptyTree)))
          case _ => None

      case _ => None
    // A case above that declines (`None`: e.g. its list pattern wants a host `List` and got one
    // built by interpreted code) still gets the generic answer from the real `QuotesImpl`.
    curated.orElse(quotesApiFallthrough(fn, args))
  end interpretQuotesApi

  /** An owner's name and its name without the module `$`, computed once per symbol: the guards of
   *  `interpretQuotesApi` read them on every call, and `Name.toString` allocates.
   */
  private final class OwnerNames(val name: String, val stripped: String, val mayBind: Boolean)
  // A `java.util.HashMap`: `get` returning null needs no `Option` or closure per call.
  private val ownerNameCache = new java.util.HashMap[Symbol, OwnerNames]
  private def ownerNames(owner: Symbol): OwnerNames =
    var r = ownerNameCache.get(owner)
    if r == null then
      val n = owner.name.toString
      r = OwnerNames(n, n.stripSuffix("$"), quotesApiOwnerMayBind(n))
      ownerNameCache.put(owner, r)
    r

  /** Every case of `moduleConstructor` is keyed by a `*Module` owner; the other calls have no
   *  tuple tests to go through.
   */
  private def quotesApiFallthrough(fn: Symbol, args: List[Object]): Option[Object] =
    val owner = fn.owner.name.toString
    if owner.endsWith("Module") then moduleConstructor(owner, fn.name.toString, args)
    else if owner.endsWith("Methods") then reflectMethods(owner, fn.name.toString, args)
    else None

  /** `ValDef.let(owner, name, rhs[, flags])(body)` and `ValDef.let(owner, terms)(body)` (jsoniter-scala),
   *  by the real `QuotesImpl`, `body` (an interpreted function) applied to the new reference(s).
   */
  private def valDefLet(args: List[Object]): Option[Object] =
    val q = scala.quoted.runtime.impl.QuotesImpl().asInstanceOf[scala.quoted.runtime.impl.QuotesImpl]
    import q.reflect.*
    def apply(f: Object, ref: Object): Term = applyFn1(f, ref)(using emptyEnv).asInstanceOf[Term]
    args match
      case (owner: Symbol) :: (name: String) :: (rhs: Tree) :: flags :: f :: Nil =>
        Some(ValDef.let(owner.asInstanceOf[q.reflect.Symbol], name, rhs.asInstanceOf[Term], flags.asInstanceOf[Flags])(r => apply(f, r)))
      case (owner: Symbol) :: (name: String) :: (rhs: Tree) :: f :: Nil =>
        Some(ValDef.let(owner.asInstanceOf[q.reflect.Symbol], name, rhs.asInstanceOf[Term])(r => apply(f, r)))
      // `let(owner, rhs)(body)`, whose library body is `let(owner, "x", rhs)(body)`
      case (owner: Symbol) :: (rhs: Tree) :: f :: Nil =>
        Some(ValDef.let(owner.asInstanceOf[q.reflect.Symbol], "x", rhs.asInstanceOf[Term])(r => apply(f, r)))
      case (owner: Symbol) :: terms :: f :: Nil =>
        Some(ValDef.let(owner.asInstanceOf[q.reflect.Symbol], asObjectList(terms).asInstanceOf[List[Term]])(rs => apply(f, rs)))
      case _ => None

  /** The `quotes.reflect` module methods (`Bind.copy`, `Symbol.newVal`, ...) with no case in
   *  `interpretQuotesApi` or `moduleConstructor`, answered by the real `QuotesImpl` like
   *  `reflectMethods` (same generator; `unapply`s are matched by `matchConcreteUnapply`).
   */
  private def reflectModules(owner: String, name: String, args: List[Object]): Option[Object] =
    val q = scala.quoted.runtime.impl.QuotesImpl().asInstanceOf[scala.quoted.runtime.impl.QuotesImpl]
    import q.reflect.{*, given}
    try
      (owner, name, args.length) match
        case ("CompilationInfoModule", "isWhileTyping", 0) => Some((CompilationInfo.isWhileTyping).asInstanceOf[Object])
        case ("CompilationInfoModule", "XmacroSettings", 0) => Some((CompilationInfo.XmacroSettings).asInstanceOf[Object])
        case ("PackageClauseModule", "apply", 2) => Some((PackageClause.apply(args(0).asInstanceOf[Ref], asObjectList(args(1)).asInstanceOf[List[Tree]])).asInstanceOf[Object])
        case ("PackageClauseModule", "copy", 3) => Some((PackageClause.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Ref], asObjectList(args(2)).asInstanceOf[List[Tree]])).asInstanceOf[Object])
        case ("ImportModule", "apply", 2) => Some((Import.apply(args(0).asInstanceOf[Term], asObjectList(args(1)).asInstanceOf[List[Selector]])).asInstanceOf[Object])
        case ("ImportModule", "copy", 3) => Some((Import.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Term], asObjectList(args(2)).asInstanceOf[List[Selector]])).asInstanceOf[Object])
        case ("ClassDefModule", "apply", 3) => Some((ClassDef.apply(args(0).asInstanceOf[Symbol], asObjectList(args(1)).asInstanceOf[List[Tree /* Term | TypeTree */]], asObjectList(args(2)).asInstanceOf[List[Statement]])).asInstanceOf[Object])
        case ("ClassDefModule", "copy", 6) => Some((ClassDef.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[String], args(2).asInstanceOf[DefDef], asObjectList(args(3)).asInstanceOf[List[Tree /* Term | TypeTree */]], args(4).asInstanceOf[Option[ValDef]], asObjectList(args(5)).asInstanceOf[List[Statement]])).asInstanceOf[Object])
        case ("ClassDefModule", "module", 3) => Some((ClassDef.module(args(0).asInstanceOf[Symbol], asObjectList(args(1)).asInstanceOf[List[Tree /* Term | TypeTree */]], asObjectList(args(2)).asInstanceOf[List[Statement]])).asInstanceOf[Object])
        case ("DefDefModule", "copy", 5) => Some((DefDef.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[String], asObjectList(args(2)).asInstanceOf[List[ParamClause]], args(3).asInstanceOf[TypeTree], args(4).asInstanceOf[Option[Term]])).asInstanceOf[Object])
        case ("ValDefModule", "apply", 2) => Some((ValDef.apply(args(0).asInstanceOf[Symbol], args(1).asInstanceOf[Option[Term]])).asInstanceOf[Object])
        case ("ValDefModule", "copy", 4) => Some((ValDef.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[String], args(2).asInstanceOf[TypeTree], args(3).asInstanceOf[Option[Term]])).asInstanceOf[Object])
        case ("TypeDefModule", "apply", 1) => Some((TypeDef.apply(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("TypeDefModule", "copy", 3) => Some((TypeDef.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[String], args(2).asInstanceOf[Tree])).asInstanceOf[Object])
        case ("TermModule", "betaReduce", 1) => Some((Term.betaReduce(args(0).asInstanceOf[Term])).asInstanceOf[Object])
        case ("RefModule", "term", 1) => Some((Ref.term(args(0).asInstanceOf[TermRef])).asInstanceOf[Object])
        case ("RefModule", "apply", 1) => Some((Ref.apply(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("IdentModule", "apply", 1) => Some((Ident.apply(args(0).asInstanceOf[TermRef])).asInstanceOf[Object])
        case ("IdentModule", "copy", 2) => Some((Ident.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[String])).asInstanceOf[Object])
        case ("WildcardModule", "apply", 0) => Some((Wildcard.apply()).asInstanceOf[Object])
        case ("SelectModule", "apply", 2) => Some((Select.apply(args(0).asInstanceOf[Term], args(1).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SelectModule", "unique", 2) => Some((Select.unique(args(0).asInstanceOf[Term], args(1).asInstanceOf[String])).asInstanceOf[Object])
        case ("SelectModule", "overloaded", 4) => Some((Select.overloaded(args(0).asInstanceOf[Term], args(1).asInstanceOf[String], asObjectList(args(2)).asInstanceOf[List[TypeRepr]], asObjectList(args(3)).asInstanceOf[List[Term]])).asInstanceOf[Object])
        case ("SelectModule", "overloaded", 5) => Some((Select.overloaded(args(0).asInstanceOf[Term], args(1).asInstanceOf[String], asObjectList(args(2)).asInstanceOf[List[TypeRepr]], asObjectList(args(3)).asInstanceOf[List[Term]], args(4).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("SelectModule", "copy", 3) => Some((Select.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Term], args(2).asInstanceOf[String])).asInstanceOf[Object])
        case ("LiteralModule", "apply", 1) => Some((Literal.apply(args(0).asInstanceOf[Constant])).asInstanceOf[Object])
        case ("LiteralModule", "copy", 2) => Some((Literal.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Constant])).asInstanceOf[Object])
        case ("ThisModule", "apply", 1) => Some((This.apply(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("ThisModule", "copy", 2) => Some((This.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Option[String]])).asInstanceOf[Object])
        case ("NewModule", "apply", 1) => Some((New.apply(args(0).asInstanceOf[TypeTree])).asInstanceOf[Object])
        case ("NewModule", "copy", 2) => Some((New.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[TypeTree])).asInstanceOf[Object])
        case ("NamedArgModule", "apply", 2) => Some((NamedArg.apply(args(0).asInstanceOf[String], args(1).asInstanceOf[Term])).asInstanceOf[Object])
        case ("NamedArgModule", "copy", 3) => Some((NamedArg.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[String], args(2).asInstanceOf[Term])).asInstanceOf[Object])
        case ("ApplyModule", "apply", 2) => Some((Apply.apply(args(0).asInstanceOf[Term], asObjectList(args(1)).asInstanceOf[List[Term]])).asInstanceOf[Object])
        case ("ApplyModule", "copy", 3) => Some((Apply.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Term], asObjectList(args(2)).asInstanceOf[List[Term]])).asInstanceOf[Object])
        case ("TypeApplyModule", "apply", 2) => Some((TypeApply.apply(args(0).asInstanceOf[Term], asObjectList(args(1)).asInstanceOf[List[TypeTree]])).asInstanceOf[Object])
        case ("TypeApplyModule", "copy", 3) => Some((TypeApply.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Term], asObjectList(args(2)).asInstanceOf[List[TypeTree]])).asInstanceOf[Object])
        case ("SuperModule", "apply", 2) => Some((Super.apply(args(0).asInstanceOf[Term], args(1).asInstanceOf[Option[String]])).asInstanceOf[Object])
        case ("SuperModule", "copy", 3) => Some((Super.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Term], args(2).asInstanceOf[Option[String]])).asInstanceOf[Object])
        case ("TypedModule", "apply", 2) => Some((Typed.apply(args(0).asInstanceOf[Term], args(1).asInstanceOf[TypeTree])).asInstanceOf[Object])
        case ("TypedModule", "copy", 3) => Some((Typed.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Term], args(2).asInstanceOf[TypeTree])).asInstanceOf[Object])
        case ("AssignModule", "apply", 2) => Some((Assign.apply(args(0).asInstanceOf[Term], args(1).asInstanceOf[Term])).asInstanceOf[Object])
        case ("AssignModule", "copy", 3) => Some((Assign.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Term], args(2).asInstanceOf[Term])).asInstanceOf[Object])
        case ("BlockModule", "apply", 2) => Some((Block.apply(asObjectList(args(0)).asInstanceOf[List[Statement]], args(1).asInstanceOf[Term])).asInstanceOf[Object])
        case ("BlockModule", "copy", 3) => Some((Block.copy(args(0).asInstanceOf[Tree])(asObjectList(args(1)).asInstanceOf[List[Statement]], args(2).asInstanceOf[Term])).asInstanceOf[Object])
        case ("ClosureModule", "apply", 2) => Some((Closure.apply(args(0).asInstanceOf[Term], args(1).asInstanceOf[Option[TypeRepr]])).asInstanceOf[Object])
        case ("ClosureModule", "copy", 3) => Some((Closure.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Tree], args(2).asInstanceOf[Option[TypeRepr]])).asInstanceOf[Object])
        case ("IfModule", "apply", 3) => Some((If.apply(args(0).asInstanceOf[Term], args(1).asInstanceOf[Term], args(2).asInstanceOf[Term])).asInstanceOf[Object])
        case ("IfModule", "copy", 4) => Some((If.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Term], args(2).asInstanceOf[Term], args(3).asInstanceOf[Term])).asInstanceOf[Object])
        case ("MatchModule", "apply", 2) => Some((Match.apply(args(0).asInstanceOf[Term], asObjectList(args(1)).asInstanceOf[List[CaseDef]])).asInstanceOf[Object])
        case ("MatchModule", "copy", 3) => Some((Match.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Term], asObjectList(args(2)).asInstanceOf[List[CaseDef]])).asInstanceOf[Object])
        case ("SummonFromModule", "apply", 1) => Some((SummonFrom.apply(asObjectList(args(0)).asInstanceOf[List[CaseDef]])).asInstanceOf[Object])
        case ("SummonFromModule", "copy", 2) => Some((SummonFrom.copy(args(0).asInstanceOf[Tree])(asObjectList(args(1)).asInstanceOf[List[CaseDef]])).asInstanceOf[Object])
        case ("TryModule", "apply", 3) => Some((Try.apply(args(0).asInstanceOf[Term], asObjectList(args(1)).asInstanceOf[List[CaseDef]], args(2).asInstanceOf[Option[Term]])).asInstanceOf[Object])
        case ("TryModule", "copy", 4) => Some((Try.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Term], asObjectList(args(2)).asInstanceOf[List[CaseDef]], args(3).asInstanceOf[Option[Term]])).asInstanceOf[Object])
        case ("ReturnModule", "apply", 2) => Some((Return.apply(args(0).asInstanceOf[Term], args(1).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("ReturnModule", "copy", 3) => Some((Return.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Term], args(2).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("RepeatedModule", "apply", 2) => Some((Repeated.apply(asObjectList(args(0)).asInstanceOf[List[Term]], args(1).asInstanceOf[TypeTree])).asInstanceOf[Object])
        case ("RepeatedModule", "copy", 3) => Some((Repeated.copy(args(0).asInstanceOf[Tree])(asObjectList(args(1)).asInstanceOf[List[Term]], args(2).asInstanceOf[TypeTree])).asInstanceOf[Object])
        case ("InlinedModule", "apply", 3) => Some((Inlined.apply(args(0).asInstanceOf[Option[Tree /* Term | TypeTree */]], asObjectList(args(1)).asInstanceOf[List[Definition]], args(2).asInstanceOf[Term])).asInstanceOf[Object])
        case ("InlinedModule", "copy", 4) => Some((Inlined.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Option[Tree /* Term | TypeTree */]], asObjectList(args(2)).asInstanceOf[List[Definition]], args(3).asInstanceOf[Term])).asInstanceOf[Object])
        case ("SelectOuterModule", "apply", 3) => Some((SelectOuter.apply(args(0).asInstanceOf[Term], args(1).asInstanceOf[String], args(2).asInstanceOf[Int])).asInstanceOf[Object])
        case ("SelectOuterModule", "copy", 4) => Some((SelectOuter.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Term], args(2).asInstanceOf[String], args(3).asInstanceOf[Int])).asInstanceOf[Object])
        case ("WhileModule", "apply", 2) => Some((While.apply(args(0).asInstanceOf[Term], args(1).asInstanceOf[Term])).asInstanceOf[Object])
        case ("WhileModule", "copy", 3) => Some((While.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Term], args(2).asInstanceOf[Term])).asInstanceOf[Object])
        case ("TypedOrTestModule", "apply", 2) => Some((TypedOrTest.apply(args(0).asInstanceOf[Tree], args(1).asInstanceOf[TypeTree])).asInstanceOf[Object])
        case ("TypedOrTestModule", "copy", 3) => Some((TypedOrTest.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Tree], args(2).asInstanceOf[TypeTree])).asInstanceOf[Object])
        case ("TypeTreeModule", "ref", 1) => Some((TypeTree.ref(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("InferredModule", "apply", 1) => Some((Inferred.apply(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeIdentModule", "apply", 1) => Some((TypeIdent.apply(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("TypeIdentModule", "copy", 2) => Some((TypeIdent.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[String])).asInstanceOf[Object])
        case ("TypeSelectModule", "apply", 2) => Some((TypeSelect.apply(args(0).asInstanceOf[Term], args(1).asInstanceOf[String])).asInstanceOf[Object])
        case ("TypeSelectModule", "copy", 3) => Some((TypeSelect.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Term], args(2).asInstanceOf[String])).asInstanceOf[Object])
        case ("TypeProjectionModule", "apply", 2) => Some((TypeProjection.apply(args(0).asInstanceOf[TypeTree], args(1).asInstanceOf[String])).asInstanceOf[Object])
        case ("TypeProjectionModule", "copy", 3) => Some((TypeProjection.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[TypeTree], args(2).asInstanceOf[String])).asInstanceOf[Object])
        case ("SingletonModule", "apply", 1) => Some((Singleton.apply(args(0).asInstanceOf[Term])).asInstanceOf[Object])
        case ("SingletonModule", "copy", 2) => Some((Singleton.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Term])).asInstanceOf[Object])
        case ("RefinedModule", "apply", 3) => Some((Refined.apply(args(0).asInstanceOf[TypeTree], asObjectList(args(1)).asInstanceOf[List[Definition]], args(2).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("RefinedModule", "copy", 3) => Some((Refined.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[TypeTree], asObjectList(args(2)).asInstanceOf[List[Definition]])).asInstanceOf[Object])
        case ("AppliedModule", "apply", 2) => Some((Applied.apply(args(0).asInstanceOf[TypeTree], asObjectList(args(1)).asInstanceOf[List[Tree /*TypeTree | TypeBoundsTree*/]])).asInstanceOf[Object])
        case ("AppliedModule", "copy", 3) => Some((Applied.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[TypeTree], asObjectList(args(2)).asInstanceOf[List[Tree /*TypeTree | TypeBoundsTree*/]])).asInstanceOf[Object])
        case ("AnnotatedModule", "apply", 2) => Some((Annotated.apply(args(0).asInstanceOf[TypeTree], args(1).asInstanceOf[Term])).asInstanceOf[Object])
        case ("AnnotatedModule", "copy", 3) => Some((Annotated.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[TypeTree], args(2).asInstanceOf[Term])).asInstanceOf[Object])
        case ("MatchTypeTreeModule", "apply", 3) => Some((MatchTypeTree.apply(args(0).asInstanceOf[Option[TypeTree]], args(1).asInstanceOf[TypeTree], asObjectList(args(2)).asInstanceOf[List[TypeCaseDef]])).asInstanceOf[Object])
        case ("MatchTypeTreeModule", "copy", 4) => Some((MatchTypeTree.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Option[TypeTree]], args(2).asInstanceOf[TypeTree], asObjectList(args(3)).asInstanceOf[List[TypeCaseDef]])).asInstanceOf[Object])
        case ("ByNameModule", "apply", 1) => Some((ByName.apply(args(0).asInstanceOf[TypeTree])).asInstanceOf[Object])
        case ("ByNameModule", "copy", 2) => Some((ByName.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[TypeTree])).asInstanceOf[Object])
        case ("LambdaTypeTreeModule", "apply", 2) => Some((LambdaTypeTree.apply(asObjectList(args(0)).asInstanceOf[List[TypeDef]], args(1).asInstanceOf[Tree /*TypeTree | TypeBoundsTree*/])).asInstanceOf[Object])
        case ("LambdaTypeTreeModule", "copy", 3) => Some((LambdaTypeTree.copy(args(0).asInstanceOf[Tree])(asObjectList(args(1)).asInstanceOf[List[TypeDef]], args(2).asInstanceOf[Tree /*TypeTree | TypeBoundsTree*/])).asInstanceOf[Object])
        case ("TypeBindModule", "copy", 3) => Some((TypeBind.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[String], args(2).asInstanceOf[Tree /*TypeTree | TypeBoundsTree*/])).asInstanceOf[Object])
        case ("TypeBlockModule", "apply", 2) => Some((TypeBlock.apply(asObjectList(args(0)).asInstanceOf[List[TypeDef]], args(1).asInstanceOf[TypeTree])).asInstanceOf[Object])
        case ("TypeBlockModule", "copy", 3) => Some((TypeBlock.copy(args(0).asInstanceOf[Tree])(asObjectList(args(1)).asInstanceOf[List[TypeDef]], args(2).asInstanceOf[TypeTree])).asInstanceOf[Object])
        case ("TypeBoundsTreeModule", "apply", 2) => Some((TypeBoundsTree.apply(args(0).asInstanceOf[TypeTree], args(1).asInstanceOf[TypeTree])).asInstanceOf[Object])
        case ("TypeBoundsTreeModule", "copy", 3) => Some((TypeBoundsTree.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[TypeTree], args(2).asInstanceOf[TypeTree])).asInstanceOf[Object])
        case ("WildcardTypeTreeModule", "apply", 1) => Some((WildcardTypeTree.apply(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("CaseDefModule", "apply", 3) => Some((CaseDef.apply(args(0).asInstanceOf[Tree], args(1).asInstanceOf[Option[Term]], args(2).asInstanceOf[Term])).asInstanceOf[Object])
        case ("CaseDefModule", "copy", 4) => Some((CaseDef.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Tree], args(2).asInstanceOf[Option[Term]], args(3).asInstanceOf[Term])).asInstanceOf[Object])
        case ("TypeCaseDefModule", "apply", 2) => Some((TypeCaseDef.apply(args(0).asInstanceOf[TypeTree], args(1).asInstanceOf[TypeTree])).asInstanceOf[Object])
        case ("TypeCaseDefModule", "copy", 3) => Some((TypeCaseDef.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[TypeTree], args(2).asInstanceOf[TypeTree])).asInstanceOf[Object])
        case ("BindModule", "apply", 2) => Some((Bind.apply(args(0).asInstanceOf[Symbol], args(1).asInstanceOf[Tree])).asInstanceOf[Object])
        case ("BindModule", "copy", 3) => Some((Bind.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[String], args(2).asInstanceOf[Tree])).asInstanceOf[Object])
        case ("UnapplyModule", "apply", 3) => Some((Unapply.apply(args(0).asInstanceOf[Term], asObjectList(args(1)).asInstanceOf[List[Term]], asObjectList(args(2)).asInstanceOf[List[Tree]])).asInstanceOf[Object])
        case ("UnapplyModule", "copy", 4) => Some((Unapply.copy(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Term], asObjectList(args(2)).asInstanceOf[List[Term]], asObjectList(args(3)).asInstanceOf[List[Tree]])).asInstanceOf[Object])
        case ("AlternativesModule", "apply", 1) => Some((Alternatives.apply(asObjectList(args(0)).asInstanceOf[List[Tree]])).asInstanceOf[Object])
        case ("AlternativesModule", "copy", 2) => Some((Alternatives.copy(args(0).asInstanceOf[Tree])(asObjectList(args(1)).asInstanceOf[List[Tree]])).asInstanceOf[Object])
        case ("TermParamClauseModule", "apply", 1) => Some((TermParamClause.apply(asObjectList(args(0)).asInstanceOf[List[ValDef]])).asInstanceOf[Object])
        case ("TypeParamClauseModule", "apply", 1) => Some((TypeParamClause.apply(asObjectList(args(0)).asInstanceOf[List[TypeDef]])).asInstanceOf[Object])
        case ("ConstantTypeModule", "apply", 1) => Some((ConstantType.apply(args(0).asInstanceOf[Constant])).asInstanceOf[Object])
        case ("TermRefModule", "apply", 2) => Some((TermRef.apply(args(0).asInstanceOf[TypeRepr], args(1).asInstanceOf[String])).asInstanceOf[Object])
        case ("SuperTypeModule", "apply", 2) => Some((SuperType.apply(args(0).asInstanceOf[TypeRepr], args(1).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("RefinementModule", "apply", 3) => Some((Refinement.apply(args(0).asInstanceOf[TypeRepr], args(1).asInstanceOf[String], args(2).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("AppliedTypeModule", "apply", 2) => Some((AppliedType.apply(args(0).asInstanceOf[TypeRepr], asObjectList(args(1)).asInstanceOf[List[TypeRepr]])).asInstanceOf[Object])
        case ("AnnotatedTypeModule", "apply", 2) => Some((AnnotatedType.apply(args(0).asInstanceOf[TypeRepr], args(1).asInstanceOf[Term])).asInstanceOf[Object])
        case ("AndTypeModule", "apply", 2) => Some((AndType.apply(args(0).asInstanceOf[TypeRepr], args(1).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("OrTypeModule", "apply", 2) => Some((OrType.apply(args(0).asInstanceOf[TypeRepr], args(1).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("MatchTypeModule", "apply", 3) => Some((MatchType.apply(args(0).asInstanceOf[TypeRepr], args(1).asInstanceOf[TypeRepr], asObjectList(args(2)).asInstanceOf[List[TypeRepr]])).asInstanceOf[Object])
        case ("ByNameTypeModule", "apply", 1) => Some((ByNameType.apply(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("MatchCaseModule", "apply", 2) => Some((MatchCase.apply(args(0).asInstanceOf[TypeRepr], args(1).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeBoundsModule", "apply", 2) => Some((TypeBounds.apply(args(0).asInstanceOf[TypeRepr], args(1).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeBoundsModule", "empty", 0) => Some((TypeBounds.empty).asInstanceOf[Object])
        case ("TypeBoundsModule", "upper", 1) => Some((TypeBounds.upper(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeBoundsModule", "lower", 1) => Some((TypeBounds.lower(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("FlexibleTypeModule", "apply", 1) => Some((FlexibleType.apply(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("BooleanConstantModule", "apply", 1) => Some((BooleanConstant.apply(args(0).asInstanceOf[Boolean])).asInstanceOf[Object])
        case ("ByteConstantModule", "apply", 1) => Some((ByteConstant.apply(args(0).asInstanceOf[Byte])).asInstanceOf[Object])
        case ("ShortConstantModule", "apply", 1) => Some((ShortConstant.apply(args(0).asInstanceOf[Short])).asInstanceOf[Object])
        case ("IntConstantModule", "apply", 1) => Some((IntConstant.apply(args(0).asInstanceOf[Int])).asInstanceOf[Object])
        case ("LongConstantModule", "apply", 1) => Some((LongConstant.apply(args(0).asInstanceOf[Long])).asInstanceOf[Object])
        case ("FloatConstantModule", "apply", 1) => Some((FloatConstant.apply(args(0).asInstanceOf[Float])).asInstanceOf[Object])
        case ("DoubleConstantModule", "apply", 1) => Some((DoubleConstant.apply(args(0).asInstanceOf[Double])).asInstanceOf[Object])
        case ("CharConstantModule", "apply", 1) => Some((CharConstant.apply(args(0).asInstanceOf[Char])).asInstanceOf[Object])
        case ("StringConstantModule", "apply", 1) => Some((StringConstant.apply(args(0).asInstanceOf[String])).asInstanceOf[Object])
        case ("UnitConstantModule", "apply", 0) => Some((UnitConstant.apply()).asInstanceOf[Object])
        case ("NullConstantModule", "apply", 0) => Some((NullConstant.apply()).asInstanceOf[Object])
        case ("ClassOfConstantModule", "apply", 1) => Some((ClassOfConstant.apply(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("ImplicitsModule", "search", 1) => Some((Implicits.search(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("SymbolModule", "spliceOwner", 0) => Some((Symbol.spliceOwner).asInstanceOf[Object])
        case ("SymbolModule", "requiredPackage", 1) => Some((Symbol.requiredPackage(args(0).asInstanceOf[String])).asInstanceOf[Object])
        case ("SymbolModule", "requiredClass", 1) => Some((Symbol.requiredClass(args(0).asInstanceOf[String])).asInstanceOf[Object])
        case ("SymbolModule", "requiredModule", 1) => Some((Symbol.requiredModule(args(0).asInstanceOf[String])).asInstanceOf[Object])
        case ("SymbolModule", "requiredMethod", 1) => Some((Symbol.requiredMethod(args(0).asInstanceOf[String])).asInstanceOf[Object])
        case ("SymbolModule", "classSymbol", 1) => Some((Symbol.classSymbol(args(0).asInstanceOf[String])).asInstanceOf[Object])
        case ("SymbolModule", "newMethod", 3) => Some((Symbol.newMethod(args(0).asInstanceOf[Symbol], args(1).asInstanceOf[String], args(2).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("SymbolModule", "newMethod", 5) => Some((Symbol.newMethod(args(0).asInstanceOf[Symbol], args(1).asInstanceOf[String], args(2).asInstanceOf[TypeRepr], args(3).asInstanceOf[Flags], args(4).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolModule", "newVal", 5) => Some((Symbol.newVal(args(0).asInstanceOf[Symbol], args(1).asInstanceOf[String], args(2).asInstanceOf[TypeRepr], args(3).asInstanceOf[Flags], args(4).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolModule", "newBind", 4) => Some((Symbol.newBind(args(0).asInstanceOf[Symbol], args(1).asInstanceOf[String], args(2).asInstanceOf[Flags], args(3).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("SymbolModule", "newTypeAlias", 5) => Some((Symbol.newTypeAlias(args(0).asInstanceOf[Symbol], args(1).asInstanceOf[String], args(2).asInstanceOf[Flags], args(3).asInstanceOf[TypeRepr], args(4).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolModule", "newBoundedType", 5) => Some((Symbol.newBoundedType(args(0).asInstanceOf[Symbol], args(1).asInstanceOf[String], args(2).asInstanceOf[Flags], args(3).asInstanceOf[TypeBounds], args(4).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolModule", "noSymbol", 0) => Some((Symbol.noSymbol).asInstanceOf[Object])
        case ("SymbolModule", "freshName", 1) => Some((Symbol.freshName(args(0).asInstanceOf[String])).asInstanceOf[Object])
        case ("defnModule", "RootPackage", 0) => Some((defn.RootPackage).asInstanceOf[Object])
        case ("defnModule", "RootClass", 0) => Some((defn.RootClass).asInstanceOf[Object])
        case ("defnModule", "EmptyPackageClass", 0) => Some((defn.EmptyPackageClass).asInstanceOf[Object])
        case ("defnModule", "ScalaPackage", 0) => Some((defn.ScalaPackage).asInstanceOf[Object])
        case ("defnModule", "ScalaPackageClass", 0) => Some((defn.ScalaPackageClass).asInstanceOf[Object])
        case ("defnModule", "AnyClass", 0) => Some((defn.AnyClass).asInstanceOf[Object])
        case ("defnModule", "MatchableClass", 0) => Some((defn.MatchableClass).asInstanceOf[Object])
        case ("defnModule", "AnyValClass", 0) => Some((defn.AnyValClass).asInstanceOf[Object])
        case ("defnModule", "ObjectClass", 0) => Some((defn.ObjectClass).asInstanceOf[Object])
        case ("defnModule", "AnyRefClass", 0) => Some((defn.AnyRefClass).asInstanceOf[Object])
        case ("defnModule", "NullClass", 0) => Some((defn.NullClass).asInstanceOf[Object])
        case ("defnModule", "NothingClass", 0) => Some((defn.NothingClass).asInstanceOf[Object])
        case ("defnModule", "UnitClass", 0) => Some((defn.UnitClass).asInstanceOf[Object])
        case ("defnModule", "ByteClass", 0) => Some((defn.ByteClass).asInstanceOf[Object])
        case ("defnModule", "ShortClass", 0) => Some((defn.ShortClass).asInstanceOf[Object])
        case ("defnModule", "CharClass", 0) => Some((defn.CharClass).asInstanceOf[Object])
        case ("defnModule", "IntClass", 0) => Some((defn.IntClass).asInstanceOf[Object])
        case ("defnModule", "LongClass", 0) => Some((defn.LongClass).asInstanceOf[Object])
        case ("defnModule", "FloatClass", 0) => Some((defn.FloatClass).asInstanceOf[Object])
        case ("defnModule", "DoubleClass", 0) => Some((defn.DoubleClass).asInstanceOf[Object])
        case ("defnModule", "BooleanClass", 0) => Some((defn.BooleanClass).asInstanceOf[Object])
        case ("defnModule", "StringClass", 0) => Some((defn.StringClass).asInstanceOf[Object])
        case ("defnModule", "ClassClass", 0) => Some((defn.ClassClass).asInstanceOf[Object])
        case ("defnModule", "ArrayClass", 0) => Some((defn.ArrayClass).asInstanceOf[Object])
        case ("defnModule", "PredefModule", 0) => Some((defn.PredefModule).asInstanceOf[Object])
        case ("defnModule", "Predef_classOf", 0) => Some((defn.Predef_classOf).asInstanceOf[Object])
        case ("defnModule", "JavaLangPackage", 0) => Some((defn.JavaLangPackage).asInstanceOf[Object])
        case ("defnModule", "ArrayModule", 0) => Some((defn.ArrayModule).asInstanceOf[Object])
        case ("defnModule", "Array_apply", 0) => Some((defn.Array_apply).asInstanceOf[Object])
        case ("defnModule", "Array_clone", 0) => Some((defn.Array_clone).asInstanceOf[Object])
        case ("defnModule", "Array_length", 0) => Some((defn.Array_length).asInstanceOf[Object])
        case ("defnModule", "Array_update", 0) => Some((defn.Array_update).asInstanceOf[Object])
        case ("defnModule", "RepeatedParamClass", 0) => Some((defn.RepeatedParamClass).asInstanceOf[Object])
        case ("defnModule", "RepeatedAnnot", 0) => Some((defn.RepeatedAnnot).asInstanceOf[Object])
        case ("defnModule", "OptionClass", 0) => Some((defn.OptionClass).asInstanceOf[Object])
        case ("defnModule", "NoneModule", 0) => Some((defn.NoneModule).asInstanceOf[Object])
        case ("defnModule", "SomeModule", 0) => Some((defn.SomeModule).asInstanceOf[Object])
        case ("defnModule", "ProductClass", 0) => Some((defn.ProductClass).asInstanceOf[Object])
        case ("defnModule", "FunctionClass", 1) => Some((defn.FunctionClass(args(0).asInstanceOf[Int])).asInstanceOf[Object])
        case ("defnModule", "FunctionClass", 2) => Some((defn.FunctionClass(args(0).asInstanceOf[Int], args(1).asInstanceOf[Boolean])).asInstanceOf[Object])
        case ("defnModule", "PolyFunctionClass", 0) => Some((defn.PolyFunctionClass).asInstanceOf[Object])
        case ("defnModule", "TupleClass", 1) => Some((defn.TupleClass(args(0).asInstanceOf[Int])).asInstanceOf[Object])
        case ("defnModule", "isTupleClass", 1) => Some((defn.isTupleClass(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("defnModule", "ScalaPrimitiveValueClasses", 0) => Some((defn.ScalaPrimitiveValueClasses).asInstanceOf[Object])
        case ("defnModule", "ScalaNumericValueClasses", 0) => Some((defn.ScalaNumericValueClasses).asInstanceOf[Object])
        case ("FlagsModule", "Abstract", 0) => Some((Flags.Abstract).asInstanceOf[Object])
        case ("FlagsModule", "AbsOverride", 0) => Some((Flags.AbsOverride).asInstanceOf[Object])
        case ("FlagsModule", "Artifact", 0) => Some((Flags.Artifact).asInstanceOf[Object])
        case ("FlagsModule", "Case", 0) => Some((Flags.Case).asInstanceOf[Object])
        case ("FlagsModule", "CaseAccessor", 0) => Some((Flags.CaseAccessor).asInstanceOf[Object])
        case ("FlagsModule", "Contravariant", 0) => Some((Flags.Contravariant).asInstanceOf[Object])
        case ("FlagsModule", "Covariant", 0) => Some((Flags.Covariant).asInstanceOf[Object])
        case ("FlagsModule", "Deferred", 0) => Some((Flags.Deferred).asInstanceOf[Object])
        case ("FlagsModule", "EmptyFlags", 0) => Some((Flags.EmptyFlags).asInstanceOf[Object])
        case ("FlagsModule", "Enum", 0) => Some((Flags.Enum).asInstanceOf[Object])
        case ("FlagsModule", "Erased", 0) => Some((Flags.Erased).asInstanceOf[Object])
        case ("FlagsModule", "Exported", 0) => Some((Flags.Exported).asInstanceOf[Object])
        case ("FlagsModule", "ExtensionMethod", 0) => Some((Flags.ExtensionMethod).asInstanceOf[Object])
        case ("FlagsModule", "FieldAccessor", 0) => Some((Flags.FieldAccessor).asInstanceOf[Object])
        case ("FlagsModule", "Final", 0) => Some((Flags.Final).asInstanceOf[Object])
        case ("FlagsModule", "Given", 0) => Some((Flags.Given).asInstanceOf[Object])
        case ("FlagsModule", "HasDefault", 0) => Some((Flags.HasDefault).asInstanceOf[Object])
        case ("FlagsModule", "Implicit", 0) => Some((Flags.Implicit).asInstanceOf[Object])
        case ("FlagsModule", "Infix", 0) => Some((Flags.Infix).asInstanceOf[Object])
        case ("FlagsModule", "Inline", 0) => Some((Flags.Inline).asInstanceOf[Object])
        case ("FlagsModule", "Invisible", 0) => Some((Flags.Invisible).asInstanceOf[Object])
        case ("FlagsModule", "JavaDefined", 0) => Some((Flags.JavaDefined).asInstanceOf[Object])
        case ("FlagsModule", "JavaStatic", 0) => Some((Flags.JavaStatic).asInstanceOf[Object])
        case ("FlagsModule", "JavaAnnotation", 0) => Some((Flags.JavaAnnotation).asInstanceOf[Object])
        case ("FlagsModule", "Lazy", 0) => Some((Flags.Lazy).asInstanceOf[Object])
        case ("FlagsModule", "Local", 0) => Some((Flags.Local).asInstanceOf[Object])
        case ("FlagsModule", "Macro", 0) => Some((Flags.Macro).asInstanceOf[Object])
        case ("FlagsModule", "Method", 0) => Some((Flags.Method).asInstanceOf[Object])
        case ("FlagsModule", "Module", 0) => Some((Flags.Module).asInstanceOf[Object])
        case ("FlagsModule", "Mutable", 0) => Some((Flags.Mutable).asInstanceOf[Object])
        case ("FlagsModule", "NoInits", 0) => Some((Flags.NoInits).asInstanceOf[Object])
        case ("FlagsModule", "Opaque", 0) => Some((Flags.Opaque).asInstanceOf[Object])
        case ("FlagsModule", "Open", 0) => Some((Flags.Open).asInstanceOf[Object])
        case ("FlagsModule", "Override", 0) => Some((Flags.Override).asInstanceOf[Object])
        case ("FlagsModule", "Package", 0) => Some((Flags.Package).asInstanceOf[Object])
        case ("FlagsModule", "Param", 0) => Some((Flags.Param).asInstanceOf[Object])
        case ("FlagsModule", "ParamAccessor", 0) => Some((Flags.ParamAccessor).asInstanceOf[Object])
        case ("FlagsModule", "Private", 0) => Some((Flags.Private).asInstanceOf[Object])
        case ("FlagsModule", "PrivateLocal", 0) => Some((Flags.PrivateLocal).asInstanceOf[Object])
        case ("FlagsModule", "Protected", 0) => Some((Flags.Protected).asInstanceOf[Object])
        case ("FlagsModule", "Scala2x", 0) => Some((Flags.Scala2x).asInstanceOf[Object])
        case ("FlagsModule", "Sealed", 0) => Some((Flags.Sealed).asInstanceOf[Object])
        case ("FlagsModule", "StableRealizable", 0) => Some((Flags.StableRealizable).asInstanceOf[Object])
        case ("FlagsModule", "Synthetic", 0) => Some((Flags.Synthetic).asInstanceOf[Object])
        case ("FlagsModule", "Trait", 0) => Some((Flags.Trait).asInstanceOf[Object])
        case ("FlagsModule", "Transparent", 0) => Some((Flags.Transparent).asInstanceOf[Object])
        case ("PositionModule", "ofMacroExpansion", 0) => Some((Position.ofMacroExpansion).asInstanceOf[Object])
        case ("PositionModule", "apply", 3) => Some((Position.apply(args(0).asInstanceOf[SourceFile], args(1).asInstanceOf[Int], args(2).asInstanceOf[Int])).asInstanceOf[Object])
        case ("SourceFileModule", "current", 0) => Some((SourceFile.current).asInstanceOf[Object])
        case ("reportModule", "error", 1) => Some((report.error(args(0).asInstanceOf[String])).asInstanceOf[Object])
        case ("reportModule", "errorAndAbort", 1) => Some((report.errorAndAbort(args(0).asInstanceOf[String])).asInstanceOf[Object])
        case ("reportModule", "throwError", 1) => Some((report.throwError(args(0).asInstanceOf[String])).asInstanceOf[Object])
        case ("reportModule", "warning", 1) => Some((report.warning(args(0).asInstanceOf[String])).asInstanceOf[Object])
        case ("reportModule", "info", 1) => Some((report.info(args(0).asInstanceOf[String])).asInstanceOf[Object])
        case ("PrinterModule", "TreeCode", 0) => Some((Printer.TreeCode).asInstanceOf[Object])
        case ("PrinterModule", "TreeShortCode", 0) => Some((Printer.TreeShortCode).asInstanceOf[Object])
        case ("PrinterModule", "TreeAnsiCode", 0) => Some((Printer.TreeAnsiCode).asInstanceOf[Object])
        case ("PrinterModule", "TreeStructure", 0) => Some((Printer.TreeStructure).asInstanceOf[Object])
        case ("PrinterModule", "TypeReprCode", 0) => Some((Printer.TypeReprCode).asInstanceOf[Object])
        case ("PrinterModule", "TypeReprShortCode", 0) => Some((Printer.TypeReprShortCode).asInstanceOf[Object])
        case ("PrinterModule", "TypeReprAnsiCode", 0) => Some((Printer.TypeReprAnsiCode).asInstanceOf[Object])
        case ("PrinterModule", "TypeReprStructure", 0) => Some((Printer.TypeReprStructure).asInstanceOf[Object])
        case ("PrinterModule", "ConstantCode", 0) => Some((Printer.ConstantCode).asInstanceOf[Object])
        case ("PrinterModule", "ConstantStructure", 0) => Some((Printer.ConstantStructure).asInstanceOf[Object])
        case _ => None
    catch case _: ClassCastException => None // an argument of another shape

  /** Every `quotes.reflect` extension method (`*Methods`) with no case in `interpretQuotesApi`,
   *  answered by the real `QuotesImpl`: the reflect types are aliases of dotc's own trees, types
   *  and symbols, which is what the interpreter holds, so the call is the compiler's own
   *  implementation. Generated from library/src/scala/quoted/Quotes.scala (every extension method
   *  without type parameters, `using` clauses or function/varargs parameters; the receiver is
   *  `args.head`); list arguments may be lists built by interpreted code, hence `asObjectList`.
   */
  private def reflectMethods(owner: String, name: String, args: List[Object]): Option[Object] =
    val q = scala.quoted.runtime.impl.QuotesImpl().asInstanceOf[scala.quoted.runtime.impl.QuotesImpl]
    import q.reflect.{*, given}
    try
      (owner, name, args.length) match
        case ("TreeMethods", "pos", 1) => Some((TreeMethods.pos(args(0).asInstanceOf[Tree])).asInstanceOf[Object])
        case ("TreeMethods", "symbol", 1) => Some((TreeMethods.symbol(args(0).asInstanceOf[Tree])).asInstanceOf[Object])
        case ("TreeMethods", "isExpr", 1) => Some((TreeMethods.isExpr(args(0).asInstanceOf[Tree])).asInstanceOf[Object])
        case ("TreeMethods", "asExpr", 1) => Some((TreeMethods.asExpr(args(0).asInstanceOf[Tree])).asInstanceOf[Object])
        case ("TreeMethods", "changeOwner", 2) => Some((TreeMethods.changeOwner(args(0).asInstanceOf[Tree])(args(1).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("PackageClauseMethods", "pid", 1) => Some((PackageClauseMethods.pid(args(0).asInstanceOf[PackageClause])).asInstanceOf[Object])
        case ("PackageClauseMethods", "stats", 1) => Some((PackageClauseMethods.stats(args(0).asInstanceOf[PackageClause])).asInstanceOf[Object])
        case ("ImportMethods", "expr", 1) => Some((ImportMethods.expr(args(0).asInstanceOf[Import])).asInstanceOf[Object])
        case ("ImportMethods", "selectors", 1) => Some((ImportMethods.selectors(args(0).asInstanceOf[Import])).asInstanceOf[Object])
        case ("ExportMethods", "expr", 1) => Some((ExportMethods.expr(args(0).asInstanceOf[Export])).asInstanceOf[Object])
        case ("ExportMethods", "selectors", 1) => Some((ExportMethods.selectors(args(0).asInstanceOf[Export])).asInstanceOf[Object])
        case ("DefinitionMethods", "name", 1) => Some((DefinitionMethods.name(args(0).asInstanceOf[Definition])).asInstanceOf[Object])
        case ("ClassDefMethods", "constructor", 1) => Some((ClassDefMethods.constructor(args(0).asInstanceOf[ClassDef])).asInstanceOf[Object])
        case ("ClassDefMethods", "parents", 1) => Some((ClassDefMethods.parents(args(0).asInstanceOf[ClassDef])).asInstanceOf[Object])
        case ("ClassDefMethods", "self", 1) => Some((ClassDefMethods.self(args(0).asInstanceOf[ClassDef])).asInstanceOf[Object])
        case ("ClassDefMethods", "body", 1) => Some((ClassDefMethods.body(args(0).asInstanceOf[ClassDef])).asInstanceOf[Object])
        case ("ValOrDefDefMethods", "tpt", 1) => Some((ValOrDefDefMethods.tpt(args(0).asInstanceOf[ValOrDefDef])).asInstanceOf[Object])
        case ("ValOrDefDefMethods", "rhs", 1) => Some((ValOrDefDefMethods.rhs(args(0).asInstanceOf[ValOrDefDef])).asInstanceOf[Object])
        case ("DefDefMethods", "paramss", 1) => Some((DefDefMethods.paramss(args(0).asInstanceOf[DefDef])).asInstanceOf[Object])
        case ("DefDefMethods", "leadingTypeParams", 1) => Some((DefDefMethods.leadingTypeParams(args(0).asInstanceOf[DefDef])).asInstanceOf[Object])
        case ("DefDefMethods", "trailingParamss", 1) => Some((DefDefMethods.trailingParamss(args(0).asInstanceOf[DefDef])).asInstanceOf[Object])
        case ("DefDefMethods", "termParamss", 1) => Some((DefDefMethods.termParamss(args(0).asInstanceOf[DefDef])).asInstanceOf[Object])
        case ("DefDefMethods", "returnTpt", 1) => Some((DefDefMethods.returnTpt(args(0).asInstanceOf[DefDef])).asInstanceOf[Object])
        case ("DefDefMethods", "rhs", 1) => Some((DefDefMethods.rhs(args(0).asInstanceOf[DefDef])).asInstanceOf[Object])
        case ("ValDefMethods", "tpt", 1) => Some((ValDefMethods.tpt(args(0).asInstanceOf[ValDef])).asInstanceOf[Object])
        case ("ValDefMethods", "rhs", 1) => Some((ValDefMethods.rhs(args(0).asInstanceOf[ValDef])).asInstanceOf[Object])
        case ("TypeDefMethods", "rhs", 1) => Some((TypeDefMethods.rhs(args(0).asInstanceOf[TypeDef])).asInstanceOf[Object])
        case ("TermMethods", "tpe", 1) => Some((TermMethods.tpe(args(0).asInstanceOf[Term])).asInstanceOf[Object])
        case ("TermMethods", "underlyingArgument", 1) => Some((TermMethods.underlyingArgument(args(0).asInstanceOf[Term])).asInstanceOf[Object])
        case ("TermMethods", "underlying", 1) => Some((TermMethods.underlying(args(0).asInstanceOf[Term])).asInstanceOf[Object])
        case ("TermMethods", "etaExpand", 2) => Some((TermMethods.etaExpand(args(0).asInstanceOf[Term])(args(1).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("TermMethods", "appliedTo", 2) => Some((TermMethods.appliedTo(args(0).asInstanceOf[Term])(args(1).asInstanceOf[Term])).asInstanceOf[Object])
        case ("TermMethods", "appliedToArgs", 2) => Some((TermMethods.appliedToArgs(args(0).asInstanceOf[Term])(asObjectList(args(1)).asInstanceOf[List[Term]])).asInstanceOf[Object])
        case ("TermMethods", "appliedToArgss", 2) => Some((TermMethods.appliedToArgss(args(0).asInstanceOf[Term])(asObjectList(args(1)).asInstanceOf[List[List[Term]]])).asInstanceOf[Object])
        case ("TermMethods", "appliedToNone", 1) => Some((TermMethods.appliedToNone(args(0).asInstanceOf[Term])).asInstanceOf[Object])
        case ("TermMethods", "ensureApplied", 1) => Some((TermMethods.ensureApplied(args(0).asInstanceOf[Term])).asInstanceOf[Object])
        case ("TermMethods", "appliedToType", 2) => Some((TermMethods.appliedToType(args(0).asInstanceOf[Term])(args(1).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TermMethods", "appliedToTypes", 2) => Some((TermMethods.appliedToTypes(args(0).asInstanceOf[Term])(asObjectList(args(1)).asInstanceOf[List[TypeRepr]])).asInstanceOf[Object])
        case ("TermMethods", "appliedToTypeTrees", 2) => Some((TermMethods.appliedToTypeTrees(args(0).asInstanceOf[Term])(asObjectList(args(1)).asInstanceOf[List[TypeTree]])).asInstanceOf[Object])
        case ("TermMethods", "select", 2) => Some((TermMethods.select(args(0).asInstanceOf[Term])(args(1).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("IdentMethods", "name", 1) => Some((IdentMethods.name(args(0).asInstanceOf[Ident])).asInstanceOf[Object])
        case ("SelectMethods", "qualifier", 1) => Some((SelectMethods.qualifier(args(0).asInstanceOf[Select])).asInstanceOf[Object])
        case ("SelectMethods", "name", 1) => Some((SelectMethods.name(args(0).asInstanceOf[Select])).asInstanceOf[Object])
        case ("SelectMethods", "signature", 1) => Some((SelectMethods.signature(args(0).asInstanceOf[Select])).asInstanceOf[Object])
        case ("LiteralMethods", "constant", 1) => Some((LiteralMethods.constant(args(0).asInstanceOf[Literal])).asInstanceOf[Object])
        case ("ThisMethods", "id", 1) => Some((ThisMethods.id(args(0).asInstanceOf[This])).asInstanceOf[Object])
        case ("NewMethods", "tpt", 1) => Some((NewMethods.tpt(args(0).asInstanceOf[New])).asInstanceOf[Object])
        case ("NamedArgMethods", "name", 1) => Some((NamedArgMethods.name(args(0).asInstanceOf[NamedArg])).asInstanceOf[Object])
        case ("NamedArgMethods", "value", 1) => Some((NamedArgMethods.value(args(0).asInstanceOf[NamedArg])).asInstanceOf[Object])
        case ("ApplyMethods", "fun", 1) => Some((ApplyMethods.fun(args(0).asInstanceOf[Apply])).asInstanceOf[Object])
        case ("ApplyMethods", "args", 1) => Some((ApplyMethods.args(args(0).asInstanceOf[Apply])).asInstanceOf[Object])
        case ("TypeApplyMethods", "fun", 1) => Some((TypeApplyMethods.fun(args(0).asInstanceOf[TypeApply])).asInstanceOf[Object])
        case ("TypeApplyMethods", "args", 1) => Some((TypeApplyMethods.args(args(0).asInstanceOf[TypeApply])).asInstanceOf[Object])
        case ("SuperMethods", "qualifier", 1) => Some((SuperMethods.qualifier(args(0).asInstanceOf[Super])).asInstanceOf[Object])
        case ("SuperMethods", "id", 1) => Some((SuperMethods.id(args(0).asInstanceOf[Super])).asInstanceOf[Object])
        case ("SuperMethods", "idPos", 1) => Some((SuperMethods.idPos(args(0).asInstanceOf[Super])).asInstanceOf[Object])
        case ("TypedMethods", "expr", 1) => Some((TypedMethods.expr(args(0).asInstanceOf[Typed])).asInstanceOf[Object])
        case ("TypedMethods", "tpt", 1) => Some((TypedMethods.tpt(args(0).asInstanceOf[Typed])).asInstanceOf[Object])
        case ("AssignMethods", "lhs", 1) => Some((AssignMethods.lhs(args(0).asInstanceOf[Assign])).asInstanceOf[Object])
        case ("AssignMethods", "rhs", 1) => Some((AssignMethods.rhs(args(0).asInstanceOf[Assign])).asInstanceOf[Object])
        case ("BlockMethods", "statements", 1) => Some((BlockMethods.statements(args(0).asInstanceOf[Block])).asInstanceOf[Object])
        case ("BlockMethods", "expr", 1) => Some((BlockMethods.expr(args(0).asInstanceOf[Block])).asInstanceOf[Object])
        case ("ClosureMethods", "meth", 1) => Some((ClosureMethods.meth(args(0).asInstanceOf[Closure])).asInstanceOf[Object])
        case ("ClosureMethods", "tpeOpt", 1) => Some((ClosureMethods.tpeOpt(args(0).asInstanceOf[Closure])).asInstanceOf[Object])
        case ("IfMethods", "cond", 1) => Some((IfMethods.cond(args(0).asInstanceOf[If])).asInstanceOf[Object])
        case ("IfMethods", "thenp", 1) => Some((IfMethods.thenp(args(0).asInstanceOf[If])).asInstanceOf[Object])
        case ("IfMethods", "elsep", 1) => Some((IfMethods.elsep(args(0).asInstanceOf[If])).asInstanceOf[Object])
        case ("IfMethods", "isInline", 1) => Some((IfMethods.isInline(args(0).asInstanceOf[If])).asInstanceOf[Object])
        case ("MatchMethods", "scrutinee", 1) => Some((MatchMethods.scrutinee(args(0).asInstanceOf[Match])).asInstanceOf[Object])
        case ("MatchMethods", "cases", 1) => Some((MatchMethods.cases(args(0).asInstanceOf[Match])).asInstanceOf[Object])
        case ("MatchMethods", "isInline", 1) => Some((MatchMethods.isInline(args(0).asInstanceOf[Match])).asInstanceOf[Object])
        case ("SummonFromMethods", "cases", 1) => Some((SummonFromMethods.cases(args(0).asInstanceOf[SummonFrom])).asInstanceOf[Object])
        case ("TryMethods", "body", 1) => Some((TryMethods.body(args(0).asInstanceOf[Try])).asInstanceOf[Object])
        case ("TryMethods", "cases", 1) => Some((TryMethods.cases(args(0).asInstanceOf[Try])).asInstanceOf[Object])
        case ("TryMethods", "finalizer", 1) => Some((TryMethods.finalizer(args(0).asInstanceOf[Try])).asInstanceOf[Object])
        case ("ReturnMethods", "expr", 1) => Some((ReturnMethods.expr(args(0).asInstanceOf[Return])).asInstanceOf[Object])
        case ("ReturnMethods", "from", 1) => Some((ReturnMethods.from(args(0).asInstanceOf[Return])).asInstanceOf[Object])
        case ("RepeatedMethods", "elems", 1) => Some((RepeatedMethods.elems(args(0).asInstanceOf[Repeated])).asInstanceOf[Object])
        case ("RepeatedMethods", "elemtpt", 1) => Some((RepeatedMethods.elemtpt(args(0).asInstanceOf[Repeated])).asInstanceOf[Object])
        case ("InlinedMethods", "call", 1) => Some((InlinedMethods.call(args(0).asInstanceOf[Inlined])).asInstanceOf[Object])
        case ("InlinedMethods", "bindings", 1) => Some((InlinedMethods.bindings(args(0).asInstanceOf[Inlined])).asInstanceOf[Object])
        case ("InlinedMethods", "body", 1) => Some((InlinedMethods.body(args(0).asInstanceOf[Inlined])).asInstanceOf[Object])
        case ("SelectOuterMethods", "qualifier", 1) => Some((SelectOuterMethods.qualifier(args(0).asInstanceOf[SelectOuter])).asInstanceOf[Object])
        case ("SelectOuterMethods", "name", 1) => Some((SelectOuterMethods.name(args(0).asInstanceOf[SelectOuter])).asInstanceOf[Object])
        case ("SelectOuterMethods", "level", 1) => Some((SelectOuterMethods.level(args(0).asInstanceOf[SelectOuter])).asInstanceOf[Object])
        case ("WhileMethods", "cond", 1) => Some((WhileMethods.cond(args(0).asInstanceOf[While])).asInstanceOf[Object])
        case ("WhileMethods", "body", 1) => Some((WhileMethods.body(args(0).asInstanceOf[While])).asInstanceOf[Object])
        case ("TypedOrTestMethods", "tree", 1) => Some((TypedOrTestMethods.tree(args(0).asInstanceOf[TypedOrTest])).asInstanceOf[Object])
        case ("TypedOrTestMethods", "tpt", 1) => Some((TypedOrTestMethods.tpt(args(0).asInstanceOf[TypedOrTest])).asInstanceOf[Object])
        case ("TypeTreeMethods", "tpe", 1) => Some((TypeTreeMethods.tpe(args(0).asInstanceOf[TypeTree])).asInstanceOf[Object])
        case ("TypeIdentMethods", "name", 1) => Some((TypeIdentMethods.name(args(0).asInstanceOf[TypeIdent])).asInstanceOf[Object])
        case ("TypeSelectMethods", "qualifier", 1) => Some((TypeSelectMethods.qualifier(args(0).asInstanceOf[TypeSelect])).asInstanceOf[Object])
        case ("TypeSelectMethods", "name", 1) => Some((TypeSelectMethods.name(args(0).asInstanceOf[TypeSelect])).asInstanceOf[Object])
        case ("TypeProjectionMethods", "qualifier", 1) => Some((TypeProjectionMethods.qualifier(args(0).asInstanceOf[TypeProjection])).asInstanceOf[Object])
        case ("TypeProjectionMethods", "name", 1) => Some((TypeProjectionMethods.name(args(0).asInstanceOf[TypeProjection])).asInstanceOf[Object])
        case ("SingletonMethods", "ref", 1) => Some((SingletonMethods.ref(args(0).asInstanceOf[Singleton])).asInstanceOf[Object])
        case ("RefinedMethods", "tpt", 1) => Some((RefinedMethods.tpt(args(0).asInstanceOf[Refined])).asInstanceOf[Object])
        case ("RefinedMethods", "refinements", 1) => Some((RefinedMethods.refinements(args(0).asInstanceOf[Refined])).asInstanceOf[Object])
        case ("AppliedMethods", "tpt", 1) => Some((AppliedMethods.tpt(args(0).asInstanceOf[Applied])).asInstanceOf[Object])
        case ("AppliedMethods", "args", 1) => Some((AppliedMethods.args(args(0).asInstanceOf[Applied])).asInstanceOf[Object])
        case ("AnnotatedMethods", "arg", 1) => Some((AnnotatedMethods.arg(args(0).asInstanceOf[Annotated])).asInstanceOf[Object])
        case ("AnnotatedMethods", "annotation", 1) => Some((AnnotatedMethods.annotation(args(0).asInstanceOf[Annotated])).asInstanceOf[Object])
        case ("MatchTypeTreeMethods", "bound", 1) => Some((MatchTypeTreeMethods.bound(args(0).asInstanceOf[MatchTypeTree])).asInstanceOf[Object])
        case ("MatchTypeTreeMethods", "selector", 1) => Some((MatchTypeTreeMethods.selector(args(0).asInstanceOf[MatchTypeTree])).asInstanceOf[Object])
        case ("MatchTypeTreeMethods", "cases", 1) => Some((MatchTypeTreeMethods.cases(args(0).asInstanceOf[MatchTypeTree])).asInstanceOf[Object])
        case ("ByNameMethods", "result", 1) => Some((ByNameMethods.result(args(0).asInstanceOf[ByName])).asInstanceOf[Object])
        case ("LambdaTypeTreeMethods", "tparams", 1) => Some((LambdaTypeTreeMethods.tparams(args(0).asInstanceOf[LambdaTypeTree])).asInstanceOf[Object])
        case ("LambdaTypeTreeMethods", "body", 1) => Some((LambdaTypeTreeMethods.body(args(0).asInstanceOf[LambdaTypeTree])).asInstanceOf[Object])
        case ("TypeBindMethods", "name", 1) => Some((TypeBindMethods.name(args(0).asInstanceOf[TypeBind])).asInstanceOf[Object])
        case ("TypeBindMethods", "body", 1) => Some((TypeBindMethods.body(args(0).asInstanceOf[TypeBind])).asInstanceOf[Object])
        case ("TypeBlockMethods", "aliases", 1) => Some((TypeBlockMethods.aliases(args(0).asInstanceOf[TypeBlock])).asInstanceOf[Object])
        case ("TypeBlockMethods", "tpt", 1) => Some((TypeBlockMethods.tpt(args(0).asInstanceOf[TypeBlock])).asInstanceOf[Object])
        case ("TypeBoundsTreeMethods", "tpe", 1) => Some((TypeBoundsTreeMethods.tpe(args(0).asInstanceOf[TypeBoundsTree])).asInstanceOf[Object])
        case ("TypeBoundsTreeMethods", "low", 1) => Some((TypeBoundsTreeMethods.low(args(0).asInstanceOf[TypeBoundsTree])).asInstanceOf[Object])
        case ("TypeBoundsTreeMethods", "hi", 1) => Some((TypeBoundsTreeMethods.hi(args(0).asInstanceOf[TypeBoundsTree])).asInstanceOf[Object])
        case ("WildcardTypeTreeMethods", "tpe", 1) => Some((WildcardTypeTreeMethods.tpe(args(0).asInstanceOf[WildcardTypeTree])).asInstanceOf[Object])
        case ("CaseDefMethods", "pattern", 1) => Some((CaseDefMethods.pattern(args(0).asInstanceOf[CaseDef])).asInstanceOf[Object])
        case ("CaseDefMethods", "guard", 1) => Some((CaseDefMethods.guard(args(0).asInstanceOf[CaseDef])).asInstanceOf[Object])
        case ("CaseDefMethods", "rhs", 1) => Some((CaseDefMethods.rhs(args(0).asInstanceOf[CaseDef])).asInstanceOf[Object])
        case ("TypeCaseDefMethods", "pattern", 1) => Some((TypeCaseDefMethods.pattern(args(0).asInstanceOf[TypeCaseDef])).asInstanceOf[Object])
        case ("TypeCaseDefMethods", "rhs", 1) => Some((TypeCaseDefMethods.rhs(args(0).asInstanceOf[TypeCaseDef])).asInstanceOf[Object])
        case ("BindMethods", "name", 1) => Some((BindMethods.name(args(0).asInstanceOf[Bind])).asInstanceOf[Object])
        case ("BindMethods", "pattern", 1) => Some((BindMethods.pattern(args(0).asInstanceOf[Bind])).asInstanceOf[Object])
        case ("UnapplyMethods", "fun", 1) => Some((UnapplyMethods.fun(args(0).asInstanceOf[Unapply])).asInstanceOf[Object])
        case ("UnapplyMethods", "implicits", 1) => Some((UnapplyMethods.implicits(args(0).asInstanceOf[Unapply])).asInstanceOf[Object])
        case ("UnapplyMethods", "patterns", 1) => Some((UnapplyMethods.patterns(args(0).asInstanceOf[Unapply])).asInstanceOf[Object])
        case ("AlternativesMethods", "patterns", 1) => Some((AlternativesMethods.patterns(args(0).asInstanceOf[Alternatives])).asInstanceOf[Object])
        case ("ParamClauseMethods", "params", 1) => Some((ParamClauseMethods.params(args(0).asInstanceOf[ParamClause])).asInstanceOf[Object])
        case ("TermParamClauseMethods", "params", 1) => Some((TermParamClauseMethods.params(args(0).asInstanceOf[TermParamClause])).asInstanceOf[Object])
        case ("TermParamClauseMethods", "isImplicit", 1) => Some((TermParamClauseMethods.isImplicit(args(0).asInstanceOf[TermParamClause])).asInstanceOf[Object])
        case ("TermParamClauseMethods", "isGiven", 1) => Some((TermParamClauseMethods.isGiven(args(0).asInstanceOf[TermParamClause])).asInstanceOf[Object])
        case ("TermParamClauseMethods", "isErased", 1) => Some((TermParamClauseMethods.isErased(args(0).asInstanceOf[TermParamClause])).asInstanceOf[Object])
        case ("TermParamClauseMethods", "erasedArgs", 1) => Some((TermParamClauseMethods.erasedArgs(args(0).asInstanceOf[TermParamClause])).asInstanceOf[Object])
        case ("TermParamClauseMethods", "hasErasedArgs", 1) => Some((TermParamClauseMethods.hasErasedArgs(args(0).asInstanceOf[TermParamClause])).asInstanceOf[Object])
        case ("TypeParamClauseMethods", "params", 1) => Some((TypeParamClauseMethods.params(args(0).asInstanceOf[TypeParamClause])).asInstanceOf[Object])
        case ("SimpleSelectorMethods", "name", 1) => Some((SimpleSelectorMethods.name(args(0).asInstanceOf[SimpleSelector])).asInstanceOf[Object])
        case ("SimpleSelectorMethods", "namePos", 1) => Some((SimpleSelectorMethods.namePos(args(0).asInstanceOf[SimpleSelector])).asInstanceOf[Object])
        case ("RenameSelectorMethods", "fromName", 1) => Some((RenameSelectorMethods.fromName(args(0).asInstanceOf[RenameSelector])).asInstanceOf[Object])
        case ("RenameSelectorMethods", "fromPos", 1) => Some((RenameSelectorMethods.fromPos(args(0).asInstanceOf[RenameSelector])).asInstanceOf[Object])
        case ("RenameSelectorMethods", "toName", 1) => Some((RenameSelectorMethods.toName(args(0).asInstanceOf[RenameSelector])).asInstanceOf[Object])
        case ("RenameSelectorMethods", "toPos", 1) => Some((RenameSelectorMethods.toPos(args(0).asInstanceOf[RenameSelector])).asInstanceOf[Object])
        case ("OmitSelectorMethods", "name", 1) => Some((OmitSelectorMethods.name(args(0).asInstanceOf[OmitSelector])).asInstanceOf[Object])
        case ("OmitSelectorMethods", "namePos", 1) => Some((OmitSelectorMethods.namePos(args(0).asInstanceOf[OmitSelector])).asInstanceOf[Object])
        case ("GivenSelectorMethods", "bound", 1) => Some((GivenSelectorMethods.bound(args(0).asInstanceOf[GivenSelector])).asInstanceOf[Object])
        case ("TypeReprMethods", "asType", 1) => Some((TypeReprMethods.asType(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeReprMethods", "widen", 1) => Some((TypeReprMethods.widen(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeReprMethods", "widenTermRefByName", 1) => Some((TypeReprMethods.widenTermRefByName(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeReprMethods", "widenByName", 1) => Some((TypeReprMethods.widenByName(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeReprMethods", "dealias", 1) => Some((TypeReprMethods.dealias(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeReprMethods", "dealiasKeepOpaques", 1) => Some((TypeReprMethods.dealiasKeepOpaques(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeReprMethods", "simplified", 1) => Some((TypeReprMethods.simplified(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeReprMethods", "classSymbol", 1) => Some((TypeReprMethods.classSymbol(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeReprMethods", "typeSymbol", 1) => Some((TypeReprMethods.typeSymbol(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeReprMethods", "termSymbol", 1) => Some((TypeReprMethods.termSymbol(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeReprMethods", "isSingleton", 1) => Some((TypeReprMethods.isSingleton(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeReprMethods", "memberType", 2) => Some((TypeReprMethods.memberType(args(0).asInstanceOf[TypeRepr])(args(1).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("TypeReprMethods", "baseClasses", 1) => Some((TypeReprMethods.baseClasses(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeReprMethods", "baseType", 2) => Some((TypeReprMethods.baseType(args(0).asInstanceOf[TypeRepr])(args(1).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("TypeReprMethods", "derivesFrom", 2) => Some((TypeReprMethods.derivesFrom(args(0).asInstanceOf[TypeRepr])(args(1).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("TypeReprMethods", "isFunctionType", 1) => Some((TypeReprMethods.isFunctionType(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeReprMethods", "isContextFunctionType", 1) => Some((TypeReprMethods.isContextFunctionType(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeReprMethods", "isErasedFunctionType", 1) => Some((TypeReprMethods.isErasedFunctionType(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeReprMethods", "isDependentFunctionType", 1) => Some((TypeReprMethods.isDependentFunctionType(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeReprMethods", "isTupleN", 1) => Some((TypeReprMethods.isTupleN(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("TypeReprMethods", "select", 2) => Some((TypeReprMethods.select(args(0).asInstanceOf[TypeRepr])(args(1).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("TypeReprMethods", "substituteTypes", 3) => Some((TypeReprMethods.substituteTypes(args(0).asInstanceOf[TypeRepr])(asObjectList(args(1)).asInstanceOf[List[Symbol]], asObjectList(args(2)).asInstanceOf[List[TypeRepr]])).asInstanceOf[Object])
        case ("TypeReprMethods", "typeArgs", 1) => Some((TypeReprMethods.typeArgs(args(0).asInstanceOf[TypeRepr])).asInstanceOf[Object])
        case ("ConstantTypeMethods", "constant", 1) => Some((ConstantTypeMethods.constant(args(0).asInstanceOf[ConstantType])).asInstanceOf[Object])
        case ("NamedTypeMethods", "qualifier", 1) => Some((NamedTypeMethods.qualifier(args(0).asInstanceOf[NamedType])).asInstanceOf[Object])
        case ("NamedTypeMethods", "name", 1) => Some((NamedTypeMethods.name(args(0).asInstanceOf[NamedType])).asInstanceOf[Object])
        case ("TypeRefMethods", "isOpaqueAlias", 1) => Some((TypeRefMethods.isOpaqueAlias(args(0).asInstanceOf[TypeRef])).asInstanceOf[Object])
        case ("TypeRefMethods", "translucentSuperType", 1) => Some((TypeRefMethods.translucentSuperType(args(0).asInstanceOf[TypeRef])).asInstanceOf[Object])
        case ("SuperTypeMethods", "thistpe", 1) => Some((SuperTypeMethods.thistpe(args(0).asInstanceOf[SuperType])).asInstanceOf[Object])
        case ("SuperTypeMethods", "supertpe", 1) => Some((SuperTypeMethods.supertpe(args(0).asInstanceOf[SuperType])).asInstanceOf[Object])
        case ("RefinementMethods", "parent", 1) => Some((RefinementMethods.parent(args(0).asInstanceOf[Refinement])).asInstanceOf[Object])
        case ("RefinementMethods", "name", 1) => Some((RefinementMethods.name(args(0).asInstanceOf[Refinement])).asInstanceOf[Object])
        case ("RefinementMethods", "info", 1) => Some((RefinementMethods.info(args(0).asInstanceOf[Refinement])).asInstanceOf[Object])
        case ("AppliedTypeMethods", "tycon", 1) => Some((AppliedTypeMethods.tycon(args(0).asInstanceOf[AppliedType])).asInstanceOf[Object])
        case ("AppliedTypeMethods", "args", 1) => Some((AppliedTypeMethods.args(args(0).asInstanceOf[AppliedType])).asInstanceOf[Object])
        case ("AnnotatedTypeMethods", "underlying", 1) => Some((AnnotatedTypeMethods.underlying(args(0).asInstanceOf[AnnotatedType])).asInstanceOf[Object])
        case ("AnnotatedTypeMethods", "annotation", 1) => Some((AnnotatedTypeMethods.annotation(args(0).asInstanceOf[AnnotatedType])).asInstanceOf[Object])
        case ("AndOrTypeMethods", "left", 1) => Some((AndOrTypeMethods.left(args(0).asInstanceOf[AndOrType])).asInstanceOf[Object])
        case ("AndOrTypeMethods", "right", 1) => Some((AndOrTypeMethods.right(args(0).asInstanceOf[AndOrType])).asInstanceOf[Object])
        case ("MatchTypeMethods", "bound", 1) => Some((MatchTypeMethods.bound(args(0).asInstanceOf[MatchType])).asInstanceOf[Object])
        case ("MatchTypeMethods", "scrutinee", 1) => Some((MatchTypeMethods.scrutinee(args(0).asInstanceOf[MatchType])).asInstanceOf[Object])
        case ("MatchTypeMethods", "cases", 1) => Some((MatchTypeMethods.cases(args(0).asInstanceOf[MatchType])).asInstanceOf[Object])
        case ("ByNameTypeMethods", "underlying", 1) => Some((ByNameTypeMethods.underlying(args(0).asInstanceOf[ByNameType])).asInstanceOf[Object])
        case ("ParamRefMethods", "binder", 1) => Some((ParamRefMethods.binder(args(0).asInstanceOf[ParamRef])).asInstanceOf[Object])
        case ("ParamRefMethods", "paramNum", 1) => Some((ParamRefMethods.paramNum(args(0).asInstanceOf[ParamRef])).asInstanceOf[Object])
        case ("ThisTypeMethods", "tref", 1) => Some((ThisTypeMethods.tref(args(0).asInstanceOf[ThisType])).asInstanceOf[Object])
        case ("RecursiveThisMethods", "binder", 1) => Some((RecursiveThisMethods.binder(args(0).asInstanceOf[RecursiveThis])).asInstanceOf[Object])
        case ("RecursiveTypeMethods", "underlying", 1) => Some((RecursiveTypeMethods.underlying(args(0).asInstanceOf[RecursiveType])).asInstanceOf[Object])
        case ("RecursiveTypeMethods", "recThis", 1) => Some((RecursiveTypeMethods.recThis(args(0).asInstanceOf[RecursiveType])).asInstanceOf[Object])
        case ("LambdaTypeMethods", "paramNames", 1) => Some((LambdaTypeMethods.paramNames(args(0).asInstanceOf[LambdaType])).asInstanceOf[Object])
        case ("LambdaTypeMethods", "paramTypes", 1) => Some((LambdaTypeMethods.paramTypes(args(0).asInstanceOf[LambdaType])).asInstanceOf[Object])
        case ("LambdaTypeMethods", "resType", 1) => Some((LambdaTypeMethods.resType(args(0).asInstanceOf[LambdaType])).asInstanceOf[Object])
        case ("MethodTypeMethods", "isImplicit", 1) => Some((MethodTypeMethods.isImplicit(args(0).asInstanceOf[MethodType])).asInstanceOf[Object])
        case ("MethodTypeMethods", "isContextual", 1) => Some((MethodTypeMethods.isContextual(args(0).asInstanceOf[MethodType])).asInstanceOf[Object])
        case ("MethodTypeMethods", "methodTypeKind", 1) => Some((MethodTypeMethods.methodTypeKind(args(0).asInstanceOf[MethodType])).asInstanceOf[Object])
        case ("MethodTypeMethods", "isErased", 1) => Some((MethodTypeMethods.isErased(args(0).asInstanceOf[MethodType])).asInstanceOf[Object])
        case ("MethodTypeMethods", "erasedParams", 1) => Some((MethodTypeMethods.erasedParams(args(0).asInstanceOf[MethodType])).asInstanceOf[Object])
        case ("MethodTypeMethods", "hasErasedParams", 1) => Some((MethodTypeMethods.hasErasedParams(args(0).asInstanceOf[MethodType])).asInstanceOf[Object])
        case ("MethodTypeMethods", "param", 2) => Some((MethodTypeMethods.param(args(0).asInstanceOf[MethodType])(args(1).asInstanceOf[Int])).asInstanceOf[Object])
        case ("PolyTypeMethods", "param", 2) => Some((PolyTypeMethods.param(args(0).asInstanceOf[PolyType])(args(1).asInstanceOf[Int])).asInstanceOf[Object])
        case ("PolyTypeMethods", "paramBounds", 1) => Some((PolyTypeMethods.paramBounds(args(0).asInstanceOf[PolyType])).asInstanceOf[Object])
        case ("TypeLambdaMethods", "param", 2) => Some((TypeLambdaMethods.param(args(0).asInstanceOf[TypeLambda])(args(1).asInstanceOf[Int])).asInstanceOf[Object])
        case ("TypeLambdaMethods", "paramBounds", 1) => Some((TypeLambdaMethods.paramBounds(args(0).asInstanceOf[TypeLambda])).asInstanceOf[Object])
        case ("TypeLambdaMethods", "paramVariances", 1) => Some((TypeLambdaMethods.paramVariances(args(0).asInstanceOf[TypeLambda])).asInstanceOf[Object])
        case ("MatchCaseMethods", "pattern", 1) => Some((MatchCaseMethods.pattern(args(0).asInstanceOf[MatchCase])).asInstanceOf[Object])
        case ("MatchCaseMethods", "rhs", 1) => Some((MatchCaseMethods.rhs(args(0).asInstanceOf[MatchCase])).asInstanceOf[Object])
        case ("TypeBoundsMethods", "low", 1) => Some((TypeBoundsMethods.low(args(0).asInstanceOf[TypeBounds])).asInstanceOf[Object])
        case ("TypeBoundsMethods", "hi", 1) => Some((TypeBoundsMethods.hi(args(0).asInstanceOf[TypeBounds])).asInstanceOf[Object])
        case ("FlexibleTypeMethods", "underlying", 1) => Some((FlexibleTypeMethods.underlying(args(0).asInstanceOf[FlexibleType])).asInstanceOf[Object])
        case ("FlexibleTypeMethods", "lo", 1) => Some((FlexibleTypeMethods.lo(args(0).asInstanceOf[FlexibleType])).asInstanceOf[Object])
        case ("FlexibleTypeMethods", "hi", 1) => Some((FlexibleTypeMethods.hi(args(0).asInstanceOf[FlexibleType])).asInstanceOf[Object])
        case ("ConstantMethods", "value", 1) => Some((ConstantMethods.value(args(0).asInstanceOf[Constant])).asInstanceOf[Object])
        case ("ImplicitSearchSuccessMethods", "tree", 1) => Some((ImplicitSearchSuccessMethods.tree(args(0).asInstanceOf[ImplicitSearchSuccess])).asInstanceOf[Object])
        case ("ImplicitSearchFailureMethods", "explanation", 1) => Some((ImplicitSearchFailureMethods.explanation(args(0).asInstanceOf[ImplicitSearchFailure])).asInstanceOf[Object])
        case ("SymbolMethods", "owner", 1) => Some((SymbolMethods.owner(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "maybeOwner", 1) => Some((SymbolMethods.maybeOwner(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "flags", 1) => Some((SymbolMethods.flags(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "privateWithin", 1) => Some((SymbolMethods.privateWithin(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "protectedWithin", 1) => Some((SymbolMethods.protectedWithin(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "name", 1) => Some((SymbolMethods.name(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "fullName", 1) => Some((SymbolMethods.fullName(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "info", 1) => Some((SymbolMethods.info(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "pos", 1) => Some((SymbolMethods.pos(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "docstring", 1) => Some((SymbolMethods.docstring(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "tree", 1) => Some((SymbolMethods.tree(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "hasAnnotation", 2) => Some((SymbolMethods.hasAnnotation(args(0).asInstanceOf[Symbol])(args(1).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "getAnnotation", 2) => Some((SymbolMethods.getAnnotation(args(0).asInstanceOf[Symbol])(args(1).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "annotations", 1) => Some((SymbolMethods.annotations(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "isDefinedInCurrentRun", 1) => Some((SymbolMethods.isDefinedInCurrentRun(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "isLocalDummy", 1) => Some((SymbolMethods.isLocalDummy(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "isRefinementClass", 1) => Some((SymbolMethods.isRefinementClass(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "isAliasType", 1) => Some((SymbolMethods.isAliasType(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "isAnonymousClass", 1) => Some((SymbolMethods.isAnonymousClass(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "isAnonymousFunction", 1) => Some((SymbolMethods.isAnonymousFunction(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "isAbstractType", 1) => Some((SymbolMethods.isAbstractType(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "isClassConstructor", 1) => Some((SymbolMethods.isClassConstructor(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "isSuperAccessor", 1) => Some((SymbolMethods.isSuperAccessor(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "isType", 1) => Some((SymbolMethods.isType(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "isTerm", 1) => Some((SymbolMethods.isTerm(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "isPackageDef", 1) => Some((SymbolMethods.isPackageDef(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "isClassDef", 1) => Some((SymbolMethods.isClassDef(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "isTypeDef", 1) => Some((SymbolMethods.isTypeDef(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "isValDef", 1) => Some((SymbolMethods.isValDef(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "isDefDef", 1) => Some((SymbolMethods.isDefDef(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "isBind", 1) => Some((SymbolMethods.isBind(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "isNoSymbol", 1) => Some((SymbolMethods.isNoSymbol(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "exists", 1) => Some((SymbolMethods.exists(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "declaredField", 2) => Some((SymbolMethods.declaredField(args(0).asInstanceOf[Symbol])(args(1).asInstanceOf[String])).asInstanceOf[Object])
        case ("SymbolMethods", "declaredFields", 1) => Some((SymbolMethods.declaredFields(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "memberField", 2) => Some((SymbolMethods.memberField(args(0).asInstanceOf[Symbol])(args(1).asInstanceOf[String])).asInstanceOf[Object])
        case ("SymbolMethods", "fieldMember", 2) => Some((SymbolMethods.fieldMember(args(0).asInstanceOf[Symbol])(args(1).asInstanceOf[String])).asInstanceOf[Object])
        case ("SymbolMethods", "memberFields", 1) => Some((SymbolMethods.memberFields(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "fieldMembers", 1) => Some((SymbolMethods.fieldMembers(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "declaredMethod", 2) => Some((SymbolMethods.declaredMethod(args(0).asInstanceOf[Symbol])(args(1).asInstanceOf[String])).asInstanceOf[Object])
        case ("SymbolMethods", "declaredMethods", 1) => Some((SymbolMethods.declaredMethods(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "memberMethod", 2) => Some((SymbolMethods.memberMethod(args(0).asInstanceOf[Symbol])(args(1).asInstanceOf[String])).asInstanceOf[Object])
        case ("SymbolMethods", "methodMember", 2) => Some((SymbolMethods.methodMember(args(0).asInstanceOf[Symbol])(args(1).asInstanceOf[String])).asInstanceOf[Object])
        case ("SymbolMethods", "memberMethods", 1) => Some((SymbolMethods.memberMethods(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "methodMembers", 1) => Some((SymbolMethods.methodMembers(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "declaredType", 2) => Some((SymbolMethods.declaredType(args(0).asInstanceOf[Symbol])(args(1).asInstanceOf[String])).asInstanceOf[Object])
        case ("SymbolMethods", "declaredTypes", 1) => Some((SymbolMethods.declaredTypes(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "memberType", 2) => Some((SymbolMethods.memberType(args(0).asInstanceOf[Symbol])(args(1).asInstanceOf[String])).asInstanceOf[Object])
        case ("SymbolMethods", "typeMember", 2) => Some((SymbolMethods.typeMember(args(0).asInstanceOf[Symbol])(args(1).asInstanceOf[String])).asInstanceOf[Object])
        case ("SymbolMethods", "memberTypes", 1) => Some((SymbolMethods.memberTypes(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "typeMembers", 1) => Some((SymbolMethods.typeMembers(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "declarations", 1) => Some((SymbolMethods.declarations(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "paramSymss", 1) => Some((SymbolMethods.paramSymss(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "allOverriddenSymbols", 1) => Some((SymbolMethods.allOverriddenSymbols(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "overridingSymbol", 2) => Some((SymbolMethods.overridingSymbol(args(0).asInstanceOf[Symbol])(args(1).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "primaryConstructor", 1) => Some((SymbolMethods.primaryConstructor(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "caseFields", 1) => Some((SymbolMethods.caseFields(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "isTypeParam", 1) => Some((SymbolMethods.isTypeParam(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "paramVariance", 1) => Some((SymbolMethods.paramVariance(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "signature", 1) => Some((SymbolMethods.signature(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "moduleClass", 1) => Some((SymbolMethods.moduleClass(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "companionClass", 1) => Some((SymbolMethods.companionClass(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "companionModule", 1) => Some((SymbolMethods.companionModule(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "children", 1) => Some((SymbolMethods.children(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "asQuotes", 1) => Some((SymbolMethods.asQuotes(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "typeRef", 1) => Some((SymbolMethods.typeRef(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SymbolMethods", "termRef", 1) => Some((SymbolMethods.termRef(args(0).asInstanceOf[Symbol])).asInstanceOf[Object])
        case ("SignatureMethods", "paramSigs", 1) => Some((SignatureMethods.paramSigs(args(0).asInstanceOf[Signature])).asInstanceOf[Object])
        case ("SignatureMethods", "resultSig", 1) => Some((SignatureMethods.resultSig(args(0).asInstanceOf[Signature])).asInstanceOf[Object])
        case ("FlagsMethods", "is", 2) => Some((FlagsMethods.is(args(0).asInstanceOf[Flags])(args(1).asInstanceOf[Flags])).asInstanceOf[Object])
        case ("FlagsMethods", "show", 1) => Some((FlagsMethods.show(args(0).asInstanceOf[Flags])).asInstanceOf[Object])
        case ("PositionMethods", "start", 1) => Some((PositionMethods.start(args(0).asInstanceOf[Position])).asInstanceOf[Object])
        case ("PositionMethods", "end", 1) => Some((PositionMethods.end(args(0).asInstanceOf[Position])).asInstanceOf[Object])
        case ("PositionMethods", "sourceFile", 1) => Some((PositionMethods.sourceFile(args(0).asInstanceOf[Position])).asInstanceOf[Object])
        case ("PositionMethods", "startLine", 1) => Some((PositionMethods.startLine(args(0).asInstanceOf[Position])).asInstanceOf[Object])
        case ("PositionMethods", "endLine", 1) => Some((PositionMethods.endLine(args(0).asInstanceOf[Position])).asInstanceOf[Object])
        case ("PositionMethods", "startColumn", 1) => Some((PositionMethods.startColumn(args(0).asInstanceOf[Position])).asInstanceOf[Object])
        case ("PositionMethods", "endColumn", 1) => Some((PositionMethods.endColumn(args(0).asInstanceOf[Position])).asInstanceOf[Object])
        case ("PositionMethods", "sourceCode", 1) => Some((PositionMethods.sourceCode(args(0).asInstanceOf[Position])).asInstanceOf[Object])
        case ("SourceFileMethods", "jpath", 1) => Some((SourceFileMethods.jpath(args(0).asInstanceOf[SourceFile])).asInstanceOf[Object])
        case ("SourceFileMethods", "getJPath", 1) => Some((SourceFileMethods.getJPath(args(0).asInstanceOf[SourceFile])).asInstanceOf[Object])
        case ("SourceFileMethods", "name", 1) => Some((SourceFileMethods.name(args(0).asInstanceOf[SourceFile])).asInstanceOf[Object])
        case ("SourceFileMethods", "path", 1) => Some((SourceFileMethods.path(args(0).asInstanceOf[SourceFile])).asInstanceOf[Object])
        case ("SourceFileMethods", "content", 1) => Some((SourceFileMethods.content(args(0).asInstanceOf[SourceFile])).asInstanceOf[Object])
        case _ => None
    catch case _: ClassCastException => None // a receiver or argument of another shape

  /** The owners `interpretQuotesApi`'s cases that bind the method name (`case n if ...`) accept. */
  private def quotesApiOwnerMayBind(ownerName: String): Boolean =
    ownerName.endsWith("Methods") || ownerName.stripSuffix("$") == "Math" || ownerName == "PrinterModule" ||
    ownerName == "reflectModule" || ownerName == "FlagsModule" || ownerName == "defnModule"


  /** `quotes.reflect.*Module#apply`/`#copy` for the tree and TypeRepr
   *  constructors not covered by a dedicated case in `interpretQuotesApi`;
   *  each mirrors the matching definition in `QuotesImpl` (positions
   *  default to the macro expansion's, as `withDefaultPos` does there).
   */
  private def moduleConstructor(owner: String, name: String, args: List[Object]): Option[Object] =
    import dotty.tools.dotc.core.{Types => T}
    import dotty.tools.dotc.ast.untpd
    def trees(o: Object): List[Tree] = asObjectList(o).asInstanceOf[List[Tree]]
    def types(o: Object): List[Type] = asObjectList(o).asInstanceOf[List[Type]]
    def opt(o: Object): Option[Object] = o.asInstanceOf[Option[Object]]
    def optTree(o: Object): Tree = opt(o) match { case Some(t: Tree) => t; case _ => tpd.EmptyTree }
    def optIdent(o: Object): untpd.Ident = opt(o) match { case Some(n: String) => untpd.Ident(n.toTypeName); case _ => untpd.EmptyTypeIdent }
    def pos0[X <: Tree](t: X): X = t.withSpan(pos.span).asInstanceOf[X]
    (owner, name, args) match
      case ("PackageClauseModule", "apply", (pid: Tree) :: stats :: Nil) => Some(pos0(tpd.PackageDef(pid.asInstanceOf[tpd.RefTree], trees(stats))))
      case ("PackageClauseModule", "copy", (orig: Tree) :: (pid: Tree) :: stats :: Nil) => Some(tpd.cpy.PackageDef(orig)(pid.asInstanceOf[tpd.RefTree], trees(stats)))
      case ("ImportModule", "apply", (expr: Tree) :: sels :: Nil) => Some(pos0(tpd.Import(expr, asObjectList(sels).asInstanceOf[List[untpd.ImportSelector]])))
      case ("ImportModule", "copy", (orig: Tree) :: (expr: Tree) :: sels :: Nil) => Some(tpd.cpy.Import(orig)(expr, asObjectList(sels).asInstanceOf[List[untpd.ImportSelector]]))
      case ("TypeDefModule", "apply", (sym: Symbol) :: Nil) => Some(pos0(tpd.TypeDef(sym.asType)))
      case ("TypeDefModule", "copy", (orig: Tree) :: (n: String) :: (rhs: Tree) :: Nil) => Some(tpd.cpy.TypeDef(orig)(n.toTypeName, rhs))
      case ("TypeBindModule", "copy", (orig: Tree) :: (n: String) :: (tpt: Tree) :: Nil) => Some(tpd.cpy.Bind(orig)(n.toTypeName, tpt))
      case ("ValDefModule", "let", _) => valDefLet(args)
      case ("ThisModule", "apply", (cls: Symbol) :: Nil) => Some(pos0(tpd.This(cls.asClass)))
      case ("ThisModule", "copy", (orig: Tree) :: q :: Nil) =>
        Some(tpd.cpy.This(orig)(opt(q) match { case Some(n: String) => untpd.Ident(n.toTypeName); case _ => untpd.EmptyTypeIdent }))
      case ("NamedArgModule", "apply", (n: String) :: (arg: Tree) :: Nil) => Some(pos0(tpd.NamedArg(n.toTermName, arg)))
      case ("NamedArgModule", "copy", (orig: Tree) :: (n: String) :: (arg: Tree) :: Nil) => Some(tpd.cpy.NamedArg(orig)(n.toTermName, arg))
      case ("SuperModule", "apply", (qual: Tree) :: mix :: Nil) => Some(pos0(tpd.Super(qual, optIdent(mix), NoSymbol)))
      case ("SuperModule", "copy", (orig: Tree) :: (qual: Tree) :: mix :: Nil) => Some(tpd.cpy.Super(orig)(qual, optIdent(mix)))
      case ("TypedOrTestModule", "apply", (expr: Tree) :: (tpt: Tree) :: Nil) => Some(pos0(tpd.Typed(expr, tpt)))
      case ("TypedOrTestModule", "copy", (orig: Tree) :: (expr: Tree) :: (tpt: Tree) :: Nil) => Some(tpd.cpy.Typed(orig)(expr, tpt))
      case ("ClosureModule", "apply", (meth: Tree) :: tpe :: Nil) =>
        Some(pos0(tpd.Closure(Nil, meth, opt(tpe) match { case Some(t: Type) => tpd.TypeTree(t); case _ => tpd.EmptyTree })))
      case ("ClosureModule", "copy", (orig: Tree) :: (meth: Tree) :: tpe :: Nil) =>
        Some(tpd.cpy.Closure(orig)(Nil, meth, opt(tpe) match { case Some(t: Type) => tpd.TypeTree(t); case _ => tpd.EmptyTree }))
      case ("SummonFromModule", "apply", cases :: Nil) => Some(pos0(tpd.Match(tpd.EmptyTree, asObjectList(cases).asInstanceOf[List[CaseDef]])))
      case ("TryModule", "apply", (expr: Tree) :: cases :: fin :: Nil) =>
        Some(pos0(tpd.Try(expr, asObjectList(cases).asInstanceOf[List[CaseDef]], optTree(fin))))
      case ("TryModule", "copy", (orig: Tree) :: (expr: Tree) :: cases :: fin :: Nil) =>
        Some(tpd.cpy.Try(orig)(expr, asObjectList(cases).asInstanceOf[List[CaseDef]], optTree(fin)))
      case ("ReturnModule", "apply", (expr: Tree) :: (from: Symbol) :: Nil) => Some(pos0(tpd.Return(expr, from)))
      case ("ReturnModule", "copy", (orig: Tree) :: (expr: Tree) :: (from: Symbol) :: Nil) => Some(tpd.cpy.Return(orig)(expr, tpd.ref(from)))
      case ("InlinedModule", "apply", call :: bindings :: (expansion: Tree) :: Nil) =>
        Some(pos0(tpd.Inlined(optTree(call), asObjectList(bindings).asInstanceOf[List[tpd.MemberDef]], expansion)))
      case ("InlinedModule", "copy", (orig: Inlined) :: call :: bindings :: (expansion: Tree) :: Nil) =>
        Some(tpd.cpy.Inlined(orig)(optTree(call), asObjectList(bindings).asInstanceOf[List[tpd.MemberDef]], expansion))
      case ("SelectOuterModule", "apply", (qual: Tree) :: (n: String) :: (levels: Integer) :: Nil) =>
        Some(pos0(tpd.Select(qual, dotty.tools.dotc.core.NameKinds.OuterSelectName(n.toTermName, levels.intValue))))
      case ("SelectOuterModule", "copy", (orig: Tree) :: (qual: Tree) :: (n: String) :: (levels: Integer) :: Nil) =>
        Some(tpd.cpy.Select(orig)(qual, dotty.tools.dotc.core.NameKinds.OuterSelectName(n.toTermName, levels.intValue)))
      case ("WhileModule", "apply", (cond: Tree) :: (body: Tree) :: Nil) => Some(pos0(tpd.WhileDo(cond, body)))
      case ("WhileModule", "copy", (orig: Tree) :: (cond: Tree) :: (body: Tree) :: Nil) => Some(tpd.cpy.WhileDo(orig)(cond, body))
      case ("TypeIdentModule", "apply", (sym: Symbol) :: Nil) =>
        assert(sym.isType, s"Expected a type symbol, but got $sym")
        Some(pos0(tpd.ref(sym)))
      case ("TypeIdentModule", "copy", (orig: Tree) :: (n: String) :: Nil) => Some(tpd.cpy.Ident(orig)(n.toTypeName))
      case ("TypeSelectModule" | "TypeProjectionModule", "apply", (qual: Tree) :: (n: String) :: Nil) => Some(pos0(tpd.Select(qual, n.toTypeName)))
      case ("TypeSelectModule" | "TypeProjectionModule", "copy", (orig: Tree) :: (qual: Tree) :: (n: String) :: Nil) => Some(tpd.cpy.Select(orig)(qual, n.toTypeName))
      case ("SingletonModule", "apply", (ref: Tree) :: Nil) => Some(pos0(tpd.SingletonTypeTree(ref)))
      case ("SingletonModule", "copy", (orig: Tree) :: (ref: Tree) :: Nil) => Some(tpd.cpy.SingletonTypeTree(orig)(ref))
      case ("RefinedModule", "apply", (tpt: Tree) :: refs :: (cls: Symbol) :: Nil) => Some(pos0(tpd.RefinedTypeTree(tpt, trees(refs), cls.asClass)))
      case ("RefinedModule", "copy", (orig: Tree) :: (tpt: Tree) :: refs :: Nil) => Some(tpd.cpy.RefinedTypeTree(orig)(tpt, trees(refs)))
      case ("AppliedModule", "apply", (tpt: Tree) :: targs :: Nil) => Some(pos0(tpd.AppliedTypeTree(tpt, trees(targs))))
      case ("AppliedModule", "copy", (orig: Tree) :: (tpt: Tree) :: targs :: Nil) => Some(tpd.cpy.AppliedTypeTree(orig)(tpt, trees(targs)))
      case ("AnnotatedModule", "apply", (arg: Tree) :: (annot: Tree) :: Nil) => Some(pos0(tpd.Annotated(arg, annot)))
      case ("AnnotatedModule", "copy", (orig: Tree) :: (arg: Tree) :: (annot: Tree) :: Nil) => Some(tpd.cpy.Annotated(orig)(arg, annot))
      case ("MatchTypeTreeModule", "apply", bound :: (sel: Tree) :: cases :: Nil) => Some(pos0(tpd.MatchTypeTree(optTree(bound), sel, asObjectList(cases).asInstanceOf[List[CaseDef]])))
      case ("MatchTypeTreeModule", "copy", (orig: Tree) :: bound :: (sel: Tree) :: cases :: Nil) =>
        Some(tpd.cpy.MatchTypeTree(orig)(optTree(bound), sel, asObjectList(cases).asInstanceOf[List[CaseDef]]))
      case ("ByNameModule", "apply", (res: Tree) :: Nil) => Some(pos0(tpd.ByNameTypeTree(res)))
      case ("ByNameModule", "copy", (orig: Tree) :: (res: Tree) :: Nil) => Some(tpd.cpy.ByNameTypeTree(orig)(res))
      case ("LambdaTypeTreeModule", "apply", tparams :: (body: Tree) :: Nil) => Some(pos0(tpd.LambdaTypeTree(asObjectList(tparams).asInstanceOf[List[TypeDef]], body)))
      case ("LambdaTypeTreeModule", "copy", (orig: Tree) :: tparams :: (body: Tree) :: Nil) =>
        Some(tpd.cpy.LambdaTypeTree(orig)(asObjectList(tparams).asInstanceOf[List[TypeDef]], body))
      case ("TypeBlockModule", "apply", aliases :: (tpt: Tree) :: Nil) => Some(pos0(tpd.Block(trees(aliases), tpt)))
      case ("TypeBlockModule", "copy", (orig: Tree) :: aliases :: (tpt: Tree) :: Nil) => Some(tpd.cpy.Block(orig)(trees(aliases), tpt))
      case ("TypeBoundsTreeModule", "apply", (lo: Tree) :: (hi: Tree) :: Nil) => Some(pos0(tpd.TypeBoundsTree(lo, hi)))
      case ("TypeBoundsTreeModule", "copy", (orig: Tree) :: (lo: Tree) :: (hi: Tree) :: Nil) => Some(tpd.cpy.TypeBoundsTree(orig)(lo, hi, tpd.EmptyTree))
      case ("WildcardTypeTreeModule", "apply", (tpe: Type) :: Nil) => Some(pos0(tpd.Underscore(tpe)))
      case ("TypeCaseDefModule", "apply", (pat: Tree) :: (rhs: Tree) :: Nil) => Some(tpd.CaseDef(pat, tpd.EmptyTree, rhs))
      case ("TypeCaseDefModule", "copy", (orig: Tree) :: (pat: Tree) :: (rhs: Tree) :: Nil) => Some(tpd.cpy.CaseDef(orig)(pat, tpd.EmptyTree, rhs))
      case ("UnapplyModule", "apply", (fun: Tree) :: impls :: pats :: Nil) => Some(pos0(tpd.UnApply(fun, trees(impls), trees(pats), defn.NothingType)))
      case ("UnapplyModule", "copy", (orig: Tree) :: (fun: Tree) :: impls :: pats :: Nil) => Some(pos0(tpd.cpy.UnApply(orig)(fun, trees(impls), trees(pats))))
      case ("AlternativesModule", "apply", pats :: Nil) => Some(pos0(tpd.Alternative(trees(pats))))
      case ("AlternativesModule", "copy", (orig: Tree) :: pats :: Nil) => Some(tpd.cpy.Alternative(orig)(trees(pats)))
      case ("TermParamClauseModule" | "TypeParamClauseModule", "apply", params :: Nil) => Some(asObjectList(params))
      case ("SimpleSelectorModule", "apply", (n: String) :: Nil) => Some(pos0(untpd.ImportSelector(untpd.Ident(n.toTermName))))
      case ("RenameSelectorModule", "apply", (from: String) :: (to: String) :: Nil) => Some(pos0(untpd.ImportSelector(untpd.Ident(from.toTermName), untpd.Ident(to.toTermName))))
      case ("OmitSelectorModule", "apply", (n: String) :: Nil) => Some(pos0(untpd.ImportSelector(untpd.Ident(n.toTermName), untpd.Ident(nme.WILDCARD))))
      case ("GivenSelectorModule", "apply", bound :: Nil) =>
        Some(pos0(untpd.ImportSelector(untpd.Ident(nme.EMPTY), bound = opt(bound) match { case Some(t: Tree) => untpd.TypedSplice(t); case _ => untpd.EmptyTree })))
      // TypeRepr constructors
      case ("ConstantTypeModule", "apply", (c: Constant) :: Nil) => Some(T.ConstantType(c))
      case ("TermRefModule", "apply", (qual: Type) :: (n: String) :: Nil) => Some(T.TermRef(qual, n.toTermName))
      case ("SuperTypeModule", "apply", (th: Type) :: (su: Type) :: Nil) => Some(T.SuperType(th, su))
      case ("RefinementModule", "apply", (parent: Type) :: (n: String) :: (info: Type) :: Nil) =>
        Some(T.RefinedType(parent, if info.isInstanceOf[T.TypeBounds] then n.toTypeName else n.toTermName, info))
      case ("AppliedTypeModule", "apply", (tycon: Type) :: targs :: Nil) => Some(T.AppliedType(tycon, types(targs)))
      case ("AnnotatedTypeModule", "apply", (underlying: Type) :: (annot: Tree) :: Nil) =>
        Some(T.AnnotatedType(underlying, dotty.tools.dotc.core.Annotations.Annotation(annot)))
      case ("AndTypeModule", "apply", (l: Type) :: (r: Type) :: Nil) => Some(T.AndType(l, r))
      case ("OrTypeModule", "apply", (l: Type) :: (r: Type) :: Nil) => Some(T.OrType(l, r, soft = false))
      case ("MatchTypeModule", "apply", (bound: Type) :: (scrut: Type) :: cases :: Nil) => Some(T.MatchType(bound, scrut, types(cases)))
      case ("ByNameTypeModule", "apply", (u: Type) :: Nil) => Some(T.ExprType(u))
      case ("RecursiveTypeModule", "apply", (f: Function1[Object, Object] @unchecked) :: Nil) =>
        Some(T.RecType(rt => f(rt).asInstanceOf[Type]))
      case ("PolyTypeModule", "apply", names :: (bounds: Function1[Object, Object] @unchecked) :: (res: Function1[Object, Object] @unchecked) :: Nil) =>
        Some(T.PolyType(asObjectList(names).map(_.toString.toTypeName))(pt => asObjectList(bounds(pt)).asInstanceOf[List[T.TypeBounds]], pt => res(pt).asInstanceOf[Type]))
      case ("TypeLambdaModule", "apply", names :: (bounds: Function1[Object, Object] @unchecked) :: (res: Function1[Object, Object] @unchecked) :: Nil) =>
        Some(T.HKTypeLambda(asObjectList(names).map(_.toString.toTypeName))(tl => asObjectList(bounds(tl)).asInstanceOf[List[T.TypeBounds]], tl => res(tl).asInstanceOf[Type]))
      // `Lambda(owner, mtpe, (meth, params) => body)` (ducktape's `fallibleVia`): the real
      // `QuotesImpl`, with the interpreted closure as the body builder. The body's definitions
      // must belong to `meth` (checked under -Xcheck-macros). A quote built inside it under
      // `given Quotes = meth.asQuotes` gets the macro's owner here (quotes are owned by the
      // splice, whatever `Quotes` they are given), so move them.
      case ("LambdaModule", "apply", (owner: Symbol) :: (mtpe: T.MethodType) :: (rhsFn: Function2[Object, Object, Object] @unchecked) :: Nil) =>
        val q = scala.quoted.runtime.impl.QuotesImpl().asInstanceOf[scala.quoted.runtime.impl.QuotesImpl]
        Some(q.reflect.Lambda.apply(owner, mtpe, (meth, params) =>
          rhsFn(meth, params).asInstanceOf[Tree].changeNonLocalOwners(meth)))
      case ("MatchCaseModule", "apply", (pat: Type) :: (rhs: Type) :: Nil) => Some(T.AppliedType(defn.MatchCaseClass.typeRef, List(pat, rhs)))
      case ("FlexibleTypeModule", "apply", (tp: Type) :: Nil) => Some(T.FlexibleType(tp))
      case _ => reflectModules(owner, name, args)

  // Maps every member of the public `scala.quoted.Quotes#FlagsModule` API
  // (`quotes.reflect.Flags.X`) to its real dotc `FlagSet` constant -- was
  // curated on demand as specific macro shapes got exercised (only the
  // dozen or so a handful of test-fixture macros needed), which left this
  // gap-prone for any other macro (e.g. upickle's enum/case-class
  // `derives ReadWriter`, which alone needed `Lazy`/`AbsOverride`/`Local`/
  // `NoInits`/`Param`/`ParamAccessor`/`Private`/`Synthetic` on top of
  // `Implicit`). Filled out exhaustively against the real public API
  // surface (`scala.quoted.Quotes`'s own `FlagsModule` trait) instead of
  // continuing to add one at a time per crash.
  private def flagConstant(name: String): FlagSet = name match
    case "EmptyFlags" => EmptyFlags
    case "Abstract" => Abstract
    case "AbsOverride" => AbsOverride
    case "Artifact" => Artifact
    case "Case" => Case
    case "CaseAccessor" => CaseAccessor
    case "Contravariant" => Contravariant
    case "Covariant" => Covariant
    case "Deferred" => Deferred
    case "Enum" => Enum
    case "Erased" => Erased
    case "Exported" => Exported
    case "ExtensionMethod" => ExtensionMethod
    case "FieldAccessor" => Accessor
    case "Final" => Final
    case "Given" => Given
    case "HasDefault" => HasDefault
    case "Implicit" => Implicit
    case "Infix" => Infix
    case "Inline" => Inline
    case "Invisible" => Invisible
    case "JavaDefined" => JavaDefined
    case "JavaStatic" | "Static" => JavaStatic
    case "JavaAnnotation" => JavaAnnotation
    case "Lazy" => Lazy
    case "Local" => Local
    case "Macro" => Macro
    case "Method" => Method
    case "Module" => Module
    case "Mutable" => Mutable
    case "NoInits" => NoInits
    case "Opaque" => Opaque
    case "Open" => Open
    case "Override" => Override
    case "Package" => Package
    case "Param" => Param
    case "ParamAccessor" => ParamAccessor
    case "Private" => Private
    case "PrivateLocal" => PrivateLocal
    case "Protected" => Protected
    case "Sealed" => Sealed
    case "StableRealizable" => StableRealizable
    case "Synthetic" => Synthetic
    case "Trait" => Trait
    case "Transparent" => Transparent
    case _ => throw new StopInterpretation(em"Interpreter (own implementation): unsupported Flags.$name", pos)

  private def defnConstant(name: String): Option[Object] = name match
    case "AnyClass" => Some(defn.AnyClass)
    case "AnyValClass" => Some(defn.AnyValClass)
    case "ObjectClass" => Some(defn.ObjectClass)
    case "AnyRefClass" => Some(defn.AnyRefAlias)
    case "NullClass" => Some(defn.NullClass)
    case "NothingClass" => Some(defn.NothingClass)
    case "UnitClass" => Some(defn.UnitClass)
    case "ByteClass" => Some(defn.ByteClass)
    case "ShortClass" => Some(defn.ShortClass)
    case "CharClass" => Some(defn.CharClass)
    case "IntClass" => Some(defn.IntClass)
    case "LongClass" => Some(defn.LongClass)
    case "FloatClass" => Some(defn.FloatClass)
    case "DoubleClass" => Some(defn.DoubleClass)
    case "BooleanClass" => Some(defn.BooleanClass)
    case "StringClass" => Some(defn.StringClass)
    case "ClassClass" => Some(defn.ClassClass)
    case "ArrayClass" => Some(defn.ArrayClass)
    case "OptionClass" => Some(defn.OptionClass)
    case "NoneModule" => Some(defn.NoneModule)
    case "SomeModule" => Some(defn.SomeClass.companionModule)
    case "ProductClass" => Some(defn.ProductClass)
    case "RootPackage" => Some(defn.RootPackage)
    case "RootClass" => Some(defn.RootClass)
    case "EmptyPackageClass" => Some(defn.EmptyPackageClass)
    case "ScalaPackage" => Some(defn.ScalaPackageVal)
    case "ScalaPackageClass" => Some(defn.ScalaPackageClass)
    case "MatchableClass" => Some(defn.MatchableClass)
    case "PredefModule" => Some(defn.ScalaPredefModule)
    case "Predef_classOf" => Some(defn.Predef_classOf)
    case "JavaLangPackage" => Some(defn.JavaLangPackageVal)
    case "ArrayModule" => Some(defn.ArrayModule)
    case "Array_apply" => Some(defn.Array_apply)
    case "Array_clone" => Some(defn.Array_clone)
    case "Array_length" => Some(defn.Array_length)
    case "Array_update" => Some(defn.Array_update)
    case "RepeatedParamClass" => Some(defn.RepeatedParamClass)
    case "RepeatedAnnot" => Some(defn.RepeatedAnnot)
    case "PolyFunctionClass" => Some(defn.PolyFunctionClass)
    case "ScalaNumericValueClasses" =>
      Some(List(defn.ByteClass, defn.ShortClass, defn.IntClass, defn.LongClass, defn.FloatClass, defn.DoubleClass, defn.CharClass))
    case "ScalaPrimitiveValueClasses" =>
      Some(defn.UnitClass :: defn.BooleanClass :: List(defn.ByteClass, defn.ShortClass, defn.IntClass, defn.LongClass, defn.FloatClass, defn.DoubleClass, defn.CharClass))
    case _ => None

  /** Field accessors of the `quotes.reflect` tree `*Methods` traits, as in
   *  `QuotesImpl` (`tpd` node fields, `Option` for the optional ones).
   *  `None` when `owner`/`name` isn't one of these or `args` isn't a matching
   *  tree.
   */
  private def treeAccessor(owner: String, name: String, args: List[Object]): Option[Object] =
    def mkName(n: Name): String = n.toString
    (owner, name, args) match
      case ("ApplyMethods", "fun", (t: Apply) :: Nil) => Some(t.fun)
      case ("ApplyMethods", "args", (t: Apply) :: Nil) => Some(t.args)
      case ("TypeApplyMethods", "fun", (t: TypeApply) :: Nil) => Some(t.fun)
      case ("TypeApplyMethods", "args", (t: TypeApply) :: Nil) => Some(t.args)
      case ("SelectMethods", "qualifier", (t: Select) :: Nil) => Some(t.qualifier)
      case ("SelectMethods", "name", (t: Select) :: Nil) => Some(mkName(t.name))
      case ("IdentMethods", "name", (t: Ident) :: Nil) => Some(mkName(t.name))
      case ("LiteralMethods", "constant", (t: Literal) :: Nil) => Some(t.const)
      case ("TypedMethods", "expr", (t: Typed) :: Nil) => Some(t.expr)
      case ("TypedMethods", "tpt", (t: Typed) :: Nil) => Some(t.tpt)
      case ("BlockMethods", "statements", (t: Block) :: Nil) => Some(t.stats)
      case ("BlockMethods", "expr", (t: Block) :: Nil) => Some(t.expr)
      case ("InlinedMethods", "call", (t: Inlined) :: Nil) => Some(if t.call.isEmpty then None else Some(t.call))
      case ("InlinedMethods", "bindings", (t: Inlined) :: Nil) => Some(t.bindings)
      case ("InlinedMethods", "body", (t: Inlined) :: Nil) => Some(t.expansion)
      case ("IfMethods", "cond", (t: If) :: Nil) => Some(t.cond)
      case ("IfMethods", "thenp", (t: If) :: Nil) => Some(t.thenp)
      case ("IfMethods", "elsep", (t: If) :: Nil) => Some(t.elsep)
      case ("IfMethods", "isInline", (t: If) :: Nil) => Some(Boolean.box(t.isInline))
      case ("MatchMethods", "scrutinee", (t: Match) :: Nil) => Some(t.selector)
      case ("MatchMethods", "cases", (t: Match) :: Nil) => Some(t.cases)
      case ("MatchMethods", "isInline", (t: Match) :: Nil) => Some(Boolean.box(t.isInline))
      case ("NamedArgMethods", "name", (t: NamedArg) :: Nil) => Some(mkName(t.name))
      case ("NamedArgMethods", "value", (t: NamedArg) :: Nil) => Some(t.arg)
      case ("AssignMethods", "lhs", (t: Assign) :: Nil) => Some(t.lhs)
      case ("AssignMethods", "rhs", (t: Assign) :: Nil) => Some(t.rhs)
      case ("NewMethods", "tpt", (t: New) :: Nil) => Some(t.tpt)
      case ("ReturnMethods", "expr", (t: Return) :: Nil) => Some(t.expr)
      case ("ReturnMethods", "from", (t: Return) :: Nil) => Some(t.from.symbol)
      case ("WhileMethods", "cond", (t: WhileDo) :: Nil) => Some(t.cond)
      case ("WhileMethods", "body", (t: WhileDo) :: Nil) => Some(t.body)
      case ("TryMethods", "body", (t: Try) :: Nil) => Some(t.expr)
      case ("TryMethods", "cases", (t: Try) :: Nil) => Some(t.cases)
      case ("TryMethods", "finalizer", (t: Try) :: Nil) => Some(if t.finalizer.isEmpty then None else Some(t.finalizer))
      case ("RepeatedMethods", "elems", (t: SeqLiteral) :: Nil) => Some(t.elems)
      case ("RepeatedMethods", "elemtpt", (t: SeqLiteral) :: Nil) => Some(t.elemtpt)
      case ("TypeProjectionMethods", "qualifier", (t: Select) :: Nil) => Some(t.qualifier)
      case ("TypeProjectionMethods", "name", (t: Select) :: Nil) => Some(mkName(t.name))
      case ("TypeIdentMethods", "name", (t: Ident) :: Nil) => Some(mkName(t.name))
      case ("TypeSelectMethods", "qualifier", (t: Select) :: Nil) => Some(t.qualifier)
      case ("TypeSelectMethods", "name", (t: Select) :: Nil) => Some(mkName(t.name))
      case ("SingletonMethods", "ref", (t: SingletonTypeTree) :: Nil) => Some(t.ref)
      case ("RefinedMethods", "tpt", (t: RefinedTypeTree) :: Nil) => Some(t.tpt)
      case ("RefinedMethods", "refinements", (t: RefinedTypeTree) :: Nil) => Some(t.refinements)
      case ("AppliedMethods", "tpt", (t: AppliedTypeTree) :: Nil) => Some(t.tpt)
      case ("AppliedMethods", "args", (t: AppliedTypeTree) :: Nil) => Some(t.args)
      case ("AnnotatedMethods", "arg", (t: Annotated) :: Nil) => Some(t.arg)
      case ("AnnotatedMethods", "annotation", (t: Annotated) :: Nil) => Some(t.annot)
      case _ => None

  /** The parameterised members of `quotes.reflect.defn` (the nullary ones are
   *  `defnConstant`'s); same definitions as `QuotesImpl`'s `defn` object.
   */
  private def defnMethod(name: String, args: List[Object]): Option[Object] = (name, args) match
    case ("isTupleClass", (sym: Symbol) :: Nil) => Some(Boolean.box(defn.isTupleClass(sym)))
    case ("TupleClass", (arity: Integer) :: Nil) => Some(defn.TupleType(arity.intValue).nn.classSymbol.asClass)
    case ("FunctionClass", (arity: Integer) :: Nil) => Some(defn.FunctionSymbol(arity.intValue, false))
    case ("FunctionClass", (arity: Integer) :: (isImplicit: java.lang.Boolean) :: Nil) =>
      Some(defn.FunctionSymbol(arity.intValue, isImplicit.booleanValue))
    case ("FunctionClass", (arity: Integer) :: (isImplicit: java.lang.Boolean) :: (isErased: java.lang.Boolean) :: Nil) =>
      if isErased.booleanValue then
        throw new Exception("Erased function classes are not supported. Use a refined `scala.PolyFunction`")
      Some(defn.FunctionSymbol(arity.intValue, isImplicit.booleanValue))
    case _ => None

  private def isExprMethodsOwner(sym: Symbol): Boolean =
    sym.exists && sym.owner.name.toString == "Quotes"

  private def summonCtx(q: scala.quoted.runtime.impl.QuotesImpl): Context = q.ctx

  /** An Expr's underlying tree for a compile-time-known value is rarely a
   *  bare `Literal` -- inline captures/ascriptions wrap it in `Inlined`,
   *  `Typed`, or a trivial `Block`. Unwrap those before giving up.
   */
  private def stripToLiteral(t: tpd.Tree): Option[Object] =
    import dotty.tools.dotc.ast.tpd.{Literal => TpdLiteral, Inlined, Typed, Block}
    t match
      case TpdLiteral(Constant(v)) => Some(v.asInstanceOf[Object])
      case Inlined(_, Nil, expansion) => stripToLiteral(expansion)
      case Typed(expr, _) => stripToLiteral(expr)
      case Block(Nil, expr) => stripToLiteral(expr)
      case _ =>
        // Not a bare literal (or a trivial wrapper around one) -- but
        // `.valueOrAbort`'s real contract is broader than that: "reduce to
        // SOME concrete compile-time value or abort", and the value asked
        // for isn't always primitive-shaped -- e.g. `org.typelevel
        // .literally.Literally#apply` (the framework behind ip4s's own
        // `port"8080"`/`host"127.0.0.1"` interpolators) calls
        // `strCtxExpr.valueOrAbort.parts`, i.e. wants the real
        // `StringContext` OBJECT itself (to read its `.parts` field), not
        // a String. Since `t` is a closed sub-expression of the macro
        // CALLER's own literal source (not arbitrary runtime code), and
        // this interpreter can already evaluate arbitrary closed
        // expressions, genuinely interpreting it and using whatever real
        // value comes back is equivalent to constant-folding it: success
        // here already means every sub-part was itself constant-derivable
        // (interpretation has no other way to produce a value).
        // Not foldable (e.g. a local `val` of the caller, whose definition isn't reachable): no
        // value, so `.value` is `None` -- `StopInterpretation` is a `ControlThrowable`, which
        // `NonFatal` lets through.
        try Some(interpretTree(t)(using emptyEnv))
        catch
          case _: StopInterpretation => None
          case scala.util.control.NonFatal(_) => None

  /** Whether a boxed `Int` is also a boxed `Byte`/`Short`/`Double` (Scala.js: all are JS numbers). */
  private val boxedNumbersShareRepresentation: Boolean = (Int.box(1): Object).isInstanceOf[java.lang.Byte]

  /** The constant for `Expr(v)`. `toExpr` is the class name of the `ToExpr` instance passed along, which
   *  fixes the numeric type where a boxed value does not carry it (see `boxedNumbersShareRepresentation`).
   */
  private def literalConstant(v: Object, toExpr: String = ""): Option[Constant] =
    (v, toExpr) match
      case (n: java.lang.Number, "DoubleToExpr") if boxedNumbersShareRepresentation => Some(Constant(n.doubleValue))
      case (n: java.lang.Number, "FloatToExpr") if boxedNumbersShareRepresentation => Some(Constant(n.floatValue))
      case (n: java.lang.Number, "ByteToExpr") if boxedNumbersShareRepresentation => Some(Constant(n.byteValue))
      case (n: java.lang.Number, "ShortToExpr") if boxedNumbersShareRepresentation => Some(Constant(n.shortValue))
      case _ => literalConstant0(v)

  private def literalConstant0(v: Object): Option[Constant] = v match
    case v: java.lang.Boolean => Some(Constant(v.booleanValue))
    // where numbers have no runtime type, an int-valued number is an `Int` (the commonest case; a
    // `Byte`/`Short`/`Double` that happens to be int-valued cannot be told apart)
    case v: Integer if boxedNumbersShareRepresentation => Some(Constant(v.intValue))
    case v: java.lang.Byte => Some(Constant(v.byteValue))
    case v: java.lang.Short => Some(Constant(v.shortValue))
    case v: Integer => Some(Constant(v.intValue))
    case v: java.lang.Long => Some(Constant(v.longValue))
    case v: java.lang.Float => Some(Constant(v.floatValue))
    case v: java.lang.Double => Some(Constant(v.doubleValue))
    case v: java.lang.Character => Some(Constant(v.charValue))
    case v: String => Some(Constant(v))
    case _ => None

  // ---------------------------------------------------------------------
  // A curated, explicitly-not-exhaustive set of stdlib intrinsics: enough
  // for the test fixtures under interpreter/test-fixtures. Extend as more
  // macro patterns are added, following the same shape.
  // ---------------------------------------------------------------------

  /** Calls a named, no-tree-available method directly on an
   *  `InterpretedInstance` with already-evaluated argument values (unlike
   *  `callUserDefDef`, which needs raw arg trees to interpret) -- for
   *  reimplementing a stdlib trait's *default* method (no retained body of
   *  its own) in terms of the *other* methods a concrete subclass (an
   *  interpreted anonymous class, e.g. a `PartialFunction` literal) does
   *  override, like `PartialFunction#lift` calling `isDefinedAt`/`apply`.
   */
  /** Calls a single-argument "function-shaped" value with `arg`, whichever
   *  of the two shapes an interpreted closure can come back as: a real host
   *  `Function1` (the common `closureDef` case), or one of our own
   *  `InterpretedInstance`s (a closure hoisted out of a loop as a reusable
   *  singleton -- e.g. `StrictOptimizedIterableOps#strictOptimizedCollect`'s
   *  own `default` callback -- retains as `new AnonFun$N(){...}`, not a
   *  `closureDef` match). Needed anywhere a callback parameter (like
   *  `applyOrElse`'s `default`) might be either.
   */
  private def applyFn1(f: Object, arg: Object)(using Env): Object = f match
    case f: Function1[Object, Object] @unchecked => f(arg)
    case inst: InterpretedInstance => callInstanceMethodDirect(inst, "apply", List(arg))
    case _ => throw new StopInterpretation(em"Interpreter (own implementation): not a callable single-argument function: ${f.toString}", pos)

  /** Like `applyFn1`, but for a whole original param-list *group* (see the
   *  call site in `interpretTree0`'s `Call(fn, args)` handling, `env
   *  .contains(fn.symbol)` case, for why grouping -- rather than a fully
   *  flattened arg list -- matters): dispatches to whichever real
   *  `FunctionN`/`InterpretedInstance` shape the group's own arity actually
   *  needs.
   */
  private def applyFnGroup(f: Object, groupArgs: List[Object])(using Env): Object = groupArgs match
    case Nil => f
    case arg :: Nil => applyFn1(f, arg)
    case a :: b :: Nil => f match
      case f: Function2[Object, Object, Object] @unchecked => f(a, b)
      case inst: InterpretedInstance => callInstanceMethodDirect(inst, "apply", groupArgs)
      case _ => throw new StopInterpretation(em"Interpreter (own implementation): not a callable two-argument function: ${f.toString}", pos)
    case a :: b :: c :: Nil => f match
      case f: Function3[Object, Object, Object, Object] @unchecked => f(a, b, c)
      case inst: InterpretedInstance => callInstanceMethodDirect(inst, "apply", groupArgs)
      case _ => throw new StopInterpretation(em"Interpreter (own implementation): not a callable three-argument function: ${f.toString}", pos)
    case a :: b :: c :: d :: Nil => f match
      case f: Function4[Object, Object, Object, Object, Object] @unchecked => f(a, b, c, d)
      case inst: InterpretedInstance => callInstanceMethodDirect(inst, "apply", groupArgs)
      case _ => throw new StopInterpretation(em"Interpreter (own implementation): not a callable four-argument function: ${f.toString}", pos)
    case a :: b :: c :: d :: e :: Nil => f match
      case f: Function5[Object, Object, Object, Object, Object, Object] @unchecked => f(a, b, c, d, e)
      case inst: InterpretedInstance => callInstanceMethodDirect(inst, "apply", groupArgs)
      case _ => throw new StopInterpretation(em"Interpreter (own implementation): not a callable 5-argument function: ${f.toString}", pos)
    case a :: b :: c :: d :: e :: f :: Nil => f match
      case f: Function6[Object, Object, Object, Object, Object, Object, Object] @unchecked => f(a, b, c, d, e, f)
      case inst: InterpretedInstance => callInstanceMethodDirect(inst, "apply", groupArgs)
      case _ => throw new StopInterpretation(em"Interpreter (own implementation): not a callable 6-argument function: ${f.toString}", pos)
    case a :: b :: c :: d :: e :: f :: g :: Nil => f match
      case f: Function7[Object, Object, Object, Object, Object, Object, Object, Object] @unchecked => f(a, b, c, d, e, f, g)
      case inst: InterpretedInstance => callInstanceMethodDirect(inst, "apply", groupArgs)
      case _ => throw new StopInterpretation(em"Interpreter (own implementation): not a callable 7-argument function: ${f.toString}", pos)
    case a :: b :: c :: d :: e :: f :: g :: h :: Nil => f match
      case f: Function8[Object, Object, Object, Object, Object, Object, Object, Object, Object] @unchecked => f(a, b, c, d, e, f, g, h)
      case inst: InterpretedInstance => callInstanceMethodDirect(inst, "apply", groupArgs)
      case _ => throw new StopInterpretation(em"Interpreter (own implementation): not a callable 8-argument function: ${f.toString}", pos)
    case _ => throw new StopInterpretation(em"Interpreter (own implementation): unsupported arity ${groupArgs.size} for direct function value application", pos)

  private def callInstanceMethodDirect(inst: InterpretedInstance, methodName: String, args: List[Object])(using Env): Object =
    inst.cls.info.member(methodName.toTermName).suchThat(_.is(Method)).symbol.defTree match
      case ddef: DefDef if !ddef.rhs.isEmpty =>
        val params = ddef.termParamss.flatten.map(_.symbol)
        // `bindThis`, not a bare `.updated(inst.cls, inst)`: the method
        // actually being run here is frequently declared on an ANCESTOR of
        // `inst.cls` (e.g. `PartialFunction#lift`'s own hand-written
        // shortcut below calls into a `Seq`'s `isDefinedAt` override, whose
        // real body -- declared on `SeqOps`, not the concrete `ofRef`/etc
        // class -- references `SeqOps.this`). Binding only the concrete
        // class leaves every ancestor `This` unresolved.
        //
        // On the instance's own `outerEnv`, as `callUserDefDef` does: an anonymous class created
        // inside a method (a polymorphic function literal compiled as `new PolyFunction { def
        // apply[X](...) }`, borer's `renderEach` callback) reads its enclosing `this` and locals
        // from there. Its own type parameters are the type arguments of the group being applied.
        val tparams = ddef.leadingTypeParams.map(_.symbol)
        val targs = currentTypeArgs
        val withTypes =
          if tparams.nonEmpty && targs.size == tparams.size then tparams.lazyZip(targs).foldLeft(inst.outerEnv)((e, st) => e.updated(st._1, st._2))
          else inst.outerEnv
        val withParams = bindThis(params.zip(args).foldLeft(withTypes)((e, pv) => e.updated(pv._1, pv._2)), inst.cls, inst)
        returnedValue(interpretTree(methodBody(ddef))(using withParams))
      case _ => throw new StopInterpretation(em"Interpreter (own implementation): cannot call $methodName directly on ${inst.toString}", pos)

  /** JVM binary name of a class symbol (`a.b.Outer$Inner`), as written in
   *  `META-INF/services` files and answered by `Class#getName`.
   */
  private def flatClassName(sym: Symbol): String =
    val flat0 = sym.fullNameSeparated(FlatName).toString
    // Nested classes come out without their package (`Iterator$ConcatIterator`).
    val flat =
      if flat0.contains(".") then flat0
      else
        val pkg = sym.enclosingPackageClass
        if pkg.exists && !pkg.isEffectiveRoot then pkg.fullName.toString + "." + flat0 else flat0
    if sym.is(Module) && !flat.endsWith("$") then flat + "$" else flat

  private def getClassIfExists(name: String)(using Context): Symbol =
    try staticRef(name.toTypeName).symbol
    catch case _: Throwable => NoSymbol

  /** Provider class names listed under `META-INF/services/<service>` by any
   *  entry (directory or jar) of the compile classpath.
   */
  private def serviceProviderNames(service: String)(using Context): List[String] =
    val resource = "META-INF/services/" + service
    def parse(lines: Iterator[String]): List[String] =
      lines.map(l => l.takeWhile(_ != '#').trim).filter(_.nonEmpty).toList
    ctx.settings.classpath.value.split(java.io.File.pathSeparator).toList.filter(_.nonEmpty).flatMap { entry =>
      val f = java.io.File(entry)
      try
        if f.isDirectory then
          val sf = java.io.File(f, resource)
          if sf.isFile then
            val src = scala.io.Source.fromFile(sf, "UTF-8")
            try parse(src.getLines()) finally src.close()
          else Nil
        else if f.isFile then
          val zf = new java.util.zip.ZipFile(f)
          try
            Option(zf.getEntry(resource)).toList.flatMap { e =>
              val src = scala.io.Source.fromInputStream(zf.getInputStream(e), "UTF-8")
              try parse(src.getLines()) finally src.close()
            }
          finally zf.close()
        else Nil
      catch case _: java.io.IOException => Nil
    }.distinct

  /** Resolves a name obtained through `getMethod` against the Quotes API
   *  (`Quotes`, `reflectModule` and every `*Module`/`*Methods` trait nested
   *  in it) and runs it through the usual `interpretQuotesApi` handlers.
   *  Unknown names raise `NoSuchMethodException`, as the real reflection
   *  would, so callers wrapping the lookup in `try`/`Try` still work.
   */
  private def invokeReflectedApi(name: String, target: Object, args: List[Object])(using Env): Option[Object] =
    name match
      case "freshName" if args.size == 1 =>
        Some(dotty.tools.dotc.core.NameKinds.MacroNames.fresh(termName(String.valueOf(args.head))).toString)
      // `Runtime.version().feature()` (hearth's `JDKVersion`): `Runtime.Version` doesn't
      // exist on Scala Native, so answer with a fixed feature number.
      case "version" if args.isEmpty && target.isInstanceOf[java.lang.Runtime] =>
        Some(ReflectedJdkVersion(17))
      case "feature" if args.isEmpty && target.isInstanceOf[ReflectedJdkVersion] =>
        Some(Integer.valueOf(target.asInstanceOf[ReflectedJdkVersion].feature))
      case "XmacroSettings" if args.isEmpty =>
        Some(ctx.settings.XmacroSettings.value)
      case _ =>
        val reflectCls = defn.QuotesClass.info.member(typeName("reflectModule")).symbol
        val owners = defn.QuotesClass :: (if reflectCls.exists then reflectCls :: reflectCls.info.decls.toList.filter(_.isClass) else Nil)
        val candidates = owners.flatMap(_.info.member(termName(name)).alternatives.map(_.symbol)).filter(_.exists)
        def arity(sym: Symbol) = sym.denot.paramSymss.flatten.count(_.isTerm)
        candidates.find(arity(_) == args.size) match
          case Some(sym) =>
            interpretQuotesApi(Some(target), sym, args).orElse(interpretSymbolMethodsExtra(name, target :: args)) match
              case None => notInterpretable(sym)
              case some => some
          case None => throw new NoSuchMethodException(name)

  /** `cls`'s companion object, looked up by name in the owner's scope when
   *  the denotation's own `companionModule` link isn't set up (observed for
   *  stdlib classes unpickled from TASTy, e.g. `List`).
   */
  private def companionModuleOf(cls: Symbol)(using Context): Symbol =
    val c = cls.denot.companionModule
    if c.exists then c else cls.owner.info.member(cls.name.toTermName).symbol

  /** The instance of an `object` nested inside the class instance `inst`,
   *  created once (running the module's own constructor body, with `inst`
   *  as its enclosing instance) and memoized in `inst.fields` under `key`.
   */
  private def nestedModuleInstance(inst: InterpretedInstance, moduleSym: Symbol, key: String)(using Env): Object =
    inst.fields.get(key) match
      case Some(existing) => existing
      case None =>
        val modCls = moduleSym.moduleClass.asClass
        val moduleEnv = bindThis(inst.outerEnv, moduleSym.owner, inst)
        // Registered BEFORE its constructor runs: the module's own body (or
        // anything it triggers, e.g. `new Type.Cache`) may well read the very
        // same module again, which must see this instance, not build another.
        val created = InterpretedInstance(modCls, moduleEnv)
        inst.fields(key) = created
        try interpretNewFromTree(modCls.primaryConstructor, Nil, modCls.typeRef, created)(using moduleEnv)
        catch
          case t: Throwable =>
            inst.fields.remove(key)
            throw t
        created

  /** The concrete implementation (a `DefDef` with a body) of the abstract
   *  method `sym` for `receiver`'s class, found by override matching first and
   *  then by name and arity across the receiver's base classes.
   */
  private def implementationOf(receiver: Object, sym: Symbol)(using Context): Option[DefDef] =
    val cc = receiverConcreteClass(receiver)
    if !(cc.exists && cc.isClass) then None
    else
      def bodyOf(s: Symbol): Option[DefDef] =
        if !s.exists then None
        else resolveExternalDefTree(s) match
          case d: DefDef if !d.rhs.isEmpty => Some(d)
          case _ => None
      def arity(x: Symbol) = x.denot.paramSymss.flatten.count(_.isTerm)
      bodyOf(sym.overridingSymbol(cc.asClass)).orElse(
        cc.asClass.baseClasses.iterator
          .filter(_ != sym.owner)
          .flatMap(_.info.decls.lookupAll(sym.name))
          .filter(c => c.is(Method) && arity(c) == arity(sym))
          .flatMap(bodyOf)
          .nextOption())

  /** A `java.util.Comparator` for `cmp`: a host comparator/`Ordering` as is, an
   *  interpreted `Ordering` through its (interpreted) `compare`.
   */
  private def asComparator(cmp: Object)(using Env): java.util.Comparator[Object] = cmp match
    case c: java.util.Comparator[Object @unchecked] => c
    case f: Function2[Object @unchecked, Object @unchecked, Object @unchecked] @unchecked => (x: Object, y: Object) => f(x, y).asInstanceOf[Integer].intValue
    case other =>
      val compareSym = requiredClass("scala.math.Ordering").info.member(termName("compare")).symbol
      if outerDiag then
        Console.err.println(s"[cmpDiag] receiver=${other.getClass.getName} concrete=${receiverConcreteClass(other)} ${other match { case i: InterpretedInstance => "fields=" + i.fields.keys.mkString(","); case m: ModuleValue => "module=" + m.moduleClass; case _ => "" }}")
      (x: Object, y: Object) => callWithValues(other, compareSym, List(x, y)).asInstanceOf[Integer].intValue

  /** Calls `sym` on `receiver` through the ordinary instance-call dispatch with
   *  already-evaluated arguments (bound to throwaway symbols in `env`).
   */
  private def callWithValues(receiver: Object, sym: Symbol, values: List[Object])(using Env): Object =
    val bound = values.zipWithIndex.map((v, i) => (newSymbol(ctx.owner, termName("arg$" + i), Synthetic, defn.AnyType), v))
    val env2 = bound.foldLeft(env)((e, sv) => e.updated(sv._1, sv._2))
    interpretInstanceCall(receiver, sym, bound.map(sv => tpd.ref(sv._1)), pos)(using env2)

  private def isReflectPrinter(o: Object): Boolean =
    o != null && o.getClass.getName.contains("Printer")

  private def showWithPrinter(x: Object, printer: Object)(using Context): String =
    val q = scala.quoted.runtime.impl.QuotesImpl().asInstanceOf[scala.quoted.runtime.impl.QuotesImpl]
    printer.asInstanceOf[q.reflect.Printer[Any]].show(x)

  private def reflectPrinter(name: String)(using Context): Option[Object] =
    val q = scala.quoted.runtime.impl.QuotesImpl().asInstanceOf[scala.quoted.runtime.impl.QuotesImpl]
    val pm = q.reflect.Printer
    def r(x: Any): Option[Object] = Some(x.asInstanceOf[Object])
    name match
      case "TreeCode" => r(pm.TreeCode)
      case "TreeShortCode" => r(pm.TreeShortCode)
      case "TreeAnsiCode" => r(pm.TreeAnsiCode)
      case "TreeStructure" => r(pm.TreeStructure)
      case "TypeReprCode" => r(pm.TypeReprCode)
      case "TypeReprShortCode" => r(pm.TypeReprShortCode)
      case "TypeReprAnsiCode" => r(pm.TypeReprAnsiCode)
      case "TypeReprStructure" => r(pm.TypeReprStructure)
      case "ConstantCode" => r(pm.ConstantCode)
      case "ConstantStructure" => r(pm.ConstantStructure)
      case _ => None

  /** The `quotes.reflect.SymbolMethods` extensions with no dedicated case in
   *  `interpretQuotesApi`, forwarded to the real `QuotesImpl` implementation
   *  (our `Symbol` is the raw dotc one, which is exactly what `QuotesImpl`
   *  itself uses).
   */
  private def interpretSymbolMethodsExtra(name: String, args: List[Object])(using Context): Option[Object] =
    val q = scala.quoted.runtime.impl.QuotesImpl().asInstanceOf[scala.quoted.runtime.impl.QuotesImpl]
    val sm = q.reflect.SymbolMethods
    def r(x: Any): Option[Object] = Some(x.asInstanceOf[Object])
    args match
      case (s0: Symbol) :: rest =>
        val s = s0.asInstanceOf[q.reflect.Symbol]
        (name, rest) match
          case ("owner", Nil) => r(sm.owner(s))
          case ("maybeOwner", Nil) => r(sm.maybeOwner(s))
          case ("privateWithin", Nil) => r(sm.privateWithin(s))
          case ("protectedWithin", Nil) => r(sm.protectedWithin(s))
          case ("info", Nil) => r(sm.info(s))
          case ("docstring", Nil) => r(sm.docstring(s))
          case ("isDefinedInCurrentRun", Nil) => Some(Boolean.box(sm.isDefinedInCurrentRun(s)))
          case ("isLocalDummy", Nil) => Some(Boolean.box(sm.isLocalDummy(s)))
          case ("isRefinementClass", Nil) => Some(Boolean.box(sm.isRefinementClass(s)))
          case ("isAnonymousClass", Nil) => Some(Boolean.box(sm.isAnonymousClass(s)))
          case ("isAnonymousFunction", Nil) => Some(Boolean.box(sm.isAnonymousFunction(s)))
          case ("isAbstractType", Nil) => Some(Boolean.box(sm.isAbstractType(s)))
          case ("isSuperAccessor", Nil) => Some(Boolean.box(sm.isSuperAccessor(s)))
          case ("isPackageDef", Nil) => Some(Boolean.box(sm.isPackageDef(s)))
          case ("isValDef", Nil) => Some(Boolean.box(sm.isValDef(s)))
          case ("isBind", Nil) => Some(Boolean.box(sm.isBind(s)))
          case ("declaredField", (n: String) :: Nil) => r(sm.declaredField(s)(n))
          case ("declaredFields", Nil) => r(sm.declaredFields(s))
          case ("memberField", (n: String) :: Nil) => r(sm.memberField(s)(n))
          case ("fieldMember", (n: String) :: Nil) => r(sm.fieldMember(s)(n))
          case ("declaredMethods", Nil) => r(sm.declaredMethods(s))
          case ("memberMethod", (n: String) :: Nil) => r(sm.memberMethod(s)(n))
          case ("declaredType", (n: String) :: Nil) => r(sm.declaredType(s)(n))
          case ("declaredTypes", Nil) => r(sm.declaredTypes(s))
          case ("memberType", (n: String) :: Nil) => r(sm.memberType(s)(n))
          case ("typeMember", (n: String) :: Nil) => r(sm.typeMember(s)(n))
          case ("memberTypes", Nil) => r(sm.memberTypes(s))
          case ("typeMembers", Nil) => r(sm.typeMembers(s))
          case ("allOverriddenSymbols", Nil) => r(sm.allOverriddenSymbols(s))
          case ("overridingSymbol", (c: Symbol) :: Nil) => r(sm.overridingSymbol(s)(c.asInstanceOf[q.reflect.Symbol]))
          case _ => None
      case _ => None

  /** hearth's `platformSpecificServiceLoader.load`/`loadWhen`/
   *  `loadExcluding` (every chimney 2.x derivation goes through it to
   *  discover Hearth's own std extensions plus any user-supplied ones):
   *  the real JDK `ServiceLoader` instantiates providers reflectively,
   *  which an interpreted macro can't do. Emulated here instead: read the
   *  `META-INF/services/<service>` entries off the compile classpath and
   *  instantiate each provider class by interpreting its constructor,
   *  keeping the `Right(Loaded(services, failures))` shape the callers
   *  expect.
   */
  private def interpretHearthServiceLoader(fn: Symbol, args: List[Object])(using Env): Option[Object] =
    if fn.owner.name.toString.stripSuffix("$") != "platformSpecificServiceLoader" then None
    else (fn.name.toString, args) match
      case (name @ ("load" | "loadWhen" | "loadExcluding"), (service: Type) :: _ :: rest) =>
        val keep: Symbol => Boolean = name match
          case "loadWhen" =>
            val cond = rest.head.asInstanceOf[Object => Object]
            sym => asBoolean(cond(sym.typeRef))
          case "loadExcluding" =>
            val excluded = rest.flatMap(asObjectList).map(String.valueOf).toSet
            sym => !excluded.contains(flatClassName(sym))
          case _ => _ => true
        val providers = serviceProviderNames(flatClassName(service.typeSymbol))
          .flatMap(n => Option(getClassIfExists(n)).filter(_.exists))
          .filter(keep)
          .map { cls =>
            val newTree = tpd.New(cls.typeRef).select(cls.asClass.primaryConstructor).appliedToNone
            interpretTree(newTree)(using env)
          }
        val loadedCls = fn.owner.info.member(typeName("Loaded")).symbol.asClass
        val loaded = InterpretedInstance(loadedCls, emptyEnv)
        loaded.fields("services") = providers.toVector
        loaded.fields("failures") = Vector.empty[Object]
        Some(scala.util.Right(loaded))
      case _ => None

  /** The stdlib collection companion `v` is, or `NoSymbol`. */
  private def companionClass(v: Object)(using Context): Symbol = v match
    case ModuleValue(cls) if isStdlibCollectionCompanion(cls) => cls
    case inst: InterpretedInstance if inst.cls.is(ModuleClass) && isStdlibCollectionCompanion(inst.cls) => inst.cls
    case _ => NoSymbol

  private def interpretStdlibIntrinsic(receiver: Object, fn: Symbol, args: List[Object])(using Env): Option[Object] =
    if debugEnabled then
      Console.err.println(s"[interpretStdlibIntrinsic] receiver.getClass=${if receiver == null then "null" else receiver.getClass} fn.name=${fn.name} args=${args.map(a => if a == null then "null" else a.getClass)}")
    (receiver, fn.name.toString, args) match
      // `xs.to(VectorMap)` (ducktape) and the like, on a host collection: the companion's `from`.
      // The companion is a `ModuleValue`, or an `InterpretedInstance` once its body ran.
      case (it: IterableOnce[Object @unchecked], "to", factory :: Nil) if companionClass(factory).exists =>
        val cls = companionClass(factory)
        val fromSym = cls.info.member("from".toTermName).suchThat(_.is(Method)).symbol
        if fromSym.exists then interpretCollectionFactory0(cls, fromSym, List(it.iterator.toSeq)) else None
      // `x.getClass.getMethod(name, ...).invoke(target, args*)`: hearth's way
      // of calling `@experimental` `quotes.reflect` members (`freshName`,
      // `SymbolMethods#tree`, `CompilationInfo#XmacroSettings`, ...) without
      // marking its whole codebase experimental. The "method" is just its
      // name; `invoke` resolves it against the real Quotes API.
      case (_, "getMethod" | "getDeclaredMethod", (name: String) :: _) if fn.owner.name.toString == "Class" && fn.owner.is(JavaDefined) =>
        Some(ReflectedApiMethod(name))
      // `reflectiveSelectable`'s `selectDynamic` (sourcecode's `RelFile` reading
      // `CompilationInfo.XmacroSettings` through a structural type) tries a field
      // first and falls back to `applyDynamic`, i.e. `getMethod` above.
      // `tt.unapply(x)` on a compiler-synthesized `TypeTest` (a SAM closure here)
      case (f: Function1[Object, Object] @unchecked, "unapply", x :: Nil) if fn.owner == defn.TypeTestClass && isBareFunctionValue(f) =>
        Some(f(x))
      case (_, "getField" | "getDeclaredField", (name: String) :: Nil) if fn.owner.name.toString == "Class" && fn.owner.is(JavaDefined) =>
        throw new NoSuchFieldException(name)
      case (_: ReflectedApiMethod, "setAccessible", _ :: Nil) => Some(().asInstanceOf[Object])
      case (_: ReflectedApiMethod, "isAccessible" | "canAccess" | "trySetAccessible", _) => Some(java.lang.Boolean.TRUE)
      // `ctx.getClass.getProtectionDomain.getCodeSource.getLocation.toString`:
      // hearth's way of reading the Scala version off the jar a class was
      // loaded from. A self-hosted native compiler has no jars, so answer
      // with the jar name the real JVM compiler would report.
      case (c: Class[?], "getProtectionDomain", Nil) if fn.owner.name.toString == "Class" =>
        Some(ReflectedCodeLocation(codeJarName(c)))
      case (l: ReflectedCodeLocation, "getCodeSource" | "getLocation", Nil) => Some(l)
      // hearth's `MacroExtension[Macro: ClassTag]`: `isDefinedAt`/`apply` compare
      // and cast against `classTag[Macro].runtimeClass`, a real `Class` the
      // interpreter doesn't have (our `classOf[T]` is a dotc `Type`, and the
      // context is an interpreted instance). Same checks, done on symbols.
      case (ext: InterpretedInstance, "isDefinedAt", (ctx: Object) :: Nil) if fn.owner.name.toString == "MacroExtension" =>
        val applicable = (ext.cls.typeRef.baseType(fn.owner), ctx) match
          case (AppliedType(_, List(macroTpe)), c: InterpretedInstance) =>
            val cs = macroTpe.dealias.classSymbol
            !cs.isClass || c.cls.derivesFrom(cs)
          case _ => true
        Some(Boolean.box(applicable))
      case (ext: InterpretedInstance, "apply", (ctx: Object) :: Nil) if fn.owner.name.toString == "MacroExtension" =>
        val extend0 = fn.owner.info.member(termName("extend")).symbol
        val extend = extend0.overridingSymbol(ext.cls.asClass).orElse(extend0)
        resolveExternalDefTree(extend) match
          case ddef: DefDef if !ddef.rhs.isEmpty => Some(callUserDefDef(Some(ext), ddef, List(ctx), Nil))
          case _ => None
      case (c: scala.collection.Iterable[Object] @unchecked, "newSpecificBuilder", Nil) if fn.owner.name.toString == "IterableOps" =>
        Some(c match
          case m: scala.collection.immutable.ListMap[Object, Object] @unchecked => scala.collection.immutable.ListMap.newBuilder[Object, Object]
          case m: scala.collection.Map[Object, Object] @unchecked => m.mapFactory.newBuilder[Object, Object]
          case other => other.iterableFactory.newBuilder[Object])
      // `IterableOps#fromSpecific` (protected, so not callable from here
      // directly): rebuild `coll` in the receiver's own collection kind.
      case (c: scala.collection.Iterable[Object] @unchecked, "fromSpecific", coll :: Nil) if fn.owner.name.toString == "IterableOps" =>
        val source = forceIterable(coll)
        Some(c match
          case m: scala.collection.immutable.ListMap[Object, Object] @unchecked => scala.collection.immutable.ListMap.from(source.map(asObjectPair))
          case m: scala.collection.Map[Object, Object] @unchecked => m.mapFactory.from(source.map(asObjectPair))
          case other => other.iterableFactory.from(source))
      // `quotes.reflect.Implicits.getClass.getMethods.find(_.getName == "searchIgnoring")`
      // and friends (hearth probing for `@experimental` members): answer with the
      // known experimental members; `invoke` resolves them against the real API.
      case (_: Class[?], "getMethods", Nil) if fn.owner.name.toString == "Class" && fn.owner.is(JavaDefined) =>
        Some(Array[Object](ReflectedApiMethod("searchIgnoring", 2), ReflectedApiMethod("newClass", 5), ReflectedApiMethod("apply", 3)))
      case (m: ReflectedApiMethod, "getName", Nil) => Some(m.name)
      case (m: ReflectedApiMethod, "getParameterCount", Nil) => Some(Integer.valueOf(m.nParams))
      case (m: ReflectedApiMethod, "invoke", target :: rest) =>
        val invokeArgs = rest match
          case (a: Array[Object @unchecked]) :: Nil => a.toList
          case (s: scala.collection.Seq[Object @unchecked]) :: Nil => s.toList
          case other => other
        invokeReflectedApi(m.name, target, invokeArgs)
      case (d: FakeDuration, "toMillis", Nil) => Some(java.lang.Long.valueOf(d.nanos / 1000000L))
      case (d: FakeDuration, "toNanos", Nil) => Some(java.lang.Long.valueOf(d.nanos))
      case (d: FakeDuration, "getSeconds", Nil) => Some(java.lang.Long.valueOf(d.nanos / 1000000000L))
      case (i: FakeInstant, "toEpochMilli", Nil) => Some(java.lang.Long.valueOf(i.nanos / 1000000L))
      // `IterableOps#iterableFactory`/`mapFactory` on a real host collection:
      // abstract on the trait, answered by the concrete class's companion.
      case (r: scala.collection.Iterable[?], "iterableFactory", Nil) =>
        Some(ModuleValue(requiredModule(r.iterableFactory.getClass.getName.stripSuffix("$")).moduleClass))
      case (r: scala.collection.Map[?, ?], "mapFactory", Nil) =>
        Some(ModuleValue(requiredModule(r.mapFactory.getClass.getName.stripSuffix("$")).moduleClass))
      case (u: java.util.concurrent.TimeUnit, "toNanos", (d: java.lang.Long) :: Nil) => Some(java.lang.Long.valueOf(u.toNanos(d)))
      case (u: java.util.concurrent.TimeUnit, "toMillis", (d: java.lang.Long) :: Nil) => Some(java.lang.Long.valueOf(u.toMillis(d)))
      case (u: java.util.concurrent.TimeUnit, "toSeconds", (d: java.lang.Long) :: Nil) => Some(java.lang.Long.valueOf(u.toSeconds(d)))
      case (u: java.util.concurrent.TimeUnit, "convert", (d: java.lang.Long) :: (v: java.util.concurrent.TimeUnit) :: Nil) => Some(java.lang.Long.valueOf(u.convert(d, v)))
      case (a: java.util.concurrent.atomic.AtomicLong, "get", Nil) => Some(java.lang.Long.valueOf(a.get()))
      case (a: java.util.concurrent.atomic.AtomicLong, "set", (n: java.lang.Number) :: Nil) => a.set(n.longValue); Some(().asInstanceOf[Object])
      case (a: java.util.concurrent.atomic.AtomicLong, "incrementAndGet", Nil) => Some(java.lang.Long.valueOf(a.incrementAndGet()))
      case (a: java.util.concurrent.atomic.AtomicLong, "getAndIncrement", Nil) => Some(java.lang.Long.valueOf(a.getAndIncrement()))
      case (a: java.util.concurrent.atomic.AtomicLong, "addAndGet", (n: java.lang.Number) :: Nil) => Some(java.lang.Long.valueOf(a.addAndGet(n.longValue)))
      case (a: java.util.concurrent.atomic.AtomicInteger, "get", Nil) => Some(java.lang.Integer.valueOf(a.get()))
      case (a: java.util.concurrent.atomic.AtomicInteger, "set", (n: java.lang.Number) :: Nil) => a.set(n.intValue); Some(().asInstanceOf[Object])
      case (a: java.util.concurrent.atomic.AtomicInteger, "incrementAndGet", Nil) => Some(java.lang.Integer.valueOf(a.incrementAndGet()))
      case (a: java.util.concurrent.atomic.AtomicInteger, "getAndIncrement", Nil) => Some(java.lang.Integer.valueOf(a.getAndIncrement()))
      case (a: java.util.concurrent.atomic.AtomicInteger, "addAndGet", (n: java.lang.Number) :: Nil) => Some(java.lang.Integer.valueOf(a.addAndGet(n.intValue)))
      case (a: java.util.concurrent.atomic.AtomicBoolean, "get", Nil) => Some(java.lang.Boolean.valueOf(a.get()))
      case (a: java.util.concurrent.atomic.AtomicBoolean, "set", (v: java.lang.Boolean) :: Nil) => a.set(v); Some(().asInstanceOf[Object])
      case (a: java.util.concurrent.atomic.AtomicBoolean, "getAndSet", (v: java.lang.Boolean) :: Nil) => Some(java.lang.Boolean.valueOf(a.getAndSet(v)))
      case (a: java.util.concurrent.atomic.AtomicBoolean, "compareAndSet", (e: java.lang.Boolean) :: (v: java.lang.Boolean) :: Nil) => Some(java.lang.Boolean.valueOf(a.compareAndSet(e, v)))
      case (a: java.util.concurrent.atomic.AtomicReference[Object @unchecked], "get", Nil) => Some(a.get())
      case (a: java.util.concurrent.atomic.AtomicReference[Object @unchecked], "set", v :: Nil) => a.set(v); Some(().asInstanceOf[Object])
      // A lambda SAM-converted to `Ordering`/`Comparator` is a bare closure here.
      case (f: Function2[Object @unchecked, Object @unchecked, Object @unchecked] @unchecked, "compare", x :: y :: Nil) => Some(f(x, y))
      // `java.lang.Boolean#booleanValue` & co: unboxing of host boxed values
      // (e.g. from a `java.util.Map` or a reflective `invoke` result).
      case (v: java.lang.Boolean, "booleanValue", Nil) => Some(v)
      case (v: java.lang.Integer, "intValue", Nil) => Some(v)
      case (v: java.lang.Long, "longValue", Nil) => Some(v)
      case (v: java.lang.Double, "doubleValue", Nil) => Some(v)
      case (v: java.lang.Character, "charValue", Nil) => Some(v)
      // unary `+x` on a boxed numeric (`+1`, `+offset`): the identity.
      case (v @ (_: Integer | _: java.lang.Long | _: java.lang.Double | _: java.lang.Float | _: java.lang.Short | _: java.lang.Byte), "unary_+", Nil) => Some(v)
      // `Class#getName` on a `classOf`-style value (our representation of a
      // `Class` is the dotc `Type` itself, see `classOf` above).
      case (t: Type, "getName", Nil) if fn.owner.name.toString == "Class" && fn.owner.is(JavaDefined) =>
        Some(flatClassName(t.typeSymbol))
      // The class's own name, without its enclosing classes; empty for an anonymous one (neotype).
      case (t: Type, "getSimpleName", Nil) if fn.owner.name.toString == "Class" && fn.owner.is(JavaDefined) =>
        val sym = t.typeSymbol
        Some(if sym.isAnonymousClass then "" else sym.name.toString)
      // ... and on a host class, `e.getClass` of a host exception (comptime's error reporting).
      case (c: Class[?], "getSimpleName", Nil) if fn.owner.name.toString == "Class" && fn.owner.is(JavaDefined) =>
        Some(c.getSimpleName)
      // `classOf[A].isAssignableFrom(classOf[B])` on our `Type` stand-ins: `B <:< A`.
      case (t: Type, "isAssignableFrom", (o: Type) :: Nil) if fn.owner.name.toString == "Class" && fn.owner.is(JavaDefined) =>
        Some(Boolean.box(o <:< t))
      case (t: Type, "isAssignableFrom", (c: Class[?]) :: Nil) if fn.owner.name.toString == "Class" && fn.owner.is(JavaDefined) =>
        val sym = requiredClass(c.getName)
        Some(Boolean.box(!sym.exists || sym.typeRef <:< t))
      // `Charset#newEncoder`/`CharsetEncoder#encode`/`CharBuffer`/`ByteBuffer` (scodec's `ByteVector.encodeString`).
      case (cs: java.nio.charset.Charset, "newEncoder", Nil) => Some(cs.newEncoder())
      case (cs: java.nio.charset.Charset, "newDecoder", Nil) => Some(cs.newDecoder())
      case (cs: java.nio.charset.Charset, "name", Nil) => Some(cs.name())
      case (e: java.nio.charset.CharsetEncoder, "encode", (cb: java.nio.CharBuffer) :: Nil) => Some(e.encode(cb))
      case (e: java.nio.charset.CharsetDecoder, "decode", (bb: java.nio.ByteBuffer) :: Nil) => Some(e.decode(bb))
      case (bb: java.nio.ByteBuffer, "remaining", Nil) => Some(Int.box(bb.remaining()))
      case (bb: java.nio.ByteBuffer, "hasArray", Nil) => Some(Boolean.box(bb.hasArray))
      case (bb: java.nio.ByteBuffer, "array", Nil) => Some(bb.array())
      case (bb: java.nio.ByteBuffer, "arrayOffset", Nil) => Some(Int.box(bb.arrayOffset()))
      case (bb: java.nio.ByteBuffer, "position", Nil) => Some(Int.box(bb.position()))
      case (bb: java.nio.ByteBuffer, "limit", Nil) => Some(Int.box(bb.limit()))
      case (bb: java.nio.ByteBuffer, "get", (dst: Array[Byte]) :: Nil) => bb.get(dst); Some(bb)
      // The interpreter's `Array[Byte]` is a plain `Array[Object]` of boxed bytes.
      case (bb: java.nio.ByteBuffer, "get", (dst: Array[Object]) :: Nil) =>
        val tmp = new Array[Byte](dst.length)
        bb.get(tmp)
        tmp.indices.foreach(i => dst(i) = java.lang.Byte.valueOf(tmp(i)))
        Some(bb)
      case (bb: java.nio.ByteBuffer, "get", Nil) => Some(java.lang.Byte.valueOf(bb.get()))
      case (bb: java.nio.ByteBuffer, "get", (i: Integer) :: Nil) => Some(java.lang.Byte.valueOf(bb.get(i)))
      case (bb: java.nio.ByteBuffer, "get", (dst: Array[Byte]) :: (off: Integer) :: (len: Integer) :: Nil) => bb.get(dst, off, len); Some(bb)
      case (bb: java.nio.ByteBuffer, "duplicate", Nil) => Some(bb.duplicate())
      case (cb: java.nio.CharBuffer, "toString", Nil) => Some(cb.toString)
      // `SetOps#incl`/`excl` (abstract, reached via a host `Set`'s uncurated `+`/`-`).
      case (st: scala.collection.immutable.Set[Object] @unchecked, "incl", (x: Object) :: Nil) => Some(st + x)
      case (st: scala.collection.immutable.Set[Object] @unchecked, "excl", (x: Object) :: Nil) => Some(st - x)
      // `RichInt`/`RichChar`/`RichLong`/etc (e.g. `65.toChar.to(90.toChar)`,
      // from `Rfc3986`'s hand-rolled char-range parsers, reached via
      // http4s's `uri"..."` literal macro): all `extends AnyVal with
      // IntegralProxy[T]`, ultimately `scala.Proxy.Typed[T] { def self: T }`.
      // A real value class is erased away entirely at runtime -- there's no
      // wrapper object left to virtually dispatch `self` against, so by the
      // time `charWrapper(...)` (the implicit conversion) has been
      // interpreted, `receiver` here is already the raw unboxed `T` value
      // itself. `self` simply IS that value (it's the value class's own
      // single constructor parameter) -- identity is correct for every such
      // proxy, not just the one call site that surfaced this.
      case (v, "self", Nil) if fn.owner.name.toString == "Typed" && fn.owner.maybeOwner.name.toString.stripSuffix("$") == "Proxy" =>
        Some(v)
      case (r: java.lang.ref.WeakReference[Object @unchecked], "get", Nil) => Some(r.get())
      // `java.util.BitSet`: real JDK-native methods, no retained Scala
      // source ever (see the matching `newStdlibCollection` case for why the
      // instance itself is a real host object) -- used by cats-parse's own
      // `BitSetUtilCompat` (reached through http4s's `uri"..."` literal
      // macro).
      case (b: java.util.BitSet, "set", (i: Integer) :: Nil) => b.set(i); Some(().asInstanceOf[Object])
      case (b: java.util.BitSet, "get", (i: Integer) :: Nil) => Some(Boolean.box(b.get(i)))
      case (b: java.util.BitSet, "flip", (from: Integer) :: (to: Integer) :: Nil) => b.flip(from, to); Some(().asInstanceOf[Object])
      case (b: java.util.BitSet, "cardinality", Nil) => Some(Int.box(b.cardinality()))
      case (b: java.util.BitSet, "nextSetBit", (from: Integer) :: Nil) => Some(Int.box(b.nextSetBit(from)))
      // `java.util.WeakHashMap`/`java.util.HashMap`: real JDK-native methods
      // (see the matching `newStdlibCollection` case) -- hearth's
      // `loader.scala` per-classloader caches, reached through chimney 2.x.
      case (m: java.util.Map[Object @unchecked, Object @unchecked], "get", k :: Nil) if fn.owner.is(JavaDefined) => Some(m.get(k))
      case (m: java.util.Map[Object @unchecked, Object @unchecked], "put", k :: v :: Nil) if fn.owner.is(JavaDefined) => Some(m.put(k, v))
      case (m: java.util.Map[Object @unchecked, Object @unchecked], "containsKey", k :: Nil) if fn.owner.is(JavaDefined) => Some(Boolean.box(m.containsKey(k)))
      case (m: java.util.Map[Object @unchecked, Object @unchecked], "remove", k :: Nil) if fn.owner.is(JavaDefined) => Some(m.remove(k))
      case (m: java.util.Map[Object @unchecked, Object @unchecked], "getOrDefault", k :: d :: Nil) if fn.owner.is(JavaDefined) => Some(m.getOrDefault(k, d))
      case (m: java.util.Map[Object @unchecked, Object @unchecked], "putIfAbsent", k :: v :: Nil) if fn.owner.is(JavaDefined) => Some(m.putIfAbsent(k, v))
      case (m: java.util.Map[Object @unchecked, Object @unchecked], "computeIfAbsent", k :: (f: Function1[Object, Object] @unchecked) :: Nil) if fn.owner.is(JavaDefined) =>
        Some(m.computeIfAbsent(k, kk => f(kk)))
      case (m: java.util.Map[Object @unchecked, Object @unchecked], "clear", Nil) if fn.owner.is(JavaDefined) => m.clear(); Some(().asInstanceOf[Object])
      case (m: java.util.Map[Object @unchecked, Object @unchecked], "size", Nil) if fn.owner.is(JavaDefined) => Some(Int.box(m.size()))
      case (m: java.util.Map[Object @unchecked, Object @unchecked], "isEmpty", Nil) if fn.owner.is(JavaDefined) => Some(Boolean.box(m.isEmpty()))
      // `java.util.regex.Pattern`/`Matcher`: real JDK classes, no retained
      // Scala source ever -- needed by `scala.util.matching.Regex`'s own
      // `replaceAllIn`/`findFirstIn`/etc (interpreted, since `Regex` itself
      // is real, retained Scala source), used by e.g. a derivation macro's
      // own compile-time string post-processing (utest's
      // `StringUtilHelpers.stripScalaCorePrefixes`, `scli test`, see
      // docs/findings.md). `java.lang.StringBuilder` (not `StringBuffer`)
      // since that's the overload `Regex.Replacement` builds against --
      // see the matching `newStdlibCollection` case.
      case (p: java.util.regex.Pattern, "matcher", List(s: CharSequence @unchecked)) => Some(p.matcher(s))
      case (m: java.util.regex.Matcher, "find", Nil) => Some(Boolean.box(m.find()))
      case (m: java.util.regex.Matcher, "find", List(i: Integer)) => Some(Boolean.box(m.find(i)))
      case (m: java.util.regex.Matcher, "matches", Nil) => Some(Boolean.box(m.matches()))
      case (m: java.util.regex.Matcher, "lookingAt", Nil) => Some(Boolean.box(m.lookingAt()))
      case (m: java.util.regex.Matcher, "hitEnd", Nil) => Some(Boolean.box(dotty.tools.dotc.util.HostCompat.hitEnd(m)))
      case (m: java.util.regex.Matcher, "reset", Nil) => Some(m.reset())
      case (m: java.util.regex.Matcher, "reset", List(s: CharSequence @unchecked)) => Some(m.reset(s))
      case (m: java.util.regex.Matcher, "replaceAll", List(r: String)) => Some(m.replaceAll(r))
      case (m: java.util.regex.Matcher, "replaceFirst", List(r: String)) => Some(m.replaceFirst(r))
      // `replaceAll(MatchResult => String)` (ducktape's `Renamer` for nested field names): the
      // interpreted replacer gets the matcher itself, as `MatchResult`.
      case (m: java.util.regex.Matcher, "replaceAll", List(f: Function1[Object, Object] @unchecked)) =>
        m.reset()
        val sb = new java.lang.StringBuilder
        while m.find() do m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(String.valueOf(f(m))))
        m.appendTail(sb)
        Some(sb.toString)
      case (p: java.util.regex.Pattern, "pattern" | "toString", Nil) => Some(p.pattern())
      case (p: java.util.regex.Pattern, "flags", Nil) => Some(Int.box(p.flags()))
      case (p: java.util.regex.Pattern, "split", List(s: CharSequence @unchecked)) => Some(p.split(s))
      case (m: java.util.regex.Matcher, "group", Nil) => Some(m.group())
      case (m: java.util.regex.Matcher, "group", List(i: Integer)) => Some(m.group(i))
      case (m: java.util.regex.Matcher, "group", List(s: String)) => Some(m.group(s))
      case (m: java.util.regex.Matcher, "start", Nil) => Some(Int.box(m.start()))
      case (m: java.util.regex.Matcher, "start", List(i: Integer)) => Some(Int.box(m.start(i)))
      case (m: java.util.regex.Matcher, "end", Nil) => Some(Int.box(m.end()))
      case (m: java.util.regex.Matcher, "end", List(i: Integer)) => Some(Int.box(m.end(i)))
      case (m: java.util.regex.Matcher, "groupCount", Nil) => Some(Int.box(m.groupCount()))
      case (m: java.util.regex.Matcher, "appendReplacement", List(sb: java.lang.StringBuilder @unchecked, r: String)) => Some(m.appendReplacement(sb, r))
      case (m: java.util.regex.Matcher, "appendTail", List(sb: java.lang.StringBuilder @unchecked)) => Some(m.appendTail(sb))
      case (sb: java.lang.StringBuilder, "toString", Nil) => Some(sb.toString)
      case (mc: java.math.MathContext, "getPrecision", Nil) => Some(Int.box(mc.getPrecision))
      case (mc: java.math.MathContext, "getRoundingMode", Nil) => Some(mc.getRoundingMode)
      // The rest of the commonly used `java.lang.StringBuilder` surface
      // (name-mapper style char-by-char string building at expansion time).
      case (sb: java.lang.StringBuilder, "append", (v: Character) :: Nil) => Some(sb.append(v.charValue))
      case (sb: java.lang.StringBuilder, "append", (v: String) :: Nil) => Some(sb.append(v))
      case (sb: java.lang.StringBuilder, "append", (v: Integer) :: Nil) => Some(sb.append(v.intValue))
      case (sb: java.lang.StringBuilder, "append", (v: java.lang.Long) :: Nil) => Some(sb.append(v.longValue))
      case (sb: java.lang.StringBuilder, "append", (v: java.lang.Boolean) :: Nil) => Some(sb.append(v.booleanValue))
      case (sb: java.lang.StringBuilder, "append", (v: java.lang.Double) :: Nil) => Some(sb.append(v.doubleValue))
      case (sb: java.lang.StringBuilder, "append", (v: Object) :: Nil) => Some(sb.append(String.valueOf(v)))
      case (sb: java.lang.StringBuilder, "length", Nil) => Some(Int.box(sb.length))
      case (sb: java.lang.StringBuilder, "isEmpty", Nil) => Some(Boolean.box(sb.isEmpty))
      case (sb: java.lang.StringBuilder, "charAt", (i: Integer) :: Nil) => Some(Character.valueOf(sb.charAt(i)))
      case (sb: java.lang.StringBuilder, "setLength", (n: Integer) :: Nil) => sb.setLength(n); Some(().asInstanceOf[Object])
      case (sb: java.lang.StringBuilder, "setCharAt", (i: Integer) :: (c: Character) :: Nil) => sb.setCharAt(i, c.charValue); Some(().asInstanceOf[Object])
      case (sb: java.lang.StringBuilder, "deleteCharAt", (i: Integer) :: Nil) => Some(sb.deleteCharAt(i))
      case (sb: java.lang.StringBuilder, "insert", (i: Integer) :: (c: Character) :: Nil) => Some(sb.insert(i.intValue, c.charValue))
      case (sb: java.lang.StringBuilder, "insert", (i: Integer) :: (v: String) :: Nil) => Some(sb.insert(i.intValue, v))
      case (sb: java.lang.StringBuilder, "reverse", Nil) => Some(sb.reverse)
      case (sb: java.lang.StringBuilder, "indexOf", (v: String) :: Nil) => Some(Int.box(sb.indexOf(v)))
      case (sb: java.lang.StringBuilder, "substring", (a: Integer) :: Nil) => Some(sb.substring(a))
      case (sb: java.lang.StringBuilder, "substring", (a: Integer) :: (b: Integer) :: Nil) => Some(sb.substring(a, b))
      // `java.io.PrintStream` (`System.out`/`System.err`, see
      // `javaStaticFieldConstant`'s own `"System"` case): real JDK-native
      // methods, no retained Scala source ever. Curated by the overloads a
      // macro debug-printing at compile time (`System.err.println(s"...")`,
      // a completely ordinary thing to reach for) actually needs -- not
      // exhaustive.
      case (p: java.io.PrintStream, "println", Nil) => p.println(); Some(().asInstanceOf[Object])
      case (p: java.io.PrintStream, "println", List(s: String)) => p.println(s); Some(().asInstanceOf[Object])
      case (p: java.io.PrintStream, "println", List(v)) => p.println(v); Some(().asInstanceOf[Object])
      case (p: java.io.PrintStream, "print", List(s: String)) => p.print(s); Some(().asInstanceOf[Object])
      case (p: java.io.PrintStream, "print", List(v)) => p.print(v); Some(().asInstanceOf[Object])
      case (p: java.io.PrintStream, "flush", Nil) => p.flush(); Some(().asInstanceOf[Object])
      // `scala.runtime.Statics.pfMarker`: a real `Statics` field access
      // (`Statics` is a Java class, so it never matches the `Ident`/`Call`
      // dispatch's own `fn.symbol.is(Module)`-based static-access
      // shortcuts -- falls all the way through to here, an ordinary
      // instance-call-shaped dispatch on the qualifier's evaluated value,
      // not `interpretStaticFieldAccess`). `PartialFunction#applyOrElse`'s
      // real `applyOrElse(x, default)` compiles to compares its result
      // against this sentinel, to tell "fell through to `default`" apart
      // from "matched and genuinely produced this same value".
      case (_, "pfMarker", Nil) if fn.owner.name.toString.stripSuffix("$") == "Statics" => Some(scala.runtime.Statics.pfMarker)
      // `scala.Product`'s methods on an `InterpretedInstance` (a case
      // class/enum-case value built via `interpretNewFromTree`): not
      // retained as interpretable source (the compiler synthesizes them
      // directly at the backend, past what `-Yretain-trees` captures) --
      // `caseFields` gives the real declared field order `productElement`'s
      // positional contract needs (unlike `inst.fields`, an unordered map).
      // A real host `Product` (e.g. a `Tuple2`/`Tuple3`/etc, or any other
      // genuine Scala tuple/case-class value already flowing through as a
      // real object, not an `InterpretedInstance`): its own real methods
      // work directly, no interpretation needed.
      case (p: Product, "productArity", Nil) => Some(Int.box(p.productArity))
      case (p: Product, "productElement", (n: Integer) :: Nil) => Some(p.productElement(n).asInstanceOf[Object])
      case (p: Product, "productPrefix", Nil) => Some(p.productPrefix)
      case (inst: InterpretedInstance, "productArity", Nil) if inst.cls.isClass =>
        Some(Int.box(inst.cls.asClass.classDenot.paramAccessors.count(_.is(CaseAccessor))))
      case (inst: InterpretedInstance, "productElement", (n: Integer) :: Nil) if inst.cls.isClass =>
        val caseFields = inst.cls.asClass.classDenot.paramAccessors.filter(_.is(CaseAccessor))
        Some(inst.fields(caseFields(n).name.toString))
      case (inst: InterpretedInstance, "productPrefix", Nil) => Some(inst.cls.name.toString)
      // `StringBuilder` (built via `newStdlibCollection`'s real host
      // object): `append` is the one method actually specific to it (not
      // shared with the generic `Seq`-based intrinsics below, even though
      // it structurally also `IS-A Seq[Char]`).
      case (b: mutable.StringBuilder, "append", (v: Object) :: Nil) => Some(b.append(v))
      case (b: mutable.StringBuilder, "toString" | "result", Nil) => Some(b.toString)
      // its `val underlying`: a field of a host object, which no reflection can read here
      // (`IterableOnceOps#addString` appends to it directly).
      case (b: mutable.StringBuilder, "underlying", Nil) => Some(b.underlying)
      // A host collection's `copyToArray` body reads its private storage (`ArrayBuffer#array`),
      // which no reflection can reach here: call the host method (reached through `sorted`).
      case (it: IterableOnce[?], "copyToArray", a :: rest) if a != null && a.getClass.isArray =>
        val xs = a.asInstanceOf[Array[Any]]
        rest match
          case Nil => Some(Int.box(it.iterator.copyToArray(xs)))
          case (start: Integer) :: Nil => Some(Int.box(it.iterator.copyToArray(xs, start)))
          case (start: Integer) :: (len: Integer) :: Nil => Some(Int.box(it.iterator.copyToArray(xs, start, len)))
          case _ => None
      // An interpreted subclass of a JDK exception: `Throwable`'s own methods have no body to run.
      case (inst: InterpretedInstance, name, _) if inst.cls.derivesFrom(defn.ThrowableClass) && throwableCall(inst, name, args).isDefined =>
        throwableCall(inst, name, args)
      // `f"..."`: `StringContext.f`'s library body is `???` (dotc's `StringInterpolatorOpt`, a later
      // phase than the trees interpreted here, implements it). A part not starting with a format
      // spec formats the argument before it with `%s`, as the real interpolator does.
      case (sc: scala.StringContext, "f", (args: Seq[?]) :: Nil) =>
        val fmt = sc.parts.iterator.zipWithIndex.map((p, i) => if i == 0 || p.startsWith("%") then p else "%s" + p).mkString
        Some(String.format(fmt, args.map(_.asInstanceOf[Object])*))
      // `classOf[T]` for a macro-expansion-time type `T`: represented as the
      // real dotc `Type` (a `TypeRef` etc, from the literal's `Constant`),
      // not a loadable JVM `Class[_]` -- `T` may not even exist as a real
      // class yet (it's being code-generated). `Class#isPrimitive` answers
      // from the type's own symbol instead of any real reflection.
      case (t: dotty.tools.dotc.core.Types.Type @unchecked, "isPrimitive", Nil) =>
        Some(Boolean.box(t.typeSymbol.isPrimitiveValueClass))
      // `getClass.getClassLoader`/`classOf[T].getClassLoader`: the macro
      // class loader, whose resources are those of the compile classpath
      // (Dumbo's `getResources("db/migration")`), see `HostResourceCalls`.
      // `Class.forName` ignores the loader it is handed
      // (`scala.runtime.ClassValueCompat`'s JDK-feature probe).
      case (_, "getClassLoader", Nil) if fn.owner.name.toString == "Class" && fn.owner.is(JavaDefined) =>
        Some(classpathLoader)
      case (l: HostResourceCalls.ClasspathLoader, name, _) => HostResourceCalls.loaderCall(l, name, args)
      // `Class#getResource(AsStream)`, relative to the class's package. A
      // `classOf[T]` is a dotc `Type`; any other `Class` here is a host one
      // (`getClass` of an interpreted object), whose package is not the
      // macro's, so its relative names resolve from the root.
      case (t: dotty.tools.dotc.core.Types.Type @unchecked, "getResource" | "getResourceAsStream", _) if fn.owner.name.toString == "Class" && fn.owner.is(JavaDefined) =>
        val pkg = t.typeSymbol.enclosingPackageClass
        HostResourceCalls.classResourceCall(classpathLoader, if pkg.isEffectiveRoot then "" else pkg.fullName.toString, fn.name.toString, args)
      case (_: Class[?], "getResource" | "getResourceAsStream", _) if fn.owner.name.toString == "Class" && fn.owner.is(JavaDefined) =>
        HostResourceCalls.classResourceCall(classpathLoader, "", fn.name.toString, args)
      // `x.getClass()` on a REAL host object (e.g. a real `Array[Object]`
      // built by an interpreted `ArrayBuilder`, seen via `Array.copy`'s own
      // real body, reached through http4s's `uri"..."` literal macro) --
      // unlike `classOf[T]` above, this object genuinely already exists as
      // a real JVM value in this process, so its real runtime `Class` is
      // both meaningful and safe to hand back directly, no reflection into
      // anything not already loaded. Guarded to real objects only --
      // `InterpretedInstance`/`ModuleValue`/etc reaching this dispatcher at
      // all means every other case already missed, so nothing here should
      // intercept those.
      case (r, "getClass", Nil)
          if !r.isInstanceOf[InterpretedInstance] && !r.isInstanceOf[ModuleValue] && !r.isInstanceOf[dotty.tools.dotc.core.Types.Type] =>
        Some(r.getClass)
      // `this.getClass` on an interpreted instance: its class, in the same
      // (erased `Type`) representation `classOf[T]` uses.
      // `ClassTag.apply(cls)`'s interpreted `GenericClassTag`: the class it
      // was built from is its sole constructor field.
      case (inst: InterpretedInstance, "runtimeClass", Nil) if inst.fields.contains("runtimeClass") || inst.fields.contains("runtimeClass1") =>
        inst.fields.get("runtimeClass").orElse(inst.fields.get("runtimeClass1"))
      case (inst: InterpretedInstance, "getClass", Nil) if inst.cls.isClass => Some(inst.cls.typeRef)
      case (c: Class[?], "isArray", Nil) => Some(Boolean.box(c.isArray))
      case (c: Class[?], "isPrimitive", Nil) => Some(Boolean.box(c.isPrimitive))
      case (c: Class[?], "getComponentType", Nil) => Some(c.getComponentType)
      case (s: scala.collection.Seq[Object] @unchecked, "sum", _) => Some(s.reduceOption(numericPlus).getOrElse(0.asInstanceOf[Object])) // ignores the `Numeric[T]` evidence arg
      case (s: scala.collection.Seq[Object] @unchecked, "map", (f: Function1[Object, Object] @unchecked) :: Nil) => Some(s.map(f))
      // Tree-interpreting the real `Range#takeWhile` (`argTakeWhile`) never
      // terminated when hearth's `Type.prettyPrint` ran `(0 to n).takeWhile(...)`
      // under chimney 2 -- delegate to the real host method instead.
      case (s: scala.collection.Seq[Object] @unchecked, "takeWhile", (f: Function1[Object, Object] @unchecked) :: Nil) =>
        Some(s.takeWhile(x => f(x).asInstanceOf[java.lang.Boolean].booleanValue))
      // `xs.collect { case ... }`: the real `IterableOps#collect` builds a lazy,
      // interpreted `Iterator` whose result came back empty here; do it on the
      // host. An interpreted partial-function literal is a plain closure that
      // throws `MatchError` for an unmatched element (see `isDefinedAt`).
      // `xs.groupBy(f)`: the real body fills an interpreted CHAMP `HashMap`
      // (`rootNode`/`copyAndInsertValue`...), and the result misbehaved downstream.
      case (s: scala.collection.Seq[Object] @unchecked, "groupBy", (f: Function1[Object, Object] @unchecked) :: Nil) =>
        Some(s.groupBy(f))
      case (s: scala.collection.Seq[Object] @unchecked, "collect", (f: Function1[Object, Object] @unchecked) :: Nil) =>
        Some(s.iterator.flatMap(x => applyIfMatched(f, x) match { case NoMatch => None; case r => Some(r) }).toSeq match
          case r if s.isInstanceOf[List[?]] => r.toList
          case r if s.isInstanceOf[Vector[?]] => r.toVector
          case r => r)
      case (s: scala.collection.Seq[Object] @unchecked, "mkString", Nil) => Some(s.mkString)
      case (s: scala.collection.Seq[Object] @unchecked, "mkString", (sep: String) :: Nil) => Some(s.mkString(sep))
      case (s: scala.collection.Seq[Object] @unchecked, "head", Nil) => Some(s.head)
      case (s: scala.collection.Seq[Object] @unchecked, "headOption", Nil) => Some(s.headOption)
      case (s: scala.collection.Seq[Object] @unchecked, "last", Nil) => Some(s.last)
      case (s: scala.collection.Seq[Object] @unchecked, "tail", Nil) => Some(s.tail)
      case (s: scala.collection.Seq[Object] @unchecked, "isEmpty", Nil) => Some(Boolean.box(s.isEmpty))
      case (s: scala.collection.Seq[Object] @unchecked, "nonEmpty", Nil) => Some(Boolean.box(s.nonEmpty))
      // A `::` cons cell built as an `InterpretedInstance` (via
      // `interpretNewFromTree`, since `::` isn't in `newStdlibCollection`'s
      // real-host-object shortcut list): always non-empty by construction,
      // so short-circuit directly instead of falling through to
      // `List`/`SeqOps`'s real `isEmpty` default -- which bottoms out in
      // `lengthCompare`/`sizeCompare` mutually calling each other's
      // compiler-generated super-accessors, an internal trait-linearization
      // dance our `superAccessorTarget` doesn't always terminate on.
      case (inst: InterpretedInstance, "isEmpty", Nil) if inst.cls.name.toString == "::" => Some(Boolean.box(false))
      case (inst: InterpretedInstance, "nonEmpty", Nil) if inst.cls.name.toString == "::" => Some(Boolean.box(true))
      case (s: scala.collection.Seq[Object] @unchecked, "size" | "length", Nil) => Some(Int.box(s.size))
      case (s: scala.collection.Seq[Object] @unchecked, "reverse", Nil) => Some(s.reverse)
      case (s: scala.collection.Seq[Object] @unchecked, "grouped", (n: Integer) :: Nil) => Some(s.grouped(n))
      case (s: scala.collection.Seq[Object] @unchecked, "sliding", (n: Integer) :: Nil) => Some(s.sliding(n))
      case (s: scala.collection.Seq[Object] @unchecked, "take", (n: Integer) :: Nil) => Some(s.take(n))
      case (s: scala.collection.Seq[Object] @unchecked, "drop", (n: Integer) :: Nil) => Some(s.drop(n))
      case (s: scala.collection.Seq[Object] @unchecked, "splitAt", (n: Integer) :: Nil) => Some(s.splitAt(n))
      case (s: scala.collection.Seq[Object] @unchecked, "distinct", Nil) => Some(s.distinct)
      case (s: scala.collection.Seq[Object] @unchecked, "filter", (f: Function1[Object, Object] @unchecked) :: Nil) =>
        Some(s.filter(f(_).asInstanceOf[Boolean]))
      case (s: scala.collection.Seq[Object] @unchecked, "exists", (f: Function1[Object, Object] @unchecked) :: Nil) =>
        Some(Boolean.box(s.exists(f(_).asInstanceOf[Boolean])))
      case (s: scala.collection.Seq[Object] @unchecked, "forall", (f: Function1[Object, Object] @unchecked) :: Nil) =>
        Some(Boolean.box(s.forall(f(_).asInstanceOf[Boolean])))
      case (s: scala.collection.Seq[Object] @unchecked, "contains", (v: Object) :: Nil) => Some(Boolean.box(s.contains(v)))
      // Immutable `Set` (e.g. a `Set("a", "b")` literal built via the
      // `Set.apply` collection factory above) -- `Seq`'s own `contains`
      // case above doesn't cover it (Set isn't a Seq).
      case (s: collection.Set[Object] @unchecked, "contains", (v: Object) :: Nil) => Some(Boolean.box(s.contains(v)))
      // Real immutable `scala.collection.Map` (e.g. `xs.groupBy(...)`'s own
      // result) -- like `List`/`Set` above, its concrete implementations'
      // real bodies for even these basics aren't reachable via
      // `resolveExternalDefTree` (backed by genuinely-optimized,
      // per-implementation native code, not a simple generic retained
      // Scala body), so they need the same kind of hardcoded shortcut.
      // `immutable.Map` specifically -- `mutable.Map` already has its own
      // block of these same operations further below.
      // `IterableOps#coll`: `protected def coll: this.type = this` -- a
      // trivial identity accessor (real `IterableOps`'s own internal name
      // for "the collection itself, viewed generically"), used by generic
      // default method bodies (e.g. `Map#collect`'s real implementation)
      // that don't have a concrete receiver type to work with directly.
      case (r, "coll", Nil) if fn.owner.name.toString == "IterableOps" => Some(r)
      case (m: collection.immutable.Map[Object, Object] @unchecked, "get", (k: Object) :: Nil) => Some(m.get(k))
      case (m: collection.immutable.Map[Object, Object] @unchecked, "apply", (k: Object) :: Nil) => Some(m(k))
      case (m: collection.immutable.Map[Object, Object] @unchecked, "contains", (k: Object) :: Nil) => Some(Boolean.box(m.contains(k)))
      // `default` is a real by-name parameter on `Map#getOrElse` -- arrives
      // here as our own `ByNameArg` (see `evalNonErased`), not a
      // `Function0`; force it only in the (rare) miss case, same laziness
      // real `getOrElse` has.
      case (m: collection.immutable.Map[Object, Object] @unchecked, "getOrElse", (k: Object) :: (default: ByNameArg) :: Nil) =>
        m.get(k) match
          case Some(v) => Some(v)
          case None => Some(default.force())
      case (m: collection.immutable.Map[Object, Object] @unchecked, "keys" | "keySet", Nil) => Some(m.keySet)
      case (m: collection.immutable.Map[Object, Object] @unchecked, "values", Nil) => Some(m.values.toList)
      case (m: collection.immutable.Map[Object, Object] @unchecked, "size", Nil) => Some(Int.box(m.size))
      case (m: collection.immutable.Map[Object, Object] @unchecked, "isEmpty", Nil) => Some(Boolean.box(m.isEmpty))
      case (m: collection.immutable.Map[Object, Object] @unchecked, "nonEmpty", Nil) => Some(Boolean.box(m.nonEmpty))
      case (m: collection.immutable.Map[Object, Object] @unchecked, "iterator", Nil) => Some(m.iterator)
      case (m: collection.immutable.Map[Object, Object] @unchecked, "toList", Nil) => Some(m.toList)
      case (m: collection.immutable.Map[Object, Object] @unchecked, "updated" | "+", (k: Object) :: (v: Object) :: Nil) => Some(m.updated(k, v))
      case (m: collection.immutable.Map[Object, Object] @unchecked, "filter", (f: Function1[Object, Object] @unchecked) :: Nil) =>
        Some(m.filter(f(_).asInstanceOf[Boolean]))
      // The overload mapping to pairs gives a map of the same kind (a `VectorMap` stays one), as
      // the real `MapOps#map`; the other one an iterable.
      case (m: collection.immutable.Map[Object, Object] @unchecked, "map", (f: Function1[Object, Object] @unchecked) :: Nil) =>
        val mapped = m.iterator.map(f).toList
        val toPairs = fn.info match
          case pt: PolyType => pt.paramNames.size == 2 // `MapOps#map[K2, V2]`, not `IterableOps#map[B]`
          case _ => false
        if toPairs then
          Some(m.mapFactory.from(mapped.map(asObjectPair)))
        else Some(mapped)
      case (m: collection.immutable.Map[Object, Object] @unchecked, "andThen", (g: Object) :: Nil) =>
        Some(m.andThen((v: Object) => applyFn1(g, v)))
      case (m: collection.immutable.Map[Object, Object] @unchecked, "mapValues", (f: Function1[Object, Object] @unchecked) :: Nil) =>
        Some(m.view.mapValues(f).toMap)
      case (m: collection.immutable.Map[Object, Object] @unchecked, "foreach", (f: Function1[Object, Object] @unchecked) :: Nil) =>
        m.iterator.foreach(f); Some(().asInstanceOf[Object])
      case (s: scala.collection.Seq[Object] @unchecked, "apply", (i: Integer) :: Nil) => Some(s(i))
      case (s: scala.collection.Seq[Object] @unchecked, "zip", (o: scala.collection.Seq[Object] @unchecked) :: Nil) => Some(s.zip(o))
      // NOT `zipAll`/`collect` (deliberately not special-cased): with
      // dist/lib/scalalib-retained.jar on the classpath, `IterableOps`'s
      // own real bodies for these run directly via `resolveExternalDefTree`
      // (`collect`'s own body dispatches to the existing
      // `"isDefinedAt"/"apply"/"lift"` cases below for its partial-function
      // argument). Interpreting the real generic implementation instead of
      // a hand-written shortcut also fixed a real bug: our shortcut's
      // differently-shaped output tree was missing a source position
      // `Splicer`'s downstream processing needed.
      case (s: scala.collection.Seq[Object] @unchecked, "zipWithIndex", Nil) => Some(s.zipWithIndex.map((v, i) => (v, Int.box(i))))
      // `IterableOps#iterableFactory`/`SeqOps#iterableFactory`: genuinely
      // abstract (each concrete collection overrides it to return its own
      // companion), so a real host receiver (as opposed to one of our own
      // `InterpretedInstance`s, which the virtual-dispatch fallback already
      // handles) needs its concrete family identified some other way.
      // `isInstanceOf` against a fixed, small set of real stdlib collection
      // types is a compile-time type test against classes this file already
      // statically depends on (same as `interpretCollectionFactory` above)
      // -- not reflection (no `getClass`, no loading a class unknown at
      // build time from a runtime-computed name).
      case (receiver, "iterableFactory", Nil) =>
        val moduleClass = receiver match
          case _: List[Object @unchecked] => defn.ListModule.moduleClass
          case _: Vector[Object @unchecked] => requiredModule("scala.collection.immutable.Vector").moduleClass
          case _: mutable.ArrayBuffer[Object @unchecked] => requiredModule("scala.collection.mutable.ArrayBuffer").moduleClass
          case _: mutable.HashSet[Object @unchecked] => requiredModule("scala.collection.mutable.HashSet").moduleClass
          case _: scala.collection.immutable.Set[Object @unchecked] => requiredModule("scala.collection.immutable.Set").moduleClass
          case _: scala.collection.immutable.Seq[Object @unchecked] => defn.SeqClass.companionModule.moduleClass
          case _ => NoSymbol
        if moduleClass.exists then Some(ModuleValue(moduleClass)) else None
      case (s: scala.collection.Seq[Object] @unchecked, "toList", Nil) => Some(s.toList)
      // `xs.toArray[B](using ClassTag[B])` on a collection (host or an
      // interpreted one such as `LinkedHashMap`): every element is a boxed
      // `Object` here, so a plain `Array[Object]` is the faithful result,
      // whatever the `ClassTag` is (it is only ever consulted for the
      // element type, which the interpreter doesn't distinguish).
      case (r, "toArray", List(_)) if r != null && !r.getClass.isArray && (r.isInstanceOf[IterableOnce[?]] || r.isInstanceOf[InterpretedInstance]) =>
        r match
          case it: IterableOnce[Object @unchecked] => Some(it.iterator.toArray[Object])
          case other => Some(forceIterable(other).toArray[Object])
      case (s: scala.collection.Seq[Object] @unchecked, "toSet", Nil) => Some(s.toSet)
      case (s: scala.collection.Seq[Object] @unchecked, "toVector", Nil) => Some(s.toVector)
      case (s: scala.collection.Seq[Object] @unchecked, "indexOf", (v: Object) :: Nil) => Some(Int.box(s.indexOf(v)))
      case (s: scala.collection.Seq[Object] @unchecked, "foldLeft", (z: Object) :: (f: Function2[Object, Object, Object] @unchecked) :: Nil) =>
        Some(s.foldLeft(z)(f))
      case (s: scala.collection.Seq[Object] @unchecked, "foldRight", (z: Object) :: (f: Function2[Object, Object, Object] @unchecked) :: Nil) =>
        Some(s.foldRight(z)(f))
      case (s: scala.collection.Seq[Object] @unchecked, "reduce" | "reduceLeft", (f: Function2[Object, Object, Object] @unchecked) :: Nil) =>
        Some(s.reduceLeft(f))
      case (s: scala.collection.Seq[Object] @unchecked, "count", (f: Function1[Object, Object] @unchecked) :: Nil) =>
        Some(Int.box(s.count(f(_).asInstanceOf[Boolean])))
      case (s: scala.collection.Seq[Object] @unchecked, "find", (f: Function1[Object, Object] @unchecked) :: Nil) =>
        Some(s.find(f(_).asInstanceOf[Boolean]))
      case (s: scala.collection.Seq[Object] @unchecked, "flatMap", (f: Function1[Object, Object] @unchecked) :: Nil) =>
        Some(s.flatMap(x => f(x) match
          case io: IterableOnce[Object @unchecked] => io
          case other => forceIterable(other)))
      case (s: Seq[scala.collection.Seq[Object] @unchecked] @unchecked, "flatten", Nil) => Some(s.flatMap(x => x match
        case io: IterableOnce[Object @unchecked] => io
        case other => forceIterable(other)))
      case (s: scala.collection.Seq[Object] @unchecked, "flatten", (asIterable: Function1[Object, IterableOnce[Object] @unchecked] @unchecked) :: Nil) =>
        // Real `flatten` takes an implicit `A => IterableOnce[B]` evidence
        // arg (already interpreted, e.g. via the `$conforms` identity
        // fallback above) -- use it as the flatMap function.
        // An element can itself be an interpreted collection (not a host
        // `IterableOnce`): drain it first.
        Some(s.flatMap(x => (asIterable(x): Any) match
          case io: IterableOnce[Object @unchecked] => io
          case other => forceIterable(other.asInstanceOf[Object])))
      case (s: scala.collection.Seq[Object] @unchecked, "foreach", (f: Function1[Object, Object] @unchecked) :: Nil) =>
        s.foreach(f); Some(().asInstanceOf[Object])
      case (s: scala.collection.Seq[Object] @unchecked, "sortBy", (f: Function1[Object, Object] @unchecked) :: Nil) =>
        Some(s.sortBy(f(_).toString))
      case (s: scala.collection.Seq[Object] @unchecked, "::" | "+:", (v: Object) :: Nil) => Some(v +: s)
      case (s: scala.collection.Seq[Object] @unchecked, ":+", (v: Object) :: Nil) => Some(s :+ v)
      case (a: scala.collection.Seq[Object] @unchecked, "++", (b: scala.collection.Seq[Object] @unchecked) :: Nil) => Some(a ++ b)
      // `List#:::` is NOT `++` under a different name: `a ::: b` means "prepend
      // b in front of a" (real signature `def :::[B >: A](prefix: List[B]):
      // List[B]`, receiver's elements come AFTER the argument's) -- the
      // opposite operand order from `++`. Confirmed via a real, reproducible
      // bug this conflation caused: upickle's own `defineEnumVisitorsImpl`
      // (upickle-implicits' macros.scala) builds `topTraitDefs.toList :::
      // subTypeDefs` expecting the whole-type definition to land FIRST (so
      // `allDefs.head` -- the value spliced back as the derived instance --
      // is the merged multi-case Writer/Reader, not an arbitrary per-case
      // one) -- with `a ++ b` computed instead of the correct `b ++ a`, the
      // whole-type definition silently ended up LAST, and `allDefs.head`
      // returned a per-case (ordinal-0) leaf instead, which every other
      // case's serialization then silently used too. See docs/findings.md,
      // "The upickle enum-writer MatchError: null bug".
      case (a: scala.collection.Seq[Object] @unchecked, ":::", (b: scala.collection.Seq[Object] @unchecked) :: Nil) => Some(b ++ a)
      case (s: String, "length", Nil) => Some(Int.box(s.length))
      case (s: String, "+", (o: Object) :: Nil) => Some(s + String.valueOf(o))
      case (s: String, "isEmpty", Nil) => Some(Boolean.box(s.isEmpty))
      case (s: String, "nonEmpty", Nil) => Some(Boolean.box(s.nonEmpty))
      case (s: String, "charAt", (i: Integer) :: Nil) => Some(Character.valueOf(s.charAt(i)))
      case (s: String, "substring", (from: Integer) :: Nil) => Some(s.substring(from))
      case (s: String, "substring", (from: Integer) :: (to: Integer) :: Nil) => Some(s.substring(from, to))
      case (s: String, "toUpperCase", Nil) => Some(s.toUpperCase)
      case (s: String, "toLowerCase", Nil) => Some(s.toLowerCase)
      case (s: String, "trim", Nil) => Some(s.trim)
      case (s: String, "indexOf", (v: String) :: Nil) => Some(Int.box(s.indexOf(v)))
      case (s: String, "indexOf", (v: Integer) :: Nil) => Some(Int.box(s.indexOf(v)))
      case (s: String, "lastIndexOf", (v: String) :: Nil) => Some(Int.box(s.lastIndexOf(v)))
      case (s: String, "indexOf", (v: Character) :: Nil) => Some(Int.box(s.indexOf(v.charValue)))
      case (s: String, "lastIndexOf", (v: Character) :: Nil) => Some(Int.box(s.lastIndexOf(v.charValue)))
      case (s: String, "lastIndexOf", (v: Integer) :: Nil) => Some(Int.box(s.lastIndexOf(v.intValue)))
      case (s: String, "indexOf", (v: String) :: (from: Integer) :: Nil) => Some(Int.box(s.indexOf(v, from)))
      case (s: String, "indexOf", (v: Character) :: (from: Integer) :: Nil) => Some(Int.box(s.indexOf(v.charValue, from)))
      case (s: String, "lastIndexOf", (v: String) :: (from: Integer) :: Nil) => Some(Int.box(s.lastIndexOf(v, from)))
      case (s: String, "lastIndexOf", (v: Character) :: (from: Integer) :: Nil) => Some(Int.box(s.lastIndexOf(v.charValue, from)))
      case (s: String, "startsWith", (v: String) :: (from: Integer) :: Nil) => Some(Boolean.box(s.startsWith(v, from)))
      case (s: String, "isBlank", Nil) => Some(Boolean.box(s.isBlank))
      case (s: String, "strip", Nil) => Some(s.strip)
      case (s: String, "replaceAll", (a: String) :: (b: String) :: Nil) => Some(s.replaceAll(a, b))
      case (s: String, "replace", (a: Character) :: (b: Character) :: Nil) => Some(s.replace(a.charValue, b.charValue))
      case (s: String, "matches", (re: String) :: Nil) => Some(Boolean.box(s.matches(re)))
      case (s: String, "concat", (v: String) :: Nil) => Some(s.concat(v))
      case (s: String, "compareTo", (v: String) :: Nil) => Some(Int.box(s.compareTo(v)))
      case (s: String, "compareToIgnoreCase", (v: String) :: Nil) => Some(Int.box(s.compareToIgnoreCase(v)))
      case (s: String, "hashCode", Nil) => Some(Int.box(s.hashCode))
      case (s: String, "intern", Nil) => Some(s.intern)
      case (s: String, "startsWith", (v: String) :: Nil) => Some(Boolean.box(s.startsWith(v)))
      // Seen via cats-parse's own `Rep0Impl`/literal-matching machinery,
      // reached through http4s's `uri"..."` literal macro.
      case (s: String, "regionMatches", (toffset: Integer) :: (other: String) :: (ooffset: Integer) :: (len: Integer) :: Nil) =>
        Some(Boolean.box(s.regionMatches(toffset, other, ooffset, len)))
      case (s: String, "regionMatches", (ignoreCase: java.lang.Boolean) :: (toffset: Integer) :: (other: String) :: (ooffset: Integer) :: (len: Integer) :: Nil) =>
        Some(Boolean.box(s.regionMatches(ignoreCase, toffset, other, ooffset, len)))
      case (s: String, "endsWith", (v: String) :: Nil) => Some(Boolean.box(s.endsWith(v)))
      case (s: String, "contains", (v: CharSequence) :: Nil) => Some(Boolean.box(s.contains(v)))
      case (s: String, "replace", (a: CharSequence) :: (b: CharSequence) :: Nil) => Some(s.replace(a, b))
      // Real JDK/Scala `String#split` returns a genuine `Array[String]`, NOT
      // a `Seq` -- returning `.toSeq` here instead used to look harmless
      // (our own Seq-based intrinsics, e.g. `map`/`filter` above, then apply
      // directly without needing real `ArrayOps` interpretation at all), but
      // it's a real representation mismatch: the SOURCE tree already has an
      // implicit `scala.Predef.refArrayOps`/`genericArrayOps` conversion
      // node wrapping the split result wherever it needs `.iterator`/etc
      // (inserted by dotc's typer, which only ever saw the STATIC
      // `Array[String]` return type) -- interpreting that conversion with
      // our substituted `ArraySeq` as `xs` instead of the real array it
      // expects crashes deep inside real `ArrayOps` source, which pattern-
      // matches on `xs`'s own runtime type (`Array[AnyRef]`/`Array[Int]`/
      // etc) to pick a primitive-vs-reference iteration strategy and has no
      // case for a boxed `ArraySeq` at all (observed via ip4s's own
      // `Hostname.fromString`, whose `value.split('.').iterator.map(...)`
      // is exactly this shape). Real `ArrayOps` interpretation already works
      // correctly given a genuine array, so returning one instead of the
      // premature `.toSeq` fixes this without needing any new intrinsic.
      case (s: String, "split", (sep: String) :: Nil) => Some(s.split(sep))
      case (s: String, "split", (sep: Character) :: Nil) => Some(s.split(java.util.regex.Pattern.quote(sep.toString)))
      case (s: String, "toCharArray", Nil) => Some(s.toCharArray)
      case (s: String, "reverse", Nil) => Some(s.reverse)
      case (s: String, "equalsIgnoreCase", (v: String) :: Nil) => Some(Boolean.box(s.equalsIgnoreCase(v)))
      case (s: String, "stripPrefix", (p: String) :: Nil) => Some(s.stripPrefix(p))
      case (s: String, "stripSuffix", (p: String) :: Nil) => Some(s.stripSuffix(p))
      case (o: Option[Object] @unchecked, "isDefined", Nil) => Some(Boolean.box(o.isDefined))
      case (o: Option[Object] @unchecked, "isEmpty", Nil) => Some(Boolean.box(o.isEmpty))
      case (o: Option[Object] @unchecked, "get", Nil) => Some(o.get)
      // `getOrElse`/`orElse`/`fold`'s default arguments are by-name: they
      // arrive as `ByNameArg` thunks and must only be forced when needed.
      case (o: Option[Object] @unchecked, "getOrElse", (default: Object) :: Nil) =>
        Some(o.getOrElse(default match { case b: ByNameArg => b.force(); case v => v }))
      case (o: Option[Object] @unchecked, "map", (f: Function1[Object, Object] @unchecked) :: Nil) => Some(o.map(f))
      case (o: Option[Object] @unchecked, "contains", (v: Object) :: Nil) => Some(Boolean.box(o.contains(v)))
      case (o: Option[Object] @unchecked, "exists", (f: Function1[Object, Object] @unchecked) :: Nil) =>
        Some(Boolean.box(o.exists(f(_).asInstanceOf[Boolean])))
      case (o: Option[Object] @unchecked, "foreach", (f: Function1[Object, Object] @unchecked) :: Nil) =>
        o.foreach(f); Some(().asInstanceOf[Object])
      case (o: Option[Object] @unchecked, "fold", (ifEmpty: Object) :: (f: Function1[Object, Object] @unchecked) :: Nil) =>
        Some(o.fold(ifEmpty match { case b: ByNameArg => b.force(); case v => v })(f))
      case (o: Option[Object] @unchecked, "flatMap", (f: Function1[Object, Option[Object] @unchecked] @unchecked) :: Nil) =>
        Some(o.flatMap(f))
      case (o: Option[Object] @unchecked, "orElse", (other: Object) :: Nil) =>
        Some(o.orElse(other match { case b: ByNameArg => b.force().asInstanceOf[Option[Object]]; case v => v.asInstanceOf[Option[Object]] }))
      case (o: Option[Object] @unchecked, "toList", Nil) => Some(o.toList)
      case (o: Option[Option[Object] @unchecked] @unchecked, "flatten", Nil) => Some(o.flatten)
      // `Symbol#asType`/`asTerm`/`asClass` (dotc core.Symbols.scala): trivial
      // `asInstanceOf` narrowing casts with no retained defTree (they live in
      // the published scala3-compiler_3 jar, not this run's own sources) --
      // our `Symbol` values don't distinguish Term/Type/Class subtypes, so
      // the cast is always a no-op.
      case (s: Symbol, "asType" | "asTerm" | "asClass", Nil) => Some(s)
      // `scala.collection.mutable.{HashMap,ListBuffer,ArrayBuffer}` (paired
      // with `newStdlibCollection` above, which builds the real host object
      // in the first place) -- likewise no retained defTree for these, but
      // common enough in derivation-macro memoization state to be worth a
      // direct intrinsic rather than failing.
      // A real host `Array[Object]` (e.g. from the `java.lang.reflect.Array`
      // stand-in above): `.apply`/`.update`/`.length` on arrays are special,
      // compiler-synthesized ops in real Scala (no real method body ever
      // exists for them, `<special-ops>` in error messages), so they need a
      // direct case here rather than falling through to `resolveExternalDefTree`.
      case (a: Array[Object] @unchecked, "apply", (i: Integer) :: Nil) => Some(a(i))
      // Primitive host arrays (`Array[Char]`, `Array[Int]`, ...): not
      // `Array[Object]`s, so the cases above miss them and dispatch would
      // fall into `Array`'s own stub body (`throw new Error()`).
      case (a, "apply", (i: Integer) :: Nil) if a.getClass.isArray => Some(java.lang.reflect.Array.get(a, i.intValue))
      case (a, "update", (i: Integer) :: v :: Nil) if a.getClass.isArray =>
        java.lang.reflect.Array.set(a, i.intValue, v); Some(().asInstanceOf[Object])
      case (a, "length", Nil) if a.getClass.isArray => Some(Int.box(java.lang.reflect.Array.getLength(a)))
      // `Array#clone`'s library body is `throw new Error()` (arrays are intrinsic).
      case (a, "clone", Nil) if a != null && a.getClass.isArray => Some(a.asInstanceOf[Array[?]].clone().asInstanceOf[Object])
      case (a: Array[Object] @unchecked, "update", (i: Integer) :: v :: Nil) =>
        a(i) = v; Some(().asInstanceOf[Object])
      case (a: Array[Object] @unchecked, "length", Nil) => Some(Int.box(a.length))
      // `mutable.IndexedSeq#update` (e.g. `ArrayBuffer#update`): unlike
      // `.apply`/`.size` (already curated above via the generic real-`Seq`
      // cases, which read the real host object's public API and never touch
      // its internals), `update`'s own retained SOURCE body
      // (`checkWithinBounds` reading the private `size0` field, then
      // `mutationCount += 1`, then the private `array`) genuinely needs
      // `reflectiveFieldRead`/`reflectiveFieldWrite` if tree-interpreted --
      // both of which are unconditionally unavailable on this toolchain
      // (Scala Native's javalib has no `java.lang.reflect.Field`/
      // `Class#getDeclaredField` at all, unlike the JVM where the real
      // java.lang.reflect-based implementation genuinely works). Tree-
      // interpreting `update` there silently replays `size0`'s stale
      // ORIGINAL value (always the initial capacity, never the real current
      // size), so any in-bounds `update` after a real mutation wrongly
      // throws a spurious `IndexOutOfBoundsException`. Calling the real
      // host method directly sidesteps the internals entirely -- correct on
      // every backend (not just a Scala-Native workaround), and consistent
      // with how `.apply`/`.size` are already handled for the exact same
      // reason.
      case (b: mutable.IndexedSeq[Object] @unchecked, "update", (i: Integer) :: (v: Object) :: Nil) =>
        b(i) = v; Some(().asInstanceOf[Object])
      // `mutable.Buffer#remove`/`insert`/`clear`: same reason as `update` above -- the real
      // bodies read the private `size0` (stale when tree-interpreted).
      case (b: mutable.Buffer[Object] @unchecked, "remove", (i: Integer) :: Nil) => Some(b.remove(i))
      case (b: mutable.Buffer[Object] @unchecked, "remove", (i: Integer) :: (n: Integer) :: Nil) => b.remove(i, n); Some(().asInstanceOf[Object])
      case (b: mutable.Buffer[Object] @unchecked, "insert", (i: Integer) :: (x: Object) :: Nil) => b.insert(i, x); Some(().asInstanceOf[Object])
      case (b: mutable.Buffer[Object] @unchecked, "clear", Nil) => b.clear(); Some(().asInstanceOf[Object])
      case (m: mutable.Map[Object, Object] @unchecked, "put", (k: Object) :: (v: Object) :: Nil) => Some(m.put(k, v))
      case (m: mutable.Map[Object, Object] @unchecked, "get", (k: Object) :: Nil) => Some(m.get(k))
      // `default`/`op` are real by-name parameters on mutable `Map#getOrElse`/
      // `#getOrElseUpdate` -- arrive here as our own `ByNameArg` (see
      // `evalNonErased`), not a `Function0`; force only in the (rare) miss
      // case, same laziness the real methods have (mirrors the immutable
      // `Map#getOrElse` case above -- this one was passing the still-wrapped
      // `ByNameArg` straight through as the value instead of forcing it).
      case (m: mutable.Map[Object, Object] @unchecked, "getOrElseUpdate", (k: Object) :: (default: ByNameArg) :: Nil) =>
        Some(m.getOrElseUpdate(k, default.force()))
      case (m: mutable.Map[Object, Object] @unchecked, "getOrElse", (k: Object) :: (default: ByNameArg) :: Nil) =>
        m.get(k) match
          case Some(v) => Some(v)
          case None => Some(default.force())
      case (m: mutable.Map[Object, Object] @unchecked, "contains", (k: Object) :: Nil) => Some(Boolean.box(m.contains(k)))
      case (m: mutable.Map[Object, Object] @unchecked, "apply", (k: Object) :: Nil) => Some(m(k))
      case (m: mutable.Map[Object, Object] @unchecked, "update", (k: Object) :: (v: Object) :: Nil) =>
        m.update(k, v); Some(().asInstanceOf[Object])
      case (m: mutable.Map[Object, Object] @unchecked, "size", Nil) => Some(Int.box(m.size))
      case (m: mutable.Map[Object, Object] @unchecked, "isEmpty", Nil) => Some(Boolean.box(m.isEmpty))
      case (m: mutable.Map[Object, Object] @unchecked, "nonEmpty", Nil) => Some(Boolean.box(m.nonEmpty))
      case (m: mutable.Map[Object, Object] @unchecked, "keys" | "keySet", Nil) => Some(m.keys)
      case (m: mutable.Map[Object, Object] @unchecked, "values", Nil) => Some(m.values)
      case (m: mutable.Map[Object, Object] @unchecked, "toList", Nil) => Some(m.toList)
      case (m: mutable.Map[Object, Object] @unchecked, "iterator", Nil) => Some(m.iterator)
      // Generic fallback for any real `IterableOnce` (Iterator, Iterable,
      // and anything returned by `.keys`/`.values`/etc that isn't already
      // caught by a more specific `Seq`/`Set`/`Map` case above).
      case (it: IterableOnce[Object] @unchecked, "iterator", Nil) => Some(it.iterator)
      case (it: IterableOnce[Object] @unchecked, "isEmpty", Nil) => Some(Boolean.box(it.iterator.isEmpty))
      case (it: IterableOnce[Object] @unchecked, "nonEmpty", Nil) => Some(Boolean.box(it.iterator.nonEmpty))
      case (it: IterableOnce[Object] @unchecked, "size", Nil) => Some(Int.box(it.iterator.size))
      case (it: IterableOnce[Object] @unchecked, "toList", Nil) => Some(it.iterator.toList)
      case (it: IterableOnce[Object] @unchecked, "toSet", Nil) => Some(it.iterator.toSet)
      case (it: Iterator[Object] @unchecked, "hasNext", Nil) => Some(Boolean.box(it.hasNext))
      case (it: Iterator[Object] @unchecked, "next", Nil) => Some(it.next())
      case (it: Iterator[Object] @unchecked, "toSeq", Nil) => Some(it.toSeq)
      case (it: Iterator[Object] @unchecked, "map", (f: Function1[Object, Object] @unchecked) :: Nil) => Some(it.map(f))
      case (it: Iterator[Object] @unchecked, "foreach", (f: Function1[Object, Object] @unchecked) :: Nil) =>
        it.foreach(f); Some(().asInstanceOf[Object])
      case (s: mutable.Set[Object] @unchecked, "add" | "addOne" | "+=", (v: Object) :: Nil) => s += v; Some(Boolean.box(true))
      case (s: mutable.Set[Object] @unchecked, "remove" | "-=", (v: Object) :: Nil) => s -= v; Some(Boolean.box(true))
      case (b: mutable.Builder[Object, Object] @unchecked, "addOne" | "+=", (v: Object) :: Nil) => b += v; Some(b)
      case (b: mutable.Builder[Object, Object] @unchecked, "result", Nil) => Some(b.result())
      case (b: mutable.Growable[Object] @unchecked, "addOne" | "+=", (v: Object) :: Nil) => b += v; Some(b)
      case (b: mutable.Shrinkable[Object] @unchecked, "subtractOne" | "-=", (v: Object) :: Nil) => b -= v; Some(b)
      // Numeric widening/narrowing conversions (`1.toLong`, `'a'.toInt`,
      // ...): real JVM primitive bytecode instructions (`i2l`, `i2c`, ...)
      // with no method body of their own to interpret, ever -- same story
      // as arithmetic operators (`interpretPrimitiveOp`), but zero-arg, so
      // they never reach `isPrimitiveOp`'s `args.nonEmpty` guard.
      case (x: Integer, "toInt", Nil) => Some(x)
      case (x: Integer, "toLong", Nil) => Some(java.lang.Long.valueOf(x.longValue))
      case (x: Integer, "toDouble", Nil) => Some(java.lang.Double.valueOf(x.doubleValue))
      case (x: Integer, "toFloat", Nil) => Some(java.lang.Float.valueOf(x.floatValue))
      case (x: Integer, "toShort", Nil) => Some(java.lang.Short.valueOf(x.shortValue))
      case (x: Integer, "toByte", Nil) => Some(java.lang.Byte.valueOf(x.byteValue))
      case (x: Integer, "toChar", Nil) => Some(Char.box(x.intValue.toChar))
      case (x: java.lang.Long, "toInt", Nil) => Some(Int.box(x.intValue))
      case (x: java.lang.Long, "toLong", Nil) => Some(x)
      case (x: java.lang.Long, "toDouble", Nil) => Some(java.lang.Double.valueOf(x.doubleValue))
      case (x: java.lang.Long, "toFloat", Nil) => Some(java.lang.Float.valueOf(x.floatValue))
      case (x: java.lang.Double, "toInt", Nil) => Some(Int.box(x.intValue))
      case (x: java.lang.Double, "toLong", Nil) => Some(java.lang.Long.valueOf(x.longValue))
      case (x: java.lang.Double, "toDouble", Nil) => Some(x)
      case (x: java.lang.Double, "toFloat", Nil) => Some(java.lang.Float.valueOf(x.floatValue))
      case (x: java.lang.Float, "toInt", Nil) => Some(Int.box(x.intValue))
      case (x: java.lang.Float, "toLong", Nil) => Some(java.lang.Long.valueOf(x.longValue))
      case (x: java.lang.Float, "toDouble", Nil) => Some(java.lang.Double.valueOf(x.doubleValue))
      case (x: java.lang.Float, "toFloat", Nil) => Some(x)
      case (x: java.lang.Short, "toInt", Nil) => Some(Int.box(x.intValue))
      case (x: java.lang.Byte, "toInt", Nil) => Some(Int.box(x.intValue))
      case (x: Character, "toInt", Nil) => Some(Int.box(x.charValue.toInt))
      // Universal `Any` methods: real Java/Scala `equals`/`hashCode`/
      // `toString` on whatever host object the receiver already is --
      // correct for every receiver we hand out (Integer, String, Symbol,
      // Type, real case-class-like values, ...), not just a curated set.
      // `List(o)` (not `(o: Object) :: Nil`): a real Java `null` argument
      // (e.g. `tag == null`) fails a `o: Object` *type* pattern outright, so
      // that shape silently missed every null-comparing call.
      // Not for an interpreted instance whose class declares its OWN `==`
      // (e.g. `IterableOps.SizeCompareOps#==`, so `xs.sizeIs == 1`).
      case (r, "==" | "equals", List(o)) if !(fn.name.toString == "==" && r.isInstanceOf[InterpretedInstance] && fn.owner.isClass && fn.owner != defn.AnyClass && fn.owner != defn.ObjectClass && fn.owner != defn.MatchableClass && !fn.owner.is(Case)) =>
        Some(Boolean.box(interpretedEquals(r, o)))
      case (r, "eq", List(o)) => Some(Boolean.box(r.asInstanceOf[AnyRef] eq o.asInstanceOf[AnyRef]))
      case (r, "ne", List(o)) => Some(Boolean.box(r.asInstanceOf[AnyRef] ne o.asInstanceOf[AnyRef]))
      case (r, "!=", List(o)) => Some(Boolean.box(r != o))
      case (r, "hashCode", Nil) => Some(Int.box(r.hashCode))
      // `Any##`: the null-safe hash operator (`scala.runtime.Statics.anyHash`
      // under the hood) -- same story as plain `hashCode` just above, no
      // retained body for the compiler-magic `##` method itself.
      case (r, "##", Nil) => Some(Int.box(scala.runtime.Statics.anyHash(r)))
      case (f: PartialFunction[Object, Object] @unchecked, "lift", Nil) => Some(f.lift)
      case (inst: InterpretedInstance, "lift", Nil) if fn.owner.name.toString == "PartialFunction" =>
        // The `PartialFunction` trait's own default `lift`, no retained body
        // -- reimplemented via the concrete anonymous class's own
        // `isDefinedAt`/`apply` overrides (which callInstanceMethodDirect
        // resolves through inst.cls, same virtual-dispatch story as above).
        Some((x: Object) =>
          if callInstanceMethodDirect(inst, "isDefinedAt", List(x)).asInstanceOf[Boolean]
          then Some(callInstanceMethodDirect(inst, "apply", List(x)))
          else None)
      case (f: PartialFunction[Object, Object] @unchecked, "isDefinedAt", (v: Object) :: Nil) =>
        Some(Boolean.box(f.isDefinedAt(v)))
      case (f: PartialFunction[Object, Object] @unchecked, "applyOrElse", (v: Object) :: (default: Object) :: Nil) =>
        Some(f.applyOrElse(v, (x: Object) => applyFn1(default, x)))
      // A `{ case ... => ... }` partial-function *literal* interprets as a
      // plain host closure (matches the existing 1-arg `closureDef` case),
      // not a real `PartialFunction` -- its `Match` still throws
      // `MatchError` on a non-matching input exactly like any incomplete
      // match would, so that's the (standard Scala) signal to use instead
      // of a real `isDefinedAt`.
      case (f: Function1[Object, Object] @unchecked, "lift", Nil) =>
        Some((x: Object) => applyIfMatched(f, x) match { case NoMatch => None; case r => Some(r) })
      case (f: Function1[Object, Object] @unchecked, "isDefinedAt", (v: Object) :: Nil) =>
        Some(Boolean.box(applyIfMatched(f, v) ne NoMatch))
      // `default` (the "if unmatched, use this instead" callback e.g.
      // `strictOptimizedCollect`'s own `((x: A) => marker)`) isn't always a
      // real host closure -- a closure hoisted out of a loop as a reusable
      // singleton (as that one is) retains as `new AnonFun$N(){...}`, an
      // `InterpretedInstance` rather than a `closureDef` match, so this
      // has to accept either shape (see `applyFn1`).
      case (f: Function1[Object, Object] @unchecked, "applyOrElse", (v: Object) :: (default: Object) :: Nil) =>
        Some(applyIfMatched(f, v) match { case NoMatch => applyFn1(default, v); case r => r })
      // Real host closures our own interpreter already produced (from a
      // `closureDef`/`lift`/etc match) called via `.apply` -- plain
      // application, not `notInterpretable`'s abstract `FunctionN#apply`.
      // `Seq`/`Map`/etc structurally implement `Function1` too (indexing
      // *is* apply) -- exclude them here so a wrong-typed `.apply` call
      // against one of those (a real bug elsewhere) fails loudly instead of
      // being silently "successfully" reinterpreted as generic application.
      case (f: Function1[Object, Object] @unchecked, "apply", (v: Object) :: Nil) if !f.isInstanceOf[Iterable[?]] =>
        Some(f(v))
      case (f: Function0[Object] @unchecked, "apply", Nil) => Some(f())
      case (f: Function2[Object, Object, Object] @unchecked, "apply", (a: Object) :: (b: Object) :: Nil) => Some(f(a, b))
      case (f: Function3[Object, Object, Object, Object] @unchecked, "apply", (a: Object) :: (b: Object) :: (c: Object) :: Nil) => Some(f(a, b, c))
      case (f: Function4[Object, Object, Object, Object, Object] @unchecked, "apply", (a: Object) :: (b: Object) :: (c: Object) :: (d: Object) :: Nil) => Some(f(a, b, c, d))
      case (f: Function5[Object, Object, Object, Object, Object, Object] @unchecked, "apply", (a: Object) :: (b: Object) :: (c: Object) :: (d: Object) :: (e: Object) :: Nil) => Some(f(a, b, c, d, e))
      case (f: Function6[Object, Object, Object, Object, Object, Object, Object] @unchecked, "apply", (a: Object) :: (b: Object) :: (c: Object) :: (d: Object) :: (e: Object) :: (g: Object) :: Nil) => Some(f(a, b, c, d, e, g))
      case (sc: scala.StringContext, "parts", Nil) => Some(sc.parts)
      // `s"a$x.jar"` as a PATTERN: `StringContext(parts*).s.unapplySeq(scrutinee)`.
      case (e: StringContextExtractor, "unapplySeq", (str: String) :: Nil) => Some(scala.StringContext.glob(e.sc.parts, str))
      case (sc: scala.StringContext, "s" | "raw", rawArgs) =>
        // A varargs call site (`.s(a, b, c)`) passes its args as one
        // already-interpreted `Seq` (see `interpretVarargs`/`SeqLiteral`),
        // not as separate positional args -- unwrap that one level before
        // spreading.
        val flatArgs = (rawArgs match { case (s: scala.collection.Seq[Object] @unchecked) :: Nil => s; case other => other }).toSeq
        Some(if fn.name.toString == "s" then sc.s(flatArgs*) else sc.raw(flatArgs*))
      // `._1`/`._2`/... on any real `Product` (any Tuple, or any real
      // case-class-shaped host value) -- no retained body for these on the
      // stdlib `TupleN` classes, but `Product#productElement` gets the same
      // field generically without one case per arity.
      case (r: Product, name, Nil) if isProductAccessorName(name) =>
        Some(r.productElement(name.tail.toInt - 1).asInstanceOf[Object])
      case (i: Integer, "until", (end: Integer) :: Nil) => Some(scala.Range(i, end))
      case (i: Integer, "to", (end: Integer) :: Nil) => Some(scala.Range.inclusive(i, end))
      // `65.toChar.to(90.toChar)`/`.until(...)` (`RichChar#to`/`#until`, via
      // the `charWrapper` implicit conversion just above): same story as
      // `Integer#to`/`#until` right above -- interpreting `RichChar`'s real
      // body instead would call `self`/`num`/`ord`, all only concretely
      // defined on `RichChar` itself, a value class erased away at runtime
      // (see `receiverConcreteClass`: a boxed `Character` has no concrete
      // class to virtually dispatch those to). Built as a real, direct
      // `NumericRange`/`Range` (exactly the class `RichChar`'s own body
      // would have produced) rather than converted to some other Seq shape
      // -- a caller may pattern-match on the concrete
      // `NumericRange.Inclusive[Char]` class itself (seen via cats-parse's
      // `Parser.charIn`, reached through http4s's `uri"..."` literal
      // macro).
      case (c: Character, "until", (end: Character) :: Nil) =>
        Some((c.charValue until end.charValue))
      case (c: Character, "to", (end: Character) :: Nil) =>
        Some((c.charValue to end.charValue))
      case (str: String, "repeat", (n: Integer) :: Nil) => Some(str.repeat(n))
      case (r, "getClass", Nil) if r != null => Some(r.getClass)
      case (r, "toString", Nil) if !hasJavalibToString(r) => Some(r.toString)
      // `Throwable#getMessage`/`#getCause`: real JDK methods with no
      // retained Scala source, needed by any interpreted `catch` handler
      // that inspects the exception it caught (e.g. a curated real
      // exception like `IndexOutOfBoundsException`, constructed above).
      case (t: Throwable, "getMessage", Nil) => Some(t.getMessage)
      case (t: Throwable, "getStackTrace", Nil) => Some(t.getStackTrace.asInstanceOf[Object])
      case (t: Throwable, "getCause", Nil) => Some(t.getCause)
      // A `ModuleValue`-qualified static call (e.g. `java.util.Arrays.copyOf`)
      // reaches this dispatcher too (not just `interpretStaticCall`), since
      // `Call`'s qualifier-based static branch now runs it through
      // `interpretInstanceCall` for `this`-binding reasons -- reuse the
      // same JDK-native-leaf cases either path can hit.
      case _ => interpretJavaReflectionIntrinsic(fn, args)

  private def numericPlus(a: Object, b: Object): Object = interpretPrimitiveOp("+", a, List(b))

  private def isPrimitiveOp(sym: Symbol, qualTpe: Type): Boolean =
    sym.name.isTermName && primitiveOpNames.contains(sym.name.toTermName) && isPrimitiveType(qualTpe)

  private def isPrimitiveType(tpe: Type): Boolean =
    val cls = tpe.classSymbol
    cls == defn.ByteClass || cls == defn.ShortClass || cls == defn.CharClass ||
    cls == defn.IntClass || cls == defn.LongClass || cls == defn.FloatClass || cls == defn.DoubleClass ||
    cls == defn.BooleanClass


  /** `xCls`/`yCls` are the operands' static classes (`Int`, `Double`, ...), `NoSymbol` when unknown. They
   *  decide the operand kinds when given: a boxed value does not reveal its static type on every host (on
   *  Scala.js `Int` and `Double` are both a JS number, and `1.isInstanceOf[Double]` is true).
   */
  private def interpretPrimitiveOp(op: String, x: Object, args: List[Object], xCls: Symbol = NoSymbol, yCls: Symbol = NoSymbol): Object =
    if op == "unary_-" then
      x match
        case x: Integer => Int.box(-x)
        case x: java.lang.Long => java.lang.Long.valueOf(-x)
        case x: java.lang.Double => java.lang.Double.valueOf(-x)
        case x: java.lang.Float => java.lang.Float.valueOf(-x)
        case _ => throw new StopInterpretation(em"Interpreter (own implementation): unsupported unary - on ${x.toString}", pos)
    else if op == "unary_!" then
      Boolean.box(!x.asInstanceOf[Boolean])
    else if op == "unary_~" then
      x match
        case x: Integer => Int.box(~x)
        case x: java.lang.Long => java.lang.Long.valueOf(~x)
        case _ => throw new StopInterpretation(em"Interpreter (own implementation): unsupported unary ~ on ${x.toString}", pos)
    else if x.isInstanceOf[java.lang.Boolean] then
      val (a, b) = (x.asInstanceOf[Boolean], args.head.asInstanceOf[Boolean])
      op match
        case "&&" | "&" => Boolean.box(a && b)
        case "||" | "|" => Boolean.box(a || b)
        case "^" => Boolean.box(a ^ b)
        case "==" => Boolean.box(a == b)
        case "!=" => Boolean.box(a != b)
        case _ => throw new StopInterpretation(em"Interpreter (own implementation): unsupported primitive op $op on Boolean", pos)
    // `1 + "s"`: a number's `+(String)` is string concatenation
    else if op == "+" && args.headOption.exists(_.isInstanceOf[String]) then
      String.valueOf(x) + args.head
    else
      val y = args.head
      def asD(o: Object): Double = o match
        case o: Integer => o.doubleValue; case o: java.lang.Long => o.doubleValue
        case o: java.lang.Double => o.doubleValue; case o: java.lang.Float => o.doubleValue
        case o: java.lang.Short => o.doubleValue; case o: java.lang.Byte => o.doubleValue
        case o: java.lang.Character => o.charValue.toDouble
        case _ => throw new StopInterpretation(em"Interpreter (own implementation): not a numeric primitive: ${o.toString}", pos)
      def asL(o: Object): Long = o match
        case o: Integer => o.longValue; case o: java.lang.Long => o.longValue
        case o: java.lang.Short => o.longValue; case o: java.lang.Byte => o.longValue
        case o: java.lang.Character => o.charValue.toLong
        case _ => throw new StopInterpretation(em"Interpreter (own implementation): not an integral primitive: ${o.toString}", pos)
      def isFloating(cls: Symbol, o: Object) =
        if cls.exists then cls == defn.DoubleClass || cls == defn.FloatClass
        else o.isInstanceOf[java.lang.Double] || o.isInstanceOf[java.lang.Float]
      def isLong(cls: Symbol, o: Object) =
        if cls.exists then cls == defn.LongClass else o.isInstanceOf[java.lang.Long]
      val bothIntegral = !isFloating(xCls, x) && !isFloating(yCls, y)
      val wide = isLong(xCls, x) || isLong(yCls, y)
      // Float (not Double) arithmetic when an operand is a Float and none a Double (statically known only)
      val floatResult = xCls.exists && yCls.exists && xCls != defn.DoubleClass && yCls != defn.DoubleClass &&
                        (xCls == defn.FloatClass || yCls == defn.FloatClass)
      def cmp(f: (Long, Long) => Boolean, g: (Double, Double) => Boolean): Object =
        Boolean.box(if bothIntegral then f(asL(x), asL(y)) else g(asD(x), asD(y)))
      op match
        case "==" => Boolean.box(x == y)
        case "!=" => Boolean.box(x != y)
        case "<" => cmp(_ < _, _ < _)
        case ">" => cmp(_ > _, _ > _)
        case "<=" => cmp(_ <= _, _ <= _)
        case ">=" => cmp(_ >= _, _ >= _)
        case "+" | "-" | "*" | "/" | "%" if bothIntegral =>
          val (a, b) = (asL(x), asL(y))
          val r = op match
            case "+" => a + b; case "-" => a - b; case "*" => a * b
            case "/" => a / b; case "%" => a % b
          if wide then java.lang.Long.valueOf(r) else Int.box(r.toInt)
        // Shifts take their result type (and shift-distance masking, 5 vs 6
        // bits) from the LEFT operand only, and `>>>` on an `Int` must
        // shift the 32-bit pattern -- not a sign-extended `Long`.
        case "<<" | ">>" | ">>>" if bothIntegral =>
          val dist = asL(y).toInt
          x match
            case l: java.lang.Long =>
              val a = l.longValue
              java.lang.Long.valueOf(op match
                case "<<" => a << dist; case ">>" => a >> dist; case _ => a >>> dist)
            case _ =>
              val a = asL(x).toInt
              Int.box(op match
                case "<<" => a << dist; case ">>" => a >> dist; case _ => a >>> dist)
        case "&" | "|" | "^" | "<<" | ">>" | ">>>" if bothIntegral =>
          val (a, b) = (asL(x), asL(y))
          val r = op match
            case "&" => a & b; case "|" => a | b; case "^" => a ^ b
            case "<<" => a << b; case ">>" => a >> b; case ">>>" => a >>> b
          if wide then java.lang.Long.valueOf(r) else Int.box(r.toInt)
        case "+" | "-" | "*" | "/" | "%" if floatResult =>
          val (a, b) = (asD(x).toFloat, asD(y).toFloat)
          java.lang.Float.valueOf(op match
            case "+" => a + b; case "-" => a - b; case "*" => a * b
            case "/" => a / b; case "%" => a % b)
        case "+" | "-" | "*" | "/" | "%" =>
          val (a, b) = (asD(x), asD(y))
          java.lang.Double.valueOf(op match
            case "+" => a + b; case "-" => a - b; case "*" => a * b
            case "/" => a / b; case "%" => a % b)
        case _ => throw new StopInterpretation(em"Interpreter (own implementation): unsupported primitive op $op", pos)

  private def unexpectedTree(tree: Tree): Object =
    throw new StopInterpretation(em"Unexpected tree could not be interpreted: ${tree.toString}${if tree.isEmpty then "\n  (interpreting: " + defStack.take(6).map(_.showLocated).mkString(" <- ") + ")" else ""}", tree.srcPos)

end Interpreter

/** A module value that was never reflectively instantiated -- calls on it are
 *  resolved purely from the callee's symbol/tree, so no backing JVM object is
 *  needed.
 */
/** What `getMethod`/`getDeclaredMethod` answer inside an interpreted macro:
 *  just the method's name. `invoke` later resolves it against the real
 *  `quotes.reflect` API (see `Interpreter#invokeReflectedApi`).
 */
final case class ReflectedApiMethod(name: String, nParams: Int = -1)

/** Stand-in for `Runtime.Version`. */
final case class ReflectedJdkVersion(feature: Int)

/** The `s` pattern extractor of a host `StringContext`. */
final case class StringContextExtractor(sc: scala.StringContext)

/** Stand-in for `ProtectionDomain`/`CodeSource`/`URL` of a class's jar. */
final case class ReflectedCodeLocation(jar: String):
  override def toString: String = "file:/" + jar

private def codeJarName(c: Class[?]): String =
  val version = dotty.tools.dotc.config.Properties.simpleVersionString
  val n = c.getName
  if n.startsWith("dotty.tools.") || n.startsWith("scala.quoted.runtime.") then s"scala3-compiler_3-$version.jar"
  else if n.startsWith("scala.runtime.") || n.startsWith("scala.quoted.") || n.startsWith("scala.annotation.") || n.startsWith("scala.compiletime.") then s"scala3-library_3-$version.jar"
  else "scala-library-2.13.18.jar"

/** Stand-ins for `java.time.Instant`/`Duration` (absent from the Scala Native
 *  javalib this compiler is linked against), enough for macros that time
 *  their own expansion.
 */
final case class FakeInstant(nanos: Long)
final case class FakeDuration(nanos: Long)

case class ModuleValue(moduleClass: Symbol)

/** A same-run object built by interpreting its constructor, instead of by
 *  loading and `invoke`-ing the real compiled constructor.
 */
final class InterpretedInstance(val cls: Symbol, val outerEnv: Map[Symbol, Object])(using Context):
  val fields: mutable.Map[String, Object] = mutable.Map.empty
  /** `Interpreter#bindThis`'s parent type-parameter bindings for this instance, once resolved. */
  private[quoted] var inheritedTypeBindings: List[(Symbol, Type)] | Null = null
  private val clsName: String = cls.name.toString
  override def toString: String =
    val render = InterpretedInstance.render
    if render != null then render(this) else s"$clsName(${fields.mkString(", ")})"
  // A real `case class` gets compiler-generated structural `equals`/
  // `hashCode` (every constructor param compared); a plain class doesn't,
  // keeping ordinary reference identity -- match that distinction here
  // too, rather than one blanket rule for every `InterpretedInstance`.
  // Real code depends on the case-class side of this being genuine,
  // terminating structural equality: cats-parse's own `Parser0#unmap0`
  // rebuilds its parser tree to a fixed point via `if (next == pa) pa else
  // unmap0(next)` (reached through http4s's `uri"..."` literal macro) --
  // under reference identity (the default `AnyRef#equals` this class would
  // otherwise inherit unchanged), every freshly-rebuilt but content-
  // identical instance compares unequal forever, an infinite loop.
  //
  // Only the constructor's own parameters, like the generated `equals`: a case class's other
  // fields (a `var parent` backlink, a `lazy val`'s cache) are not part of its value, and can make
  // the structure cyclic (borer's `AdtTypeNode` links every node to its parent).
  private lazy val caseFieldNames: List[String] = cls.caseAccessors.map(_.name.toString)
  override def equals(other: Any): Boolean = other match
    case that: InterpretedInstance if cls.is(Case) && that.cls == cls =>
      (this eq that) || caseFieldNames.forall(n => this.fields.get(n) == that.fields.get(n))
    case _ => super.equals(other)
  override def hashCode(): Int =
    if cls.is(Case) then caseFieldNames.foldLeft(cls.hashCode)((h, n) => 31 * h + fields.get(n).##)
    else super.hashCode()

/** `InterpretedInstance.fields` keys of an interpreted exception's message and cause. */
val ThrowableMessageField = "<throwable-message>"
val ThrowableCauseField = "<throwable-cause>"

object InterpretedInstance:
  /** Whole-program runs (`Interpreter#runMain`): `toString` of an instance runs its interpreted
   *  `toString`, so host code printing it (`println`, a host `List`'s own `toString`) shows what the
   *  program would. Macro expansion keeps the field dump.
   */
  var render: (InterpretedInstance => String) | Null = null

/** A local `lazy val` slot: `thunk` runs on first read, and its result is cached. */
final class LocalLazyVal(thunk: () => Object):
  private var cached: Object = null
  private var done = false
  def force(): Object =
    if !done then
      cached = thunk()
      done = true
    cached

/** A mutable local (`var`) slot in the interpreter's environment. */
final class InterpretedVar(initial: Object):
  var value: Object = initial

/** A by-name argument (`x: => B`) bound in a call's environment: `thunk`
 *  re-interprets the ORIGINAL argument expression, deferred until (and
 *  every time) the parameter is actually referenced in the callee's body --
 *  never eagerly, and never cached (unlike `InterpretedVar`/a real local
 *  `val`, a by-name parameter re-runs its expression on every read). Without
 *  this, an idiom as common as `reduceLeftIterator(throw new
 *  UnsupportedOperationException("empty.max"))(op)` -- passing a `throw` as
 *  the by-name "value to use if the collection turns out empty" -- would
 *  blow up unconditionally, since evaluating the thunk eagerly to build the
 *  call means running the `throw` whether or not the collection is
 *  actually empty.
 */
final class ByNameArg(thunk: () => Object):
  def force(): Object = thunk()

/** A local `def` recorded in the environment so later calls to it (by name,
 *  within the same block) can be interpreted instead of just returned as a
 *  value the way a local `val` reference would be.
 */
final case class LocalDef(ddef: tpd.DefDef, var closureEnv: Map[Symbol, Object]):
  // A self-recursive local `def`'s own `closureEnv` is mutated (see the
  // call site binding it) to map its own symbol back to *this* `LocalDef`,
  // a deliberate cycle so the def can call itself. The case class's
  // auto-generated `toString` walks `closureEnv` (a plain `Map#toString`),
  // which walks back into this `LocalDef`, forever -- a real
  // `StackOverflowError` seen via any incidental `.toString`/`.show` of an
  // environment containing one (an error message, `mkString`, a debug
  // print). Print just the def's name; nothing here needs the full
  // (cyclic) closure printed anyway.
  override def toString: String = s"LocalDef(${ddef.name})"

/** Interprets `return[label] value` / the enclosing `Labeled(label, ...)` block
 *  it targets -- how dotc lowers matches (among other things) internally.
 */
final case class LabeledReturn(label: Symbol, value: Object) extends Exception(null, null, false, false)

/** `throw expr`: dotc desugars it to `Apply(Ident(defn.throwMethod), List(expr))`
 *  (`<special-ops>.throw`, a synthetic method with no retained/interpretable
 *  body of its own -- see `Definitions#throwMethod`), not a dedicated tree
 *  node. `expr`'s own interpreted value (e.g. an `InterpretedInstance` for
 *  a macro-defined exception class) is never a real `java.lang.Throwable`
 *  a JVM `throw` could raise directly, so wrap it to actually unwind the
 *  interpreter's own call stack; `Try`'s own `case InterpretedThrow(value)`
 *  unwraps it back before matching catch cases against it.
 */
final case class InterpretedThrow(value: Object) extends Exception(null, null, false, false)

/** `sys.exit(status)` in an interpreted program: unwinds to `ScalinoInterpret`, which flushes and exits. */
final case class ProgramExit(status: Int) extends scala.util.control.ControlThrowable

object NonFatalInterpretedException:
  def unapply(ex: Throwable): Option[Throwable] = scala.util.control.NonFatal.unapply(ex)

object Interpreter:
  /** `allMembers` symbols of classpath (not current-run) symbols, for the run in `membersRun`. */
  private var membersRun: AnyRef | Null = null
  private val membersOfRun = new java.util.HashMap[Symbol, List[Symbol]]()
  private def classpathMembers(s: Symbol, compute: => List[Symbol])(using Context): List[Symbol] = synchronized {
    if membersRun ne ctx.run then
      membersOfRun.clear()
      membersRun = ctx.run
    val cached = membersOfRun.get(s)
    if cached != null then cached
    else
      val r = compute
      membersOfRun.put(s, r)
      r
  }

  /** The state of `object`s (their `val`s and `var`s) one `Interpreter` leaves behind. Usually
   *  one per interpreter; the REPL (`ScalinoRepl`) shares one across the interpreters of all its
   *  inputs, so a later line sees the objects earlier lines initialised.
   */
  final class Session:
    val moduleVars: mutable.Map[(Symbol, String), Object] = mutable.Map.empty
    val staticFieldCache: mutable.Map[Symbol, Object] = mutable.Map.empty

  /** The method names `interpretQuotesApi`'s cases test as literals (generated from its source;
   *  keep in step when adding a case).
   */
  private val quotesApiNames: Set[String] = Set(
    "&", "<:<", "=:=", "annotations", "appliedTo", "appliedToArgs",
    "appliedToArgss", "appliedToNone", "appliedToType", "appliedToTypes", "apply", "asExpr",
    "asExprOf", "asTerm", "asType", "baseClasses", "baseType", "betaReduce",
    "body", "byteWrapper", "caseFields", "changeOwner", "charWrapper", "children",
    "classSymbol", "companionClass", "companionModule", "constructor", "copy", "current",
    "dealias", "dealiasKeepOpaques", "declarations", "declaredMethod", "derivesFrom", "doubleWrapper",
    "empty", "end", "endColumn", "endLine", "erasedArgs", "error",
    "errorAndAbort", "throwError", "exists", "explanation", "fieldMembers", "flags", "floatWrapper",
    "forName", "fullName", "getAnnotation", "getBoolean", "getFileName", "getJPath",
    "hasAnnotation", "hasErasedArgs", "hi", "info", "intWrapper", "is",
    "isAliasType", "isClassConstructor", "isClassDef", "isContextFunctionType", "isDefDef", "isDependentFunctionType",
    "isErased", "isErasedFunctionType", "isExprOf", "isFunctionType", "isGiven", "isImplicit",
    "isNoSymbol", "isSingleton", "isTerm", "isTupleN", "isType", "isTypeDef",
    "isTypeParam", "jpath", "leadingTypeParams", "longWrapper", "low", "lower",
    "memberFields", "memberMethods", "memberType", "methodMember", "methodMembers", "moduleClass",
    "name", "newBind", "newBuilder", "newMethod", "newVal", "noSymbol",
    "of", "ofMacroExpansion", "overloaded", "param", "paramNames", "paramSymss",
    "paramTypes", "paramVariance", "params", "paramss", "parents", "path",
    "pos", "primaryConstructor", "reflect", "requiredClass", "requiredMethod", "requiredModule",
    "resType", "returnTpt", "rhs", "seal", "search", "searchIgnoring",
    "select", "shortWrapper", "show", "signature", "simplified", "sourceCode",
    "sourceFile", "spliceOwner", "start", "startColumn", "startLine", "substituteTypes",
    "symbol", "term", "termParamss", "termRef", "termSymbol", "toString",
    "tpe", "tpt", "trailingParamss", "translucentSuperType", "tree", "typeArgs",
    "typeConstructorOf", "typeRef", "typeSymbol", "underlying", "underlyingArgument", "unique",
    "unpickleExprV2", "unpickleTypeV2", "upper", "value", "valueOrAbort", "warning",
    "widen", "widenByName", "widenTermRefByName", "|"
  )

  private val primitiveOpNames: Set[TermName] =
    Set("+", "-", "*", "/", "%", "<", ">", "<=", ">=", "==", "!=", "unary_-", "unary_!",
      "&&", "||", "&", "|", "^", "<<", ">>", ">>>", "unary_~").map(termName)

  // Name sets the intrinsic dispatch tests against, built once rather than on every call.
  private val arrayFactoryNames: Set[String] = Set("Array", "ArraySeq")
  private val boxCompanionNames: Set[String] = Set("Int", "Boolean", "Long", "Double", "Float", "Byte", "Short", "Char", "Unit")
  private val integerLongNames: Set[String] = Set("Integer", "Long")
  private val javaMapClassNames: Set[String] = Set("WeakHashMap", "HashMap", "IdentityHashMap", "LinkedHashMap", "ConcurrentHashMap")
  private val atomicClassNames: Set[String] = Set("AtomicLong", "AtomicInteger", "AtomicBoolean", "AtomicReference")
  private val lambdaTypeMethodsOwners: Set[String] = Set("MethodTypeMethods", "PolyTypeMethods", "TypeLambdaMethods")

  // Cached once, not re-queried on every recursive interpretation step: `sys.env`
  // rebuilds a whole `Map` from the process environment on every call, and while
  // that's cheap enough on a real JVM (`System.getenv()` returns an already-parsed,
  // cached `java.util.Map`) not to matter even hit millions of times, Scala
  // Native's `System.getenv()`/`sys.env` is measured ~7x more expensive per call
  // (a 2,000,000-iteration microbenchmark: ~4.8s on JVM vs ~34.8s on Scala Native) --
  // and this debug gate is checked from ~35 call sites across `interpretTree0`'s own
  // recursive descent, hit on every node of every macro interpretation. Against a
  // real, macro-derivation-heavy project (`~/scala/ape`), re-querying `sys.env` on
  // every step (rather than once here) was severe enough to turn a ~2 minute real
  // compile into one that hadn't finished after 15+ minutes. The env var can't
  // change mid-run, so computing this once is always correct, not just a
  // Scala-Native-specific workaround.
  /** `SCALINO_OUTER_DIAG`: extra diagnostics on some hot paths (`unpickleTypeV2`, outer-instance
   *  binding, the step watchdog). Read once: a native `System.getenv` scans the environment. */
  private[quoted] val outerDiag: Boolean = System.getenv("SCALINO_OUTER_DIAG") != null
  private val debugOn: Boolean = sys.env.contains("SCALINO_INTERP_DEBUG")
  /** `SCALINO_INTERP_DEBUG_FN=name`: only trace while inside an interpreted call of method `name`. */
  private val debugFn: String = sys.env.getOrElse("SCALINO_INTERP_DEBUG_FN", null)
  private[dotc] var debugWindow: Boolean = debugFn == null
  private[dotc] def debugEnabled: Boolean = debugOn && debugWindow
  private[dotc] val debugMatchEnabled: Boolean = sys.env.contains("SCALINO_INTERP_DEBUG_MATCH")

  /** Exception that stops interpretation if some issue is found */
  // `ControlThrowable`, not a plain `Exception`: this is a control-flow
  // signal ("give up interpreting, report this and abort"), never a real
  // exception raised by the program being interpreted -- and per its own
  // doc, `scala.util.control.NonFatal` deliberately does NOT match
  // `ControlThrowable` ("should not normally be caught"). That distinction
  // is load-bearing here, not cosmetic: interpreted STDLIB/library source
  // frequently wraps calls in its own `try { ... } catch { case
  // NonFatal(e) => ... }` (e.g. `scala.sys.SystemProperties#wrapAccess`),
  // and this interpreter's own `Try`-node handling (see `interpretTree0`)
  // matches a catch clause's exception type via `matchesRuntimeType`, which
  // defaults to `true` ("matches") for any type it doesn't specifically
  // recognize -- so a plain-`Exception` `StopInterpretation` raised INSIDE
  // such a `try` used to get silently swallowed by totally unrelated catch
  // clauses (e.g. `case _: AccessControlException => None`), turning a
  // clean "unsupported feature" abort into silently wrong output instead
  // of a compile error. `ControlThrowable` fixes this at the root for
  // every such site at once, instead of needing an explicit rethrow guard
  // at each one.
  class StopInterpretation(val msg: Message, val pos: SrcPos) extends scala.util.control.ControlThrowable

  object Call:
    import tpd.*
    /** Matches an expression that is either a field access or an application
     *  It returns a TermRef containing field accessed or a method reference and the arguments passed to it.
     */
    def unapply(arg: Tree)(using Context): Option[(RefTree, List[List[Tree]])] =
      // Walks the `Apply`/`TypeApply` spine without `Call0`'s per-level `Some` and tuple and the
      // final `reverse`: prepending each group on the way down leaves the innermost one first.
      // `Select(_, apply)` may need `Call0`'s context-function unwrapping: delegate those.
      var t = arg
      var argss: List[List[Tree]] = Nil
      while true do
        t match
          case Apply(f, args) => argss = args :: argss; t = f
          case TypeApply(f, _) => t = f
          case fn: Ident => return Some((tpd.desugarIdent(fn).withSpan(fn.span), argss))
          case fn: Select if fn.name != nme.apply => return Some((fn, argss))
          case _: Select => return Call0.unapply(arg).map((fn, args) => (fn, args.reverse))
          case _ => return None
      None

    private object Call0 {
      def unapply(arg: Tree)(using Context): Option[(RefTree, List[List[Tree]])] = arg match {
        case Select(Call0(fn, args), nme.apply) if defn.isContextFunctionType(fn.tpe.widenDealias.finalResultType) =>
          Some((fn, args))
        case fn: Ident => Some((tpd.desugarIdent(fn).withSpan(fn.span), Nil))
        case fn: Select => Some((fn, Nil))
        case Apply(f @ Call0(fn, argss), args) => Some((fn, args :: argss))
        case TypeApply(Call0(fn, argss), _) => Some((fn, argss))
        case _ => None
      }
    }
  end Call

  enum ClassOrigin:
    case Classpath, Source

  object MissingClassValidInCurrentRun {
    def unapply(targetException: Throwable)(using Context): Option[(Symbol, ClassOrigin)] = {
      if !ctx.compilationUnit.isSuspendable then None
      else targetException match
        case _: NoClassDefFoundError | _: ClassNotFoundException =>
          val message = targetException.getMessage
          if message eq null then None
          else
            val className = message.replace('/', '.')
            val sym =
              if className.endsWith(str.MODULE_SUFFIX) then
                staticRef(className.stripSuffix(str.MODULE_SUFFIX).toTermName).symbol.moduleClass
              else
                staticRef(className.toTypeName).symbol
            if sym.isDefinedInBinary then
              // i.e. the associated file is `.tasty`, if the macro classloader is not able to find the class,
              // possibly it indicates that it comes from a pipeline-compiled dependency.
              Some((sym, ClassOrigin.Classpath))
            else if sym.isDefinedInCurrentRun || (sym.exists && !sym.srcPos.span.exists) then
              // If the symbol does not a a position we assume that it came from the current run and it has an error
              Some((sym, ClassOrigin.Source))
            else
              None
        case _ => None
    }
  }

  def suspendOnMissing(sym: Symbol, origin: ClassOrigin, pos: SrcPos)(using Context): Nothing =
    if origin == ClassOrigin.Classpath then
      throw StopInterpretation(
          em"""Macro code depends on ${sym.showLocated} found on the classpath, but could not be loaded while evaluating the macro.
              |  This is likely because class files could not be found in the classpath entry for the symbol.
              |
              |  A possible cause is if the origin of this symbol was built with pipelined compilation;
              |  in which case, this problem may go away by disabling pipelining for that origin.
              |
              |  $sym is defined in file ${sym.associatedFile}""", pos)
    else if ctx.settings.YnoSuspendedUnits.value then
      throw StopInterpretation(em"suspension triggered by a dependency on missing ${sym.showLocated} not allowed with -Yno-suspended-units", pos)
    else
      ctx.compilationUnit.suspend(i"suspension triggered by a dependency on missing ${sym.showLocated}") // this throws a SuspendException
