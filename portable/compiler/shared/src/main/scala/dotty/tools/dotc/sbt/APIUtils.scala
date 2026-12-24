// shadows compiler/src/dotty/tools/dotc/sbt/APIUtils.scala @ 42843a89c0ab34bf25a41dfc452f83855e4a1a40
package dotty.tools.dotc
package sbt

import core.Contexts.Context
import core.Symbols.ClassSymbol

object APIUtils:
  /** Upstream registers the class with zinc, which this build does not support. */
  def registerDummyClass(classSym: ClassSymbol)(using Context): Unit = ()
