# javalib-node

JDK classes that Scala.js's javalib lacks (`java.io.File`, `java.nio.file.*`, `java.util.zip/jar`,
`WeakHashMap`, ...), written in Scala as `java.*` classes so that the linker finds them. Only
`compilerJS` depends on this project. Everything goes through `javalibnode/Node.scala`, a facade
over Node's synchronous `fs`, `path` and `zlib`.

- Compile-time resolution: a full compile sees our `java.*` sources; an incremental one sees the
  JDK's classes for the files it does not recompile. Code here may therefore only use the API both
  share, and must reach our own helpers (`NodePath`, `NodeStreams`) by names the JDK does not have.
- Static members (`Paths.get`, `File.separator`, ...) come from companion objects (static forwarders), so
  only top-level classes can have them; nested ones like `Attributes.Name` are declared as
  `` `Attributes$Name` ``.
- Supported: read-only file access, directory listing, writing plain files, reading zip/jar
  (central directory parsed here, entries inflated with `zlib.inflateRawSync`).
- Throwing: writing zip/jar (`ZipOutputStream`, `JarOutputStream`), `FileSystems.newFileSystem`
  (zip file systems, `ct.sym`). ZIP64 (so also 65535 entries or more) is rejected with a `ZipException`.
- As on the JVM, Windows paths compare ignoring case, and `\dir` and `C:dir` are relative.
- `test/run.sh` compares these classes with the JDK's (see `test/Conformance.scala`): add a line there with a change.
- Windows UNC paths (`\\server\share`) are rejected with an `IllegalArgumentException`: map a drive instead.
- `WeakHashMap` is a strong `HashMap`; `AbstractQueuedSynchronizer` only exists for
  `scala.concurrent.impl.CompletionLatch` and fails when a thread would have to block.
