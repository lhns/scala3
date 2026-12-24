#!/usr/bin/env bash
# Downloads (idempotently) the published jars the smoke test needs from Maven Central into
# portable/target/jars, and writes classpath lists (one jar path per line) there:
#   ref-compiler.cp   published scala3-compiler 3.10.0 and its runtime dependencies
#   nscplugin.cp      Scala Native compiler plugin 0.5.13 for Scala 3.10.0 (the reference's -Xplugin)
#   native-user.cp    Scala Native 3.10.0+0.5.13 runtime libs (user classpath for the native target)
#   js-user.cp        Scala.js 1.22.0 library jars (user classpath for -scalajs)
#   java.base.jar     the JDK's java.base classes (for -javabootclasspath), built by MakeJavaBase.java from
#                     the pinned Temurin JDK's jmods/java.base.jmod (also downloaded)
# Usage: fetch-jars.sh        (needs bash, curl, java, tar, sha256sum)
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JARS="$HERE/../target/jars"
mkdir -p "$JARS"
M=https://repo1.maven.org/maven2

get() { # <group path> <artifact> <version>: print the jar's path, downloading it if needed
  local f="$JARS/$2-$3.jar"
  if [[ ! -s "$f" ]]; then
    echo "fetch $2-$3.jar" >&2
    # separate commands: `set -e` ignores a failure on the left of `&&`
    curl -fsSL --retry 3 -o "$f.tmp" "$M/$1/$2/$3/$2-$3.jar"
    mv "$f.tmp" "$f"
  fi
  echo "$f"
}

# the versions are the build's (build.sbt, project/plugins.sbt)
S=$(sed -n 's/^val dotcVersion = "\([^"]*\)".*/\1/p' "$HERE/../build.sbt")
plugin() { sed -n "s/.*\"$1\" *% *\"\([^\"]*\)\".*/\1/p" "$HERE/../project/plugins.sbt"; }
SN=$(plugin sbt-scala-native); SJS=$(plugin sbt-scalajs); SNL="$S+$SN"; ASM=9.10.1
[[ -n "$S" && -n "$SN" && -n "$SJS" ]] || { echo "cannot read the versions from build.sbt / plugins.sbt" >&2; exit 1; }

{
  get org/scala-lang scala3-compiler_3 $S
  get org/scala-lang scala3-interfaces $S
  get org/scala-lang tasty-core_3 $S
  get org/scala-lang scala3-library_3 $S
  get org/scala-lang scala-library $S
  get org/scala-lang scala3-directives-parser_3 $S
  for a in asm asm-tree asm-analysis asm-commons asm-util; do get org/ow2/asm $a $ASM; done
  get org/scala-sbt compiler-interface 1.12.0
  get org/scala-sbt util-interface 1.11.5
} > "$JARS/ref-compiler.cp"

get org/scala-native "nscplugin_$S" $SN > "$JARS/nscplugin.cp"

{
  get org/scala-native scala3lib_native0.5_3 "$SNL"
  get org/scala-native scalalib_native0.5_3 "$SNL"
  for a in nativelib javalib auxlib clib posixlib windowslib; do get org/scala-native ${a}_native0.5_3 $SN; done
  get org/scala-lang scala-library $S  # the platform libs ship no .tasty; typing needs the stdlib's
} > "$JARS/native-user.cp"

{
  get org/scala-lang scala3-library_sjs1_3 $S
  get org/scala-js scalajs-scalalib_2.13 $S
  get org/scala-js scalajs-library_2.13 $SJS
  get org/scala-js scalajs-javalib $SJS
  get org/scala-lang scala-library $S  # the platform libs ship no .tasty; typing needs the stdlib's
} > "$JARS/js-user.cp"

# java.base.jar: the same bytes on every host. It is built from the pinned Temurin JDK's jmods/java.base.jmod
# (not from the local JDK: a Windows and a Linux JDK differ in OS-specific classes, and dotc's member order
# depends on the names it interns while scanning java.lang), by test/MakeJavaBase.java (sorted, stored, fixed times).
JDK_TGZ=OpenJDK21U-jdk_x64_linux_hotspot_21.0.5_11.tar.gz
JDK_URL="https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.5%2B11/$JDK_TGZ"
JDK_SHA256=3c654d98404c073b8a7e66bffb27f4ae3e7ede47d13284c132d40a83144bfd8c
JAVA_BASE_SHA256=32a89216b161a647b9e817d49d474d11e82df3269e4eb9bb140af8f93bd2e7e0
if [[ ! -s "$JARS/java.base.jar" ]]; then
  if [[ ! -s "$JARS/java.base.jmod" ]]; then
    echo "fetch $JDK_TGZ" >&2
    curl -fsSL --retry 3 -o "$JARS/$JDK_TGZ.tmp" "$JDK_URL"
    echo "$JDK_SHA256  $JARS/$JDK_TGZ.tmp" | sha256sum -c - >&2
    tmp="$JARS/jdk-extract"; rm -rf "$tmp"; mkdir -p "$tmp"
    tar -xzf "$JARS/$JDK_TGZ.tmp" -C "$tmp" --wildcards '*/jmods/java.base.jmod'
    mv "$tmp"/*/jmods/java.base.jmod "$JARS/java.base.jmod"
    rm -rf "$tmp" "$JARS/$JDK_TGZ.tmp"
  fi
  java "$HERE/MakeJavaBase.java" "$JARS/java.base.jmod" "$JARS/java.base.jar.tmp"
  mv "$JARS/java.base.jar.tmp" "$JARS/java.base.jar"
fi
echo "$JAVA_BASE_SHA256  $JARS/java.base.jar" | sha256sum -c - >&2 || { echo "java.base.jar is not the pinned one" >&2; exit 1; }
echo "jars ready in $JARS" >&2
