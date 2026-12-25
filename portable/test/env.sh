#!/usr/bin/env bash
# Environment sensitivity: compiles the fixtures `basic` and `macro` and one tests/pos file for both targets
# and requires the outputs (.sjsir / .nir / .tasty) not to depend on the surroundings. Each variation is
# compared with the same compiler's plain run:
#   sources-jar  a sibling -sources.jar (not a zip file) next to every classpath jar
#   checkout     the sources in another directory
#   unicode      the sources and outputs under a directory with spaces and non-ASCII characters
#   locale       -Duser.language=tr -Duser.country=TR (JVM), LANG=LC_ALL=tr_TR.UTF-8 (Node)
#   timezone     TZ (and -Duser.timezone on the JVM) far east and far west
# and CRLF line ends, where positions move: there the published scala3-compiler says what is expected, so our
# build must give the published compiler's verdict (changed or not, per file) and, where our LF output is
# the published one, the same CRLF bytes.
# .sjsir records the source file's URI, which is mapped with -scalajs-mapSourceURI as in smoke.sh; the
# `checkout` variation also checks that without the mapping the .sjsir does differ (that the comparison can fail).
# Usage (Git Bash or Linux), after the builds in README.md:  portable/test/env.sh
# Optional env: HOSTS="jvm node", TARGETS="js native", UNITS="basic macro pos"
# Exit status is non-zero if any check fails.
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PORTABLE="$(cd "$HERE/.." && pwd)"
FIX="$HERE/fixtures"
POS="$(cd "$PORTABLE/../tests/pos" && pwd)"
JARS="$PORTABLE/target/jars"
source "$HERE/lib.sh"
HOSTS="${HOSTS:-jvm node}"; TARGETS="${TARGETS:-js native}"; UNITS="${UNITS:-basic macro pos}"
bash "$HERE/fetch-jars.sh" || exit 2
JB="$(native "$JARS/java.base.jar")"
NSC="$(native "$(head -1 "$JARS/nscplugin.cp")")"
JVM=(java -Xmx1536m -Xss512m -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8)
[[ -f "$PORTABLE/target/jvm.cp" ]] && JVM_CP="$(tr -d '\r\n' < "$PORTABLE/target/jvm.cp")" || JVM_CP=
REF_CP="$(cpof "$JARS/ref-compiler.cp")"
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT

fail=0; npass=0
report() { # <ok|fail> <check> <message>
  if [[ $1 == ok ]]; then npass=$((npass+1)); echo "[$2] PASS: $3"; else echo "[$2] FAIL: $3"; fail=1; fi
}

# The sources of the units, copied so that every variation starts from the same files.
sources() { # <unit> <destination>
  mkdir -p "$2"
  case $1 in pos) cp "$POS/i1444.scala" "$2/" ;; *) cp "$FIX/$1"/*.scala "$2/" ;; esac
}

# The URI under which a compiler records the directory: percent-encoded spaces, non-ASCII as is.
uri_of() { local s; s="$(native "$1")"; s="${s// /%20}"; echo "file:/${s#/}/"; }

# compile <jvm|node|published> <target> <unit> <srcdir> <outroot>: one step per NAME_<n>.scala, else one in all.
# Variation knobs, read from the caller: D (extra JVM -D options), E (env assignments), CPDIR (classpath jars
# are taken from there), NOMAP (no -scalajs-mapSourceURI).
compile() {
  local host=$1 t=$2 unit=$3 src=$4 root=$5 n xcp="" step steps=() files cp=() l plugin=()
  local run=()
  case $host in
    jvm) run=("${JVM[@]}" ${D[@]+"${D[@]}"} -cp "$JVM_CP" dotty.tools.dotc.Main) ;;
    node) run=(node "$(native "$PORTABLE/compiler/js/launcher/dotc.js")") ;;
    published) run=("${JVM[@]}" -cp "$REF_CP" dotty.tools.dotc.Main) ;;
  esac
  while IFS= read -r l; do
    [[ -n "$l" ]] || continue
    [[ -n "${CPDIR:-}" ]] && l="$CPDIR/$(basename "$l")"
    cp+=("$(native "$l")")
  done < <(tr -d '\r' < "$JARS/$t-user.cp")
  if [[ $t == native ]]; then plugin=(-Xplugin-require:scalanative); [[ $host == published ]] && plugin+=("-Xplugin:$NSC"); else plugin=(-scalajs); fi
  if ls "$src"/*_1.scala >/dev/null 2>&1; then steps=(1 2); else steps=(0); fi
  for n in "${steps[@]}"; do
    local out="$root/s$n" args=() joined
    mkdir -p "$out"
    [[ $n == 0 ]] && files=$(cd "$src" && ls *.scala) || { files=$(cd "$src" && ls *_$n.scala); args+=(-Yretain-trees); }
    [[ $t == js && -z "${NOMAP:-}" ]] && args+=("-scalajs-mapSourceURI:$(uri_of "$src")->fixture:/")
    joined="$(IFS="$SEP"; echo "${cp[*]}")"
    [[ -n "$xcp" ]] && joined="$xcp$SEP$joined"
    (cd "$src" && env ${E[@]+"${E[@]}"} "${run[@]}" -color:never -javabootclasspath "$JB" "${plugin[@]}" \
      -classpath "$joined" ${args[@]+"${args[@]}"} -d "$(native "$out")" -Xearly-tasty-output "$(native "$out")" $files) \
      > "$out.log" 2>&1 || { echo "compile failed ($host $t $unit):"; head -20 "$out.log"; return 1; }
    xcp="$(native "$out")${xcp:+$SEP$xcp}"
  done
}

# differing <hashes a> <hashes b>: the files whose hashes differ
differing() { diff <(echo "$1") <(echo "$2") | sed -n 's/^[<>] [0-9a-f]*  //p' | LC_ALL=C sort -u | tr '\n' ' '; }

# same <check> <plain outroot> <variant outroot>
same() {
  local a b d f
  a="$(hashes "$2")"; b="$(hashes "$3")"
  [[ -n "$a" ]] || { report fail "$1" "no output"; return; }
  if [[ "$a" == "$b" ]]; then report ok "$1" "$(wc -l <<<"$a") files identical"; return; fi
  d="$(differing "$a" "$b")"; f="${d%% *}"
  report fail "$1" "host dependence: $d(first: $f, $(cmp -l "$2/$f" "$3/$f" 2>/dev/null | wc -l) bytes differ, $(cmp "$2/$f" "$3/$f" 2>&1 | head -1 | sed 's/.* differ: //'))"
}

# variant <check> <host> <target> <unit> <plain outroot> <srcdir> <outroot>
variant() { compile "$2" "$3" "$4" "$6" "$7" && same "$1" "$5" "$7" || { [[ -d "$7" ]] && ! ls "$7"/*.log >/dev/null 2>&1; } || [[ -n "$(hashes "$7" 2>/dev/null)" ]] || report fail "$1" "compile failed"; }

# What the hosts' runtimes make of the variations: a variation the runtime ignores proves nothing.
echo "node: locale with LANG=tr_TR.UTF-8: $(LANG=tr_TR.UTF-8 LC_ALL=tr_TR.UTF-8 node -p 'Intl.DateTimeFormat().resolvedOptions().locale'), UTC offset with TZ=Pacific/Kiritimati: $(TZ=Pacific/Kiritimati node -p 'new Date(0).getTimezoneOffset()')"
echo "jvm: $(TZ=Pacific/Kiritimati java -Xmx64m -XshowSettings:properties -version 2>&1 | grep -E 'user\.timezone' | tr -d ' \r' || echo 'user.timezone not listed')"

D=(); E=(); CPDIR=; NOMAP=
for t in $TARGETS; do
  mkdir -p "$WORK/cp-$t"
  while IFS= read -r l; do
    [[ -n "$l" ]] || continue
    cp "$l" "$WORK/cp-$t/"; echo "not a zip file" > "$WORK/cp-$t/$(basename "${l%.jar}")-sources.jar"
  done < <(tr -d '\r' < "$JARS/$t-user.cp")
  for unit in $UNITS; do
    plain="$WORK/src/$unit"; sources "$unit" "$plain"
    other="$WORK/another/checkout/of/the/sources/$unit"; sources "$unit" "$other"
    odd="$WORK/a dir with spaces/é ü ñ 漢/$unit"; sources "$unit" "$odd"
    crlf="$WORK/crlf/$unit"; sources "$unit" "$crlf"; sed -i 's/\r$//; s/$/\r/' "$crlf"/*.scala
    sed -i 's/\r$//' "$plain"/*.scala "$other"/*.scala "$odd"/*.scala
    for host in $HOSTS; do
      o="$WORK/out/$host-$t-$unit"; c="$host/$t/$unit"
      compile $host $t $unit "$plain" "$o/plain" || { report fail "$c" "the plain compile failed"; continue; }

      CPDIR="$WORK/cp-$t"; variant "$c sources-jar" $host $t $unit "$o/plain" "$plain" "$o/sources-jar"; CPDIR=
      variant "$c checkout" $host $t $unit "$o/plain" "$other" "$o/checkout"
      if [[ $t == js ]]; then # control: without the mapping the recorded URI must show
        NOMAP=1
        if compile $host $t $unit "$plain" "$o/nomap1" && compile $host $t $unit "$other" "$o/nomap2" && [[ "$(hashes "$o/nomap1")" != "$(hashes "$o/nomap2")" ]]; then
          report ok "$c checkout-control" "without -scalajs-mapSourceURI the outputs differ"
        else report fail "$c checkout-control" "the unmapped outputs do not differ: the comparison proves nothing"; fi
        NOMAP=
      fi
      variant "$c unicode" $host $t $unit "$o/plain" "$odd" "$o/a dir é 漢/unicode"

      if [[ $host == jvm ]]; then D=(-Duser.language=tr -Duser.country=TR); else E=(LANG=tr_TR.UTF-8 LC_ALL=tr_TR.UTF-8); fi
      variant "$c locale" $host $t $unit "$o/plain" "$plain" "$o/locale"; D=(); E=()

      for tz in Pacific/Kiritimati America/Anchorage; do
        E=("TZ=$tz"); [[ $host == jvm ]] && D=("-Duser.timezone=$tz")
        variant "$c timezone $tz" $host $t $unit "$o/plain" "$plain" "$o/tz-${tz##*/}"; D=(); E=()
      done
    done

    # CRLF, against the published compiler
    p="$WORK/out/published-$t-$unit"
    if ! { compile published $t $unit "$plain" "$p/lf" && compile published $t $unit "$crlf" "$p/crlf"; }; then
      report fail "published/$t/$unit crlf" "the published compiler failed"; continue
    fi
    ref_changed="$(differing "$(hashes "$p/lf")" "$(hashes "$p/crlf")")"
    echo "[published/$t/$unit] CRLF changes: ${ref_changed:-nothing}"
    for host in $HOSTS; do
      o="$WORK/out/$host-$t-$unit"; c="$host/$t/$unit crlf"
      compile $host $t $unit "$crlf" "$o/crlf" || { report fail "$c" "compile failed"; continue; }
      changed="$(differing "$(hashes "$o/plain")" "$(hashes "$o/crlf")")"
      if [[ "$changed" != "$ref_changed" ]]; then
        report fail "$c" "CRLF changes '${changed:-nothing}', for the published compiler '${ref_changed:-nothing}'"
      elif [[ "$(hashes "$o/plain")" != "$(hashes "$p/lf")" ]]; then
        report ok "$c" "the same files change as for the published compiler (the LF outputs already differ from it: bytes not compared)"
      else same "$c (= published)" "$p/crlf" "$o/crlf"; fi
    done
  done
done
echo "$npass checks passed"
exit $fail
