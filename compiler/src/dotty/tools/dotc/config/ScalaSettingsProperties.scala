package dotty.tools.dotc
package config

import Settings.Setting.ChoiceWithHelp
import dotty.tools.io.{AbstractFile, Directory, PlainDirectory, NoAbstractFile}

object ScalaSettingsProperties:

  // Only the supported *keys* (JDK release numbers) matter here, not their
  // ASM classfile-version values -- so this is a local copy of
  // `backend.jvm.BackendUtils.classfileVersionMap`'s key set, avoiding a
  // dependency on `backend.jvm` (whose `org.scala-lang.modules:scala-asm`
  // dependency has no Scala Native cross-build) from this reduced source
  // set. Keep in sync with `BackendUtils.classfileVersionMap`'s keys.
  private val supportedTargetVersionKeys = 17 to 27
  private lazy val minTargetVersion = supportedTargetVersionKeys.min
  private lazy val maxTargetVersion = supportedTargetVersionKeys.max

  private val minReleaseVersion = 17

  def supportedTargetVersions: List[String] =
    (minTargetVersion to maxTargetVersion).toList.map(_.toString)

  def supportedReleaseVersions: List[String] =
    // Upstream caps this at the *running* JDK's own feature version
    // (`Runtime.version().feature()`, no Scala Native port -- confirmed absent from
    // `vendor/scala-native`'s `java.lang.Runtime`) since you can't target a release newer than
    // the JDK actually running the compiler. There is no running JDK at all once self-hosted,
    // so this just reports the full known range instead. See docs/findings.md's
    // "frontend-only smoke test" scoping.
    (minReleaseVersion to maxTargetVersion).toList.map(_.toString)

  def supportedSourceVersions: List[String] =
    SourceVersion.values.diff(SourceVersion.illegalInSettings)
      .map(_.toString).toList

  def supportedLanguageFeatures: List[ChoiceWithHelp[String]] =
    (Feature.values ++ Feature.deprecatedFeatures.map((n, _) => (n, "(deprecated, no effect)")))
      .map((n, d) => ChoiceWithHelp(n.toString, d))

  val legacyLanguageFeatures: List[String] =
    Feature.legacyFeatures

  def defaultClasspath: String = sys.env.getOrElse("CLASSPATH", ".")

  def defaultPageWidth: Int = {
    val defaultWidth = 80
    val columnsVar = System.getenv("COLUMNS")
    if columnsVar != null then columnsVar.toInt
    else if Properties.isWin then
      val ansiconVar = System.getenv("ANSICON") // eg. "142x32766 (142x26)"
      if ansiconVar != null && ansiconVar.matches("[0-9]+x.*") then
        ansiconVar.substring(0, ansiconVar.indexOf("x")).toInt
      else defaultWidth
    else defaultWidth
  }
