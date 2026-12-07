package scala.scalanative.nscplugin

import java.net.URI
import java.nio.file.Path

import dotty.tools._
import dotty.tools.dotc._
import dotty.tools.dotc.core.Contexts._
import dotty.tools.dotc.core._
import dotty.tools.dotc.plugins._

class GenNIR(settings: GenNIR.Settings) extends PluginPhase {
  val phaseName = GenNIR.name

  override val runsAfter = Set(transform.MoveStatics.name)
  // `backend.jvm.GenBCode` is excluded from this self-hosted build entirely (its
  // `org.scala-lang.modules:scala-asm` dependency has no Scala Native cross-build --
  // see docs/findings.md's "frontend-only smoke test"/self-hosting milestone scoping),
  // so there is no such phase to ever run before.
  override val runsBefore = Set.empty[String]

  override def run(using Context): Unit = {
    NirCodeGen(settings).run()
  }
}

object GenNIR {
  val name = "scalanative-genNIR"
  case class Settings(
      /** Should static forwarders be emitted for non-top-level objects.
       *
       *  Scala/JVM does not do that and, we do not do it by default either, but
       *  this option can be used to opt in. This is necessary for
       *  implementations of JDK classes.
       */
      genStaticForwardersForNonTopLevelObjects: Boolean = false,

      /** Treat all final fields like if they would be marked with safePublish
       */
      forceStrictFinalFields: Boolean = false,

      /** List of paths usd for relativization of source file positions
       */
      positionRelativizationPaths: Seq[Path] = Nil
  )
}
