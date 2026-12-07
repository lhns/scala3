package dotty.tools.dotc
package transform

import ast.tpd
import ast.Trees.*
import config.Printers.macroAnnot as debug
import core.Annotations.*
import core.Contexts.*
import core.Decorators.*
import core.DenotTransformers.DenotTransformer
import core.Flags.*
import core.MacroClassLoader
import core.Symbols.*
import core.Types.*
import quoted.*
import util.SrcPos

object MacroAnnotations:

  import tpd.*

  extension (annot: Annotation)
    /** Is this an annotation that implements `scala.annation.MacroAnnotation` */
    def isMacroAnnotation(using Context): Boolean =
      annot.symbol.exists &&
      annot.tree.symbol.maybeOwner.derivesFrom(defn.MacroAnnotationClass)
  end extension

  extension (sym: Symbol)
    /** Is this symbol annotated with an annotation that implements `scala.annation.MacroAnnotation` */
    def hasMacroAnnotation(using Context): Boolean =
      sym.getAnnotation(defn.MacroAnnotationClass).isDefined
  end extension

  /** Expands every macro annotation that is on this tree.
   *  Returns a list with transformed definition and any added definitions.
   */
  def expandAnnotations(tree: MemberDef, companion: Option[MemberDef])(using Context): (List[MemberDef], Option[MemberDef]) =
    if !tree.symbol.hasMacroAnnotation then
      (List(tree), companion)
    else if tree.symbol.is(ModuleVal) then
      // only module classes are transformed
      (List(tree), companion)
    else if tree.symbol.isType && !tree.symbol.isClass then
      report.error("macro annotations are not supported on type", tree)
      (List(tree), companion)
    else
      debug.println(i"Expanding macro annotations of:\n$tree")
      val macroInterpreter = new Interpreter(tree.srcPos, MacroClassLoader.fromContext)

      val prefixedTrees = List.newBuilder[MemberDef]

      // Apply all macro annotation to `tree` and collect new definitions in order
      val unprocessed = (tree, companion, List.empty[MemberDef])
      val (transformedTree, transformedCompanion, suffixed) =
        tree.symbol.annotations.foldLeft(unprocessed): (lastResult, annot) =>
          if annot.isMacroAnnotation then
            val (tree, companion, suffixed) = lastResult
            debug.println(i"Expanding macro annotation: ${annot}")
            // Interpret call to `new myAnnot(..).transform(using <Quotes>)(<tree>, <companion>)`
            val (transformedTrees, transformedCompanion) = callMacro(macroInterpreter, tree, companion, annot)
            // Establish the trees order and check the integrity of the trees
            transformedTrees.span(_.symbol != tree.symbol) match
              case (newPrefixed, newTree :: newSuffixed) =>
                // Check the integrity of the generated trees
                for prefixedTree <- newPrefixed do checkMacroDef(prefixedTree, tree, annot)
                for suffixedTree <- newSuffixed do checkMacroDef(suffixedTree, tree, annot)
                for tcompanion <- transformedCompanion do TreeChecker.checkMacroGeneratedTree(companion.get, tcompanion)
                TreeChecker.checkMacroGeneratedTree(tree, newTree)
                prefixedTrees ++= newPrefixed
                (newTree, transformedCompanion, newSuffixed ::: suffixed)
              case (_, Nil) =>
                report.error(i"Transformed tree for ${tree.symbol} was not return by `(${annot.tree}).transform(..)` during macro expansion", annot.tree.srcPos)
                lastResult
          else
            lastResult
      end val

      // Complete the list of transformed/generated definitions
      val result = prefixedTrees.result() ::: transformedTree :: suffixed
      debug.println(result.map(_.show).mkString("expanded to:\n", "\n", ""))
      (result, transformedCompanion)
  end expandAnnotations

  /** Interpret the code `new annot(..).transform(using <Quotes(ctx)>)(<tree>, <companion>)`
   *
   *  Deliberately unsupported on this toolchain: real support needs either
   *  reflectively invoking the annotation's own compiled `transform` method
   *  (`scala.reflect.Selectable.reflectiveSelectable`, backed by
   *  `java.lang.reflect.Method#invoke` -- unavailable in a closed-world AOT
   *  target; see docs/findings.md "Blocker C") or extending this project's
   *  own reflection-free tree interpreter (already used for ordinary
   *  inline/quote macros) to cover macro-*annotation* invocation too, which
   *  hasn't been done. Macro annotations remain an experimental, rarely-used
   *  Scala 3 feature, so this reports a clear error instead of attempting
   *  either.
   */
  private def callMacro(interpreter: Interpreter, tree: MemberDef, companion: Option[MemberDef], annot: Annotation)
                       (using Context): (List[MemberDef], Option[MemberDef]) =
    report.error(
      i"Macro annotation `$annot` cannot be expanded: macro annotations are not supported by this toolchain.",
      annot.tree)
    (List(tree), companion)
  end callMacro

  /** Check that this tree can be added by the macro annotation */
  private def checkMacroDef(newTree: DefTree, annotatedTree: Tree, annot: Annotation)(using Context) =
    TreeChecker.checkMacroGeneratedTree(annotatedTree, newTree)
    val sym = newTree.symbol
    val annotated = annotatedTree.symbol
    if sym.isType && !sym.isClass then
      report.error(i"macro annotation cannot return a `type`. $annot tried to add $sym", annot.tree)
    else if sym.owner != annotated.owner && !(annotated.owner.isPackageObject && (sym.isClass || sym.is(Module)) && sym.owner == annotated.owner.owner) then
      report.error(i"macro annotation $annot added $sym with an inconsistent owner. Expected it to be owned by ${annotated.owner} but was owned by ${sym.owner}.", annot.tree)
    else if annotated.isClass && annotated.owner.is(Package) /*&& !sym.isClass*/ then
      report.error(i"macro annotation can not add top-level ${sym.showKind}. $annot tried to add $sym.", annot.tree)
  end checkMacroDef

  /** Enter the symbols generated by MacroAnnotations */
  def enterMissingSymbols(tree: MemberDef, phase: DenotTransformer)(using Context) = new TreeTraverser {
    def traverse(tree: tpd.Tree)(using Context): Unit = tree match
      case tdef @ TypeDef(_, template: Template) =>
        val isSymbolInDecls = atNextPhase(tdef.symbol.asClass.info.decls.toList.toSet)
        for tree <- template.body if tree.isDef do
          if tree.symbol.owner != tdef.symbol then
            report.error(em"Macro added a definition with the wrong owner - ${tree.symbol.owner} - ${tdef.symbol} in ${tree.source}", tree.srcPos)
          else if !isSymbolInDecls(tree.symbol) then
            tree.symbol.enteredAfter(phase)
        traverseChildren(tree)
      case _ => traverseChildren(tree)
  }.traverse(tree)

end MacroAnnotations
