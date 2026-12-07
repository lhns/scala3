# Scala.js link inventory for dotc (phase 0)

> **Historical record (phase 0).** This is the link-error inventory taken before any host support existed; the gaps it lists
> have since been closed (see `../javalib-node/README.md` and `../README.md`). The numbers below are not current.

What `sbt compilerJS/fastLinkJS` (Scala.js 1.22.0, Scala 3.10.0, entry `dotty.tools.portable.PortableDotcMain`)
reports as missing from Scala.js's javalib/scalalib. No fixes are attempted here; this is the input for designing
the zip reader, the filesystem layer, etc.

- Full log: `portable/target/js-link-errors.log` (not committed; regenerate as below).
- Parsed by `portable/tools/parse-js-link-log.py`; grouping done on its JSON output.
- Reproduce: `cd portable && sbt compilerJS/fastLinkJS > target/js-link-errors.log 2>&1`
  (about 9 min cold, 5.5 min with the compile cached; Windows, JDK 25, `-Xmx6g`).
- The linker prints only 20 errors by default; `portable/.jvmopts` sets
  `-Dorg.scalajs.linker.maxlinkingerrors=1000000` so the log is complete (no "Not showing N more").

## How to read the numbers

The analyzer reports one error per (missing symbol, first call chain that reached it). A missing class and each
missing member of it are separate errors, and one symbol can appear several times when reached from different
roots. So: **766 link errors, 222 distinct missing symbols** (500 "non-existent class" errors, 266 "non-existent
method" errors). Only code reachable from `PortableDotcMain.main` is analysed; reachability includes
the macro interpreter, REPL, daemon and the nscplugin, all linked in unconditionally.

Every chain is rooted at `Driver.process`/`Driver.setup`/`Driver.doCompile`, so almost everything is reachable
in a plain compile, not only in rare paths (the reachability analysis is conservative: virtual dispatch over
instantiated classes).

## Summary by feature

| group | link errors | distinct symbols | main callers |
|---|---:|---:|---|
| java.nio.file / channels | 349 | 84 | `dotty.tools.io.{AbstractFile,FileWriters,File,Path}`, `HostResourceCalls`, `BestEffortTastyWriter`, `CommandLineParser.expandArg` |
| java.io.File + file streams | 186 | 28 | `dotty.tools.io.File`, `DirectoryClassPath`, `Interpreter`, `scala.io.Source.fromFile`, `PrintStream` ctor |
| java.util.zip / jar | 104 | 41 | `FileZipArchive`, `FileWriters.JarEntryWriter`, `ClassPathFactory.expandManifestPath`, `Properties` (jar Manifest attrs) |
| weak references | 51 | 14 | `WeakHashSet`, `Positioned.init`, `Types.TypeVar` |
| threads / executors / Await / classloader-on-Thread | 29 | 20 | `Splicer.macroThread`/`onBigStack`, `util.concurrent.Executor`, `report.error` (`Thread.dumpStack`), `CompletionLatch` |
| other java.io | 21 | 12 | `io.File.bufferedWriter`, `JSCodeGen.genIRFile`, `FileWriters` |
| java.util.stream / String stream methods | 13 | 11 | `io.Directory.list`, `HostValueCalls.string` |
| misc | 9 | 8 | `Reporter.displayPrompt` (`System.exit`), `Interpreter` (`SecureRandom`, `Math.IEEEremainder`), `Enumeration.asIterator` |
| reflection / class loading / resources | 3 | 3 | `MacroClassLoader.makeMacroClassLoader`, `Interpreter.interpretQuotesApi` |
| regex | 1 | 1 | `Interpreter.interpretStdlibIntrinsic` (`Matcher.hitEnd`) |
| Locale / Charset / java.text | 0 | 0 | none reported |

Observations:

- Over 85% of the errors are the filesystem family (nio.file, java.io.File, zip/jar, other java.io streams): about
  660 of 766. `java.nio.file.Path` (134) and `java.io.File` (126) alone are a third of all errors, because every
  signature mentioning them is a separate reference.
- `scala.io.Source.fromFile`, `scala.io.BufferedSource` (needs `PushbackReader`) and `PrintStream(File)` come from
  scalalib itself, not from dotc.
- Threads: the compiler's own use is small (the big-stack macro thread in `Splicer`, `util.concurrent.Executor`,
  `Thread.dumpStack`); `Await` shows up as `scala.concurrent.impl.CompletionLatch` (AbstractQueuedSynchronizer).
  `dotc.Main`'s 512 MB-stack thread is not an error because `PortableDotcMain` bypasses `Main`.
- Reflection is almost absent (only `Class.forName`, `getClassLoader`, `getResourceAsStream`); the MiniPhase
  reflection was already replaced by the generated table, and the macro interpreter replaces classloading.
  Runtime resource loading (`compiler.properties`, via `getResourceAsStream`) is not an error here but
  has no resources on JS at all: `Properties.versionNumberString` will be empty at run time.
- Locale/Charset: nothing is missing at link time. Unreached-but-present javalib stubs may still behave
  differently (not checked here).
- Many errors sit behind the interpreter (`dotty.tools.dotc.quoted.*`: `HostResourceCalls`, `HostValueCalls`,
  `Interpreter`) which models JDK calls by name; dropping the macro interpreter from the JS build would likely remove a good part of the
  `nio.file`/`zip`/regex/stream/SecureRandom errors.

## Details per group

### java.nio.file / java.nio.channels (Path, Paths, Files, FileSystem, attributes, channels)

349 link errors, 84 distinct symbols.

Called-from examples:

- `java.nio.file.InvalidPathException`: `dotty.tools.dotc.core.Contexts$Context.getFile <- dotty.tools.dotc.Driver.setup <- dotty.tools.dotc.Driver.process <- dotty.tools.dotc.Driver.process <- dotty.tools.dotc.Driver.process <- dotty.tools.portable.PortableDotcMain$.main <- dotty.tools.portable.PortableDotcMain.main`
- `java.nio.file.Path`: `dotty.tools.io.Path$.apply <- dotty.tools.dotc.core.Contexts$Context.getFile <- dotty.tools.dotc.Driver.setup <- dotty.tools.dotc.Driver.process <- dotty.tools.dotc.Driver.process <- dotty.tools.dotc.Driver.process <- dotty.tools.portable.PortableDotcMain$.main <- ...`

Missing symbols (count = link errors naming it):

| count | symbol |
|---:|---|
| 134 | `java.nio.file.Path` |
| 27 | `java.nio.file.Files` |
| 18 | `java.nio.file.LinkOption` |
| 12 | `java.nio.file.attribute.FileTime` |
| 10 | `java.nio.file.Paths` |
| 10 | `static java.nio.file.Files.exists(java.nio.file.Path,[java.nio.file.LinkOption)boolean` |
| 8 | `static java.nio.file.Paths.get(java.lang.String,[java.lang.String)java.nio.file.Path` |
| 8 | `java.nio.file.attribute.FileAttribute` |
| 7 | `java.nio.file.StandardOpenOption` |
| 6 | `java.nio.file.OpenOption` |
| 6 | `java.nio.channels.WritableByteChannel` |
| 5 | `static java.nio.file.Files.isDirectory(java.nio.file.Path,[java.nio.file.LinkOption)boolean` |
| 4 | `static java.nio.file.Files.newInputStream(java.nio.file.Path,[java.nio.file.OpenOption)java.io.InputStream` |
| 4 | `static java.nio.file.Files.createDirectories(java.nio.file.Path,[java.nio.file.attribute.FileAttribute)java.nio.file.Path` |
| 3 | `static java.nio.file.Paths.get(java.net.URI)java.nio.file.Path` |
| 3 | `static java.nio.file.Files.isRegularFile(java.nio.file.Path,[java.nio.file.LinkOption)boolean` |
| 3 | `java.nio.file.FileAlreadyExistsException` |
| 3 | `java.nio.channels.ClosedByInterruptException` |
| 3 | `java.nio.file.FileSystem` |
| 3 | `static java.nio.file.Path.of(java.lang.String,[java.lang.String)java.nio.file.Path` |
| 2 | `static java.nio.file.Files.list(java.nio.file.Path)java.util.stream.Stream` |
| 2 | `static java.nio.file.Files.readAllLines(java.nio.file.Path)java.util.List` |
| 2 | `java.nio.channels.Channels` |
| 2 | `static java.nio.file.Files.getLastModifiedTime(java.nio.file.Path,[java.nio.file.LinkOption)java.nio.file.attribute.FileTime` |
| 2 | `static java.nio.file.StandardOpenOption.CREATE()java.nio.file.StandardOpenOption` |
| 2 | `static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING()java.nio.file.StandardOpenOption` |
| 2 | `static java.nio.file.Files.deleteIfExists(java.nio.file.Path)boolean` |
| 2 | `static java.nio.file.Files.createDirectory(java.nio.file.Path,[java.nio.file.attribute.FileAttribute)java.nio.file.Path` |
| 1 | `java.nio.file.FileVisitOption` |
| 1 | `java.nio.file.Path.getName(int)java.nio.file.Path` |
| 1 | `java.nio.file.Path.endsWith(java.nio.file.Path)boolean` |
| 1 | `java.nio.file.Path.startsWith(java.lang.String)boolean` |
| 1 | `java.nio.file.Path.compareTo(java.nio.file.Path)int` |
| 1 | `java.nio.file.Path.getRoot()java.nio.file.Path` |
| 1 | `static java.nio.file.Files.notExists(java.nio.file.Path,[java.nio.file.LinkOption)boolean` |
| 1 | `static java.nio.file.Files.size(java.nio.file.Path)long` |
| 1 | `static java.nio.file.Files.walk(java.nio.file.Path,int,[java.nio.file.FileVisitOption)java.util.stream.Stream` |
| 1 | `static java.nio.file.Files.readString(java.nio.file.Path)java.lang.String` |
| 1 | `static java.nio.file.Files.isReadable(java.nio.file.Path)boolean` |
| 1 | `static java.nio.file.Files.readAllBytes(java.nio.file.Path)[byte` |
| 1 | `static java.nio.file.Files.lines(java.nio.file.Path)java.util.stream.Stream` |
| 1 | `static java.nio.file.Files.walk(java.nio.file.Path,[java.nio.file.FileVisitOption)java.util.stream.Stream` |
| 1 | `java.nio.file.NoSuchFileException` |
| 1 | `java.nio.file.attribute.BasicFileAttributes.fileKey()java.lang.Object` |
| 1 | `java.nio.file.attribute.BasicFileAttributes.lastModifiedTime()java.nio.file.attribute.FileTime` |
| 1 | `java.nio.file.attribute.BasicFileAttributes` |
| 1 | `static java.nio.file.Files.readAttributes(java.nio.file.Path,java.lang.Class,[java.nio.file.LinkOption)java.nio.file.attribute.BasicFileAttributes` |
| 1 | `static java.nio.channels.Channels.newOutputStream(java.nio.channels.WritableByteChannel)java.io.OutputStream` |
| 1 | `static java.nio.channels.Channels.newChannel(java.io.OutputStream)java.nio.channels.WritableByteChannel` |
| 1 | `java.nio.channels.WritableByteChannel.close()void` |
| 1 | `java.nio.file.Path.iterator()java.util.Iterator` |
| 1 | `static java.nio.file.StandardOpenOption.WRITE()java.nio.file.StandardOpenOption` |
| 1 | `static java.nio.file.StandardOpenOption.CREATE_NEW()java.nio.file.StandardOpenOption` |
| 1 | `static java.nio.file.Files.write(java.nio.file.Path,[byte,[java.nio.file.OpenOption)java.nio.file.Path` |
| 1 | `java.nio.file.Path.resolve(java.nio.file.Path)java.nio.file.Path` |
| 1 | `java.nio.file.attribute.FileTime.toMillis()long` |
| 1 | `static java.nio.file.Files.createFile(java.nio.file.Path,[java.nio.file.attribute.FileAttribute)java.nio.file.Path` |
| 1 | `static java.nio.file.Files.newBufferedWriter(java.nio.file.Path,[java.nio.file.OpenOption)java.io.BufferedWriter` |
| 1 | `java.nio.file.FileSystem.close()void` |
| 1 | `java.nio.file.FileSystem.isOpen()boolean` |
| 1 | `java.nio.file.Path.getFileSystem()java.nio.file.FileSystem` |
| 1 | `static java.nio.file.FileSystems.getFileSystem(java.net.URI)java.nio.file.FileSystem` |
| 1 | `static java.nio.file.FileSystems.newFileSystem(java.net.URI,java.util.Map)java.nio.file.FileSystem` |
| 1 | `java.nio.file.FileSystems` |
| 1 | `java.nio.file.FileSystem.getRootDirectories()java.lang.Iterable` |
| 1 | `java.nio.file.FileSystemAlreadyExistsException` |
| 1 | `java.nio.file.Path.toUri()java.net.URI` |
| 1 | `java.nio.file.Path.resolveSibling(java.lang.String)java.nio.file.Path` |
| 1 | `java.nio.file.Path.getNameCount()int` |
| 1 | `static java.nio.file.StandardOpenOption.APPEND()java.nio.file.StandardOpenOption` |
| 1 | `static java.nio.file.Files.newOutputStream(java.nio.file.Path,[java.nio.file.OpenOption)java.io.OutputStream` |
| 1 | `java.nio.file.Path.toFile()java.io.File` |
| 1 | `java.nio.file.Path.isAbsolute()boolean` |
| 1 | `java.nio.file.FileSystemException` |
| 1 | `java.nio.file.Path.getParent()java.nio.file.Path` |
| 1 | `java.nio.file.Path.endsWith(java.lang.String)boolean` |
| 1 | `java.nio.file.Path.startsWith(java.nio.file.Path)boolean` |
| 1 | `java.nio.file.Path.relativize(java.nio.file.Path)java.nio.file.Path` |
| 1 | `java.nio.file.Path.getFileName()java.nio.file.Path` |
| 1 | `java.nio.file.Path.resolve(java.lang.String)java.nio.file.Path` |
| 1 | `java.nio.file.Path.toAbsolutePath()java.nio.file.Path` |
| 1 | `java.nio.file.Path.normalize()java.nio.file.Path` |
| 1 | `java.nio.file.InvalidPathException.getMessage()java.lang.String` |
| 1 | `java.nio.file.InvalidPathException` |

### java.io.File and file streams

186 link errors, 28 distinct symbols.

Called-from examples:

- `static java.io.File.pathSeparator()java.lang.String`: `dotty.tools.dotc.Driver.fromTastySetup <- dotty.tools.dotc.Driver.setup <- dotty.tools.dotc.Driver.process <- dotty.tools.dotc.Driver.process <- dotty.tools.dotc.Driver.process <- dotty.tools.portable.PortableDotcMain$.main <- dotty.tools.portable.PortableDotcMain.main`
- `java.io.File`: `dotty.tools.dotc.classpath.ZipAndJarClassPathFactory$ZipArchiveClassPath.equals <- java.lang.Object.equals <- dotty.tools.dotc.Driver.setup <- dotty.tools.dotc.Driver.process <- dotty.tools.dotc.Driver.process <- dotty.tools.dotc.Driver.process <- dotty.tools.portable.PortableDotcMain$.main <- ...`

Missing symbols (count = link errors naming it):

| count | symbol |
|---:|---|
| 126 | `java.io.File` |
| 8 | `static java.io.File.separatorChar()char` |
| 7 | `static java.io.File.separator()java.lang.String` |
| 6 | `static java.io.File.pathSeparator()java.lang.String` |
| 5 | `constructor java.io.File.<init>(java.lang.String)void` |
| 5 | `constructor java.io.File.<init>(java.io.File,java.lang.String)void` |
| 2 | `constructor java.io.FileNotFoundException.<init>(java.lang.String)void` |
| 2 | `java.io.FileNotFoundException` |
| 2 | `java.io.File.getAbsoluteFile()java.io.File` |
| 2 | `java.io.File.getPath()java.lang.String` |
| 2 | `constructor java.io.FileOutputStream.<init>(java.io.File)void` |
| 2 | `java.io.FileOutputStream` |
| 2 | `java.io.File.toPath()java.nio.file.Path` |
| 1 | `static java.io.File.pathSeparatorChar()char` |
| 1 | `java.io.FileFilter` |
| 1 | `java.io.File.isFile()boolean` |
| 1 | `java.io.File.listFiles(java.io.FileFilter)[java.io.File` |
| 1 | `java.io.File.isDirectory()boolean` |
| 1 | `java.io.File.exists()boolean` |
| 1 | `java.io.File.toURI()java.net.URI` |
| 1 | `constructor java.io.FileInputStream.<init>(java.io.File)void` |
| 1 | `java.io.FileInputStream.close()void` |
| 1 | `java.io.FileInputStream` |
| 1 | `java.io.File.getAbsolutePath()java.lang.String` |
| 1 | `java.io.File.listFiles()[java.io.File` |
| 1 | `java.io.File.getName()java.lang.String` |
| 1 | `java.io.File.mkdirs()boolean` |
| 1 | `java.io.File.delete()boolean` |

### java.util.zip / java.util.jar

104 link errors, 41 distinct symbols.

Called-from examples:

- `java.util.jar.Attributes$Name`: `constructor scala.util.Properties$.<init> <- dotty.tools.dotc.report$.enrichErrorMessage1 <- dotty.tools.dotc.report$.enrichErrorMessage <- dotty.tools.dotc.Run$.enrichErrorMessage <- dotty.tools.dotc.Driver.doCompile <- dotty.tools.dotc.Driver.process <- dotty.tools.dotc.Driver.process <- ...`
- `constructor java.util.jar.Attributes$Name.<init>(java.lang.String)void`: `constructor dotty.tools.dotc.config.Properties$.<init> <- dotty.tools.dotc.ScalacCommand$.versionMsg <- dotty.tools.dotc.config.CliCommand.versionMsg <- dotty.tools.dotc.config.CliCommand.checkUsage <- dotty.tools.dotc.config.CompilerCommand.checkUsage <- dotty.tools.dotc.Driver.setup <- dotty.tools.dotc.Driver.process <- ...`

Missing symbols (count = link errors naming it):

| count | symbol |
|---:|---|
| 22 | `java.util.zip.ZipFile` |
| 20 | `java.util.zip.ZipEntry` |
| 8 | `java.util.jar.Attributes$Name` |
| 6 | `constructor java.util.zip.ZipFile.<init>(java.io.File)void` |
| 6 | `java.util.jar.JarOutputStream` |
| 3 | `java.util.zip.CRC32` |
| 2 | `java.util.jar.Attributes` |
| 2 | `java.util.jar.Manifest.getMainAttributes()java.util.jar.Attributes` |
| 2 | `java.util.jar.Manifest` |
| 2 | `constructor java.util.jar.Attributes$Name.<init>(java.lang.String)void` |
| 1 | `java.util.zip.ZipFile.size()int` |
| 1 | `java.util.zip.ZipFile.getName()java.lang.String` |
| 1 | `constructor java.util.zip.ZipFile.<init>(java.lang.String)void` |
| 1 | `java.util.zip.ZipFile.entries()java.util.Enumeration` |
| 1 | `java.util.zip.ZipEntry.getName()java.lang.String` |
| 1 | `java.util.zip.ZipEntry.getSize()long` |
| 1 | `java.util.zip.ZipEntry.getTime()long` |
| 1 | `java.util.zip.ZipEntry.isDirectory()boolean` |
| 1 | `java.util.zip.CRC32.update([byte)void` |
| 1 | `java.util.zip.CRC32.getValue()long` |
| 1 | `java.util.zip.CRC32.reset()void` |
| 1 | `java.util.jar.JarOutputStream.write([byte,int,int)void` |
| 1 | `java.util.jar.JarOutputStream.putNextEntry(java.util.zip.ZipEntry)void` |
| 1 | `java.util.jar.JarOutputStream.flush()void` |
| 1 | `java.util.jar.JarOutputStream.close()void` |
| 1 | `constructor java.util.jar.JarOutputStream.<init>(java.io.OutputStream,java.util.jar.Manifest)void` |
| 1 | `java.util.jar.JarOutputStream.setMethod(int)void` |
| 1 | `java.util.jar.JarOutputStream.setLevel(int)void` |
| 1 | `java.util.jar.Attributes.put(java.lang.Object,java.lang.Object)java.lang.Object` |
| 1 | `static java.util.jar.Attributes$Name.MANIFEST_VERSION()java.util.jar.Attributes$Name` |
| 1 | `constructor java.util.zip.ZipEntry.<init>(java.lang.String)void` |
| 1 | `java.util.zip.ZipEntry.setCrc(long)void` |
| 1 | `java.util.zip.ZipEntry.setSize(long)void` |
| 1 | `constructor java.util.jar.JarInputStream.<init>(java.io.InputStream)void` |
| 1 | `java.util.jar.JarInputStream.getManifest()java.util.jar.Manifest` |
| 1 | `java.util.jar.JarInputStream.close()void` |
| 1 | `java.util.jar.JarInputStream` |
| 1 | `static java.util.jar.Attributes$Name.CLASS_PATH()java.util.jar.Attributes$Name` |
| 1 | `java.util.zip.ZipFile.getInputStream(java.util.zip.ZipEntry)java.io.InputStream` |
| 1 | `java.util.zip.ZipFile.getEntry(java.lang.String)java.util.zip.ZipEntry` |
| 1 | `java.util.zip.ZipFile.close()void` |

### Weak references (java.lang.ref, WeakHashMap)

51 link errors, 14 distinct symbols.

Called-from examples:

- `java.util.WeakHashMap`: `dotty.tools.dotc.ast.Positioned$.init <- dotty.tools.dotc.Driver.setup <- dotty.tools.dotc.Driver.process <- dotty.tools.dotc.Driver.process <- dotty.tools.dotc.Driver.process <- dotty.tools.portable.PortableDotcMain$.main <- dotty.tools.portable.PortableDotcMain.main`
- `java.util.WeakHashMap`: `constructor dotty.tools.dotc.ast.Positioned$.<init> <- dotty.tools.dotc.Driver.setup <- dotty.tools.dotc.Driver.process <- dotty.tools.dotc.Driver.process <- dotty.tools.dotc.Driver.process <- dotty.tools.portable.PortableDotcMain$.main <- dotty.tools.portable.PortableDotcMain.main`

Missing symbols (count = link errors naming it):

| count | symbol |
|---:|---|
| 15 | `java.lang.ref.WeakReference` |
| 11 | `java.util.WeakHashMap` |
| 6 | `java.lang.ref.ReferenceQueue` |
| 4 | `constructor java.lang.ref.WeakReference.<init>(java.lang.Object)void` |
| 3 | `dotty.tools.dotc.util.WeakHashSet$Entry.get()java.lang.Object` |
| 2 | `java.lang.ref.Reference` |
| 2 | `java.lang.ref.ReferenceQueue.poll()java.lang.ref.Reference` |
| 2 | `java.lang.ref.WeakReference.get()java.lang.Object` |
| 1 | `constructor java.util.WeakHashMap.<init>(int)void` |
| 1 | `java.util.WeakHashMap.keySet()java.util.Set` |
| 1 | `constructor java.lang.ref.WeakReference.<init>(java.lang.Object,java.lang.ref.ReferenceQueue)void` |
| 1 | `java.util.WeakHashMap.put(java.lang.Object,java.lang.Object)java.lang.Object` |
| 1 | `java.util.WeakHashMap.containsKey(java.lang.Object)boolean` |
| 1 | `java.util.WeakHashMap.get(java.lang.Object)java.lang.Object` |

### Threads, executors, Await, classloader-on-Thread

29 link errors, 20 distinct symbols.

Called-from examples:

- `static java.lang.Thread.dumpStack()void`: `dotty.tools.dotc.report$.error <- dotty.tools.dotc.Driver.fromTastySetup <- dotty.tools.dotc.Driver.setup <- dotty.tools.dotc.Driver.process <- dotty.tools.dotc.Driver.process <- dotty.tools.dotc.Driver.process <- dotty.tools.portable.PortableDotcMain$.main <- ...`
- `scala.concurrent.impl.CompletionLatch.releaseShared(int)boolean`: `scala.concurrent.impl.CompletionLatch.releaseShared <- scala.concurrent.impl.CompletionLatch.apply <- scala.concurrent.impl.CompletionLatch.apply <- scala.Function1.apply <- scala.Option.map <- dotty.tools.dotc.Driver.setup <- dotty.tools.dotc.Driver.process <- ...`

Missing symbols (count = link errors naming it):

| count | symbol |
|---:|---|
| 6 | `static java.lang.Thread.dumpStack()void` |
| 3 | `java.util.concurrent.ExecutorService` |
| 2 | `java.util.concurrent.locks.AbstractQueuedSynchronizer` |
| 2 | `dotty.tools.dotc.util.concurrent$Executor.start()void` |
| 1 | `scala.concurrent.impl.CompletionLatch.releaseShared(int)boolean` |
| 1 | `scala.concurrent.impl.CompletionLatch.tryAcquireSharedNanos(int,long)boolean` |
| 1 | `scala.concurrent.impl.CompletionLatch.acquireSharedInterruptibly(int)void` |
| 1 | `static java.util.concurrent.Executors.newSingleThreadExecutor(java.util.concurrent.ThreadFactory)java.util.concurrent.ExecutorService` |
| 1 | `java.util.concurrent.Executors` |
| 1 | `java.util.concurrent.Future.get()java.lang.Object` |
| 1 | `java.util.concurrent.Future` |
| 1 | `java.util.concurrent.ExecutorService.submit(java.util.concurrent.Callable)java.util.concurrent.Future` |
| 1 | `java.lang.Thread.setContextClassLoader(java.lang.ClassLoader)void` |
| 1 | `dotty.tools.dotc.util.concurrent$Executor.setContextClassLoader(java.lang.ClassLoader)void` |
| 1 | `java.lang.Thread.getContextClassLoader()java.lang.ClassLoader` |
| 1 | `dotty.tools.dotc.util.concurrent$Executor.getContextClassLoader()java.lang.ClassLoader` |
| 1 | `dotty.tools.dotc.util.concurrent$Future.wait(long)void` |
| 1 | `dotty.tools.dotc.util.concurrent$Executor.isAlive()boolean` |
| 1 | `dotty.tools.dotc.util.concurrent$Executor.wait(long)void` |
| 1 | `constructor java.lang.Thread.<init>()void` |

### Other java.io (buffered streams, PushbackReader, UncheckedIOException)

21 link errors, 12 distinct symbols.

Called-from examples:

- `constructor java.io.UncheckedIOException.<init>(java.lang.String,java.io.IOException)void`: `dotty.tools.dotc.quoted.Interpreter$$anon$16.applyOrElse <- dotty.tools.dotc.quoted.Interpreter$$anon$16.applyOrElse <- scala.runtime.AbstractPartialFunction.applyOrElse <- scala.runtime.AbstractPartialFunction.apply <- scala.Function1.apply <- scala.Option.map <- dotty.tools.dotc.Driver.setup <- ...`
- `constructor java.io.PushbackReader.<init>(java.io.Reader)void`: `scala.io.BufferedSource.scala$io$BufferedSource$$decachedReader <- scala.io.BufferedSource.addString <- scala.collection.IterableOnceOps.addString <- scala.collection.IterableOnceOps.mkString <- scala.collection.IterableOnceOps.mkString <- dotty.tools.dotc.Driver.fromTastySetup <- dotty.tools.dotc.Driver.setup <- ...`

Missing symbols (count = link errors naming it):

| count | symbol |
|---:|---|
| 5 | `java.io.BufferedWriter` |
| 4 | `java.io.BufferedOutputStream` |
| 3 | `constructor java.io.BufferedOutputStream.<init>(java.io.OutputStream)void` |
| 1 | `constructor java.io.UncheckedIOException.<init>(java.lang.String,java.io.IOException)void` |
| 1 | `java.io.UncheckedIOException` |
| 1 | `constructor java.io.BufferedOutputStream.<init>(java.io.OutputStream,int)void` |
| 1 | `constructor java.io.PushbackReader.<init>(java.io.Reader)void` |
| 1 | `java.io.PushbackReader.unread(int)void` |
| 1 | `java.io.PushbackReader` |
| 1 | `java.io.BufferedOutputStream.close()void` |
| 1 | `java.io.BufferedWriter.close()void` |
| 1 | `constructor java.io.BufferedWriter.<init>(java.io.Writer)void` |

### java.util.stream and String stream methods

13 link errors, 11 distinct symbols.

Called-from examples:

- `java.util.stream.Stream`: `dotty.tools.io.Directory.list <- dotty.tools.io.PlainDirectory.iterator <- dotty.tools.io.AbstractFile.iterator <- dotty.tools.io.AbstractFile.deepIterator <- dotty.tools.io.JarArchive.deepIterator <- dotty.tools.dotc.fromtasty.TASTYRun.tastyUnits <- dotty.tools.dotc.fromtasty.TASTYRun.compile <- ...`
- `java.util.stream.Stream.toArray(java.util.function.IntFunction)[java.lang.Object`: `java.util.stream.Stream.toArray <- dotty.tools.io.Directory.list <- dotty.tools.io.PlainDirectory.iterator <- dotty.tools.io.AbstractFile.iterator <- dotty.tools.io.AbstractFile.deepIterator <- dotty.tools.io.JarArchive.deepIterator <- dotty.tools.dotc.fromtasty.TASTYRun.tastyUnits <- ...`

Missing symbols (count = link errors naming it):

| count | symbol |
|---:|---|
| 3 | `java.util.stream.Stream` |
| 1 | `java.util.stream.IntStream` |
| 1 | `java.lang.String.contentEquals(java.lang.CharSequence)boolean` |
| 1 | `java.lang.String.chars()java.util.stream.IntStream` |
| 1 | `java.lang.String.lines()java.util.stream.Stream` |
| 1 | `java.lang.String.codePoints()java.util.stream.IntStream` |
| 1 | `java.util.stream.BaseStream.close()void` |
| 1 | `java.util.stream.BaseStream.iterator()java.util.Iterator` |
| 1 | `java.util.stream.BaseStream` |
| 1 | `java.util.stream.Stream.toArray(java.util.function.IntFunction)[java.lang.Object` |
| 1 | `java.util.stream.Stream.close()void` |

### Reflection / class loading / resources

3 link errors, 3 distinct symbols.

Called-from examples:

- `java.lang.Class.getClassLoader()java.lang.ClassLoader`: `java.lang.Class.getClassLoader <- dotty.tools.dotc.core.MacroClassLoader$.makeMacroClassLoader <- dotty.tools.dotc.core.MacroClassLoader$.init <- dotty.tools.dotc.Driver.finish <- dotty.tools.dotc.Driver.doCompile <- dotty.tools.dotc.Driver.process <- dotty.tools.dotc.Driver.process <- ...`
- `static java.lang.Class.forName(java.lang.String)java.lang.Class`: `dotty.tools.dotc.quoted.Interpreter.interpretQuotesApi <- dotty.tools.dotc.quoted.Interpreter.dotty$tools$dotc$quoted$Interpreter$$interpretInstanceCall <- dotty.tools.dotc.quoted.Interpreter.forceIterable <- dotty.tools.dotc.quoted.Interpreter.callMacroAnnotation <- dotty.tools.dotc.transform.MacroAnnotations$.callMacro <- dotty.tools.dotc.transform.MacroAnnotations$.expandAnnotations <- dotty.tools.dotc.transform.Inlining$InliningTreeMap.transformMemberDef <- ...`

Missing symbols (count = link errors naming it):

| count | symbol |
|---:|---|
| 1 | `static java.lang.Class.forName(java.lang.String)java.lang.Class` |
| 1 | `java.lang.Class.getResourceAsStream(java.lang.String)java.io.InputStream` |
| 1 | `java.lang.Class.getClassLoader()java.lang.ClassLoader` |

### Regex

1 link errors, 1 distinct symbols.

Called-from examples:

- `java.util.regex.Matcher.hitEnd()boolean`: `java.util.regex.Matcher.hitEnd <- dotty.tools.dotc.quoted.Interpreter.interpretStdlibIntrinsic <- dotty.tools.dotc.quoted.Interpreter.dotty$tools$dotc$quoted$Interpreter$$interpretInstanceCall <- dotty.tools.dotc.quoted.Interpreter.forceIterable <- dotty.tools.dotc.quoted.Interpreter.callMacroAnnotation <- dotty.tools.dotc.transform.MacroAnnotations$.callMacro <- dotty.tools.dotc.transform.MacroAnnotations$.expandAnnotations <- ...`

Missing symbols (count = link errors naming it):

| count | symbol |
|---:|---|
| 1 | `java.util.regex.Matcher.hitEnd()boolean` |

### Locale / Charset / java.text

0 link errors, 0 distinct symbols.

None reported.

### Misc

9 link errors, 8 distinct symbols.

Called-from examples:

- `static java.lang.System.exit(int)void`: `dotty.tools.dotc.reporting.Reporter$.loop$1 <- dotty.tools.dotc.reporting.Reporter$.displayPrompt <- dotty.tools.dotc.reporting.ConsoleReporter.doReport <- dotty.tools.dotc.reporting.Reporter.doReport <- dotty.tools.dotc.reporting.Reporter.printSummary <- dotty.tools.dotc.Run.printSummary <- dotty.tools.dotc.Driver.finish <- ...`
- `java.security.SecureRandom`: `dotty.tools.dotc.quoted.Interpreter.newStdlibCollection <- dotty.tools.dotc.quoted.Interpreter.interpretNew <- dotty.tools.dotc.quoted.Interpreter.interpretTree0 <- dotty.tools.dotc.quoted.Interpreter.interpretTree <- dotty.tools.dotc.quoted.Interpreter.interpret <- dotty.tools.dotc.transform.Splicer$SpliceInterpreter.interpret <- dotty.tools.dotc.transform.Splicer$.splice <- ...`

Missing symbols (count = link errors naming it):

| count | symbol |
|---:|---|
| 2 | `java.util.Enumeration.asIterator()java.util.Iterator` |
| 1 | `java.util.Collections$$anon$21.asIterator()java.util.Iterator` |
| 1 | `static java.lang.Math.IEEEremainder(double,double)double` |
| 1 | `java.security.SecureRandom` |
| 1 | `static java.lang.Boolean.getBoolean(java.lang.String)boolean` |
| 1 | `java.nio.HeapByteBuffer.get(int,[byte,int,int)java.nio.ByteBuffer` |
| 1 | `java.nio.ByteBuffer.get(int,[byte,int,int)java.nio.ByteBuffer` |
| 1 | `static java.lang.System.exit(int)void` |
