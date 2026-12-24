# portable dotc

A Scala 3.10.0 compiler (this checkout's `compiler/`, `tasty/` and `interfaces/` sources, including a macro
interpreter and portability patches, see "Origin") cross-compiled by the
sub-build in this directory to **three hosts**: the JVM, **Node** (Scala.js) and a **Scala Native** binary,
so that dotc can run where there is no JVM. It compiles for the Scala.js (`-scalajs`, `.sjsir`) and Scala
Native (`-Xplugin-require:scalanative`, `.nir`) targets, with the Scala.js IR writer and Scala Native's
`nscplugin` built in; macros run in a tree interpreter (no class loading), which needs
`-Yretain-trees`. For most test units the output is byte-identical to the published `scala3-compiler` 3.10.0's; all
of it is identical across the three hosts (see "Tests" for what is claimed and how it is checked).

The sub-build (`build.sbt`) is independent of the repo's own build. Layout:

| Path | What |
| --- | --- |
| `build.sbt` | `compilerJVM`, `compilerJS`, `compilerNative` (one crossProject over the repo's sources), `javalibNode` |
| `compiler/{shared,jvm,js,native}` | host-specific sources; `compiler/js/launcher/dotc.js` runs the linked JS in a worker thread with a big stack |
| `javalib-node/` | the JDK classes Scala.js lacks (`java.io.File`, `java.nio.file.*`, zip reading...) over Node's `fs`; see its README |
| `vendor/` | Scala Native `nir`/`nscplugin`/`util` sources and their patches; the Scala.js IR replacement file |
| `docker/` | Linux container: Native build, stress, benchmark |
| `test/` | `smoke.sh`, `run.sh` (runs it on a given host), fixtures, golden hashes |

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

`dotc.js` loads `compiler/js/target/fastopt/main.js` (or `$DOTC_MAIN`) in a worker with a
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
  jar of `java.base`. dotc's member order depends on the names it interns while scanning `java.lang`, so the jar's exact
  contents matter: the tests use one canonical jar, built by `test/fetch-jars.sh` from the pinned Temurin 21.0.5+11
  `jmods/java.base.jmod` (`test/MakeJavaBase.java`: sorted entries, stored, fixed timestamps), sha256
  `32a89216b161a647b9e817d49d474d11e82df3269e4eb9bb140af8f93bd2e7e0`, identical on Windows and Linux. A JDK's own
  `lib/modules` differs per OS (`ProcessImpl$*`, ...) and must not be used for outputs that are compared across hosts.
- **The standard library with its TASTy**: `scala-library-3.10.0.jar` (since 3.8 it ships `.tasty`; the Scala.js and
  Native platform jars do not), plus the target's libraries (`scala3-library_sjs1_3`, `scalajs-library`,
  `scalajs-javalib`, `scalajs-scalalib` for Scala.js; `scala3lib`, `scalalib`, `javalib`, `nativelib`, ... for Native).
  `test/fetch-jars.sh` fetches the exact set used by the tests (`target/jars/js-user.cp`, `native-user.cp`).
- **`-Xearly-tasty-output <dir>`** together with `-d <dir>`: the portable builds have no JVM backend, so `.tasty` files
  are only written through this option. Separate compilation of macros needs them.
- **Macros: `-Yretain-trees` in both compilations**, the one defining the macro and the one expanding it. The interpreter
  runs the macro's retained trees (a dependency's TASTy always contains them); nothing is loaded as a class.
  Stdlib code called by macros is interpreted from `scala-library`'s own `.tasty` or run natively as a host object:
  No separate stdlib jar with retained trees is needed (since 3.8 the published stdlib jar carries the TASTy; the fixtures in `test/fixtures/macro` call `List`, `Map`,
  `Vector`, `ArrayBuffer`, `groupBy`, `Regex`, `StringBuilder`, folds and string operations).
  JDK classes (`java.math.BigInteger`, `java.util.StringJoiner`, ...) have no TASTy: a macro that calls one that is
  not one of the interpreter's built-in intrinsics fails with "...there is no body to interpret".
  `-Ymacro-interpreter-debug` traces the trees the interpreter evaluates.

## Tests

```
sbt "export compilerJVM/Runtime/fullClasspath" | tail -1 > target/jvm.cp     # once, for `jvm`
test/run.sh jvm node                      # the JVM build, then the Node build, on this machine
docker/build-native.sh                    # Native: builds, then smokes in the container
test/run.sh native                        # smoke the already built Native binary again
test/run.sh docker-node docker-jvm        # the Node and JVM builds on Linux, in the container
docker/stress.sh 100                      # Native: 100 macro compiles
```

`test/run.sh` runs `test/smoke.sh`; `DOTC=<launcher> test/smoke.sh` does the same for any other dotc.

`test/smoke.sh` (see its header for the options) compiles the cases in `test/fixtures` for the Scala.js and Scala
Native targets and compares every output file (`.sjsir`, `.nir`, `.tasty`) with a fixed reference:

| Case | |
| --- | --- |
| `basic` | two files; also deterministic over 3 runs |
| `semantics` | Double/Float/Long edge values, constant folding, Unicode: where the Scala.js runtime differs from the JVM's |
| `macro` | `Macro_1` then `Use_2`: inline + quoted macros interpreted against stdlib code, `-Yretain-trees` in both steps |
| `neg` | must fail with exit code 1 and the published compiler's diagnostics |
| `scalino`, `scalino-same-run` | interpreter fixtures taken from scalino's test suite (separate compilation; macros used in their own run); the name is kept in the golden unit names |
| `pos` | the 112 single-file `tests/pos` sources (no special flags) named in `test/pos-sample.txt`, compiled one by one for the Scala.js target |
| `load` | `basic`, `semantics`, `macro` and three `pos` files, each compiled 4 times at the same time: the outputs must equal the reference and each other |

**What "identical" means.** For every unit except `neg` the reference is a golden hash list
`test/golden/<target>/<unit>.md5`, written by the JVM build of this compiler (`GOLDEN=write`, which compiles each unit
twice and refuses to write if the two differ). Each host must reproduce those hashes byte for byte, so a pass means
"the same bytes on every host and run" (JVM on Windows and Linux, Node on Windows and Linux, Native on Linux). `neg`
is compared with the published compiler's diagnostics as text (UTF-8 flags, since the reference JVM runs with them too).
Source URIs in `.sjsir` are mapped to a fixed one (`-scalajs-mapSourceURI`), so outputs do not depend on the checkout's path.

**Relation to the published compiler.** `test/golden/published-match.txt` records per unit whether the golden equals the
published compiler's output when the goldens were written (Windows, canonical java.base): 100 units do, 39 do not
and 4 cannot be compared (macros used in their own run, which the published compiler cannot compile). The published
compiler is not a host-independent reference: its names' hash codes are identity hash codes, so the order of members
taken from hash-ordered sets (static forwarders, given instances...) is whatever the JVM's identity hashes give. The
same input compiled by the published compiler on Linux gave other bytes than on Windows (`pos-andtypes` `Test.sjsir`:
`128e44e5...` on Linux, `cee29f4e...` on Windows, with the same inputs and the same java.base.jar; our Native build on Linux
gives the Windows one). The 39 that differ are:

- **Member order** in most `pos` units (`i0239`, `i11003`, `i11681`, `i13349`, `i14783`, ... see the file): the IR dumps show the same members in another order.
- **Positions of macro-expanded trees** (`.sjsir` of `macro`, `scalino/*`). The published compiler leaves the unpickled quote trees without
  spans, so the Scala.js backend gives them an enclosing node's position; the interpreter builds the trees itself and
  `Splicer.scala` gives nodes without a position of the call site's source the call's span. Only line/column differ.
- **Same-run macros** (a macro used in the run that defines it): the published compiler cannot compile them.
- `scalino/i8746` is left out: its macro prints `Expr#toString`, which contains an identity hash.

A fixture directory can hold a `flags` file (extra dotc flags) and an `xfail` file (a message the compile must fail
with: a known gap, such as `scalino-same-run/interpreter-regressions`, which calls a `StringJoiner` method that has no intrinsic).

**Determinism fixes this depends on.**
- `82a97d950d`: the JVM pickled on a second thread that interned names concurrently; `Pickler.ParallelPickling` is now `false`.
- `a01808ae83`: `TypeName` and `DerivedName` used `System.identityHashCode`, so hash-ordered member sets varied between runs of the
  same JVM build (the same `pos-i6384` compiled 10 times gave 2 distinct `app.sjsir`; 20 of 20 identical after the fix).

The published compiler's outputs are cached in `target/ref-<fixtures hash>/` (used by `neg` and by `GOLDEN=write`); delete it to regenerate.

## Known limits

- No JVM bytecode: there is no `genBCode` (excluded in `build.sbt`), so no `-d` classes and no `.class` for macros;
  macros are interpreted. Compiler plugins other than the built-in Scala.js and Scala Native ones are not loaded
  (no class loading; `-Xplugin` only works for `nscplugin`, which is compiled in). Macro annotations are not supported by the interpreter.
- The interpreter covers what has been exercised, not everything; calls into JDK classes without an intrinsic fail (see above).
- Native: Linux x86_64 only so far, built in Docker; the debug link is 79 MB; expansion of a macro runs on a
  dedicated 512 MB-stack thread (`HostCompat.runWithBigStack`).
- Node: see `javalib-node/README.md` (read-only file access, writing plain files, reading zips; writing jars,
  zip file systems, ZIP64 throw; `WeakHashMap` is strong; no threads: the compiler runs inline). The launcher is needed
  for the stack size.
- The MiniPhase override table (`target/generated/MiniPhaseOverrides.scala`) is generated from the JVM classes and
  reused by JS and Native: after adding or changing a MiniPhase delete it (or run `sbt genMiniPhaseOverrides`) and build again.
- `-Yexplicit-nulls`/`-language:unsafeNulls` flags for compiling the compiler itself are in `build.sbt`.

## Test status (last full run)

All cases of `test/smoke.sh` (`basic`, `semantics`, `macro`, `neg`, `scalino`, `scalino-same-run`, `pos` with 112 files, `load`), js and native targets
where applicable, against the goldens, with the canonical `java.base.jar`:

| Host | Result | Wall time |
| --- | --- | --- |
| JVM (Windows) | all pass | 62 min |
| Node (Windows) | all pass | 47 min |
| Native (Linux, Docker) | all pass | 0.5 min (smoke only) |
| Node (Linux, Docker) | all pass | 105 min |
| JVM (Linux, Docker) | all pass (`test/run.sh docker-jvm`) | 93 min |

Determinism: every unit is compiled 3 times (`basic`, `semantics`, `pos` goldens are written from two compiles) and `load` compiles
4 times concurrently on every host; all outputs are identical. `docker/stress.sh 100` (the `macro` fixture, two steps, 100 times with the Native
binary) was last run before the determinism fixes: 100 identical outputs, 0 hangs, 0 crashes (median 5.3 s per step).

## Origin

The macro tree interpreter, the patches that make dotc and Scala Native's `nir`/`nscplugin`/`util` sources
portable (including the pure-Scala `SHA1.scala` and the `0001`, `0002` and `0004` patches under
`vendor/scala-native/patches/`), and the `scalino*` test fixtures come from
[lolgab/scalino](https://github.com/lolgab/scalino) (Apache-2.0).
