#!/usr/bin/env bash
# Runs inside the container (started by build-native.sh); sources are in /work/repo.
set -euo pipefail
cd /work/repo/portable
export DOTC_NATIVE_MODE="$MODE" DOTC_NATIVE_GC="$GC"
# the linker needs a lot of heap and stack (appended after .jvmopts, so these win)
export SBT_OPTS="$SBT_OPTS -Xss64m -Xmx24g"
{ time sbt -batch compilerNative/nativeLink "print compilerNative/nativeLink" ; } 2>&1 | tee /out/sbt-link-$MODE.log
BIN=$(grep -aE '^/work/repo/' /out/sbt-link-$MODE.log | tail -1)
[ -f "$BIN" ] || { echo "no linked binary found (link failed?)" >&2; exit 1; }
cp "$BIN" /work/dotc-native            # run from the container's fs, not the host mount
cp "$BIN" /out/dotc-native-$MODE
ls -l "$BIN" | tee /out/binary-size-$MODE.txt
if [ "$SMOKE" = 1 ]; then
  DOTC=/work/dotc-native bash test/smoke.sh 2>&1 | tee /out/smoke-$MODE.log
fi
