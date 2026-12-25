#!/usr/bin/env bash
# Smoke test for a portable dotc build. It compiles the fixtures in test/fixtures for the Scala.js
# (-scalajs) and Scala Native (-Xplugin-require:scalanative) targets, and checks that the output
# (.sjsir / .nir / .tasty) is byte-identical to the golden hashes (the JVM build's output; for most units equal to what
# the published scala3-compiler 3.10.0 + nscplugin 0.5.13 produces). Cases (one directory each under test/fixtures):
#   basic      two source files; also checked for determinism (3 runs, same hashes)
#   semantics  Double/Float/Long/String constants, constant folding, Unicode (where Scala.js's runtime
#              differs from the JVM's); also checked for determinism
#   macro      Macro_1.scala then Use_2.scala: an inline + quoted macro defined in step 1 (compiled with
#              -Xearly-tasty-output) and expanded in step 2 against step 1's output, -Yretain-trees in both;
#              the macro runs the tree interpreter over stdlib code (List/Map/String ops)
#   longname   class names over 240 characters, which are shortened with an MD5 of the name
#   annot-throws  a macro annotation that throws: the compile must fail with the thrown message
#   neg        must fail (exit 1) with the same diagnostics (text and positions) as the reference
#   wunused    like neg: -Wunused on patterns over quotes.reflect, which looks up compiler classes
#   scalino    separately compiled macro fixtures (fixtures/scalino/*,
#              NAME_1.scala then NAME_2.scala, -Yretain-trees)
#   scalino-same-run  macros used in their own compilation run (same-run fixtures and
#              interpreter-regressions): the published compiler cannot compile these, so the
#              reference is the golden hashes (below)
#   pos        the tests/pos files listed in pos-sample.txt, compiled one by one; js target only
#   load       basic, semantics, macro and three pos files, each compiled 4 times at the same time (PAR_N): the
#              outputs must equal the reference and each other
#   errors     inputs that must end in a diagnostic, not a crash or a hang (each compile has a time limit,
#              ERR_TIMEOUT seconds, default 300): a missing classpath entry (ignored, as by the published
#              compiler), corrupt .tasty files on the classpath and an expression beyond dotc's recursion limit
#              (same exit code and diagnostics as the published compiler), and in fixtures/errors a macro
#              compiled without -Yretain-trees, a throwing macro and a diverging macro
# The reference of every unit but `neg` and `wunused` is its golden file test/golden/<target>/<unit>.md5 (output hashes of the JVM build
# of this compiler, same on every host: see portable/README.md, "Tests"); `neg` and `wunused` are compared with the published
# compiler's diagnostics. GOLDEN=write (with DOTC = the JVM build) regenerates the goldens and test/golden/published-match.txt, which
# says per unit whether the golden equals the published compiler's output (run on the machine that writes it; the
# units not run keep their lines). A case directory with an `xfail` (known gap) or `error` (expected diagnostic)
# file holds a text the compile must fail with.
# Usage:
#   DOTC="java -cp <portable classpath> dotty.tools.dotc.Main" portable/test/smoke.sh
#   DOTC="node portable/compiler/js/launcher/dotc.js"          portable/test/smoke.sh   # JS build
#   DOTC=/path/to/dotc-native                                  portable/test/smoke.sh   # Native build
# DOTC is split on whitespace (no spaces inside paths); the dotc flags are appended to it.
# Optional env:
#   TARGETS="js native"                 subset of targets to check (default both)
#   CASES="basic semantics longname macro annot-throws neg wunused errors scalino scalino-same-run pos load"  subset of cases (default all; pos only runs for js)
#   FAST=1                              quick check for every commit: basic semantics longname macro annot-throws neg wunused, and the first POS_MAX
#                                       (default 20) pos files
#   POS_MAX=N                           only the first N pos files (0, the default: all)
#   REF_JAVA="java -Dfile.encoding=UTF-8 ..."  JVM running the published reference compiler (UTF-8 so that diagnostics
#                                       quoting non-ASCII source compare equal; give a JVM DOTC the same -D flags)
# Downloads (once) published jars to portable/target/jars (see fetch-jars.sh) and caches the reference
# outputs in portable/target/ref-<fixtures hash>/; delete that dir to regenerate. Works in Git Bash
# on Windows and on Linux. Exit status is non-zero if any check fails.
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PORTABLE="$(cd "$HERE/.." && pwd)"
FIX="$HERE/fixtures"
POS="$(cd "$PORTABLE/../tests/pos" && pwd)"
POS_SAMPLE="$(tr -d '\r' < "$HERE/pos-sample.txt")"
JARS="$PORTABLE/target/jars"
: "${DOTC:?set DOTC to the dotc launcher command}"
REF_JAVA="${REF_JAVA:-java -Xmx1536m -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8}"
TARGETS="${TARGETS:-js native}"
if [[ -n "${FAST:-}" ]]; then CASES="${CASES:-basic semantics longname macro annot-throws neg wunused pos}"; POS_MAX="${POS_MAX:-20}"
else CASES="${CASES:-basic semantics longname macro annot-throws neg wunused errors scalino scalino-same-run pos load}"; fi
POS_MAX="${POS_MAX:-0}"  # 0: every pos file

bash "$HERE/fetch-jars.sh" || exit 2

source "$HERE/lib.sh"

REF_CP="$(cpof "$JARS/ref-compiler.cp")"
NSC="$(native "$(head -1 "$JARS/nscplugin.cp")")"
JB="$(native "$JARS/java.base.jar")"
# fixtures and their names, and the jars' names (which carry the compiler, Scala.js and Native versions)
FIXHASH="$({ (cd "$FIX" && find . -type f | LC_ALL=C sort | xargs md5sum); (cd "$POS" && md5sum $POS_SAMPLE); sed 's|.*/||' "$JARS"/*.cp; } | md5sum | cut -c1-8)"
REFDIR="$PORTABLE/target/ref-$FIXHASH"
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT

# flags <target> <ref|ours> <extra classpath entries>
flags() {
  local common="-color:never -javabootclasspath $JB" extra="${3:+$3$SEP}"
  case "$1" in
    js) echo "$common -scalajs -classpath $extra$(cpof "$JARS/js-user.cp")" ;;
    native) echo "$common -Xplugin-require:scalanative $([[ $2 == ref ]] && echo "-Xplugin:$NSC") -classpath $extra$(cpof "$JARS/native-user.cp")" ;;
  esac
}

# compile <launcher> <target> <ref|ours> <outdir> <srcdir> <extra flags> <extra classpath> files...
# The diagnostics go to <outdir>.log; the exit status is the compiler's.
compile() {
  local launcher="$1" t="$2" v="$3" out="$4" src="$5" extra="$6" xcp="$7"; shift 7
  mkdir -p "$out"
  # .sjsir records the source file's URI: map it to a fixed one so that outputs do not depend on the checkout's path
  if [[ $t == js ]]; then local s; s="$(native "$src")"; extra="$extra -scalajs-mapSourceURI:file:/${s#/}/->fixture:/"; fi
  (cd "$src" && $launcher $(flags "$t" "$v" "$xcp") $extra -d "$(native "$out")" -Xearly-tasty-output "$(native "$out")" "$@") > "$out.log" 2>&1
}

# build_case <launcher> <target> <ref|ours> <srcdir> <outroot> [file]: compiles the case in <srcdir> into
# <outroot>/s<n>. Files NAME_<n>.scala form step n (in order, each step sees the previous steps' output on
# its classpath; -Yretain-trees for macros); otherwise all files (or just [file]) form one step. Extra
# flags can be put in a `flags` file in the case directory.
# Stops at the first failing step; the status is that step's exit code.
build_case() {
  local launcher="$1" t="$2" v="$3" dir="$4" root="$5" one="${6:-}" extra="" xcp="" rc=0 n files
  [[ -f "$dir/flags" ]] && extra="$(tr -d '\r' < "$dir/flags")"
  if [[ -z "$one" ]] && ls "$dir"/*_1.scala >/dev/null 2>&1; then
    extra="-Yretain-trees $extra"
    for n in 1 2 3 4; do
      files=$(cd "$dir" && ls *_$n.scala 2>/dev/null) || break
      compile "$launcher" "$t" "$v" "$root/s$n" "$dir" "$extra" "$xcp" $files; rc=$?
      [[ $rc -eq 0 ]] || return $rc
      xcp="$(native "$root/s$n")${xcp:+$SEP$xcp}"
    done
  else
    compile "$launcher" "$t" "$v" "$root/s1" "$dir" "$extra" "" ${one:-$(cd "$dir" && ls *.scala)}; rc=$?
  fi
  return $rc
}

fail=0; npass=0
report() { # <ok|fail> <unit> <message>; passes of QUIET units are only counted
  if [[ $1 == ok ]]; then npass=$((npass+1)); [[ -n "${QUIET:-}" ]] || echo "[$2] PASS: $3"
  else echo "[$2] FAIL: $3"; fail=1; fi
}

# Golden hashes: test/golden/<target>/<unit>.md5 holds the output hashes of the JVM build of this compiler for
# units whose published-compiler output differs for reasons unrelated to the host (see the README: the order
# of members that dotc takes from name-hash sets depends on the name table's interning order, and the macro
# interpreter's expansions differ in internal details), and for units the published compiler cannot compile
# (macros used in their own compilation run). GOLDEN=write (run with the JVM build) regenerates them.
GOLD="$HERE/golden"

# check_unit <target> <unit name> <kind: plain|neg|golden> <deterministic 0|1> <srcdir> [file]
check_unit() {
  local t="$1" u="$2" kind="$3" det="$4" dir="$5" one="${6:-}" ref="$REFDIR/$1/$2" i rc n l
  local want=0 gold="$GOLD/$1/$2.md5" exp="$WORK/$1-$2.exp"
  [[ $kind == neg ]] && want=1
  local expect=""
  [[ -f "$dir/xfail" ]] && expect="$dir/xfail"   # known gap
  [[ -f "$dir/error" ]] && expect="$dir/error"   # a diagnostic that is meant to happen
  if [[ -n "$expect" ]]; then # must fail with the recorded message (the unit is then not compared)
    build_case "$DOTC" "$t" ours "$dir" "$WORK/$t/$u-x" $one; rc=$?
    if [[ $rc -eq 1 ]] && grep -qF -- "$(tr -d '\r' < "$expect")" "$WORK/$t/$u-x"/s*.log; then report ok "$t/$u" "expected failure: $(tr -d '\r' < "$expect")"
    else report fail "$t/$u" "expected the failure '$(cat "$expect")' but the compile exited $rc"; cat "$WORK/$t/$u-x"/s*.log | head -30; fi
    return
  fi
  if [[ ${GOLDEN:-} == write ]]; then
    [[ $kind == neg ]] && { report ok "$t/$u" "negative case: no golden"; return; }
    build_case "$DOTC" "$t" ours "$dir" "$WORK/$t/$u-g" $one || { report fail "$t/$u" "compile failed"; return; }
    # a reference must be reproducible: compile again and compare
    build_case "$DOTC" "$t" ours "$dir" "$WORK/$t/$u-g2" $one || { report fail "$t/$u" "compile failed"; return; }
    hashes "$WORK/$t/$u-g" | diff -q - <(hashes "$WORK/$t/$u-g2") >/dev/null || { report fail "$t/$u" "two compiles differ: no reference written"; return; }
    mkdir -p "$GOLD/$t"
    hashes "$WORK/$t/$u-g" > "$gold"
    if [[ $kind == golden ]]; then echo "$t/$u not-compilable-by-published" >> "$WORK/published-match"; report ok "$t/$u" "golden written"; return; fi
    if ! published_ref "$t" "$u" "$dir" "$want" "$one"; then echo "$t/$u published-compile-failed" >> "$WORK/published-match"; report ok "$t/$u" "golden written; the published compiler fails on it"; return; fi
    if diff -q "$gold" <(hashes "$ref") >/dev/null; then echo "$t/$u matches-published" >> "$WORK/published-match"; report ok "$t/$u" "golden written (equal to the published compiler's output on this host)"
    else echo "$t/$u differs-from-published" >> "$WORK/published-match"; report ok "$t/$u" "golden written (differs from the published compiler's output)"; fi
    return
  fi
  if [[ $kind != neg ]]; then
    sed -E 's/^([0-9a-f]+) [ *]/\1  /' "$gold" > "$exp" 2>/dev/null || { report fail "$t/$u" "no golden file $gold (run with GOLDEN=write on the JVM build)"; return; }
  else
    published_ref "$t" "$u" "$dir" "$want" "$one" || { report fail "$t/$u" "reference compile exited $PUBLISHED_RC (wanted $want), see $ref/s*.log"; return; }
  fi
  local runs=$((det ? ${PAR:-3} : 1)) pids=() rcs=()
  if [[ -n "${PAR:-}" ]]; then # PAR compiles of the unit at the same time (load); otherwise one after the other
    for i in $(seq 1 $runs); do build_case "$DOTC" "$t" ours "$dir" "$WORK/$t/$u$i" $one & pids[$i]=$!; done
    for i in $(seq 1 $runs); do wait "${pids[$i]}"; rcs[$i]=$?; done
  else
    for i in $(seq 1 $runs); do build_case "$DOTC" "$t" ours "$dir" "$WORK/$t/$u$i" $one; rcs[$i]=$?; done
  fi
  for i in $(seq 1 $runs); do
    rc=${rcs[$i]}
    if [[ $rc -ne $want ]]; then
      report fail "$t/$u" "compile #$i exited $rc (wanted $want):"; cat "$WORK/$t/$u$i"/s*.log | head -30; return
    fi
  done
  if [[ $want == 1 ]]; then
    # the diagnostics must be the reference's, character for character
    for l in "$ref"/s*.log; do
      if samelog "$l" "$WORK/$t/${u}1/$(basename "$l")"; then
        report ok "$t/$u" "exit code 1, and the diagnostics ($(grep -c -E '^-- ' "$l") errors) match the reference"
      else
        report fail "$t/$u" "diagnostics differ (< ours, > reference):"; diff <(tr -d '\015' < "$WORK/$t/${u}1/$(basename "$l")") <(tr -d '\015' < "$l") | head -20
      fi
    done
    return
  fi
  n=$(wc -l < "$exp")
  [[ $n -gt 0 ]] || { report fail "$t/$u" "reference produced no files"; return; }
  if hashes "$WORK/$t/${u}1" | diff -q - "$exp" >/dev/null; then
    report ok "$t/$u" "$n files identical to the JVM build's golden hashes"
  else
    report fail "$t/$u" "output differs from the JVM build's golden hashes (< ours, > reference):"
    diff <(hashes "$WORK/$t/${u}1") "$exp" | head -20
  fi
  if [[ $det == 1 ]]; then
    local same=1
    for i in $(seq 2 $runs); do hashes "$WORK/$t/${u}1" | diff -q - <(hashes "$WORK/$t/$u$i") >/dev/null || same=0; done
    if [[ $same == 1 ]]; then
      report ok "$t/$u" "deterministic over $runs runs${PAR:+ (at the same time)}"
    else
      report fail "$t/$u" "not deterministic over $runs runs${PAR:+ (at the same time)}"
    fi
  fi
}

# published_ref <target> <unit> <srcdir> <wanted exit code> [file]: builds (once) the published compiler's output
published_ref() {
  local t="$1" u="$2" dir="$3" want="$4" one="${5:-}" ref="$REFDIR/$1/$2" rc
  [[ -f "$ref.ok" ]] && return 0
  rm -rf "$ref"; mkdir -p "$ref"
  build_case "$REF_JAVA -cp $REF_CP dotty.tools.dotc.Main" "$t" ref "$dir" "$ref" $one; rc=$?
  [[ $rc -eq $want ]] || { PUBLISHED_RC=$rc; return 1; }
  touch "$ref.ok"
}

# err_compile <target> <ref|ours> <name> <srcdir> <extra flags> <extra classpath> <wanted exit code> file:
# one time-limited compile into $WORK/<target>/errors-<name>-<ref|ours>; the log must show no crash.
err_compile() {
  local t="$1" v="$2" name="errors-$3" out="$WORK/$1/errors-$3-$2" launcher="$DOTC" rc
  # the published compiler gets a deep stack, as our launchers have
  [[ $v == ref ]] && launcher="$REF_JAVA -Xss512m -cp $REF_CP dotty.tools.dotc.Main"
  compile "timeout ${ERR_TIMEOUT:-300} $launcher" "$t" "$v" "$out" "$4" "$5" "$6" "$8"; rc=$?
  if [[ $rc -eq 124 ]]; then report fail "$t/$name" "$v: still running after ${ERR_TIMEOUT:-300} s"
  elif [[ $rc -ne $7 ]]; then report fail "$t/$name" "$v: exit code $rc (wanted $7):"; head -30 "$out.log"
  elif grep -qE 'Exception in thread|FATAL ERROR|Stack trace:|^[[:space:]|]+at [A-Za-z]|main\.js:[0-9]' "$out.log"; then
    report fail "$t/$name" "$v: a crash trace instead of a diagnostic:"; head -30 "$out.log"
  else return 0; fi
  return 1
}

# err_like_published <target> <name> <srcdir> <extra classpath> <wanted exit code> file
err_like_published() {
  local t="$1" name="$2" dir="$3" xcp="$4" want="$5" f="$6" out="$WORK/$1/errors-$2"
  err_compile "$t" ref "$name" "$dir" "" "$xcp" "$want" "$f" || return
  err_compile "$t" ours "$name" "$dir" "" "$xcp" "$want" "$f" || return
  # Scala.js's (and Native's) IndexOutOfBoundsException carries only the index, the JVM's a sentence around it
  local same_index='s/^  Index \([0-9]*\) out of bounds for length [0-9]*/  \1/'
  if samelog <(sed "$same_index" "$out-ref.log") <(sed "$same_index" "$out-ours.log"); then report ok "$t/errors-$name" "exit code $want and the published compiler's diagnostics"
  else report fail "$t/errors-$name" "diagnostics differ (< ours, > published):"; diff <(tr -d '\015' < "$out-ours.log") <(tr -d '\015' < "$out-ref.log") | head -20; fi
}

# err_message <target> <name> <srcdir> <extra flags> <extra classpath> <text> file: exit code 1 and the text
err_message() {
  local t="$1" name="$2" out="$WORK/$1/errors-$2-ours"
  err_compile "$t" ours "$name" "$3" "$4" "$5" 1 "$7" || return
  if grep -qF -- "$6" "$out.log"; then report ok "$t/errors-$name" "exit code 1: $6"
  else report fail "$t/errors-$name" "the diagnostics lack '$6':"; head -30 "$out.log"; fi
}

errors_case() {
  local t="$1" src="$WORK/$1/errors-src" lib="$WORK/$1/errors-lib" tasty size mode m
  mkdir -p "$src" "$lib"; cp "$FIX"/errors/*.scala "$src/"

  err_like_published "$t" missing-classpath "$FIX/basic" "$(native "$WORK/no-such.jar")$SEP$(native "$WORK/no-such-dir")" 0 Hello.scala

  err_compile "$t" ours lib "$src" "" "" 0 Lib.scala || return
  tasty="$WORK/$t/errors-lib-ours/errlib/Box.tasty"
  size=$(wc -c < "$tasty")
  for mode in truncated not-tasty; do
    mkdir -p "$lib/$mode/errlib"
    if [[ $mode == truncated ]]; then head -c $((size / 2)) "$tasty" > "$lib/$mode/errlib/Box.tasty"
    else { printf 'XXXX'; tail -c +5 "$tasty"; } > "$lib/$mode/errlib/Box.tasty"; fi
    err_like_published "$t" "tasty-$mode" "$src" "$(native "$lib/$mode")" 1 UseLib.scala
  done

  # a chain of 2000 additions: the typer runs into dotc's recursion limit
  { echo "object Deep:"; printf '  val sum: Int = 1'; printf ' + 1%.0s' {1..2000}; echo; } > "$src/Deep.scala"
  err_like_published "$t" deep-expression "$src" "" 1 Deep.scala

  # macro defined with -Yretain-trees (but for no-retain), used in a second step
  err_compile "$t" ours no-retain-def "$FIX/macro" "" "" 0 Macro_1.scala &&
    err_message "$t" no-retain "$FIX/macro" "" "$(native "$WORK/$t/errors-no-retain-def-ours")" "its definition tree is not retained" Use_2.scala
  for m in Throws:'java.lang.RuntimeException: boom 42' Diverges:'java.lang.StackOverflowError'; do
    local n="${m%%:*}"
    err_compile "$t" ours "$n-def" "$src" -Yretain-trees "" 0 "Macro$n.scala" &&
      err_message "$t" "macro-$n" "$src" -Yretain-trees "$(native "$WORK/$t/errors-$n-def-ours")" "Caused by class ${m#*:}" "Use$n.scala"
  done
}

# units "<name> <dir>" of a directory of cases
each_dir() { local d; for d in "$FIX/$1"/*/; do basename "$d"; done; }

for t in $TARGETS; do
  for c in $CASES; do
    case "$c" in
      annot-throws) check_unit "$t" "$c" plain 0 "$FIX/$c" ;;
      basic|semantics|longname|macro) check_unit "$t" "$c" plain $([[ $c == macro ]] && echo 0 || echo 1) "$FIX/$c" ;;
      neg|wunused) check_unit "$t" "$c" neg 0 "$FIX/$c" ;;
      errors) errors_case "$t" ;;
      scalino) # separately compiled macro fixtures
        before=$npass; total=0
        for f in $(each_dir scalino); do total=$((total+1)); QUIET=1 check_unit "$t" "scalino-$f" plain 0 "$FIX/scalino/$f"; done
        echo "[$t/scalino] $((npass-before)) of $total fixtures pass" ;;
      scalino-same-run) # macros used in their own run: only compilable with the interpreter, so golden hashes
        before=$npass; total=0
        for f in $(each_dir scalino-same-run); do total=$((total+1)); QUIET=1 check_unit "$t" "scalino-same-run-$f" golden 0 "$FIX/scalino-same-run/$f"; done
        echo "[$t/scalino-same-run] $((npass-before)) of $total fixtures pass" ;;
      load) # a few units compiled PAR_N (default 4) times at the same time: the outputs must not depend on timing.
        # GOLDEN=write writes them like any unit: the native goldens of the pos files come only from here.
        for f in basic semantics macro pos-i7056 pos-i1444 pos-t3880; do
          case $f in
            pos-*) PAR=${PAR_N:-4} check_unit "$t" "$f" plain 1 "$POS" "${f#pos-}.scala" ;;
            *) PAR=${PAR_N:-4} check_unit "$t" "$f" plain 1 "$FIX/$f" ;;
          esac
        done ;;
      pos)
        [[ $t == js ]] || continue
        before=$npass; total=0
        for f in $POS_SAMPLE; do
          [[ $POS_MAX -gt 0 && $total -ge $POS_MAX ]] && break
          total=$((total+1)); QUIET=1 check_unit "$t" "pos-${f%.scala}" plain 0 "$POS" "$f"
        done
        echo "[$t/pos] $((npass-before)) of $total sampled tests/pos files pass" ;;
    esac
  done
done
# the lines of this run replace those of the same units; the others are kept
if [[ ${GOLDEN:-} == write && -f "$WORK/published-match" ]]; then
  touch "$GOLD/published-match.txt"
  awk '!seen[$1]++' "$WORK/published-match" "$GOLD/published-match.txt" | sort > "$WORK/published-match.merged"
  cp "$WORK/published-match.merged" "$GOLD/published-match.txt"
fi
exit $fail
