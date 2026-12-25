#!/usr/bin/env bash
# javalib-node conformance: runs Conformance.scala on the JVM (the reference) and on Node with javalib-node,
# each in an empty directory, and requires equal output. Lines starting with `reject ` are inputs that
# javalib-node refuses on purpose and the JVM accepts: they are only checked for the refusal.
# Path semantics are the host's, so Windows paths are only checked on Windows and POSIX paths elsewhere.
# Usage (Git Bash or Linux): portable/javalib-node/test/run.sh
# (builds with sbt first; NO_BUILD=1 reuses the last build). Output: portable/target/javalib-test/{jvm,node}.out
set -uo pipefail
PORTABLE="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
OUT="$PORTABLE/target/javalib-test"
mkdir -p "$OUT"
if command -v cygpath >/dev/null 2>&1; then windows=1; native() { cygpath -m "$1"; }; else windows=; native() { echo "$1"; }; fi

if [[ -z "${NO_BUILD:-}" ]]; then
  (cd "$PORTABLE" && sbt -J-Xmx2g -batch javalibTestJS/fastLinkJS "export javalibTestJVM/Runtime/fullClasspath") > "$OUT/build.log" 2>&1 ||
    { tail -30 "$OUT/build.log"; exit 2; }
  tr -d '\r' < "$OUT/build.log" | grep -E 'scala-library.*\.jar' | tail -1 > "$OUT/jvm.cp"
fi
CP="$(cat "$OUT/jvm.cp")"

run() { # <name> <command...>
  local name="$1"; shift
  rm -rf "$OUT/$name.dir"; mkdir -p "$OUT/$name.dir"
  (cd "$OUT/$name.dir" && "$@") > "$OUT/$name.out" 2>&1 || { echo "$name failed:"; tail -20 "$OUT/$name.out"; exit 1; }
  tr -d '\r' < "$OUT/$name.out" > "$OUT/$name.lf" && mv "$OUT/$name.lf" "$OUT/$name.out"
}
run jvm java -Xmx256m -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "$CP" Conformance
run node node "$(native "$OUT/js/linked/main.js")"

status=0
if diff <(grep -v '^reject ' "$OUT/jvm.out") <(grep -v '^reject ' "$OUT/node.out") > "$OUT/diff.txt"; then
  echo "PASS: $(grep -vc '^reject ' "$OUT/jvm.out") lines identical on the JVM and Node"
else
  echo "FAIL: JVM (<) and Node (>) differ:"; cat "$OUT/diff.txt"; status=1
fi
rejects="$(grep '^reject ' "$OUT/node.out")"
bad="$(grep -E 'zip64' <<<"$rejects" | grep -v 'throws ZipException$')"
# UNC paths exist on Windows only
[[ -n $windows ]] && bad+="$(grep -v 'zip64' <<<"$rejects" | grep -v 'throws IllegalArgumentException$')"
if [[ -z "$bad" ]]; then echo "PASS: ZIP64${windows:+ and UNC} inputs rejected on Node"
else echo "FAIL: not rejected on Node:"; echo "$bad"; status=1; fi
exit $status
