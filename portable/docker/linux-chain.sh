#!/usr/bin/env bash
# Linux half of the matrix: the Native binary (link + smoke in the container), then the Node build in the
# same container image. Logs in portable/target/docker-out/.
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SMOKE=1 bash "$HERE/build-native.sh" debug > "$HERE/../target/docker-out/chain-native.log" 2>&1
echo "native exit $?" >> "$HERE/../target/docker-out/chain-native.log"
bash "$HERE/node-smoke.sh" > "$HERE/../target/docker-out/chain-node.log" 2>&1
echo "node exit $?" >> "$HERE/../target/docker-out/chain-node.log"
