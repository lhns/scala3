package java.util.jar

import java.io.*
import java.util.LinkedHashMap
import java.util.zip.{ZipArchiveBytes, ZipEntry, ZipOutputStream}

class Attributes extends LinkedHashMap[Object, Object]:
  def getValue(name: `Attributes$Name`): String = get(name) match
    case null => null
    case v => v.toString
  def getValue(name: String): String = getValue(new `Attributes$Name`(name))
  def putValue(name: String, value: String): String = put(new `Attributes$Name`(name), value) match
    case null => null
    case v => v.toString

object Attributes:
  type Name = `Attributes$Name`

// Top-level so that the companion gets static forwarders, as `Attributes.Name.MANIFEST_VERSION` is a Java static field.
final class `Attributes$Name`(private val name: String):
  override def equals(o: Any): Boolean = o match
    case n: `Attributes$Name` => n.name.equalsIgnoreCase(name)
    case _ => false
  override def hashCode(): Int = name.toLowerCase.hashCode
  override def toString(): String = name

object `Attributes$Name`:
  val MANIFEST_VERSION: `Attributes$Name` = new `Attributes$Name`("Manifest-Version")
  val CLASS_PATH: `Attributes$Name` = new `Attributes$Name`("Class-Path")
  val MAIN_CLASS: `Attributes$Name` = new `Attributes$Name`("Main-Class")
  val IMPLEMENTATION_VERSION: `Attributes$Name` = new `Attributes$Name`("Implementation-Version")

class Manifest:
  private val main = new Attributes
  def getMainAttributes(): Attributes = main

object Manifest:
  /** Main section only, with continuation lines joined. */
  private[jar] def parse(bytes: Array[Byte]): Manifest =
    val m = new Manifest
    val lines = new String(bytes, "UTF-8").split("\r?\n", -1)
    val joined = scala.collection.mutable.ArrayBuffer.empty[String]
    for l <- lines do
      if l.startsWith(" ") && joined.nonEmpty then joined(joined.length - 1) = joined.last + l.substring(1)
      else joined += l
    joined.takeWhile(_.nonEmpty).foreach { l =>
      val i = l.indexOf(": ")
      if i > 0 then m.getMainAttributes().putValue(l.substring(0, i), l.substring(i + 2))
    }
    m

class JarInputStream(in: InputStream) extends InputStream:
  private val manifest: Manifest =
    val bytes =
      val out = new ByteArrayOutputStream
      val buf = new Array[Byte](8192)
      var n = in.read(buf)
      while n >= 0 do { out.write(buf, 0, n); n = in.read(buf) }
      out.toByteArray
    val zip = new ZipArchiveBytes(bytes)
    zip.entries.find(_.getName().equalsIgnoreCase("META-INF/MANIFEST.MF")).map(e => Manifest.parse(zip.read(e))).orNull
  def getManifest(): Manifest = manifest
  override def read(): Int = -1
  override def close(): Unit = in.close()

class JarOutputStream(out: OutputStream, manifest: Manifest) extends ZipOutputStream(out):
  def this(out: OutputStream) = this(out, null)
