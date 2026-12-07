#!/usr/bin/env bash
# Smoke test for a portable dotc build: compiles the fixtures in test/fixtures for the Scala.js
# (-scalajs) and Scala Native (-Xplugin-require:scalanative) targets, and checks that the output
# (.sjsir / .nir / .tasty) is byte-identical to what the published scala3-compiler 3.10.0 produces
# (with its nscplugin 0.5.13 for Native), and that compiling is deterministic (3 runs, same hashes).
#
# Usage:
#   DOTC="java -cp <portable classpath> dotty.tools.dotc.Main" portable/test/smoke.sh
#   DOTC="node portable/compiler/js/target/.../main.js"        portable/test/smoke.sh   # JS build
#   DOTC=/path/to/dotc-native                                  portable/test/smoke.sh   # Native build
# DOTC is split on whitespace (no spaces inside paths); the dotc flags are appended to it.
# Optional env:
#   TARGETS="js native"   subset of targets to check (default both)
#   REF_JAVA=java         JVM running the published reference compiler
#   JAVA_BASE_HOME=...    JDK whose java.base becomes -javabootclasspath (default JAVA_HOME / PATH java);
#                         pin it (e.g. to JDK 21) for outputs independent of the JDK that ran the build
# Downloads (once) published jars to portable/target/jars (see fetch-jars.sh) and caches the reference
# outputs in portable/target/ref-<fixtures hash>/; delete that dir to regenerate. Works in Git Bash
# on Windows and on Linux. Exit status is non-zero if any check fails.
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PORTABLE="$(cd "$HERE/.." && pwd)"
FIX="$HERE/fixtures"
JARS="$PORTABLE/target/jars"
: "${DOTC:?set DOTC to the dotc launcher command}"
REF_JAVA="${REF_JAVA:-java}"
TARGETS="${TARGETS:-js native}"

"$HERE/fetch-jars.sh" || exit 2

if command -v cygpath >/dev/null 2>&1; then SEP=';'; native() { cygpath -m "$1"; }; else SEP=':'; native() { echo "$1"; }; fi
cpof() { local out="" l; while IFS= read -r l; do [[ -n "$l" ]] && out+="${out:+$SEP}$(native "$l")"; done < "$1"; echo "$out"; }

REF_CP="$(cpof "$JARS/ref-compiler.cp")"
NSC="$(native "$(head -1 "$JARS/nscplugin.cp")")"
JB="$(native "$JARS/java.base.jar")"
FILES=(Hello.scala Bigger.scala)
FIXHASH="$(cat "$FIX"/*.scala | md5sum | cut -c1-8)"
REFDIR="$PORTABLE/target/ref-$FIXHASH"
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT

# flags <target> <ref|ours>: dotc flags for the target; $2 only matters for the plugin jar
flags() {
  local common="-color:never -javabootclasspath $JB"
  case "$1" in
    js) echo "$common -scalajs -classpath $(cpof "$JARS/js-user.cp")" ;;
    native) echo "$common -Xplugin-require:scalanative $([[ $2 == ref ]] && echo "-Xplugin:$NSC") -classpath $(cpof "$JARS/native-user.cp")" ;;
  esac
}

# compile <launcher> <target> <ref|ours> <outdir>
compile() {
  local out="$4"; mkdir -p "$out"
  (cd "$FIX" && $1 $(flags "$2" "$3") -d "$(native "$out")" -Xearly-tasty-output "$(native "$out")" "${FILES[@]}") > "$out.log" 2>&1
}

# .class files are not compared: the portable build has no JVM backend (the reference writes them too)
hashes() { (cd "$1" && find . -type f ! -name '*.class' | LC_ALL=C sort | xargs md5sum); }

fail=0
for t in $TARGETS; do
  ref="$REFDIR/$t"
  if [[ ! -f "$ref.ok" ]]; then
    echo "[$t] building reference with published scala3-compiler 3.10.0"
    rm -rf "$ref"
    if ! compile "$REF_JAVA -cp $REF_CP dotty.tools.dotc.Main" "$t" ref "$ref"; then
      echo "[$t] FAIL: reference compile failed, see $ref.log"; fail=1; continue
    fi
    touch "$ref.ok"
  fi
  for i in 1 2 3; do
    if ! compile "$DOTC" "$t" ours "$WORK/$t$i"; then
      echo "[$t] FAIL: compile #$i failed:"; head -30 "$WORK/$t$i.log"; fail=1; continue 2
    fi
  done
  n=$(hashes "$ref" | wc -l)
  [[ $n -gt 0 ]] || { echo "[$t] FAIL: reference produced no files"; fail=1; continue; }
  if hashes "$WORK/${t}1" | diff -q - <(hashes "$ref") >/dev/null; then
    echo "[$t] PASS: $n files identical to the published compiler"
  else
    echo "[$t] FAIL: output differs from the published compiler (< ours, > reference):"
    diff <(hashes "$WORK/${t}1") <(hashes "$ref") | head -20; fail=1
  fi
  if hashes "$WORK/${t}1" | diff -q - <(hashes "$WORK/${t}2") >/dev/null &&
     hashes "$WORK/${t}1" | diff -q - <(hashes "$WORK/${t}3") >/dev/null; then
    echo "[$t] PASS: deterministic over 3 runs"
  else
    echo "[$t] FAIL: not deterministic"; fail=1
  fi
done
exit $fail
