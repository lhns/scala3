#!/usr/bin/env bash
# Runs the smoke test (test/smoke.sh) against the Scala.js build of dotc on Node in a Linux container
# (the image has Node 22 and a JDK 21 for the published reference compiler). The linked main.js is the
# one built on the host (sbt compilerJS/fastLinkJS in portable/); javalib-node's path handling is thereby
# checked on Linux, where paths are POSIX.
# Run from a host Git Bash:   portable/docker/node-smoke.sh
#   TARGETS=..., CASES=...    passed on to smoke.sh
# It shares build-native.sh's volumes, so the downloaded jars and the published compiler's cached outputs are reused.
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
OUT="$ROOT/portable/target/docker-out"
MAIN=portable/compiler/js/target/scala-3.10.0/compiler-fastopt/main.js
[ -f "$ROOT/$MAIN" ] || { echo "$MAIN missing: run sbt compilerJS/fastLinkJS in portable/ first" >&2; exit 1; }
mkdir -p "$OUT"
export MSYS_NO_PATHCONV=1
if command -v cygpath >/dev/null 2>&1; then OUT_H="$(cygpath -m "$OUT")"; HERE_H="$(cygpath -m "$HERE")"; else OUT_H="$OUT"; HERE_H="$HERE"; fi
docker build -q -t dotc-native-build "$HERE_H" >/dev/null
tar -C "$ROOT" --exclude=target -cf "$OUT/node-src.tar" portable/test portable/compiler/js/launcher
tar -C "$ROOT" -rf "$OUT/node-src.tar" "$MAIN"
docker run --rm -i -v "$OUT_H:/out" -v dotc-native-cache:/cache -v dotc-native-work:/work -e TARGETS="${TARGETS:-js native}" -e CASES="${CASES:-basic semantics macro neg scalino scalino-same-run pos load}" \
  dotc-native-build bash -s <<'INNER'
set -uo pipefail
mkdir -p /work/repo && rm -rf /work/repo/portable/test && tar -C /work/repo -xf /out/node-src.tar
find /work/repo/portable -name "*.sh" -exec sed -i "s/\x0d$//" {} +
cd /work/repo/portable
node --version
time DOTC="node /work/repo/portable/compiler/js/launcher/dotc.js" bash test/smoke.sh 2>&1 | tee /out/node-smoke.log
exit ${PIPESTATUS[0]}
INNER
rc=$?
rm -f "$OUT/node-src.tar"
exit $rc
