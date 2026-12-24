#!/usr/bin/env bash
# Runs the smoke test (test/smoke.sh) against the portable dotc on one or more hosts, in order:
#   jvm           the JVM build, here (classpath from target/jvm.cp: see README.md, "Build")
#   node          the Scala.js build on Node, here (sbt compilerJS/fastLinkJS first)
#   native        the Scala Native binary, in the Linux container (docker/build-native.sh first; MODE=debug)
#   docker-jvm    the JVM build in the container, from the sources docker/build-native.sh left there
#   docker-node   the main.js linked here, on Node in the container: javalib-node's path handling is
#                 thereby checked on POSIX paths
# Usage (Git Bash or Linux):  portable/test/run.sh jvm|node|native|docker-jvm|docker-node ...
# TARGETS, CASES, FAST, POS_MAX are passed on to smoke.sh. Output: portable/target/smoke-<host>.log.
# Exit status is non-zero if any host fails.
set -uo pipefail
PORTABLE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ROOT="$(cd "$PORTABLE/.." && pwd)"
MAIN=portable/compiler/js/target/fastopt/main.js
JVMOPTS="-Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -Xss512m"
if command -v cygpath >/dev/null 2>&1; then host_path() { cygpath -m "$1"; }; else host_path() { echo "$1"; }; fi

# in_container <host>: smoke.sh in the build image, sharing build-native.sh's volumes (so the downloaded
# jars and the published compiler's cached outputs are reused). Only the tests (and main.js) are re-sent.
in_container() {
  local host="$1" out="$PORTABLE/target/docker-out" rc files
  mkdir -p "$out"
  # MSYS would rewrite /out etc. in docker arguments; the host side of -v gets a Windows-style path instead
  export MSYS_NO_PATHCONV=1
  docker build -q -t dotc-native-build "$(host_path "$PORTABLE/docker")" >/dev/null || return
  files="portable/test $(tr -d '\r' < "$PORTABLE/test/pos-sample.txt" | sed 's|^|tests/pos/|')"
  # fetch-jars.sh reads the versions from these; docker-jvm builds there, so it keeps build-native.sh's
  [[ $host == docker-jvm ]] || files="$files portable/build.sbt portable/project/plugins.sbt"
  if [[ $host == docker-node ]]; then
    [[ -f "$ROOT/$MAIN" ]] || { echo "$MAIN missing: run sbt compilerJS/fastLinkJS in portable/ first" >&2; return 1; }
    files="$files portable/compiler/js/launcher $MAIN"
  fi
  tar -C "$ROOT" -cf "$out/smoke-src.tar" $files || return
  docker run --rm -i -v "$(host_path "$out"):/out" -v dotc-native-cache:/cache -v dotc-native-work:/work \
    -e HOST="$host" -e MODE="${MODE:-debug}" -e TARGETS="${TARGETS:-}" -e CASES="${CASES:-}" \
    -e FAST="${FAST:-}" -e POS_MAX="${POS_MAX:-}" dotc-native-build bash -s <<'INNER'
set -uo pipefail
mkdir -p /work/repo && rm -rf /work/repo/portable/test && tar -C /work/repo -xf /out/smoke-src.tar
find /work/repo/portable -name "*.sh" -exec sed -i "s/\x0d$//" {} +
cd /work/repo/portable
case $HOST in
  native) cp "/out/dotc-native-$MODE" /work/dotc-native || exit 2; DOTC=/work/dotc-native ;;
  docker-node) node --version; DOTC="node /work/repo/portable/compiler/js/launcher/dotc.js" ;;
  docker-jvm)
    export SBT_OPTS="$SBT_OPTS -Xss64m -Xmx8g"
    CP=$(sbt -batch "export compilerJVM/Runtime/fullClasspath" 2>/dev/null | tail -1)
    DOTC="java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -Xss512m -cp $CP dotty.tools.dotc.Main" ;;
esac
export DOTC
time bash test/smoke.sh
INNER
  rc=$?
  rm -f "$out/smoke-src.tar"
  return $rc
}

run_host() {
  case "$1" in
    jvm)
      [[ -f "$PORTABLE/target/jvm.cp" ]] || { echo "target/jvm.cp missing: see README.md, \"Build\"" >&2; return 2; }
      DOTC="java $JVMOPTS -cp $(tr -d '\r\n' < "$PORTABLE/target/jvm.cp") dotty.tools.dotc.Main" bash "$PORTABLE/test/smoke.sh" ;;
    node) DOTC="node $(host_path "$PORTABLE")/compiler/js/launcher/dotc.js" bash "$PORTABLE/test/smoke.sh" ;;
    native | docker-jvm | docker-node) in_container "$1" ;;
  esac
}

usage() { echo "usage: run.sh jvm|node|native|docker-jvm|docker-node ..." >&2; exit 2; }
[[ $# -gt 0 ]] || usage
for h in "$@"; do case "$h" in jvm | node | native | docker-jvm | docker-node) ;; *) usage ;; esac; done

mkdir -p "$PORTABLE/target"
status=0
for h in "$@"; do
  echo "=== $h: $(date +%T)"
  { time run_host "$h"; } 2>&1 | tee "$PORTABLE/target/smoke-$h.log"
  rc=${PIPESTATUS[0]}
  echo "=== $h exit $rc" | tee -a "$PORTABLE/target/smoke-$h.log"
  [[ $rc -eq 0 ]] || status=1
done
exit $status
