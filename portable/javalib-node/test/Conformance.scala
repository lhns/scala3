/** Exercises the `java.io` / `java.nio.file` / `java.util.zip` / `java.util.jar` calls that javalib-node
 *  implements. Run on the JVM (the reference) and on Node with javalib-node, from the same empty directory:
 *  every line must be equal (test/run.sh). Lines starting with `reject ` are deliberate differences (inputs
 *  the JVM accepts and javalib-node refuses) and are checked apart.
 */
import java.io.*
import java.nio.file.*
import java.nio.charset.StandardCharsets.UTF_8
import java.util.jar.{Attributes, JarInputStream}
import java.util.zip.*

object Conformance:
  private lazy val cwd = new File("").getAbsolutePath()

  private def show(label: String)(value: => Any): Unit =
    val text =
      try
        value match
          case null => "null"
          case a: Array[Byte] => a.map(_ & 0xff).mkString("bytes[", ",", "]")
          case a: Array[?] => a.map(String.valueOf(_)).mkString("[", ",", "]")
          case v => v.toString
      catch case e: Exception => "throws " + e.getClass.getSimpleName
    println(label + " -> " + text.replace(cwd, "<cwd>").replace(cwd.replace('\\', '/'), "<cwd>")
      .replace("\r", "\\r").replace("\n", "\\n"))

  private def path(s: String): Path = Paths.get(s)

  private val samples = Seq(
    "", "a", "a/b", "a\\b", "a//b/", "/", "/a/b", "\\a", "C:\\", "C:/", "C:", "C:foo", "C:\\foo", "C:/foo/bar/",
    "C:\\a\\..\\b", "a/../b", "./a/./b", "../a", "a/..", "a/b/../..", "/..", "/a/../..", ".", "..", "a b/é.scala",
    "x.tar.gz", ".hidden")

  private def paths(): Unit =
    for s <- samples do
      val q = "'" + s + "'"
      show(s"Path $q")(path(s))
      show(s"Path $q isAbsolute")(path(s).isAbsolute())
      show(s"Path $q root")(path(s).getRoot())
      show(s"Path $q parent")(path(s).getParent())
      show(s"Path $q fileName")(path(s).getFileName())
      show(s"Path $q nameCount")(path(s).getNameCount())
      show(s"Path $q normalize")(path(s).normalize())
      show(s"Path $q names")((0 until path(s).getNameCount()).map(path(s).getName(_)).mkString("|"))
      val f = new File(s)
      show(s"File $q")(f.getPath())
      show(s"File $q name")(f.getName())
      show(s"File $q parent")(f.getParent())
      show(s"File $q isAbsolute")(f.isAbsolute())
      show(s"File $q absolute")(f.getAbsolutePath())
      show(s"File $q toPath")(f.toPath())
    val pairs = Seq(
      "a" -> "b", "a" -> "", "" -> "b", "a/b" -> "../c", "a" -> "/b", "C:\\x" -> "y", "C:\\x" -> "\\y",
      "C:\\x" -> "C:y", "C:\\x" -> "D:y", "/x" -> "y", "a/b/c" -> "a/d", "a" -> "a", "a/b" -> "a", "/a/b" -> "/a/c/d", "C:\\a" -> "C:\\b")
    for (a, b) <- pairs do
      val q = s"'$a' '$b'"
      show(s"resolve $q")(path(a).resolve(b))
      show(s"resolveSibling $q")(path(a).resolveSibling(b))
      show(s"relativize $q")(path(a).relativize(path(b)))
      show(s"startsWith $q")(path(a).startsWith(path(b)))
      show(s"endsWith $q")(path(a).endsWith(path(b)))
      show(s"File($q)")(new File(a, b).getPath())
      show(s"File(File $q)")(new File(new File(a), b).getPath())
    show("File(null String, 'b')")(new File(null: String, "b").getPath())
    show("File(null File, 'b')")(new File(null: File, "b").getPath())
    show("Paths.get varargs")(Paths.get("a", "", "b/c", "d"))
    show("Path.of varargs")(Path.of("a", "b"))
    show("toUri relative")(path("a b/é").toUri())
    show("File toURI")(new File("a b/é#?%").toURI())
    show("Paths.get(uri) round trip")(Paths.get(new File("a b/é").toURI()))
    show("equals same")(path("a/b") == path("a//b/"))
    show("Path equals other case")(path("a/B") == path("a/b"))
    show("Path compareTo other case")(math.signum(path("a/B").compareTo(path("a/b"))))
    show("Path startsWith other case")(path("A/b").startsWith(path("a")))
    show("File equals other case")(new File("a/B") == new File("a/b"))
    show("File compareTo other case")(math.signum(new File("a/B").compareTo(new File("a/b"))))
    show("Path hashCode equal")(path("a/b").hashCode() == path("a//b").hashCode())
    show("separators")(File.separator + " " + File.pathSeparator + " " + File.separatorChar)

  private def writeBytes(name: String, bytes: Array[Byte]): Unit =
    val out = new FileOutputStream(name)
    try out.write(bytes) finally out.close()

  private def readAll(in: InputStream): String =
    val out = new ByteArrayOutputStream
    val buf = new Array[Byte](7)
    var n = in.read(buf)
    while n >= 0 do { out.write(buf, 0, n); n = in.read(buf) }
    in.close()
    new String(out.toByteArray, UTF_8)

  private def names(s: java.util.stream.Stream[Path]): Array[String] =
    try
      val it = s.iterator()
      val b = Array.newBuilder[String]
      while it.hasNext() do b += it.next().toString
      b.result()
    finally s.close()

  private def files(): Unit =
    show("mkdirs")(new File("work/list/sub/deeper").mkdirs())
    show("mkdirs again")(new File("work/list/sub/deeper").mkdirs())
    show("createDirectories")(Files.createDirectories(path("work/list/made/here")))
    show("createDirectory existing")(Files.createDirectory(path("work/list/made")))
    for n <- Seq("b", "A", "a1", "_x", "Z", "é", "a.scala", "B.scala") do writeBytes("work/list/" + n, n.getBytes(UTF_8))
    writeBytes("work/list/sub/inner.txt", "0123456789".getBytes(UTF_8))
    show("File.list")(new File("work/list").list())
    show("File.list sorted")(new File("work/list").list().sorted)
    show("File.listFiles")(new File("work/list").listFiles())
    show("File.listFiles filtered")(new File("work/list").listFiles((f: File) => f.isDirectory()))
    show("File.list of a file")(new File("work/list/b").list())
    show("File.list missing")(new File("work/nope").list())
    show("Files.list")(names(Files.list(path("work/list"))))
    show("Files.list of a file")(names(Files.list(path("work/list/b"))))
    show("Files.walk")(names(Files.walk(path("work/list"))).sorted)
    show("Files.walk depth 1")(names(Files.walk(path("work/list"), 1)).sorted)
    val sub = "work/list/sub/inner.txt"
    val f = new File(sub)
    show("exists isFile isDirectory")(Seq(f.exists(), f.isFile(), f.isDirectory(), f.canRead()).mkString(" "))
    show("length")(f.length())
    show("length missing")(new File("work/nope").length())
    show("lastModified positive")(f.lastModified() > 0)
    show("lastModified missing")(new File("work/nope").lastModified())
    show("canonical")(new File("work/list/sub/../sub/inner.txt").getCanonicalPath())
    show("canonical missing")(new File("work/list/sub/../nope").getCanonicalPath())
    show("toRealPath")(path("work/list/sub/../sub").toRealPath())
    show("toRealPath missing")(path("work/nope").toRealPath())
    show("Files.exists")(Seq(Files.exists(path(sub)), Files.notExists(path(sub)), Files.isDirectory(path("work")),
      Files.isRegularFile(path("work")), Files.isReadable(path(sub))).mkString(" "))
    show("Files.size")(Files.size(path(sub)))
    show("Files.size missing")(Files.size(path("work/nope")))
    show("attributes")({
      val a = Files.readAttributes(path(sub), classOf[java.nio.file.attribute.BasicFileAttributes])
      Seq(a.isRegularFile(), a.isDirectory(), a.size(), a.lastModifiedTime().toMillis() == f.lastModified()).mkString(" ")
    })
    show("attributes missing")(Files.readAttributes(path("work/nope"), classOf[java.nio.file.attribute.BasicFileAttributes]))
    show("lastModifiedTime missing")(Files.getLastModifiedTime(path("work/nope")))
    show("readAllBytes")(Files.readAllBytes(path(sub)))
    show("readAllBytes missing")(Files.readAllBytes(path("work/nope")))
    show("readString")(Files.readString(path(sub)))
    Files.write(path("work/text"), "one\r\ntwo\nthré\n".getBytes(UTF_8))
    show("readAllLines")(Files.readAllLines(path("work/text")))
    show("newBufferedReader")(Files.newBufferedReader(path("work/text")).readLine())
    show("newInputStream")(readAll(Files.newInputStream(path(sub))))
    show("newInputStream missing")(Files.newInputStream(path("work/nope")))
    show("FileInputStream missing")(new FileInputStream("work/nope"))
    show("FileInputStream directory")(new FileInputStream("work/list"))
    show("FileOutputStream no parent")(new FileOutputStream("work/no/such/dir"))
    show("stream ops") {
      val in = new FileInputStream(sub)
      val a = in.read()
      val skipped = in.skip(2)
      val available = in.available()
      val marks = in.markSupported()
      val b = in.read()
      val buf = new Array[Byte](4)
      val n = in.read(buf, 0, 4)
      val rest = in.skip(1) // (past the end, FileInputStream.skip returns what it was asked for on the JVM)
      val eof = in.read()
      in.close()
      Seq(a, skipped, available, marks, b, n, new String(buf, UTF_8), rest, eof).mkString(" ")
    }
    show("append") {
      val out = new FileOutputStream("work/app")
      out.write('a')
      out.close()
      val again = new FileOutputStream("work/app", true)
      again.write("bcd".getBytes(UTF_8), 1, 2)
      again.close()
      Files.readString(path("work/app"))
    }
    show("write after close") {
      val out = new FileOutputStream("work/closed")
      out.close()
      out.write(1)
    }
    show("BufferedOutputStream") {
      val out = new BufferedOutputStream(Files.newOutputStream(path("work/buf")), 4)
      out.write('x')
      out.write("yz".getBytes(UTF_8))
      out.write("0123456789".getBytes(UTF_8))
      out.write("ab".getBytes(UTF_8))
      out.close()
      Files.readString(path("work/buf"))
    }
    show("BufferedWriter") {
      val w = Files.newBufferedWriter(path("work/writer"))
      w.write("é€")
      w.write('z')
      w.write("abcdef", 1, 3)
      w.close()
      Files.readString(path("work/writer"))
    }
    show("PrintWriter") {
      val w = new PrintWriter("work/printed", "UTF-8")
      w.print("é")
      w.println()
      w.close()
      Files.readAllBytes(path("work/printed")).length > 1
    }
    show("PushbackReader") {
      val r = new PushbackReader(new StringReader("abc"))
      val a = r.read()
      r.unread(a)
      val buf = new Array[Char](3)
      val n = r.read(buf)
      val m = r.read(buf, n, 3 - n)
      Seq(a, n, m, buf.mkString).mkString(" ")
    }
    show("CREATE_NEW existing")(Files.newOutputStream(path("work/app"), StandardOpenOption.CREATE_NEW))
    show("createFile existing")(Files.createFile(path("work/app")))
    show("createNewFile")(Seq(new File("work/new").createNewFile(), new File("work/new").createNewFile()).mkString(" "))
    show("renameTo")(new File("work/new").renameTo(new File("work/renamed")))
    show("delete")(Seq(new File("work/renamed").delete(), new File("work/renamed").delete()).mkString(" "))
    show("delete non-empty dir")(new File("work/list").delete())
    show("Files.delete missing")(Files.delete(path("work/nope")))
    show("deleteIfExists")(Seq(Files.deleteIfExists(path("work/app")), Files.deleteIfExists(path("work/app"))).mkString(" "))

  // ---- zip ----

  private final class Entry(val name: String, val data: Array[Byte], val method: Int, val uncompressed: Array[Byte])

  private def stored(name: String, text: String): Entry =
    val b = text.getBytes(UTF_8)
    new Entry(name, b, 0, b)

  private def u16(out: ByteArrayOutputStream, v: Int): Unit =
    out.write(v & 0xff)
    out.write((v >>> 8) & 0xff)
  private def u32(out: ByteArrayOutputStream, v: Long): Unit =
    u16(out, (v & 0xffff).toInt)
    u16(out, ((v >>> 16) & 0xffff).toInt)

  /** A zip archive (javalib-node cannot write one). The `zip64` flags put the ZIP64 marker values where a
   *  reader would otherwise find the entry count or the first entry's size.
   */
  private def zip(entries: Seq[Entry], zip64Count: Boolean = false, zip64Size: Boolean = false): Array[Byte] =
    val out = new ByteArrayOutputStream
    val central = new ByteArrayOutputStream
    val dosTime = (13 << 11) | (37 << 5) | 21
    val dosDate = ((2024 - 1980) << 9) | (6 << 5) | 15
    for (e, i) <- entries.zipWithIndex do
      val crc = new CRC32
      crc.update(e.uncompressed)
      val name = e.name.getBytes(UTF_8)
      val offset = out.size()
      def common(o: ByteArrayOutputStream, size: Long): Unit =
        u16(o, 20); u16(o, 0x800); u16(o, e.method); u16(o, dosTime); u16(o, dosDate)
        u32(o, crc.getValue()); u32(o, e.data.length); u32(o, size); u16(o, name.length); u16(o, 0)
      u32(out, 0x04034b50L); common(out, e.uncompressed.length); out.write(name); out.write(e.data)
      u32(central, 0x02014b50L); u16(central, 20)
      common(central, if zip64Size && i == 0 then 0xffffffffL else e.uncompressed.length)
      u16(central, 0); u16(central, 0); u16(central, 0); u32(central, 0); u32(central, offset)
      central.write(name)
    val cdOffset = out.size()
    out.write(central.toByteArray)
    val count = if zip64Count then 0xffff else entries.length
    u32(out, 0x06054b50L); u16(out, 0); u16(out, 0); u16(out, count); u16(out, count)
    u32(out, central.size()); u32(out, cdOffset); u16(out, 0)
    out.toByteArray

  private val entries = Seq(
    stored("META-INF/MANIFEST.MF",
      "Manifest-Version: 1.0\r\nClass-Path: a.jar b\r\n .jar\r\nMain-Class: Main\r\n\r\nName: x\r\nSealed: true\r\n"),
    stored("dir/", ""),
    stored("dir/é.txt", "stored content"),
    new Entry("dir/b.txt", java.util.Base64.getDecoder().decode("y0jNyclXyEAnuTBECIgDAA=="), 8,
      ("hello hello hello hello\n" * 3).getBytes(UTF_8)),
    stored("a.class", "not a class"))

  private def zips(): Unit =
    writeBytes("work/test.jar", zip(entries))
    show("ZipFile") {
      val z = new ZipFile(new File("work/test.jar"))
      println("size -> " + z.size())
      val it = z.entries()
      while it.hasMoreElements() do
        val e = it.nextElement()
        show("entry " + e.getName())(Seq(e.isDirectory(), e.getSize(), e.getCompressedSize(), e.getCrc(), e.getMethod(),
          e.getTime()).mkString(" "))
        show("content " + e.getName())(readAll(z.getInputStream(e)))
      show("getEntry")(z.getEntry("dir/b.txt").getName())
      show("getEntry missing")(z.getEntry("nope"))
      show("getName")(z.getName())
      z.close()
      "read"
    }
    show("ZipFile missing")(new ZipFile("work/nope.jar"))
    writeBytes("work/notzip.jar", "this is not a zip archive, but it is long enough".getBytes(UTF_8))
    show("ZipFile not a zip")(new ZipFile("work/notzip.jar"))
    writeBytes("work/truncated.jar", zip(entries).dropRight(30))
    show("ZipFile truncated")(new ZipFile("work/truncated.jar"))
    writeBytes("work/empty.jar", zip(Nil))
    show("ZipFile empty archive")(new ZipFile("work/empty.jar").size())
    writeBytes("work/empty-file.jar", Array.emptyByteArray)
    show("ZipFile empty file")(new ZipFile("work/empty-file.jar"))
    show("JarInputStream manifest") {
      val in = new JarInputStream(new FileInputStream("work/test.jar"))
      val attrs = in.getManifest().getMainAttributes()
      val v = Seq(Attributes.Name.MANIFEST_VERSION, Attributes.Name.CLASS_PATH, Attributes.Name.MAIN_CLASS)
        .map(attrs.getValue(_)).mkString(" | ")
      in.close()
      v
    }
    show("CRC32") {
      val c = new CRC32
      c.update("The quick brown fox".getBytes(UTF_8))
      c.update(7)
      c.getValue()
    }
    for (name, bytes) <- Seq("zip64 entry count" -> zip(entries, zip64Count = true),
        "zip64 entry size" -> zip(entries, zip64Size = true)) do
      writeBytes("work/zip64.jar", bytes)
      show("reject " + name)({ new ZipFile("work/zip64.jar").close(); "accepted" })

  def main(args: Array[String]): Unit =
    paths()
    files()
    zips()
    // Windows UNC paths: javalib-node refuses them (see javalib-node/README.md)
    for unc <- Seq("\\\\server\\share\\x", "//server/share/x") do
      show(s"reject File '$unc'")(new File(unc).getPath())
      show(s"reject Path '$unc'")(path(unc))
      show(s"reject File(parent '$unc')")(new File(unc, "y").getPath())
