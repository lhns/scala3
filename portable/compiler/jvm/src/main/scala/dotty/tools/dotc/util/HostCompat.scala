// shadows compiler/src/dotty/tools/dotc/util/HostCompat.scala @ d9a01cc8f544fb3404407a06162a786797cc0d23
package dotty.tools.dotc.util

/** The portable build's `HostCompat` on the JVM: like Scala Native's, but with upstream's reflection. */
object HostCompat extends ThreadedHostCompat:
  def declaredMethodNames(cls: Class[?]): Array[String] = cls.getDeclaredMethods.map(_.nn.getName)

  /** The parameter names of the first public constructor of the named class. A class that cannot be had,
   *  or has none, is not found, as in the other hosts' table.
   */
  def constructorParameterNames(className: String): List[String] =
    val constructors =
      try Class.forName(className).getConstructors
      catch case _: NoClassDefFoundError => throw new ClassNotFoundException(className) // a case-insensitive file system
    constructors.headOption match
      case Some(c) => c.getParameters.map(p => p.getName).toList
      case None => throw new ClassNotFoundException(className)
