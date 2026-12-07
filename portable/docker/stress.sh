#!/usr/bin/env bash
# Stress test of the Scala Native dotc: compiles the macro fixture (test/fixtures/macro, two steps) N times
# in the build container and records hangs (timeout), crashes and output differences between runs. Macro
# expansion goes through HostCompat.runWithBigStack (single-thread Executor + Future.get), the thread
# park/unpark path in which scalino found a Scala Native race.
# Run from a host Git Bash after build-native.sh:   portable/docker/stress.sh [N=100] [binary=dotc-native-debug]
#   TIMEOUT=300   seconds before a compile counts as hung
#   CPUSET=0      docker --cpuset-cpus (e.g. one CPU, to change thread interleavings); TAG=-1cpu suffix for the result files
# Results: portable/target/docker-out/stress.txt (one line per run) and stress-summary.txt; failed runs'
# logs are kept in stress-fail-<n>-<step>.log.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
OUT="$ROOT/portable/target/docker-out"
N="${1:-100}"; BIN="${2:-dotc-native-debug}"; TAG="${TAG:-}"
export MSYS_NO_PATHCONV=1
if command -v cygpath >/dev/null 2>&1; then OUT_H="$(cygpath -m "$OUT")"; else OUT_H="$OUT"; fi
tar -C "$ROOT" --exclude=target -cf "$OUT/test.tar" portable/test
docker run --rm -i ${CPUSET:+--cpuset-cpus=$CPUSET} -v "$OUT_H:/out" -v dotc-native-cache:/cache -v dotc-native-work:/work \
  -e N="$N" -e BIN="$BIN" -e TAG="$TAG" -e TIMEOUT="${TIMEOUT:-300}" dotc-native-build bash -s <<'INNER'
set -uo pipefail
tar -C /work/repo -xf /out/test.tar
find /work/repo/portable -name "*.sh" -exec sed -i "s/\x0d$//" {} +
cd /work/repo/portable
bash test/fetch-jars.sh
cp "/out/$BIN" /work/dotc-stress
J=target/jars
cpof() { tr '\n' ':' < "$1" | sed 's/:$//'; }
JB=$PWD/$J/java.base.jar
FL="-color:never -javabootclasspath $JB -scalajs"
UCP=$(cpof $J/js-user.cp)
FIX=$PWD/test/fixtures/macro
RES=/out/stress$TAG.txt; : > $RES
W=/work/stress; rm -rf $W; mkdir -p $W
ok=0; hang=0; crash=0; diffs=0; ref=""
start=$(date +%s)
for i in $(seq 1 $N); do
  d=$W/$i; mkdir -p $d/s1 $d/s2
  for step in 1 2; do
    if [ $step = 1 ]; then cp=$UCP; else cp="$d/s1:$UCP"; fi
    s=$(date +%s%N)
    (cd $FIX && timeout -s KILL $TIMEOUT /work/dotc-stress $FL -Yretain-trees -classpath "$cp" -d $d/s$step -Xearly-tasty-output $d/s$step *_$step.scala) > $d/s$step.log 2>&1
    rc=$?
    ms=$(( ($(date +%s%N)-s)/1000000 ))
    echo "run $i step $step rc=$rc ms=$ms" >> $RES
    if [ $rc -ne 0 ]; then
      if [ $rc -eq 137 ]; then hang=$((hang+1)); kind=hang; else crash=$((crash+1)); kind=crash-rc$rc; fi
      cp $d/s$step.log /out/stress$TAG-fail-$i-$step-$kind.log
      continue 2
    fi
  done
  h=$(cd $d && find s1 s2 -type f ! -name '*.class' | LC_ALL=C sort | xargs md5sum | md5sum | cut -c1-32)
  if [ -z "$ref" ]; then ref=$h; fi
  if [ "$h" = "$ref" ]; then ok=$((ok+1)); else diffs=$((diffs+1)); echo "run $i OUTPUT DIFFERS ($h vs $ref)" >> $RES; fi
  rm -rf $d
done
echo "runs=$N identical=$ok hangs=$hang crashes=$crash output-differences=$diffs wall=$(( $(date +%s)-start ))s" | tee /out/stress$TAG-summary.txt
INNER
rm -f "$OUT/test.tar"
