#!/usr/bin/env bash
# Runs the smoke test against the JVM build of dotc inside the Linux container: the JVM classes are the ones
# build-native.sh compiled in the dotc-native-work volume (run it first). Run from a host Git Bash:
#   portable/docker/jvm-smoke.sh        (TARGETS=..., CASES=... are passed on to smoke.sh)
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
OUT="$ROOT/portable/target/docker-out"
mkdir -p "$OUT"
export MSYS_NO_PATHCONV=1
if command -v cygpath >/dev/null 2>&1; then OUT_H="$(cygpath -m "$OUT")"; else OUT_H="$OUT"; fi
tar -C "$ROOT" --exclude=target -cf "$OUT/jvm-src.tar" portable/test
docker run --rm -i -v "$OUT_H:/out" -v dotc-native-cache:/cache -v dotc-native-work:/work -e TARGETS="${TARGETS:-js native}" -e CASES="${CASES:-basic semantics macro neg scalino scalino-same-run pos load}" \
  dotc-native-build bash -s <<'INNER'
set -uo pipefail
mkdir -p /work/repo && rm -rf /work/repo/portable/test && tar -C /work/repo -xf /out/jvm-src.tar
find /work/repo/portable -name "*.sh" -exec sed -i "s/\x0d$//" {} +
cd /work/repo/portable
export SBT_OPTS="$SBT_OPTS -Xss64m -Xmx8g"
CP=$(sbt -batch "export compilerJVM/Runtime/fullClasspath" 2>/dev/null | tail -1)
time DOTC="java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -Xss512m -cp $CP dotty.tools.dotc.Main" bash test/smoke.sh 2>&1 | tee /out/jvm-smoke.log
exit ${PIPESTATUS[0]}
INNER
rc=$?
rm -f "$OUT/jvm-src.tar"
exit $rc
