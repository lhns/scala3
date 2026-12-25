# portable dotc

A Scala 3.10.0 compiler (this checkout's `compiler/` and `tasty/` sources, plus a macro
interpreter and host implementations from this directory, see "Origin") cross-compiled by the
sub-build in this directory to **three hosts**: the JVM, **Node** (Scala.js) and a **Scala Native** binary,
so that dotc can run where there is no JVM. It compiles for the Scala.js (`-scalajs`, `.sjsir`) and Scala
Native (`-Xplugin-require:scalanative`, `.nir`) targets, with the Scala.js IR writer and Scala Native's
`nscplugin` built in; macros run in a tree interpreter (no class loading), which needs
`-Yretain-trees`. For most test units the output is byte-identical to the published `scala3-compiler` 3.10.0's; all
of it is identical across the three hosts (see "Tests" for what is claimed and how it is checked).

The sub-build (`build.sbt`) is independent of the repo's own build. Layout:

| Path | What |
| --- | --- |
| `build.sbt`, `project/`, `tools/` | `compilerJVM`, `compilerJS`, `compilerNative` (one crossProject over the repo's sources), `javalibNode`; the table generator (for JS and Native) |
| `compiler/shared/` | every host: driver, `Main`, macro interpreter, phase stubs, sbt interface ports, `xsbti` stand-ins, `PortableHostCompat` |
| `compiler/jvm/` | JVM: `HostCompat`, with upstream's reflection |
| `compiler/jvm-native/` | JVM and Native: the `HostCompat` members that use threads |
| `compiler/nonjvm/` | JS and Native: the `HostCompat` members answered from a generated table, `java.net.URL`, `java.security.MessageDigest` (MD5) |
| `compiler/native/` | Native: `HostCompat`, `SecureRandom`, `Timer`, `TimerTask` (never fires) |
| `compiler/js/` | JS: `HostCompat`, `concurrent`, the entry point; `launcher/dotc.js` runs the linked JS in a worker thread with a big stack |
| `interfaces/src` | Scala ports of the repo's `interfaces/src` (Java), used instead of it |
| `javalib-node/` | the JDK classes Scala.js lacks (`java.io.File`, `java.nio.file.*`, zip reading...) over Node's `fs`; see its README |
| `vendor/` | Scala Native `nir`/`nscplugin`/`util` sources and their patches; the Scala.js IR replacement file |
| `docker/` | Linux container: Native build, stress, benchmark, upstream's own build and tests |
| `test/` | `smoke.sh`, `run.sh` (runs it on a given host), fixtures, golden hashes, the upstream-diff audit |

## Living next to upstream's build

scala3's own build (`sbt` at the repo root) compiles and tests this tree without loading `portable/`.
What the portable build needs different it takes from here.

### Replaced files and the drift guard

A source under `compiler/<dir>/src/main/scala` with the same relative path as one under the repo's
`compiler/src` replaces `compiler/src/<path>` on the hosts that compile `<dir>`. Two portable sources for
one path on one host fail the build. The first line records what was replaced or ported:

```
// shadows compiler/src/<path> @ <git blob sha>
// Scala port of <path of the .java> @ <git blob sha>
```

When that file changes upstream, the build fails until the change is ported and the sha updated
(`git diff <old sha> <new sha>` shows it). The sha is that of the file with LF line ends:
`tr -d '\r' < <file> | git hash-object --stdin`.

`dotc/config/Properties.scala` is the one exception: `build.sbt` generates it from upstream's, with the
`compiler.properties` resource lookup replaced by constants, and fails if it no longer finds the lookup.
`keepSource` in `build.sbt` leaves out what needs a JVM or a library without a portable build.

### Seams

Where one call in an upstream file is missing on a host, it goes through `dotc.util.HostCompat`. The one in
`compiler/src` (compiled by scala3's own build) keeps upstream's behaviour; `jvm`, `native` and `js` each replace it,
and share what they can in traits (`PortableHostCompat`, `ThreadedHostCompat`, `TableHostCompat`). A new member goes
into all four; changing the `compiler/src` one means updating the sha in the other three.

| Member | Abstracts | `compiler/src` | Portable JVM | Native | JS |
| --- | --- | --- | --- | --- | --- |
| `executionContext` | background futures | global | global | global | runs inline |
| `scalaLibraryVersionNumber`, `...String` | `scala.util.Properties` reads a resource | `Properties` | `Properties` | `Properties` | build constant |
| `runtimeJavaFeatureVersion` | `Runtime.version()` | it | `Int.MaxValue` | same | same |
| `openMultiReleaseJar` | `Runtime.Version` | release-aware `JarFile` | `ZipFile`, no release selection | same | same |
| `toURL` | `URI#toURL` | it | it | it | `new URL(string)` |
| `ifHasJrt` | the running JDK's classes (`jrt:/`, `ct.sym`) | looks them up | never: `-javabootclasspath` | never | never |
| `dumpStack`, `exit` | `Thread.dumpStack`, `System.exit` | them | them | them | stack trace, `process.exit` |
| `newInstance` | `-Yreporter` by class name | reflection | `ClassNotFoundException` | same | same |
| `newContextBase` | plugin loading needs class loading | `ContextBase` | `PortableContextBase` | same | same |
| `declaredMethodNames` | `Class#getDeclaredMethods` in `MegaPhase` | reflection | reflection | generated table | generated table |
| `constructorParameterNames` | reflective parameter names for `-Wunused` | reflection | reflection | generated table | generated table |
| `zincHasDependencyByMacroExpansion` | `getFields` on a Zinc enum | reflection | `true` | `true` | `true` |
| `toLowerCaseEnglish` | `java.util.Locale` | `Locale.ENGLISH` | per `Char` | per `Char` | per `Char` |

The portable ones also have what only `Main` and the interpreter use (`runWithBigStack`, `hitEnd`,
`stringStream`).

Not a `HostCompat` member: `ClassPathFactory` and `FileWriters` ask `dotc.config.Properties` (generated for
the portable build) instead of `scala.util.Properties` for `propOrFalse` and `isWin`.

### Driver, phases, nscplugin

`PortableDriver` (which the portable `dotc.Main` extends) creates a `PortableContextBase` and a
`PortableCompiler`. `PortablePhases` is upstream's phase plan minus `GenBCode`, `ExtractAPI` and the two
semanticdb phases: those files are stubs here, so that upstream's `Compiler` still compiles, and filtering
them out keeps their real code unreachable for the linkers. `PortableScalacCommand` makes `-Xshow-phases`
list that plan. `PortableContextBase` loads no plugins at run time; `nscplugin` is compiled in and enabled
by `-Xplugin-require:scalanative`. Any reachable `new ContextBase` would link the reflective plugin loader,
hence the `newContextBase` seam (`CliCommand`) and `vendor/scala-native/patches/0101-portable-context-base.patch`,
which does the same inside `nscplugin`.

### Macro interpreter

`compiler/shared` replaces `quoted/Interpreter`, `transform/Splicer`, `transform/MacroAnnotations` and
`core/MacroClassLoader` (and adds `quoted/Host{Resource,Value}Calls`), for every portable host including
the JVM. There is no runtime switch: scala3's own build keeps reflective macros. `-Xdebug-macros` traces the
trees the interpreter evaluates. Because the two builds execute macros differently, the bootstrapped
upstream compiler could serve as a differential oracle for the interpreter; that is not implemented.

### What differs from upstream

`test/check-upstream-diff.sh` compares every path changed outside `portable/` against 3.10.0 with
`test/upstream-diff.txt`, which gives the reason for each, and fails on an unexpected or missing one.

These are fixes that upstream could take, independent of the portable build:

| Fix | Test |
| --- | --- |
| `core/Names`: type and derived names hash by name table order, not identity | `NameTest` |
| `transform/Pickler`: `ParallelPickling = false`, so output does not depend on thread timing | none (timing); the goldens check it |
| `inlines/Inliner`: see through aliases of opaque types in a macro expansion's type | `tests/pos-macros/opaque-behind-alias` |
| `transform/PickleQuotes`: a quote inlined from another file is pickled with its own source | `tests/pos/quote-inlined-from-other-file.scala` |
| `typer/Namer`: constructor proxy for a class compiled from `-sourcepath` | `tests/pos-special/sourcepath-proxy` (in `CompilationTests`) |
| `io/PlainFile`: equality by path, not by interned identity | `AbstractFileTest` (passes without the fix on the JVM) |

## Upstream build and tests

From a host Git Bash, at the repo root:

```
portable/docker/upstream-gates.sh <tree-name> [a b c d e]
```

runs scala3's own build on this checkout in the container. Logs, `gates.txt` (one exit code per gate) and
the JUnit reports go to `portable/target/upstream-gates/<tree-name>` (or `$OUT`).

| Gate | What |
| --- | --- |
| a | non-bootstrapped compile: interfaces and compiler, sbt-bridge, repl (three sbt runs) |
| b | bootstrapped compile: compiler, sbt-bridge, repl, presentation compiler, language server |
| c | `testCompilation macro` |
| d | JUnit: determinism, name hash codes, plugins, profiler, io, classpath, sbt; sbt-bridge tests |
| e | full bootstrapped `testCompilation` |

Judge failures against a baseline: run the same gates on a checkout of the tag `3.10.0`
(`git worktree add <dir> 3.10.0`) under another `<tree-name>`, and compare the failing tests in the reports
and the `[error]` lines of the logs. The tag has no `portable/`, and the script runs itself from the tree it
tests, so copy `portable/docker/` into that checkout first.

## Build and run

All commands from `portable/`. JDK 17+ and sbt are needed to build; the sbt options are in `.jvmopts`.

### JVM

```
sbt compilerJVM/compile "export compilerJVM/Runtime/fullClasspath"   # last line: the runtime classpath
java -Xss512m -cp <that classpath> dotty.tools.dotc.Main <dotc arguments>
```

The JVM build has no bytecode backend: it is for the Scala.js and Scala Native targets, like all three hosts.

### Node (Scala.js)

```
sbt compilerJS/fastLinkJS
node compiler/js/launcher/dotc.js <dotc arguments>
```

The JS and Native builds first compile the JVM build and run `genMiniPhaseOverrides`, which writes
`target/generated/MiniPhaseOverrides.scala`: tables of what upstream and the JVM build find by reflection (the
MiniPhases' overridden methods, the constructor parameter names of the tree classes).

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
  `-Xdebug-macros` traces the trees the interpreter evaluates.

## Tests

```
sbt "export compilerJVM/Runtime/fullClasspath" | tail -1 > target/jvm.cp     # once, for `jvm`
test/run.sh jvm node                      # the JVM build, then the Node build, on this machine
docker/build-native.sh                    # Native: builds, then smokes in the container
test/run.sh native                        # smoke the already built Native binary again
test/run.sh docker-node docker-jvm        # the Node and JVM builds on Linux, in the container
docker/stress.sh 100                      # Native: 100 macro compiles
test/env.sh                               # outputs do not depend on the surroundings (JVM and Node, here)
javalib-node/test/run.sh                  # javalib-node behaves as the JDK does
```

`test/run.sh` runs `test/smoke.sh`; `DOTC=<launcher> test/smoke.sh` does the same for any other dotc.

`test/smoke.sh` (see its header for the options) compiles the cases in `test/fixtures` for the Scala.js and Scala
Native targets and compares every output file (`.sjsir`, `.nir`, `.tasty`) with a fixed reference:

| Case | |
| --- | --- |
| `basic` | two files; also deterministic over 3 runs |
| `longname` | class names over 240 characters, shortened with an MD5 as the published compiler does |
| `semantics` | Double/Float/Long edge values, constant folding, Unicode: where the Scala.js runtime differs from the JVM's |
| `macro` | `Macro_1` then `Use_2`: inline + quoted macros interpreted against stdlib code, `-Yretain-trees` in both steps |
| `annot-throws` | a macro annotation that throws: the error must carry the thrown message |
| `neg` | must fail with exit code 1 and the published compiler's diagnostics, including an import suggestion |
| `errors` | a diagnostic, no crash or hang: missing classpath entry, truncated and non-TASTy `.tasty`, an expression beyond the recursion limit (as the published compiler), a macro without `-Yretain-trees`, a throwing and a diverging macro |
| `wunused` | like `neg`: `-Wunused` on patterns over `quotes.reflect` extractors |
| `scalino`, `scalino-same-run` | interpreter fixtures taken from scalino's test suite (separate compilation; macros used in their own run); the name is kept in the golden unit names |
| `pos` | the 112 single-file `tests/pos` sources (no special flags) named in `test/pos-sample.txt`, compiled one by one for the Scala.js target |
| `load` | `basic`, `semantics`, `macro` and three `pos` files, each compiled 4 times at the same time: the outputs must equal the reference and each other |

**Environment.** `test/env.sh` compiles `basic`, `macro` and a `tests/pos` file for both targets on the JVM and Node
under changed surroundings (a `-sources.jar` next to each classpath jar, another checkout path, spaces and non-ASCII
characters in paths, a Turkish locale, other time zones, CRLF sources) and requires unchanged outputs, or, where a
change is by design, the published compiler's: positions in TASTy move with CRLF, and a macro's `toUpperCase` follows the
JVM's `user.language`. A Node variation that the runtime ignores is reported as skipped (`LANG` and `TZ` on Windows).
A Windows JVM gets its arguments in the ANSI code page, so paths outside it cannot be given to any JVM program.

**javalib-node.** `javalib-node/test/run.sh` runs one program on the JVM and on Node with `javalib-node` (paths, files,
streams, zip and jar reading) and requires equal output; path semantics are the host's, so Windows and POSIX paths are
each checked on their own host.

**Determinism.** `basic`, `semantics` and `longname` are compiled 3 times and `load` 4 times concurrently, with identical
outputs required; every golden is written from two compiles.

**What "identical" means.** For every unit except `neg`, `wunused` and the expected failures the reference is a golden hash list
`test/golden/<target>/<unit>.md5`, written by the JVM build of this compiler (`GOLDEN=write`, which compiles each unit
twice and refuses to write if the two differ). Each host must reproduce those hashes byte for byte, so a pass means
"the same bytes on every host and run" (JVM on Windows and Linux, Node on Windows and Linux, Native on Linux). `neg` and `wunused`
are compared with the published compiler's diagnostics as text (UTF-8 flags, since the reference JVM runs with them too).
Source URIs in `.sjsir` are mapped to a fixed one (`-scalajs-mapSourceURI`), so outputs do not depend on the checkout's path.

**Relation to the published compiler.** `test/golden/published-match.txt` records per unit whether the golden equals the
published compiler's output when the goldens were written (Windows, canonical java.base): 102 units do, 39 do not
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

A fixture directory can hold a `flags` file (extra dotc flags) and an `error` or `xfail` file (a message the compile
must fail with: `error` for a diagnostic that is meant to happen, `xfail` for a known gap, such as `scalino-same-run/interpreter-regressions`, which calls a `StringJoiner` method that has no intrinsic).

The published compiler's outputs are cached in `target/ref-<fixtures hash>/` (used by `neg`, `wunused` and by `GOLDEN=write`); delete it to regenerate.

### Sweep over `tests/`

`test/sweep/` (scala-cli, Scala 3.10.0) compiles whole `tests/` directories with the published compiler and with
`compilerJVM`, in one JVM (each compiler in its own class loader, recycled every 200 units), and compares the two
(T2: runs what each produces):

| Suite | Directories | Targets |
| --- | --- | --- |
| T1 | `tests/pos`, `tests/neg` | Scala.js |
| T1n | the same | Scala Native (published with `nscplugin`) |
| T2 | `tests/run`, `tests/run-macros` | Scala.js, linked and run with node |
| T3 | `tests/pos-macros`, `tests/neg-macros` | both |

```
test/fetch-jars.sh
sbt "export compilerJVM/Runtime/fullClasspath" | tail -1 > target/jvm.cp
test/sweep/run.sh --suite T3 --jobs 3        # also T1 (about 45 minutes on 16 cores) and T1n (75)
test/sweep/run.sh --suite T1 --filter 'js/pos/i9967' --rerun --keep    # one unit; --keep leaves the outputs in target/sweep/work
test/sweep/run.sh --suite T2 --jobs 3        # about 20 minutes; needs node; --run-timeout SECONDS (default 30)
test/sweep/run.sh report                     # test/matrix/<suite>.md and .xfail from target/sweep
```

Results are one JSON file per unit in `target/sweep/<suite>/`; units that have one are skipped, so an interrupted
run is resumed by starting it again (`--rerun` recompiles, `--budget SECONDS` stops cleanly, `--limit N --sample`
spreads N units over the suite, `--jobs N` compiles N units at once). `SWEEP_XMX` is the heap (default 3g). Units are found as upstream's vulpix finds
them: a file, or a directory compiled in the order of its `_N` suffixes, with the `//> using options` of each step's
files and vulpix's flags that change what compiles (`-Wsafe-init` for `pos`, `-Xcheck-macros` for the macro suites,
`-indent -Yno-deep-subtypes -Yno-double-bindings`). Unlike upstream it leaves out `-Ycheck:all`, `-Xsemanticdb`,
`-Yforce-sbt-phases`, `-Xverify-signatures` and `-Xtarget`, and it does not check `// error` annotations or
`.check` files: the published compiler is the reference. `-Yretain-trees` is added for our compiler in the macro
suites and for units that mention `quoted`. Skipped: units with Java sources (there is no javac step), `// scalajs: --skip`
(Scala.js), other target platforms and other compiler versions.

The published compiler's classpath is the given `java.base.jar` and, unlike ours, also the modules of the JDK that
runs it (the recorded matrices: Temurin 25 on Windows), so tests that use `java.desktop` and the like differ.

**T2** links each compiler's output as upstream's `ScalaJSCompilationTests` does (linker 1.22.0 with `checkIR`,
`Test.main`, a plain script; compliant semantics under `// scalajs: --compliant-semantics`) against the published
3.10.0 libraries, runs it with `node` in the unit's work directory, and compares stderr followed by stdout with
`<unit>.scala-js.check` or `<unit>.check`, as vulpix does; without one the unit only has to exit normally (note
`differs-from-published` if it prints something else). `run-macros` gets `-Xcheck-macros`; upstream does not run it on
Scala.js, so it has no `--skip` tags. Kinds:

| Kind | Meaning |
| --- | --- |
| `pass` | ours compiles, links, runs and matches |
| `published-fails` | the published compiler's output does not pass (the diff starts with the stage: `compile`, `link`, `run`, `output`), so the unit is excluded |
| `ours-compile-fail`, `ours-link-fail`, `ours-run-fail`, `output-diff`, `timeout` | only ours fails, at this stage; the diff ends with the `.sjsir` files that differ from the published compiler's |

The sweeps T1, T1n and T3 compare the two compilers' outputs instead. Compared, in this order: whether it failed, the diagnostics (severity, message, file, line; as a multiset),
`.tasty` bytes, and the `.sjsir`/`.nir` files; IR that differs in bytes is printed with its members sorted and
without positions before it counts as different (note `ir-reordered` if the two are then equal). The kinds:

| Kind | Meaning |
| --- | --- |
| `same` | equal; in `neg` also when both fail with the same diagnostics (note `both-fail`) |
| `diag-diff`, `exit-diff` | other diagnostics; one fails and the other does not |
| `tasty-diff`, `ir-diff` | other output; note `same-names`: the two name tables hold the same names, so most likely only the order differs |
| `ours-crash` | our compiler threw or did not finish |
| `published-fails` | nothing to compare: the published compiler threw, or a `pos` unit that both reject alike |
| `skipped`, `not-run` | see above |

`test/matrix/<suite>.md` has the counts, `test/matrix/<suite>.xfail` every other unit with its reason class, from
the rules in `test/sweep/reasons.txt`.

Not everything is stable from run to run. A reused compiler orders some members by what it compiled before (the name
table is global), and the published compiler by identity hashes, so `tasty-diff` units with `same-names`, the
`order-dependent-choice` class and the `ir-reordered` notes change between runs: compare a new matrix with the old one
unit by unit, and rerun a changed unit alone (`--filter`, `--rerun`, which starts a fresh compiler) before reading it as a
change of behaviour. The T3 kinds were identical over two runs; in T1, rerunning the units that differed turned about a
sixth of them into `same`.

## Known limits

- The sweep's reason classes (`test/matrix/*.xfail`) list what is known to differ, mostly in macros: missing
  interpreter intrinsics and checks, other trees in expansions, and another order of members.
- Macros that compile but expand differently (T2): a quoted pattern with statements before the hole
  (`'{ println("a"); $x }`, `'{ def f = 1; $g(f) }`) does not match, and `show` with an explicit `Printer`
  returns source code whatever the printer.
- TASTy records the source files of macro-built trees relative to the working directory, not to `-sourceroot`.
- No JVM bytecode: `GenBCode` is a stub, so there are no `-d` classes and no `.class` files for macros;
  macros are interpreted.
- No compiler plugins besides the built-in Scala.js and Scala Native ones: `-Xplugin` loads nothing
  (no class loading). `-Yreporter` cannot name a class.
- The interpreter covers what has been exercised, not everything; calls into JDK classes without an
  intrinsic fail (see above). It runs macro annotations too; the only fixture for them is one that throws.
- `Class.forName` in a macro always finds nothing, on every host (so jsoniter-scala's reflective `NameMapper`
  path, e.g. for `withDiscriminatorFieldName(Some("type"))`, is not supported).
- Multi-release jars: the release-specific entries are not selected.
- Native: Linux x86_64 only so far, built in Docker; the debug link is 79 MB; no timer, so there is no
  periodic progress output, and import suggestions have only their overall time budget, none per candidate;
  the compiler runs on a dedicated thread with a 512 MB stack (`HostCompat.runWithBigStack`).
- Node: see `javalib-node/README.md` (read-only file access, writing plain files, reading zips; writing jars,
  zip file systems, ZIP64 throw; `WeakHashMap` is strong; no threads: the compiler runs inline). The launcher
  is needed for the stack size.
- `-Yexplicit-nulls`/`-language:unsafeNulls` flags for compiling the compiler itself are in `build.sbt`.

## Origin

The macro tree interpreter, the patches that make dotc and Scala Native's `nir`/`nscplugin`/`util` sources
portable (including the pure-Scala `SHA1.scala` and the `0001`, `0002` and `0004` patches under
`vendor/scala-native/patches/`), and the `scalino*` test fixtures come from
[lolgab/scalino](https://github.com/lolgab/scalino) (Apache-2.0).
