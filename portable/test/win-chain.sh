#!/usr/bin/env bash
# Runs the smoke test against the JVM build, then the Node build, on the host (Git Bash on Windows): the cases
# that exercise the host first, the tests/pos sample last. Output: portable/target/chain-<host>.log
set -uo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
export JAVA_BASE_HOME="${JAVA_BASE_HOME:-C:/Users/pierr/.jdks/temurin-21.0.4}"
JVMOPTS="-Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -Xss512m"
for host in jvm node; do
  if [ $host = jvm ]; then DOTC="java $JVMOPTS -cp $(tr -d '\r\n' < target/jvm.cp) dotty.tools.dotc.Main"
  else DOTC="node $(cygpath -m "$PWD")/compiler/js/launcher/dotc.js"; fi
  export DOTC
  echo "=== $host: $(date +%T)" | tee -a target/chain-$host.log
  { time bash test/smoke.sh; } > target/chain-$host.log 2>&1
  echo "=== $host exit $?" >> target/chain-$host.log
done
