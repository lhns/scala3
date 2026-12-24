#!/usr/bin/env bash
# Runs scala3's own build and test gates on this checkout, in Docker. Run from a host Git Bash:
#   portable/docker/upstream-gates.sh <tree-name> [gate...]     gates: a b c d e (default: all, in order)
# The checkout (without .git and target/ dirs) goes to /work/<tree-name> in the named volume
# dotc-upstream-work, so that several trees (e.g. a baseline at the upstream tag) can be compared; each
# keeps its sbt target dirs, so repeated runs compile incrementally. Logs, gates.txt (one exit code per
# gate) and the JUnit reports go to $OUT (default portable/target/upstream-gates/<tree-name>).
#   XMX=5g          sbt heap
#   DOCKER_MEMORY   container memory cap (default 12g here). The test JVMs upstream's build forks set no heap size, so
#                   the JVM's container-aware default caps them at a quarter of it (3 GB); Build.scala stays as is.
# Exit status is non-zero if any gate fails.
set -uo pipefail

if [[ "${1:-}" == --inside ]]; then
  cd "/work/$TREE" || exit 2
  # project/VersionUtil.scala reads the commit hash, which JGit only finds with a detached HEAD
  [[ -e .git ]] || git init -q || exit 2
  git rev-parse -q --verify HEAD >/dev/null ||
    git -c user.name=gates -c user.email=gates@localhost commit -q --allow-empty -m gates || exit 2
  git checkout -q --detach || exit 2
  export SBT_OPTS="${SBT_OPTS:-} -Xmx${XMX} -Xss4m"
  rm -rf /out/reports; : > /out/gates.txt
  status=0
  gate() { local name="$1" rc; shift; echo "== $name $(date +%T)" | tee -a /out/gates.txt
    ( time sbt -batch "$@" ) > "/out/$name.log" 2>&1; rc=$?
    echo "$name exit $rc" | tee -a /out/gates.txt; [[ $rc -eq 0 ]] || status=1; }
  for g in $GATES; do
    case $g in
      a) # one sbt run per consumer of the compiler, so that each one's state shows
         gate a scala3-interfaces/compile scala3-compiler-nonbootstrapped/compile
         gate a-sbt-bridge scala3-sbt-bridge-nonbootstrapped/compile
         gate a-repl scala3-repl-nonbootstrapped/compile ;;
      b) gate b scala3-compiler-bootstrapped/compile scala3-sbt-bridge-bootstrapped/compile scala3-repl/compile scala3-presentation-compiler/compile scala3-language-server/compile ;;
      c) gate c "scala3-bootstrapped/testCompilation macro" ;;
      d) gate d "scala3-compiler-bootstrapped/testOnly dotty.tools.dotc.DeterminismTest dotty.tools.dotc.core.NameTest dotty.tools.dotc.plugins.* dotty.tools.dotc.profile.* dotty.tools.io.* dotty.tools.dotc.classpath.* dotty.tools.dotc.sbt.*" scala3-sbt-bridge-bootstrapped/test ;;
      e) gate e scala3-bootstrapped/testCompilation ;;
    esac
  done
  mkdir -p /out/reports
  find . -path '*/target/test-reports/*.xml' -exec cp --parents {} /out/reports/ \;
  echo "ALLDONE $(date +%T)" | tee -a /out/gates.txt
  exit $status
fi

[[ $# -gt 0 ]] || { echo "usage: upstream-gates.sh <tree-name> [gate...]" >&2; exit 2; }
TREE="$1"; shift
GATES="${*:-a b c d e}"
for g in $GATES; do case $g in a | b | c | d | e) ;; *) echo "unknown gate $g" >&2; exit 2 ;; esac; done
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
OUT="${OUT:-$ROOT/portable/target/upstream-gates/$TREE}"
mkdir -p "$OUT"
# only here: the copy that runs inside the container has no common.sh next to it
source "$HERE/common.sh"
prepare_docker || exit 2
# The old sources are removed first (target dirs stay), so that deleted files do not linger in the volume.
# Windows checkouts have CRLF line ends in this script.
UNPACK='mkdir -p "/work/$TREE" && find "/work/$TREE" -type f -not -path "*/target/*" -not -path "*/.git/*" -delete && tar --no-same-owner -C "/work/$TREE" -xf - && chown -R root:root "/work/$TREE" && sed "s/\r$//" "/work/$TREE/portable/docker/upstream-gates.sh" > /tmp/gates.sh && exec bash /tmp/gates.sh --inside'
tar -C "$ROOT" --exclude=target --exclude=.git --exclude=.bsp -cf - . |
  DOCKER_MEMORY="${DOCKER_MEMORY:-12g}" docker_run "$OUT" dotc-upstream-work \
    -e TREE="$TREE" -e GATES="$GATES" -e XMX="${XMX:-5g}" \
    $IMAGE bash -c "$UNPACK"
