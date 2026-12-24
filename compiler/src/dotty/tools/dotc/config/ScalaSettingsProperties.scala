package dotty.tools.dotc
package config

import Settings.Setting.ChoiceWithHelp
import dotty.tools.io.{AbstractFile, Directory, PlainDirectory}

object ScalaSettingsProperties:

  // A copy of the keys of `backend.jvm.BackendUtils.classfileVersionMap` (keep in
  // sync): `backend.jvm` needs scala-asm, which has no Scala Native build.
  private val supportedTargetVersionKeys = 17 to 27
  private lazy val minTargetVersion = supportedTargetVersionKeys.min
  private lazy val maxTargetVersion = supportedTargetVersionKeys.max

  private val minReleaseVersion = 17

  def supportedTargetVersions: List[String] =
    (minTargetVersion to maxTargetVersion).toList.map(_.toString)

  def supportedReleaseVersions: List[String] =
    // Upstream caps this at the running JDK's version. There is no running JDK here,
    // so report the whole range.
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
