package java.net

/** `java.net.URL`, which neither Scala.js's nor Scala Native's javalib has: the compiler's classpath APIs
 *  (`ClassPath.asURLs`, `AbstractFile.toURL`) name it. Only holds the external form; nothing can be opened.
 */
final class URL(spec: String) extends java.io.Serializable {
  if (!spec.matches("[A-Za-z][A-Za-z0-9+.-]*:(?s:.*)"))
    throw new MalformedURLException("no protocol: " + spec)

  /** For `io.AbstractFileClassLoader`, which compiles here but cannot be linked: there is no class loading. */
  def this(context: URL | Null, spec: String, handler: URLStreamHandler) = this(spec)

  def toExternalForm(): String = spec
  def toURI(): URI = new URI(spec)
  override def toString(): String = spec

  override def equals(that: Any): Boolean = that match {
    case that: URL => spec == that.toExternalForm()
    case _ => false
  }
  override def hashCode(): Int = spec.hashCode()
}
