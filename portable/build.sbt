import sbtcrossproject.CrossPlugin.autoImport.*
import org.scalajs.linker.interface.{CheckedBehavior, ModuleKind}

// Sub-build, independent of scala3's main build: dotc (+ Scala Native's nscplugin, Scala.js IR)
// from the repo's own sources, cross-compiled to JVM / Scala.js / Scala Native.

// The version of this checkout's compiler sources and of the published compiler that builds them
// (test/fetch-jars.sh reads it from here). The Scala.js and Scala Native versions are the sbt plugins'.
val dotcVersion = "3.10.0"

ThisBuild / scalaVersion := dotcVersion
ThisBuild / organization := "org.scala-lang.portable"
ThisBuild / version := s"$dotcVersion-portable"

val SourceDeps = config("sourcedeps").hide

val repoRoot = file("..").getCanonicalFile
val portableDir = file(".").getCanonicalFile
val miniPhaseTable = file("target/generated/MiniPhaseOverrides.scala").getAbsoluteFile

// A source under compiler/<dir>/src/main/scala whose relative path also exists under the repo's compiler/src
// replaces that file on the platforms that compile <dir>. Its first line records the replaced file:
//   // shadows compiler/src/<path> @ <git blob sha>
// so that a change from upstream fails the build instead of being silently left out. A Scala port of a
// Java source (the portable build compiles no Java) records it the same way:
//   // Scala port of <path of the .java> @ <git blob sha>
def portableDirs(platform: String): Seq[File] = {
  val names = Seq("shared", platform) ++
    (if (platform != "js") Seq("jvm-native") else Nil) ++
    (if (platform != "jvm") Seq("nonjvm") else Nil)
  names.map(n => portableDir / "compiler" / n / "src/main/scala")
}

// Replaced by a generated copy, see compilerProperties below.
val generatedShadows = Seq("dotty/tools/dotc/config/Properties.scala")

def gitBlobSha(f: File): String = {
  val bytes = IO.read(f).replace("\r\n", "\n").getBytes("UTF-8")
  val sha = java.security.MessageDigest.getInstance("SHA-1")
  sha.update(s"blob ${bytes.length}\u0000".getBytes("UTF-8"))
  sha.digest(bytes).map(b => f"${b & 0xff}%02x").mkString
}

/** Fails unless the first line of `f`, a portable file taking the place of `repoRoot/path`, is
 *  `// <what> <path> @ <sha>` with that file's current blob sha.
 */
def checkDrift(f: File, what: String, path: String): Unit = {
  val original = repoRoot / path
  val first = IO.readLines(f).headOption.getOrElse("")
  val prefix = s"// $what $path @ "
  if (!first.startsWith(prefix)) sys.error(s"""$f takes the place of $original: its first line must be "$prefix<sha>"""")
  val old = first.stripPrefix(prefix).trim
  val now = gitBlobSha(original)
  if (old != now) sys.error(
    s"$original changed: port upstream changes $old -> $now into $f, then update its first line " +
    s"(`git diff $old $now` shows them)")
}

/** The `.scala` files under `dir`, with their paths relative to it. */
def relativeSources(dir: File): Seq[(String, File)] =
  (dir ** "*.scala").get.map(f => dir.toPath.relativize(f.toPath).toString.replace('\\', '/') -> f)

/** `sources` without the compiler/src files that `platform`'s portable sources replace. */
def shadow(platform: String, sources: Seq[File]): Seq[File] = {
  val upstream = repoRoot / "compiler/src"
  val portable: Seq[(String, File)] = portableDirs(platform).flatMap(relativeSources)
  portable.groupBy(_._1).filter(_._2.size > 1).foreach { case (path, files) =>
    sys.error(s"two portable sources for $path on $platform: ${files.map(_._2).mkString(", ")}")
  }
  // The ports of Java sources, in this build's own dirs and in interfaces/src's replacement.
  val javaPorts =
    portable.map { case (path, f) => (s"compiler/src/${path.stripSuffix(".scala")}.java", f) } ++
    relativeSources(portableDir / "interfaces/src").map { case (path, f) =>
      (s"interfaces/src/${path.stripSuffix(".scala")}.java", f)
    }
  javaPorts.foreach { case (path, f) =>
    if ((repoRoot / path).exists) checkDrift(f, "Scala port of", path)
    else if (IO.readLines(f).headOption.exists(_.startsWith("// Scala port of ")))
      sys.error(s"$f: the file it ports is gone, port upstream changes")
  }
  val replaced = portable.flatMap { case (path, f) =>
    val original = upstream / path
    if (!original.exists) {
      if (IO.readLines(f).headOption.exists(_.startsWith("// shadows ")))
        sys.error(s"$f: the file it shadows is gone, port upstream changes")
      None
    } else {
      checkDrift(f, "shadows", s"compiler/src/$path")
      Some(original)
    }
  }
  val excluded = (replaced ++ generatedShadows.map(upstream / _)).map(_.getCanonicalFile).toSet
  sources.filterNot(f => excluded(f.getCanonicalFile))
}

// The compiler/src files left out: what needs a JVM (backend.jvm, ...) or a library without a portable build.
def keepSource(f: File): Boolean = {
  val p = f.getPath.replace(java.io.File.separatorChar, '/')
  val n = f.getName
  n.endsWith(".scala") &&
  // backend.jvm's symbol extensions, which nscplugin and the Scala.js backend also use, need no scala-asm
  (p.endsWith("/dotty/tools/backend/jvm/SymbolUtils.scala") || !Seq(
    "/dotty/tools/backend/jvm/", "/dotty/tools/debug/", "/dotty/tools/dotc/decompiler/",
    "/dotty/tools/dotc/semanticdb/", "/dotty/tools/scripting/"
  ).exists(p.contains)) &&
  !Set(
    "MainGenericCompiler.scala", "ClasspathFromClassloader.scala",
    "ShowAPI.scala", "ThunkHolder.scala", "ProfiledThreadPool.scala"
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

/** `platform`'s own source directories, with the compiler/src files they replace left out. */
def hostSettings(platform: String) = Seq(
  Compile / unmanagedSourceDirectories :=
    ((Compile / unmanagedSourceDirectories).value ++ portableDirs(platform)).distinct,
  Compile / unmanagedSources := shadow(platform, (Compile / unmanagedSources).value)
)

// Scala.js and Native answer HostCompat's reflective members from a table (see compiler/nonjvm).
val miniPhaseTableSettings = Seq(
  Compile / sourceGenerators += Def.task { Seq(genMiniPhaseOverrides.value) }.taskValue
)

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

// The conformance program for javalib-node (javalib-node/test/run.sh): one source, built for the JVM (the
// reference) and for Node.
def javalibTest(platform: String) = Seq(
  target := portableDir / "target/javalib-test" / platform,
  Compile / unmanagedSources := Seq(portableDir / "javalib-node/test/Conformance.scala")
)
lazy val javalibTestJVM = project.in(file("target/javalib-test/jvm-project")).settings(javalibTest("jvm"))
lazy val javalibTestJS = project.in(file("target/javalib-test/js-project"))
  .enablePlugins(ScalaJSPlugin)
  .dependsOn(javalibNode)
  .settings(javalibTest("js"))
  .settings(
    scalaJSUseMainModuleInitializer := true,
    Compile / fastLinkJS / scalaJSLinkerOutputDirectory := portableDir / "target/javalib-test/js/linked",
    scalaJSLinkerConfig ~= { _.withModuleKind(ModuleKind.CommonJSModule) }
  )

lazy val compiler = crossProject(JVMPlatform, JSPlatform, NativePlatform)
  .crossType(CrossType.Full)
  .in(file("compiler"))
  .settings(
    Compile / unmanagedSourceDirectories ++= Seq(
      repoRoot / "compiler/src",
      repoRoot / "tasty/src",
      // Scala ports of interfaces/src (Java, which only the JVM can compile)
      portableDir / "interfaces/src",
      portableDir / "vendor/scala-native/nscplugin/src/main/scala-3",
      // the CompilerCompat dir covering SCALA_VERSION (gen-file-list.sh picks it by version range)
      portableDir / "vendor/scala-native/nscplugin/src/main/scala-between_3.10.0_3.10.0",
      portableDir / "vendor/scala-native/nir/src/main/scala",
      portableDir / "vendor/scala-native/util/src/main/scala"
    ),
    Compile / unmanagedSources / includeFilter := "*.scala",
    // keepSource is about the repo's and the vendored sources; this build's own are all compiled.
    Compile / unmanagedSources := (Compile / unmanagedSources).value.filter { f =>
      f.toPath.startsWith((portableDir / "compiler").toPath) || keepSource(f)
    },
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
          if (f.getName == "SHA1.scala") IO.read(portableDir / "vendor/scalajs-ir/SHA1.scala")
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
    scalacOptions ++= Seq(
      "-Yexplicit-nulls", "-language:unsafeNulls", "-language:implicitConversions",
      // Warnings are shown for this build's own sources (portable/) and silenced for
      // vendored, generated and imported compiler sources, which are kept close to their origin.
      "-Wconf:src=/portable/vendor/.*:silent",
      "-Wconf:src=/src_managed/.*:silent",
      "-Wconf:src=/(tasty|interfaces)/src/.*:silent",
      "-Wconf:src=/compiler/src/.*:silent"
    )
  )
  .jvmSettings(hostSettings("jvm"))
  .jvmSettings(
    Compile / mainClass := Some("dotty.tools.dotc.Main")
  )
  .jsConfigure(_.dependsOn(javalibNode))
  .jsSettings(hostSettings("js"))
  .jsSettings(miniPhaseTableSettings)
  .jsSettings(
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
    }
  )
  .nativeSettings(hostSettings("native"))
  .nativeSettings(miniPhaseTableSettings)
  .nativeSettings(
    Compile / mainClass := Some("dotty.tools.dotc.Main"),
    // Link settings (docker/build-native.sh sets the env vars). Debug links fastest;
    // release-fast/release-size are slower to link. Multithreading: dotc's Pickler/Executor use threads.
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
    }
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
  // Rewrite only on change, so that Scala.js and Native are not recompiled for nothing.
  if (!out.exists || IO.read(out) != IO.read(tmp)) {
    IO.copyFile(tmp, out)
    log.info(s"wrote $out")
  }
  out
}
