#!/usr/bin/env bash
# Checks that what this fork changes outside portable/ is exactly what upstream-diff.txt lists, so that a
# change to an upstream file is a decision and not an accident. Run from anywhere in a git checkout:
#   portable/test/check-upstream-diff.sh [base]     base: the upstream tag (default 3.10.0)
# The working tree counts, untracked files included. Exit status: 0 as listed, 1 unexpected or missing
# paths, 2 cannot check.
set -euo pipefail
export LC_ALL=C
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BASE="${1:-3.10.0}"
cd "$HERE/../.."
git rev-parse -q --verify "$BASE^{commit}" >/dev/null 2>&1 ||
  { echo "check-upstream-diff: not a git checkout, or no tag '$BASE' (git fetch upstream tag $BASE)" >&2; exit 2; }

changed="$(git diff --name-only --no-renames "$BASE" -- . ':(exclude)portable')"
untracked="$(git ls-files --others --exclude-standard -- . ':(exclude)portable')"
actual="$(printf '%s\n%s\n' "$changed" "$untracked" | sed '/^$/d' | sort -u)"
list="$(tr -d '\r' < "$HERE/upstream-diff.txt" | sed -e '/^[[:space:]]*#/d' -e '/^[[:space:]]*$/d')"
expected="$(sed 's/[[:space:]]*#.*//' <<<"$list" | sort -u)"

status=0
unexpected="$(comm -23 <(echo "$actual") <(echo "$expected"))"
missing="$(comm -13 <(echo "$actual") <(echo "$expected"))"
if [[ -n "$unexpected" ]]; then
  echo "changed against $BASE but not in upstream-diff.txt:"; sed 's/^/  /' <<<"$unexpected"; status=1
fi
if [[ -n "$missing" ]]; then
  echo "in upstream-diff.txt but the same as in $BASE:"; sed 's/^/  /' <<<"$missing"; status=1
fi
echo "$(grep -c . <<<"$actual") paths differ from $BASE outside portable/; listed by category:"
sed -n 's/^[^#]*#[[:space:]]*\([^:]*\):.*/\1/p' <<<"$list" | sort | uniq -c
exit $status
