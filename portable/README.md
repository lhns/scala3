# portable dotc

A Scala 3.10.0 compiler (this checkout's `compiler/`, `tasty/` and `interfaces/` sources, plus the macro
interpreter and other patches of [scalino](https://github.com/lolgab/scalino)) cross-compiled by the
sub-build in this directory to **three hosts**: the JVM, **Node** (Scala.js) and a **Scala Native** binary,
so that dotc can run where there is no JVM. It compiles for the Scala.js (`-scalajs`, `.sjsir`) and Scala
Native (`-Xplugin-require:scalanative`, `.nir`) targets, with the Scala.js IR writer and Scala Native's
`nscplugin` built in; macros run in scalino's tree interpreter (no class loading), which needs
`-Yretain-trees`. The output is byte-identical to the published `scala3-compiler` 3.10.0 for ordinary code
(see "Tests" for the exceptions).

The sub-build (`build.sbt`) is independent of the repo's own build. Layout:

| Path | What |
| --- | --- |
| `build.sbt` | `compilerJVM`, `compilerJS`, `compilerNative` (one crossProject over the repo's sources), `javalibNode` |
| `compiler/{shared,jvm,js,native}` | host-specific sources; `compiler/js/launcher/dotc.js` runs the linked JS in a worker thread with a big stack |
| `javalib-node/` | the JDK classes Scala.js lacks (`java.io.File`, `java.nio.file.*`, zip reading...) over Node's `fs`; see its README |
| `vendor/` | Scala.js IR and Scala Native `nir`/`nscplugin`/`util` sources |
| `docker/` | Linux container: Native build, Node smoke, stress, benchmark |
| `test/` | `smoke.sh`, `win-chain.sh`, fixtures, golden hashes |
| `docs/js-link-inventory.md` | historical, see its header |

## Build and run

All commands from `portable/`. JDK 17+ and sbt are needed to build; the sbt options are in `.jvmopts`.

### JVM

```
sbt compilerJVM/compile "export compilerJVM/Runtime/fullClasspath"   # last line: the runtime classpath
java -Xss512m -cp <that classpath> dotty.tools.dotc.Main <dotc arguments>
```

The first compile generates `target/generated/MiniPhaseOverrides.scala` (a table of the MiniPhases' overridden
methods, computed by loading the compiled classes; JS and Native reuse it) and compiles again.
The JVM build has no bytecode backend: it is for the Scala.js and Scala Native targets, like all three hosts.

### Node (Scala.js)

```
sbt compilerJS/fastLinkJS
node compiler/js/launcher/dotc.js <dotc arguments>
```

`dotc.js` loads `compiler/js/target/scala-3.10.0/compiler-fastopt/main.js` (or `$DOTC_MAIN`) in a worker with a
256 MB stack (`$DOTC_STACK_MB`). Node 18+; tested with Node 22 on Windows and Linux.

### Scala Native (Linux x86_64, via Docker)

```
portable/docker/build-native.sh [debug|release-fast|release-size]     # from a host Git Bash, repo root
```

builds the image (`docker/Dockerfile`: JDK 21, clang, sbt, Node 22), links `compilerNative` in the container
(named volumes `dotc-native-cache`/`dotc-native-work` keep sbt and incremental state; about 6 minutes for a
debug link when only sources changed, 20 from scratch) and runs `test/smoke.sh` against the binary. The binary
is `portable/target/docker-out/dotc-native-<mode>` (a Linux ELF; 79 MB in debug mode). Only Linux x86_64 has
been built and tested. `docker/bench.sh` compares cold-start times with the JVM build.

## What a compile needs on its classpath

```
dotc -javabootclasspath java.base.jar -classpath <stdlib TASTy jar>:<target libraries> -scalajs|-Xplugin-require:scalanative ... File.scala
```

- **`-javabootclasspath <java.base.jar>`**: there is no JRT to read the JDK from, so the JDK's classes come from a
  jar of `java.base` (`jimage extract` of a JDK's `lib/modules`, then `jar cf`; `test/fetch-jars.sh` does it).
  Outputs depend on the JDK it came from only through the classes' signatures; use one JDK version (21 is used in the tests).
- **The standard library with its TASTy**: `scala-library-3.10.0.jar` (since 3.8 it ships `.tasty`; the Scala.js and
  Native platform jars do not), plus the target's libraries (`scala3-library_sjs1_3`, `scalajs-library`,
  `scalajs-javalib`, `scalajs-scalalib` for Scala.js; `scala3lib`, `scalalib`, `javalib`, `nativelib`, ... for Native).
  `test/fetch-jars.sh` fetches the exact set used by the tests (`target/jars/js-user.cp`, `native-user.cp`).
- **`-Xearly-tasty-output <dir>`** together with `-d <dir>`: the portable builds have no JVM backend, so `.tasty` files
  are only written through this option. Separate compilation of macros needs them.
- **Macros: `-Yretain-trees` in both compilations**, the one defining the macro and the one expanding it. The interpreter
  runs the macro's retained trees (a dependency's TASTy always contains them); nothing is loaded as a class.
  Stdlib code called by macros is interpreted from `scala-library`'s own `.tasty` or run natively as a host object:
  scalino's `scalalib-retained.jar` (build step `03b`) is **not needed** with 3.10.0 and is not part of this build
  (since 3.8 the published stdlib jar carries the TASTy; the fixtures in `test/fixtures/macro` call `List`, `Map`,
  `Vector`, `ArrayBuffer`, `groupBy`, `Regex`, `StringBuilder`, folds and string operations).
  JDK classes (`java.math.BigInteger`, `java.util.StringJoiner`, ...) have no TASTy: a macro that calls one that is
  not one of the interpreter's built-in intrinsics fails with "...its body is only available through
  javalib-tasty.jar". scalino builds that jar from Scala Native's javalib (`-Xmacro-settings:javalibTasty=<jar>`);
  this build does not.

## Tests

```
export JAVA_BASE_HOME=<JDK 21 home>                      # pins the java.base.jar the tests extract
DOTC="java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -Xss512m -cp $(cat target/jvm.cp) dotty.tools.dotc.Main" test/smoke.sh   # JVM
DOTC="node compiler/js/launcher/dotc.js"                  test/smoke.sh      # Node
portable/docker/build-native.sh                                              # Native: builds, then smokes in the container
portable/docker/node-smoke.sh                                                # Node on Linux, in the container
portable/docker/stress.sh 100                                                # Native: 100 macro compiles
```

`test/smoke.sh` (see its header for the options) compiles the cases in `test/fixtures` for the Scala.js and Scala
Native targets and compares every output file (`.sjsir`, `.nir`, `.tasty`) with the published compiler's:

| Case | |
| --- | --- |
| `basic` | two files; also deterministic over 3 runs |
| `semantics` | Double/Float/Long edge values, constant folding, Unicode: where the Scala.js runtime differs from the JVM's |
| `macro` | `Macro_1` then `Use_2`: inline + quoted macros interpreted against stdlib code, `-Yretain-trees` in both steps |
| `neg` | must fail with exit code 1 and the published compiler's diagnostics |
| `scalino`, `scalino-same-run` | scalino's interpreter fixtures (separate compilation; macros used in their own run) |
| `pos` | 52 single-file `tests/pos` sources, compiled one by one for the Scala.js target |

The published compiler is the reference (its outputs are cached in `target/ref-*`; delete them to regenerate). Source
URIs in `.sjsir` are mapped to a fixed one (`-scalajs-mapSourceURI`), so outputs do not depend on where the tests run;
the diagnostics of `neg` are compared as text, hence the UTF-8 flags (the reference JVM runs with them too).
A fixture directory can hold a `flags` file (extra dotc flags) and an `xfail` file (a message the compile must fail
with: a known gap, such as `scalino-same-run/interpreter-regressions`, which needs javalib's TASTy for `StringJoiner`).

**Golden hashes.** Where the published compiler's output differs from ours, the reference is a hash list in
`test/golden/<target>/<unit>.md5`, written by the JVM build of this compiler (`GOLDEN=write`, with `DOTC` = the JVM
build), so that the Node and Native builds are still checked against the JVM build. Used for the `macro` and
`scalino*` units:

- **Positions of macro-expanded trees** (`.sjsir`). The published compiler leaves the unpickled quote trees without
  spans, so the Scala.js backend gives them an enclosing node's position; the interpreter builds the trees itself and
  `Splicer.scala` gives nodes without a position of the call site's source the call's span. Only line/column differ.
- **Member order** in units whose macro object or top-level `$package` has several methods (`.sjsir` of
  `scalino/i7715`, `quote-type-structural`, ...; `.nir` of `i4515`, `i4515b`, `i7715`, ... on Native): the IR dump shows
  the same members in another order (checked for the `.sjsir` ones, assumed for the `.nir` ones). Such a unit can also
  differ between runs of the same build (see below), so the golden check on them is not fully reliable.
- **Same-run macros** (a macro used in the run that defines it): the published compiler cannot compile them.
- `scalino/i8746` is left out: its macro prints `Expr#toString`, which contains an identity hash.

**`pos` is a filtered sample.** 91 `tests/pos` files without special flags were tried; 39 whose `.sjsir` differs
from the published compiler's were dropped, and the 52 that match remain. In the dropped ones the members of a class
come out in a different order (static forwarders, given instances: `Lst`, `One`, `Two`, `TC$`...), while the IR
contents are the same. The cause is not established: the order follows the name table (a name's hash is its position
in it), which depends on what was interned earlier, and the JVM builds pickle on a second thread. The same file gave
different `.sjsir` between runs of the JVM build under CPU load (`scalino-same-run/macros-in-same-project1` `Test.sjsir`: 2 distinct hashes in 8 runs; `pos-derive-eq` once; not reproduced in isolation), so a
unit that passes may still be order-sensitive.


## Known limits

- No JVM bytecode: there is no `genBCode` (excluded in `build.sbt`), so no `-d` classes and no `.class` for macros;
  macros are interpreted. Compiler plugins other than the built-in Scala.js and Scala Native ones are not loaded
  (no class loading; `-Xplugin` only works for `nscplugin`, which is compiled in). Macro annotations are not supported by the interpreter.
- The interpreter handles what scalino's patches cover; calls into JDK classes without an intrinsic fail (see above).
- Native: Linux x86_64 only so far, built in Docker; the debug link is 79 MB; expansion of a macro runs on a
  dedicated 512 MB-stack thread (`HostCompat.runWithBigStack`).
- Node: see `javalib-node/README.md` (read-only file access, writing plain files, reading zips; writing jars,
  zip file systems, ZIP64 throw; `WeakHashMap` is strong; no threads: the compiler runs inline). The launcher is needed
  for the stack size.
- The MiniPhase override table (`target/generated/MiniPhaseOverrides.scala`) is generated from the JVM classes and
  reused by JS and Native: after adding or changing a MiniPhase delete it (or run `sbt genMiniPhaseOverrides`) and build again.
- `-Yexplicit-nulls`/`-language:unsafeNulls` flags for compiling the compiler itself are in `build.sbt`.

## Test status (last full run)

| Host | basic, semantics, macro, neg, scalino (js + native targets) | `pos` (52) |
| --- | --- | --- |
| JVM (Windows) | all pass except `scalino-same-run/macros-in-same-project1` (flaky, see above) | 52 |
| Node (Windows) | same | 52 |
| Native (Linux, Docker) | all native-target cases pass; js target: 3 `scalino` units and `macros-in-same-project1` differ from the JVM goldens in member order | 48 (4 differ from published) |
| Node (Linux, Docker) | same as Native | 48 |

`docker/stress.sh 100` (the `macro` fixture, two steps, 100 times with the Native binary): 100 identical outputs, 0 hangs,
0 crashes (median 5.3 s per step). The goldens were written on Windows; on Linux the member order of order-sensitive
units differs (name-table contents depend on the host), so those units are not host-independent checks.
