#!/usr/bin/env bash
# Builds the Scala Native binary of dotc in Docker (Linux) and runs the smoke test against it.
# Run from a host Git Bash:   portable/docker/build-native.sh [debug|release-fast|release-size]
#   MODE=...   link mode (default debug; also $1)
#   GC=immix|commix   (default immix)
#   SMOKE=0    skip the smoke test
# The sources go into the container as a tar stream (compiler/src, tasty/src, interfaces/src, portable,
# the tests/pos files of test/pos-sample.txt, no target/ dirs); a read-only bind mount of the whole worktree was far slower on Docker Desktop.
# /work (sources + sbt target dirs) and /cache (sbt, coursier, ivy) are named volumes, so repeated
# runs recompile incrementally; `docker volume rm dotc-native-work` forces a from-scratch build.
# The binary and logs end up in portable/target/docker-out/ (the only host bind mount).
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
OUT="$ROOT/portable/target/docker-out"
mkdir -p "$OUT"
MODE="${1:-${MODE:-debug}}"
# MSYS would rewrite /out etc. in docker arguments; the host side of -v gets a Windows-style path instead
export MSYS_NO_PATHCONV=1
if command -v cygpath >/dev/null 2>&1; then OUT_H="$(cygpath -m "$OUT")"; HERE_H="$(cygpath -m "$HERE")"
else OUT_H="$OUT"; HERE_H="$HERE"; fi

docker build -q -t dotc-native-build "$HERE_H"
tar -C "$ROOT" --exclude=target --exclude=.bsp -cf "$OUT/src.tar" compiler/src tasty/src interfaces/src portable \
  $(tr -d '\r' < "$ROOT/portable/test/pos-sample.txt" | sed 's|^|tests/pos/|')
# CRLF checkouts (Windows) would break the shell scripts
# The old sources are removed first (target dirs stay), so that deleted files do not linger in the volume.
UNPACK='mkdir -p /work/repo && find /work/repo -type f -not -path "*/target/*" -not -path "*/.bsp/*" -delete && tar -C /work/repo -xf /out/src.tar && find /work/repo/portable -name "*.sh" -exec sed -i "s/\x0d$//" {} + && exec bash /work/repo/portable/docker/inner.sh'
docker run --rm -i -v "$OUT_H:/out" -v dotc-native-cache:/cache -v dotc-native-work:/work \
  -e MODE="$MODE" -e GC="${GC:-immix}" -e SMOKE="${SMOKE:-1}" \
  dotc-native-build bash -c "$UNPACK"
rm -f "$OUT/src.tar"
