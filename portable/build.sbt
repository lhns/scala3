import sbtcrossproject.CrossPlugin.autoImport.*
import org.scalajs.linker.interface.{CheckedBehavior, ModuleKind}

// Sub-build, independent of scala3's main build: dotc (+ Scala Native's nscplugin, Scala.js IR)
// from the repo's own sources, cross-compiled to JVM / Scala.js / Scala Native.
// Source selection mirrors scalino's build/selfhost/gen-file-list.sh.

// The version of this checkout's compiler sources and of the published compiler that builds them
// (test/fetch-jars.sh reads it from here). The Scala.js and Scala Native versions are the sbt plugins'.
val dotcVersion = "3.10.0"

ThisBuild / scalaVersion := dotcVersion
ThisBuild / organization := "org.scala-lang.portable"
ThisBuild / version := s"$dotcVersion-portable"

val SourceDeps = config("sourcedeps").hide

val repoRoot = file("..").getCanonicalFile
val vendorDir = file(".").getCanonicalFile
val miniPhaseTable = file("target/generated/MiniPhaseOverrides.scala").getAbsoluteFile

// The exclusions of scalino gen-file-list.sh, applied to compiler/src.
def keepSource(f: File): Boolean = {
  val p = f.getPath.replace(java.io.File.separatorChar, '/')
  val n = f.getName
  n.endsWith(".scala") &&
  !Seq(
    "/dotty/tools/backend/jvm/", "/dotty/tools/debug/", "/dotty/tools/dotc/decompiler/",
    "/dotty/tools/dotc/semanticdb/", "/dotty/tools/scripting/"
  ).exists(p.contains) &&
  !Set(
    "Properties.scala", // replaced by the generated copy, see compilerProperties below
    "MainGenericCompiler.scala", "ClasspathFromClassloader.scala", "ExtractAPI.scala",
    "ShowAPI.scala", "APIUtils.scala", "ThunkHolder.scala", "ProfiledThreadPool.scala"
  ).contains(n) &&
  // IDE support (dotty.tools.dotc.interactive): only the logical-package classpath helpers are used by the batch compiler
  !(p.contains("/dotty/tools/dotc/interactive/") && !n.startsWith("Logical") && n != "ParsedLogicalPackage.scala") &&
  !p.endsWith("/dotty/tools/dotc/util/Signatures.scala") // signature help, IDE only
}

// The contents of dotc's compiler.properties (same keys as the published scala3-compiler jar).
val compilerProperties = Seq(
  "version.number" -> dotcVersion,
  "maven.version.number" -> dotcVersion,
  "git.hash" -> "portable",
  "copyright.string" -> "Copyright 2002-2026, LAMP/EPFL"
)

val genMiniPhaseOverrides = taskKey[File]("Generate the MiniPhase override table from compilerJVM's classes")

lazy val tools = project.in(file("tools"))
  .settings(
    crossPaths := false,
    autoScalaLibrary := false,
    Compile / unmanagedSourceDirectories := Seq(baseDirectory.value),
    Compile / unmanagedSources / includeFilter := "*.java"
  )

// JDK classes that Scala.js's javalib lacks, backed by Node's synchronous APIs (see javalib-node/).
lazy val javalibNode = project.in(file("javalib-node"))
  .enablePlugins(ScalaJSPlugin)
  .settings(
    scalacOptions ++= Seq("-language:implicitConversions", "-deprecation")
  )

lazy val compiler = crossProject(JVMPlatform, JSPlatform, NativePlatform)
  .crossType(CrossType.Full)
  .in(file("compiler"))
  .settings(
    Compile / unmanagedSourceDirectories ++= Seq(
      repoRoot / "compiler/src",
      repoRoot / "tasty/src",
      repoRoot / "interfaces/src",
      vendorDir / "vendor/scala-native/nscplugin/src/main/scala-3",
      // the CompilerCompat dir covering SCALA_VERSION (gen-file-list.sh picks it by version range)
      vendorDir / "vendor/scala-native/nscplugin/src/main/scala-between_3.10.0_3.10.0",
      vendorDir / "vendor/scala-native/nir/src/main/scala",
      vendorDir / "vendor/scala-native/util/src/main/scala"
    ),
    Compile / unmanagedSources / includeFilter := "*.scala",
    Compile / unmanagedSources := (Compile / unmanagedSources).value.filter(keepSource),
    // The Scala.js IR, which backend/sjs emits against as dotty.tools.sjs.ir: unpacked from the published
    // sources and renamed, as project/Build.scala does; SHA1.scala is replaced (see vendor/README.md).
    ivyConfigurations += SourceDeps,
    libraryDependencies +=
      ("org.scala-js" % "scalajs-ir_2.13" % scalaJSVersion % SourceDeps).classifier("sources").intransitive(),
    Compile / sourceGenerators += Def.task {
      val jar = update.value
        .select(configurationFilter(SourceDeps.name), moduleFilter(), artifactFilter(classifier = "sources"))
        .headOption.getOrElse(sys.error("could not fetch the scalajs-ir sources"))
      val out = (Compile / sourceManaged).value / "scalajs-ir-src"
      IO.delete(out)
      val files = IO.unzip(jar, out, "*.scala").toSeq.sortBy(_.getPath)
      files.foreach { f =>
        val text =
          if (f.getName == "SHA1.scala") IO.read(vendorDir / "vendor/scalajs-ir/SHA1.scala")
          else IO.read(f).replace("org.scalajs.ir", "dotty.tools.sjs.ir")
        IO.write(f, text)
      }
      files
    }.taskValue,
    // referenced by nir's Versions.scala; scala-native generates it with sbt-buildinfo
    Compile / sourceGenerators += Def.task {
      val out = (Compile / sourceManaged).value / "ScalaNativeBuildInfo.scala"
      IO.write(out,
        s"""package scala.scalanative.nir
           |object ScalaNativeBuildInfo {
           |  val version: String = "$nativeVersion"
           |  val scalaVersion: String = "$dotcVersion"
           |}
           |""".stripMargin)
      Seq(out)
    }.taskValue,
    // dotc reads its version from a `compiler.properties` classpath resource, which Scala.js lacks and
    // Scala Native would need --embed-resources for. Instead, generate dotty.tools.dotc.config.Properties
    // from the repo's own source with the resource lookup replaced by these constants.
    Compile / sourceGenerators += Def.task {
      val src = repoRoot / "compiler/src/dotty/tools/dotc/config/Properties.scala"
      val load =
        """    val stream = pickJarBasedOn.getResourceAsStream(propFilename)
          |    if (stream ne null)
          |      quietlyDispose(props.load(stream), stream.close)
          |""".stripMargin
      val consts = compilerProperties.map { case (k, v) => s"""    props.setProperty("$k", "$v")""" }
        .mkString("", "\n", "\n")
      val text = IO.read(src).replace("\r\n", "\n")
      require(text.contains(load), s"$src changed: cannot replace the compiler.properties lookup")
      val out = (Compile / sourceManaged).value / "dotty/tools/dotc/config/Properties.scala"
      IO.write(out, text.replace(load, consts))
      Seq(out)
    }.taskValue,
    // compiler/src is written for -Yexplicit-nulls; nscplugin, nir and the patches are not.
    // (scalino also passes -Yretain-trees for its NIR build; not needed to compile.)
    scalacOptions ++= Seq(
      "-Yexplicit-nulls", "-language:unsafeNulls", "-language:implicitConversions",
      // Warnings are shown for this build's own sources (portable/, HostCompat) and silenced for
      // vendored, generated and imported compiler sources, which are kept close to their origin.
      "-Wconf:src=/portable/vendor/.*:silent",
      "-Wconf:src=/src_managed/.*:silent",
      "-Wconf:src=/(tasty|interfaces)/src/.*:silent",
      "-Wconf:src=/compiler/src/(?!dotty/tools/dotc/util/HostCompat).*:silent"
    )
  )
  .jvmSettings(
    Compile / mainClass := Some("dotty.tools.dotc.Main"),
    // Bootstrap: the first compile uses an empty table (like scalino's 02a); run
    // `genMiniPhaseOverrides`, then compile again for the real one.
    Compile / sourceGenerators += Def.task {
      val out = (Compile / sourceManaged).value / "MiniPhaseOverrides.scala"
      if (miniPhaseTable.exists) IO.copyFile(miniPhaseTable, out)
      else IO.write(out,
        """package dotty.tools.dotc.transform
          |object MiniPhaseOverrides {
          |  val declaredMethodNames: Map[String, Set[String]] = Map.empty
          |}
          |""".stripMargin)
      Seq(out)
    }.taskValue
  )
  .jsConfigure(_.dependsOn(javalibNode))
  .jsSettings(
    // The JVM/Native HostCompat and util.concurrent use threads and class loaders; the JS ones are under compiler/js/.
    Compile / unmanagedSources := (Compile / unmanagedSources).value.filterNot { f =>
      val p = f.getPath.replace(java.io.File.separatorChar, '/')
      Seq("HostCompat", "concurrent").exists(n => p.contains(s"/compiler/src/dotty/tools/dotc/util/$n.scala"))
    },
    Compile / sourceGenerators += Def.task {
      val out = (Compile / sourceManaged).value / "JsBuildInfo.scala"
      val libVersion = scalaVersion.value
      IO.write(out,
        s"""package dotty.tools.dotc.util
           |object JsBuildInfo {
           |  /** `scala.util.Properties.versionNumberString` of the standard library (from 3.8 on it is versioned like Scala 3). */
           |  val scalaLibraryVersion: String = "$libVersion"
           |}
           |""".stripMargin)
      Seq(out)
    }.taskValue,
    // java.lang.ref.* and SecureRandom: published for 2.13 only, usable from Scala 3.
    libraryDependencies ++= Seq(
      "org.scala-js" % "scalajs-weakreferences_sjs1_2.13" % "1.0.0",
      "org.scala-js" % "scalajs-java-securerandom_sjs1_2.13" % "1.0.0"
    ),
    scalaJSUseMainModuleInitializer := true,
    // a path without the Scala version in it, for js/launcher/dotc.js
    Compile / fastLinkJS / scalaJSLinkerOutputDirectory := baseDirectory.value / "target/fastopt",
    Compile / mainClass := Some("dotty.tools.portable.PortableDotcMain"),
    scalaJSLinkerConfig ~= {
      _.withModuleKind(ModuleKind.CommonJSModule)
        .withSemantics(_.withAsInstanceOfs(CheckedBehavior.Compliant)
          .withArrayIndexOutOfBounds(CheckedBehavior.Compliant)
          .withArrayStores(CheckedBehavior.Compliant)
          .withNegativeArraySizes(CheckedBehavior.Compliant)
          .withNullPointers(CheckedBehavior.Compliant)
          .withStringIndexOutOfBounds(CheckedBehavior.Compliant))
    },
    // Reuse an existing table instead of rebuilding compilerJVM on every JS change; delete
    // target/generated/MiniPhaseOverrides.scala (or run genMiniPhaseOverrides) after adding a MiniPhase.
    Compile / sourceGenerators += Def.taskDyn {
      if (miniPhaseTable.exists) Def.task(Seq(miniPhaseTable))
      else Def.task(Seq(genMiniPhaseOverrides.value))
    }.taskValue
  )
  .nativeSettings(
    Compile / mainClass := Some("dotty.tools.dotc.Main"),
    // Link settings (docker/build-native.sh sets the env vars). Debug links fastest; scalino ships
    // release-size/release-fast. Multithreading: dotc's Pickler/Executor use threads.
    nativeConfig ~= { c =>
      import scala.scalanative.build.{GC, Mode}
      val mode = sys.env.getOrElse("DOTC_NATIVE_MODE", "debug") match {
        case "debug" => Mode.debug
        case "release-fast" => Mode.releaseFast
        case "release-size" => Mode.releaseSize
        case "release-full" => Mode.releaseFull
        case other => sys.error(s"unknown DOTC_NATIVE_MODE $other")
      }
      val gc = sys.env.getOrElse("DOTC_NATIVE_GC", "immix") match {
        case "immix" => GC.immix
        case "commix" => GC.commix
        case other => sys.error(s"unknown DOTC_NATIVE_GC $other")
      }
      c.withMode(mode).withGC(gc).withMultithreading(true).withIncrementalCompilation(false)
    },
    Compile / sourceGenerators += Def.task { Seq(genMiniPhaseOverrides.value) }.taskValue
  )

lazy val compilerJVM = compiler.jvm
lazy val compilerJS = compiler.js
lazy val compilerNative = compiler.native

Global / genMiniPhaseOverrides := {
  val log = streams.value.log
  (compilerJVM / Compile / compile).value
  val classes = (compilerJVM / Compile / classDirectory).value
  val deps = (compilerJVM / Compile / dependencyClasspath).value.files
  val toolClasses = {
    (tools / Compile / compile).value
    (tools / Compile / classDirectory).value
  }
  val out = miniPhaseTable
  val tmp = streams.value.cacheDirectory / "MiniPhaseOverrides.scala"
  val cp = deps.map(_.getAbsolutePath).mkString(java.io.File.pathSeparator)
  val rc = Fork.java(
    ForkOptions(),
    Seq("-cp", toolClasses.getAbsolutePath, "GenMiniPhaseOverrides",
      classes.getAbsolutePath, cp, tmp.getAbsolutePath))
  if (rc != 0) sys.error(s"GenMiniPhaseOverrides failed ($rc)")
  // Rewrite only on change, so that recompiling compilerJVM against the table does not loop.
  if (!out.exists || IO.read(out) != IO.read(tmp)) {
    IO.copyFile(tmp, out)
    log.info(s"wrote $out")
  }
  out
}
