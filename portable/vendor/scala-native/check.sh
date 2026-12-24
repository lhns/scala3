#!/usr/bin/env bash
# Checks that the committed sources are pristine Scala Native plus patches/*.patch (in name order).
# Usage: portable/vendor/scala-native/check.sh   (needs bash, git, curl, tar)
# To change a vendored source: edit it, then add or update a patch until this passes.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
COMMIT=de14ea747ce5aa199d137bee41e1f7b9de8b0108  # tag v0.5.13
DIRS=(nscplugin/src/main/scala-3 nscplugin/src/main/scala-between_3.10.0_3.10.0 nir/src/main/scala util/src/main/scala)
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT

curl -fsSL --retry 3 -o "$WORK/sn.tar.gz" "https://github.com/scala-native/scala-native/archive/$COMMIT.tar.gz"
mkdir "$WORK/sn"
tar -xzf "$WORK/sn.tar.gz" -C "$WORK/sn" --strip-components=1 "${DIRS[@]/#/scala-native-$COMMIT/}"
cd "$WORK/sn"
git init -q .  # without a repo of its own, `git apply` would look for one further up
for p in "$HERE"/patches/*.patch; do
  tr -d '\r' < "$p" | git -c core.autocrlf=false apply --whitespace=nowarn -
done
status=0
for d in "${DIRS[@]}"; do diff -r --strip-trailing-cr "$d" "$HERE/$d" || status=1; done
[[ $status == 0 ]] && echo "vendored Scala Native sources match v0.5.13 + patches"
exit $status
