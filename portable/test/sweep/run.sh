#!/usr/bin/env bash
# Builds the sweep harness (once per change) and runs it: portable/test/sweep/run.sh --suite T1 [options]
#   --filter REGEX  --limit N  --sample  --rerun  --keep  --budget SECONDS  --jobs N  --recycle N  --timeout SECONDS  --run-timeout SECONDS  --out DIR
# Needs test/fetch-jars.sh's jars and target/jvm.cp (README.md, "Tests"). `run.sh report` writes the matrix.
# SWEEP_XMX (default 3g) is the heap of the one JVM that runs both compilers. A compile that hangs or runs out
# of memory ends that JVM; it is restarted here and goes on with the next unit (results are per unit, on disk).
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PORTABLE="$(cd "$HERE/../.." && pwd)"
ROOT="$(cd "$PORTABLE/.." && pwd)"
if command -v cygpath >/dev/null 2>&1; then native() { cygpath -m "$1"; }; else native() { echo "$1"; }; fi
BUILD="$PORTABLE/target/sweep-build"
stamp="$(cat "$HERE"/*.scala | md5sum | cut -c1-32)"
if [[ "$(cat "$BUILD/stamp" 2>/dev/null)" != "$stamp" ]]; then
  mkdir -p "$BUILD"
  # --server=false: no Bloop daemon that would stay around with its own heap
  JAVA_TOOL_OPTIONS=-Xmx2g scala-cli compile --server=false --print-class-path "$(native "$HERE")" \
    --workspace "$(native "$BUILD")" 2>"$BUILD/compile.log" | tail -1 > "$BUILD/classpath" || { cat "$BUILD/compile.log" >&2; exit 1; }
  echo "$stamp" > "$BUILD/stamp"
fi
cd "$ROOT"  # vulpix runs in the repository root; relative source paths must mean the same there
MAIN=sweep.sweepMain
if [[ "${1:-}" == report ]]; then MAIN=sweep.reportMain; shift; fi
rc=3
while [[ $rc -eq 3 ]]; do
  rc=0
  java "-Xmx${SWEEP_XMX:-3g}" -XX:+UseParallelGC -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 \
    -cp "$(tr -d '\r\n' < "$BUILD/classpath")" $MAIN --root "$(native "$ROOT")" "$@" || rc=$?
done
exit $rc
