package dotty.tools.pc

import java.net.URI
import java.nio.file.Paths

import scala.jdk.CollectionConverters.*
import scala.meta.internal.pc.DefinitionResultImpl
import scala.meta.pc.DefinitionResult
import scala.meta.pc.OffsetParams
import scala.meta.pc.SymbolSearch

import dotty.tools.dotc.ast.NavigateAST
import dotty.tools.dotc.ast.tpd.*
import dotty.tools.dotc.ast.untpd
import dotty.tools.dotc.core.Contexts.Context
import dotty.tools.dotc.core.Flags.{Exported, ModuleClass}
import dotty.tools.dotc.core.Symbols.*
import dotty.tools.dotc.interactive.Interactive
import dotty.tools.dotc.interactive.Interactive.Include
import dotty.tools.dotc.interactive.InteractiveDriver
import dotty.tools.dotc.util.SourceFile
import dotty.tools.dotc.util.SourcePosition
import dotty.tools.dotc.util.Spans.{NoSpan, Span}
import dotty.tools.pc.utils.InteractiveEnrichments.*

import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.{Position, Range}

class PcDefinitionProvider(
    driver: InteractiveDriver,
    params: OffsetParams,
    search: SymbolSearch
):

  def definitions(): DefinitionResult =
    definitions(findTypeDef = false)

  def typeDefinitions(): DefinitionResult =
    definitions(findTypeDef = true)

  private def definitions(findTypeDef: Boolean): DefinitionResult =
    val uri = params.uri().nn
    val text = params.text().nn
    val filePath = Paths.get(uri)
    driver.run(
      uri,
      SourceFile.virtual(filePath.toString, text)
    )

    val pos = driver.sourcePosition(params)
    val path =
      Interactive.pathTo(driver.openedTrees(uri), pos)(using driver.currentCtx)

    val unit = driver.currentCtx.run.nn.units.head
    val newctx = driver.currentCtx.fresh.setCompilationUnit(unit)
    val indexedContext = IndexedContext(pos, path, newctx)
    import indexedContext.ctx
    val result =
      if findTypeDef then findTypeDefinitions(path, pos, indexedContext, uri)
      else findDefinitions(path, pos, indexedContext, uri)

    if result.locations().nn.isEmpty() then fallbackToUntyped(pos, uri)(using ctx)
    else result
  end definitions

  /** Some nodes might disapear from the typed tree, since they are mostly used
   *  as syntactic sugar. In those cases we check the untyped tree and try to
   *  get the symbol from there, which might actually be there, because these
   *  are the same nodes that go through the typer.
   *
   *  This will happen for:
   *    - `.. derives Show`
   *  @param unit compilation unit of the file
   *  @param pos cursor position
   *  @return definition result
   */
  private def fallbackToUntyped(pos: SourcePosition, uri: URI)(
      using ctx: Context
  ) =
    def untpdSymbols(span: Span) = NavigateAST
      .untypedPath(span)
      .collect { case t: untpd.Tree => t }
      .headOption.map(_.symbol).toList.filter(_.exists)

    // On the first character of an identifier (a click on its first letter), the untyped path
    // ends at the enclosing tree, e.g. the template for `derives Show`: look one character in.
    val content = pos.source.content()
    val start = pos.span.start
    val onIdentStart =
      start + 1 < content.length && Character.isUnicodeIdentifierStart(content(start)) &&
        (start == 0 || !Character.isUnicodeIdentifierPart(content(start - 1)))
    val symbols = untpdSymbols(pos.span) match
      case Nil if onIdentStart => untpdSymbols(Span(start + 1))
      case syms => syms
    definitionsForSymbols(symbols, uri, pos)

  private def findDefinitions(
      path: List[Tree],
      pos: SourcePosition,
      indexed: IndexedContext,
      uri: URI
  ): DefinitionResult =
    import indexed.ctx
    definitionsForSymbols(
      MetalsInteractive.enclosingSymbols(path, pos, indexed),
      uri,
      pos
    )

  private def findTypeDefinitions(
      path: List[Tree],
      pos: SourcePosition,
      indexed: IndexedContext,
      uri: URI
  ): DefinitionResult =
    import indexed.ctx
    val enclosing = path.expandRangeToEnclosingApply(pos)
    val typeSymbols = MetalsInteractive
      .enclosingSymbolsWithExpressionType(enclosing, pos, indexed)
      .map { case (_, tpe, _) =>
        tpe.typeSymbol
      }
    typeSymbols match
      case Nil =>
        path.headOption match
          case Some(value: Literal) =>
            definitionsForSymbols(List(value.typeOpt.widen.typeSymbol), uri, pos)
          case _ => DefinitionResultImpl.empty
      case _ =>
        definitionsForSymbols(typeSymbols, uri, pos)

  private def definitionsForSymbols(
      symbols: List[Symbol],
      uri: URI,
      pos: SourcePosition
  )(using ctx: Context): DefinitionResult =
    semanticSymbolsSorted(symbols) match
      case Nil => DefinitionResultImpl.empty
      case syms @ ((_, headSym) :: _) =>
        val locations = syms.flatMap:
          case (sym, semanticdbSymbol) =>
            locationsForSymbol(sym, semanticdbSymbol, uri, pos)
        DefinitionResultImpl(headSym, locations.asJava)

  private def locationsForSymbol(
      symbol: Symbol,
      semanticdbSymbol: String,
      uri: URI,
      pos: SourcePosition
  )(using ctx: Context): List[Location] =
    val isLocal = symbol.source == pos.source
    if isLocal then
      val trees = driver.openedTrees(uri)
      val include = Include.definitions | Include.local
      val (exportedDefs, otherDefs) =
        Interactive.findTreesMatching(trees, include, symbol)
          .partition(_.tree.symbol.is(Exported))
      otherDefs.headOption.orElse(exportedDefs.headOption).collect:
        case srcTree if srcTree.namePos.exists =>
          new Location(params.uri().toString(), srcTree.namePos.toLsp)
      .toList
    else
      // Classpath symbol (stdlib or a dependency jar). `Symbol.source`
      // (patches/scala3-0014) transparently upgrades to a real on-disk file
      // extracted from the jar's sibling `-sources.jar` when one exists --
      // when it does, `symbol.sourcePos` carries real, usable offsets into
      // that file (same source text the library was built from), so build a
      // `Location` from it directly instead of going through `search`
      // (`SymbolSearch`, always `EmptySymbolSearch` on this backend -- see
      // lsp-shim/PcLanguageServer.scala -- which would otherwise silently
      // drop every classpath symbol).
      val upgraded = symbol.source
      val fromJarSources =
        if upgraded.exists && upgraded != pos.source then
          val symPos = symbol.sourcePos
          // In-memory `jar:file:///x-sources.jar!/pkg/X.scala` virtual file
          // (patches/scala3-0014): its path IS the URI to report.
          val uriStr = upgraded.file.path
          if !symPos.exists then Nil
          else if uriStr.startsWith("jar:") then List(new Location(uriStr, symPos.toLsp))
          else
            // A jar source the editor has open is compiled as a regular
            // buffer (virtual `file:` path from the LSP shim), which makes
            // its symbols shadow the classpath ones: `Predef.println`'s
            // source is then that virtual file, not the `jar:` entry. Report
            // it as a `file:` URI; the shim maps it back to the `jar:` URI.
            scala.util.Try(java.nio.file.Paths.get(uriStr).toUri.toString).toOption
              .map(u => new Location(u, symPos.toLsp)).toList
        else Nil
      if fromJarSources.nonEmpty then fromJarSources
      else
        val fromJavalibNative = javalibNativeSourceFallback(symbol)
        if fromJavalibNative.nonEmpty then fromJavalibNative
        else
          val fromProject = projectSourceFallback(symbol)
          if fromProject.nonEmpty then fromProject
          else search.definition(semanticdbSymbol, uri).asScala.toList

  /** A symbol defined in a project source file the editor has not opened:
   *  `-Ylogical-package-loading` resolves it from the source path, but no
   *  tree is retained for it, so `Symbol.source`/`sourcePos` can come back
   *  empty and the branches above find nothing. Complete the symbol, then
   *  locate it through its associated file and own span.
   */
  private def projectSourceFallback(symbol: Symbol)(using ctx: Context): List[Location] =
    try
      symbol.ensureCompleted()
      val file = symbol.associatedFile
      if file == null || file.file == null then Nil
      else
        val name = file.name
        if !(name.endsWith(".scala") || name.endsWith(".java")) then Nil
        else
          val uriStr = file.file.toPath.toUri.toString
          val sf = ctx.getSource(file)
          // The file was never typed, so the symbol has no span: find its
          // declaration by name in the text instead, falling back to the top.
          val span =
            if symbol.span.exists then symbol.span
            else
              val declName = java.util.regex.Pattern.quote(symbol.name.toString.stripSuffix("$"))
              val decl = java.util.regex.Pattern.compile(
                s"\\b(?:object|class|trait|enum|def|val|var|type|given)\\s+(?:`)?($declName)\\b")
              val m = decl.matcher(new String(sf.content()))
              if m.find() then Span(m.start(1)) else NoSpan
          val range =
            if span.exists then sf.atSpan(span).toLsp
            else new Range(new Position(0, 0), new Position(0, 0))
          List(new Location(uriStr, range))
    catch case scala.util.control.NonFatal(_) => Nil

  /** `java.*` symbols (java.lang.Object, java.util.ArrayList, ...) typecheck
   *  against `dist/java.base.jar` -- real OpenJDK-compiled classfiles fed to
   *  dotc via `-javabootclasspath` so it has *something* to bootstrap its
   *  core symbol table from (see build/02-build-java-base.sh). Those
   *  classfiles carry no TASTY/Scala pickling at all, so `symbol.source`
   *  (the `fromJarSources` case above, patches/scala3-0014/0018) never finds
   *  anything for them -- there is no pickled path to upgrade from in the
   *  first place. Scala Native's own real reimplementation of these classes
   *  (source for what actually gets linked into a native binary, NOT what
   *  dotc typechecks against -- that's javalib_native0.5_3.jar, .nir-only,
   *  never consulted by the frontend either) DOES ship real .scala sources
   *  in its own sibling `-sources.jar`, keyed by the exact same
   *  package/top-level-class-name scheme as java.base.jar's own class
   *  files, just with a ".scala" extension instead of ".java" -- so for a
   *  `java.*` symbol specifically, look there instead.
   *
   *  Deliberately NOT implemented via `Symbol.source`/`CompilationUnitInfo`
   *  (unlike the TASTY case): that machinery runs on every single symbol
   *  touched by the compiler, including during `Definitions.init`'s
   *  performance-critical, very-early bootstrap of `java.lang.Object`/
   *  `Class`/`String`/etc, which self-hosted `scalino-dotc`'s docs already
   *  flag as EXTREMELY hot (see `Symbol.source`'s own profiling comment).
   *  This lives entirely in the LSP request path instead -- it only ever
   *  runs once, lazily, when an editor actually asks for a `java.*`
   *  symbol's definition, never during ordinary compilation.
   */
  private def javalibNativeSourceFallback(symbol: Symbol)(using ctx: Context): List[Location] =
    try
      val file = symbol.associatedFile
      val backedByJavaBase =
        file != null && file.enclosing.exists(_.name == "java.base.jar")
      if !backedByJavaBase then Nil
      else
        val cp = ctx.settings.classpath.value
        val javalibJarPath = cp.split(java.io.File.pathSeparatorChar).find { p =>
          val n = new java.io.File(p).getName
          n.startsWith("javalib_native") && n.endsWith(".jar") && !n.endsWith("-sources.jar")
        }
        javalibJarPath match
          case None => Nil
          case Some(jarPathStr) =>
            val jarPath = java.nio.file.Paths.get(jarPathStr)
            val sourcesJarPath = jarPath.resolveSibling(
              jarPath.getFileName.toString.stripSuffix(".jar") + "-sources.jar"
            )
            if !java.nio.file.Files.exists(sourcesJarPath) then Nil
            else
              val top = symbol.topLevelClass
              val pkg = top.owner.fullName.toString
              val entryName =
                (if pkg.isEmpty then "" else pkg.replace('.', '/') + "/") + top.name.toString + ".scala"
              val zf = new java.util.zip.ZipFile(sourcesJarPath.toFile)
              try
                Option(zf.getEntry(entryName)) match
                  case None => Nil
                  case Some(_) =>
                    // No pickled/classfile position to point at (see the
                    // doc comment above) -- opening the right file at its
                    // top beats not opening anything.
                    List(new Location(
                      "jar:" + sourcesJarPath.toUri.toString + "!/" + entryName,
                      new Range(new Position(0, 0), new Position(0, 0))
                    ))
              finally zf.close()
    catch case scala.util.control.NonFatal(_) => Nil

  def semanticSymbolsSorted(
      syms: List[Symbol]
  )(using ctx: Context): List[(Symbol, String)] =
    syms
      .collect {
        case sym if sym.exists =>
          // in case of having the same type and teerm symbol
          // term comes first
          // used only for ordering symbols that come from `Import`
          val termFlag =
            if sym.is(ModuleClass) then sym.sourceModule.isTerm
            else sym.isTerm
          (termFlag, sym.sourceSymbol, SemanticdbSymbols.symbolName(sym))
      }
      .sortBy { case (termFlag, _, name) => (termFlag, name) }
      .map(_.tail)

end PcDefinitionProvider
