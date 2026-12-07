package dotty.tools.dotc
package core

/** A handful of `Symbol` extension methods originally defined alongside
 *  `backend.jvm.DottyBackendInterface.symExtensions`, used outside
 *  `backend/jvm` too (`SymbolLoaders.scala`, `profile/Profiler.scala`,
 *  `transform/TreeChecker.scala`). Extracted to its own file, verbatim,
 *  so those callers don't need `backend.jvm` at all -- that package's
 *  `org.scala-lang.modules:scala-asm` dependency has no Scala Native
 *  cross-build, so `backend/jvm` is excluded entirely from this reduced
 *  source set (see docs/findings.md's "frontend-only smoke test" scoping).
 *  `backend.jvm.DottyBackendInterface`'s own `symExtensions` (identical
 *  body) still exists for that package's own internal use.
 */
object SymExtensions {
  import Contexts.*
  import Types.*
  import Symbols.*
  import Phases.*
  import Decorators.em
  import StdNames.nme
  import NameKinds.{LazyBitMapName, LazyLocalName}
  import Flags.*

  given symExtensions: AnyRef with
    extension (sym: Symbol)

      def isInterface(using Context): Boolean = sym.is(PureInterface) || sym.is(Trait)

      def isStaticConstructor(using Context): Boolean = (sym.isStaticMember && sym.isClassConstructor) || (sym.name eq nme.STATIC_CONSTRUCTOR)

      /** Fields of static modules will be static at backend
       *
       *  Note that lazy val encoding assumes bitmap fields are non-static.
       *  See also `genPlainClass` in `backend.jvm.BCodeSkelBuilder.scala`.
       *
       *  TODO: remove the special handing of `LazyBitMapName` once we swtich to
       *        the new lazy val encoding: https://github.com/scala/scala3/issues/7140
       */
      private def isStaticModuleField(using Context): Boolean =
        sym.owner.isStaticModuleClass && sym.isField && !sym.name.is(LazyBitMapName) && !sym.name.is(LazyLocalName)

      def isStaticMember(using Context): Boolean =
        // guard against no symbol cause this code is executed to select which call type(static\dynamic) to use to call array.clone
        (sym ne NoSymbol) &&
        (sym.is(JavaStatic) || sym.isScalaStatic || sym.isStaticModuleField)

      /**
      * True for module classes of modules that are top-level or owned only by objects. Module classes
      * for such objects will get a MODULE$ flag and a corresponding static initializer.
      */
      def isStaticModuleClass(using Context): Boolean =
        sym.is(Module) && {
          // scalac uses atPickling here
          // this would not work if modules are created after pickling
          // for example by specialization
          val original = toDenot(sym).initial
          val validity = original.validFor
          atPhase(validity.lastPhaseId) {
            toDenot(sym).isStatic
          }
        }

      def originalLexicallyEnclosingClass(using Context): Symbol =
        // used to populate the EnclosingMethod attribute.
        // it is very tricky in presence of classes(and anonymous classes) defined inside supper calls.
        if (sym.exists) {
          val validity = toDenot(sym).initial.validFor
          atPhase(validity.lastPhaseId) {
            toDenot(sym).lexicallyEnclosingClass
          }
        } else NoSymbol

      /**
      * True for module classes of package level objects. The backend will generate a mirror class for
      * such objects.
      */
      def isTopLevelModuleClass(using Context): Boolean =
        sym.is(ModuleClass) &&
        atPhase(flattenPhase) {
          toDenot(sym).owner.is(PackageClass)
        }

      def javaSimpleName(using Context): String = toDenot(sym).name.mangledString
      def javaClassName(using Context): String = toDenot(sym).fullName.mangledString
      def javaBinaryName(using Context): String = javaClassName.replace('.', '/')

    end extension

  end symExtensions
}
