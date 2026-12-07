#!/usr/bin/env bash
# Wall time of cold dotc processes over the smoke fixtures: the JVM build (java -cp, JIT cold) vs the
# Scala Native binaries produced by build-native.sh (portable/target/docker-out/dotc-native-*).
# Runs in the build container, reusing the volumes (so build-native.sh must have run before).
# Usage (host Git Bash): portable/docker/bench.sh        -> portable/target/docker-out/bench.txt
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT="$(cd "$HERE/.." && pwd)/target/docker-out"
export MSYS_NO_PATHCONV=1
if command -v cygpath >/dev/null 2>&1; then OUT_H="$(cygpath -m "$OUT")"; else OUT_H="$OUT"; fi
docker run --rm -i -v "$OUT_H:/out" -v dotc-native-cache:/cache -v dotc-native-work:/work dotc-native-build bash -s <<'INNER'
set -euo pipefail
cd /work/repo/portable
export SBT_OPTS="$SBT_OPTS -Xss64m -Xmx8g"
CP=$(sbt -batch -error "export compilerJVM/Runtime/fullClasspath" | tail -1)
# a wrapper that logs the wall time (ms) of every dotc invocation, then runs the real launcher
mk() { # <name> <command...>
  local n=$1; shift
  printf '#!/bin/bash\ns=$(date +%%s%%N)\n%s "$@"; rc=$?\necho $(( ($(date +%%s%%N)-s)/1000000 )) >> /work/times-%s\nexit $rc\n' "$*" "$n" > /work/dotc-$n.sh
  chmod +x /work/dotc-$n.sh; rm -f /work/times-$n
}
mk jvm java -Xss64m -cp "$CP" dotty.tools.dotc.Main
for f in /out/dotc-native-*; do mk "$(basename "$f")" "$f"; done
{
  for n in jvm $(cd /out && ls dotc-native-*); do
    for t in js native; do
      TARGETS=$t DOTC=/work/dotc-$n.sh bash test/smoke.sh > /dev/null
      echo "$n $t: ms per cold compile of Hello+Bigger (3 runs): $(tr '\n' ' ' < /work/times-$n)"
      rm -f /work/times-$n
    done
  done
} 2>&1 | tee /out/bench.txt
INNER
