#!/usr/bin/env bash
# Environment sensitivity: compiles the fixtures `basic` and `macro` and one tests/pos file for both targets
# and requires the outputs (.sjsir / .nir / .tasty) not to depend on the surroundings. Each variation is
# compared with the same compiler's plain run:
#   sources-jar  a sibling -sources.jar (not a zip file) next to every classpath jar
#   checkout     the sources in another directory
#   unicode      the sources and outputs under a directory with spaces and non-ASCII characters
#   locale       -Duser.language=tr -Duser.country=TR (JVM), LANG=LC_ALL=tr_TR.UTF-8 (Node)
#   timezone     TZ (and -Duser.timezone on the JVM) far east and far west
# (a Node variation the runtime ignores is reported as SKIP; a JVM setting that does change the output, as a
# macro's locale-dependent string operations do, must change it as for the published compiler)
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
# A Windows JVM gets its arguments in the ANSI code page, so no JVM program can be given a path outside it.
if [[ $SEP == ';' ]]; then HAN=ß; else HAN=漢; fi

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
  local host=$1 t=$2 unit=$3 src=$4 root=$5 n xcp="" steps=() files cp=() l plugin=()
  local run=()
  case $host in
    jvm) run=("${JVM[@]}" ${D[@]+"${D[@]}"} -cp "$JVM_CP" dotty.tools.dotc.Main) ;;
    node) run=(node "$(native "$PORTABLE/compiler/js/launcher/dotc.js")") ;;
    published) run=("${JVM[@]}" ${D_PLAIN:+"${D[@]}"} -cp "$REF_CP" dotty.tools.dotc.Main) ;;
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
variant() {
  if ! compile "$2" "$3" "$4" "$6" "$7"; then report fail "$1" "compile failed"; return; fi
  # A JVM runtime setting can reach the output by design (a macro's `toUpperCase` follows user.language):
  # then the published compiler, on the same JVM, decides what has to change.
  if [[ $2 == jvm && ${#D[@]} -gt 0 && "$(hashes "$5")" != "$(hashes "$7")" ]]; then
    if compile published "$3" "$4" "$6" "$7-published-plain" && D_PLAIN=1 compile published "$3" "$4" "$6" "$7-published"; then
      like_published "$1" "$5" "$7" "$7-published-plain" "$7-published"
    else report fail "$1" "the published compiler failed"; fi
  else same "$1" "$5" "$7"; fi
}

# like_published <check> <our plain> <our variant> <published plain> <published variant>: we must change no file
# that the published compiler keeps, and keep none that it changes; where our plain output is the published
# one, the variant's must be too. A file whose plain output already differs from the published one (the
# `macro` expansion: see README.md) has no bytes to compare, and may be less sensitive than published:
# published copies positions of the macro's own source into it, which CRLF moves, ours does not.
like_published() {
  local f ours ref comparable=() extra="" missing="" n=0
  ours=" $(differing "$(hashes "$2")" "$(hashes "$3")")"; ref=" $(differing "$(hashes "$4")" "$(hashes "$5")")"
  while IFS= read -r f; do
    cmp -s "$2/$f" "$4/$f" && comparable+=("$f")
  done < <(hashes "$2" | sed 's/^[0-9a-f]*  //')
  for f in $ours; do [[ "$ref" == *" $f "* ]] || extra+="$f "; done
  for f in $ref; do
    [[ "$ours" == *" $f "* ]] && continue
    if cmp -s "$2/$f" "$4/$f"; then missing+="$f "; else echo "[$1] note: only the published compiler's $f changes"; fi
  done
  if [[ -n "$extra$missing" ]]; then
    report fail "$1" "only ours changes '${extra:-nothing}', only the published compiler's changes '${missing:-nothing}'"; return
  fi
  for f in ${comparable[@]+"${comparable[@]}"}; do
    n=$((n+1)); cmp -s "$3/$f" "$5/$f" || { report fail "$1" "$f is not the published compiler's"; return; }
  done
  report ok "$1" "changes as for the published compiler ('${ours# }'); $n files byte-identical to it"
}

# What Node makes of the variations: one that the runtime ignores proves nothing (Node on Windows takes
# neither LANG nor, from a Git Bash, TZ). The JVM gets -D options, which always apply.
node_locale=; node_tz=
[[ "$(LANG=tr_TR.UTF-8 LC_ALL=tr_TR.UTF-8 node -p 'Intl.DateTimeFormat().resolvedOptions().locale')" == tr* ]] && node_locale=1
[[ "$(TZ=Pacific/Kiritimati node -p 'new Date(2024, 0, 1).getTimezoneOffset()')" == -840 ]] && node_tz=1

D=(); E=(); CPDIR=; NOMAP=; D_PLAIN=
for t in $TARGETS; do
  mkdir -p "$WORK/cp-$t"
  while IFS= read -r l; do
    [[ -n "$l" ]] || continue
    cp "$l" "$WORK/cp-$t/"; echo "not a zip file" > "$WORK/cp-$t/$(basename "${l%.jar}")-sources.jar"
  done < <(tr -d '\r' < "$JARS/$t-user.cp")
  for unit in $UNITS; do
    plain="$WORK/src/$unit"; sources "$unit" "$plain"
    other="$WORK/another/checkout/of/the/sources/$unit"; sources "$unit" "$other"
    odd="$WORK/a dir with spaces/é ü ñ $HAN/$unit"; sources "$unit" "$odd"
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
      variant "$c unicode" $host $t $unit "$o/plain" "$odd" "$o/a dir é $HAN/unicode"

      if [[ $host == node && -z $node_locale ]]; then echo "[$c locale] SKIP: this Node ignores LANG"
      else
        if [[ $host == jvm ]]; then D=(-Duser.language=tr -Duser.country=TR); else E=(LANG=tr_TR.UTF-8 LC_ALL=tr_TR.UTF-8); fi
        variant "$c locale" $host $t $unit "$o/plain" "$plain" "$o/locale"; D=(); E=()
      fi

      [[ $host == node && -z $node_tz ]] && echo "[$c timezone] SKIP: this Node ignores TZ"
      for tz in Pacific/Kiritimati America/Anchorage; do
        [[ $host == node && -z $node_tz ]] && break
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
      like_published "$c" "$o/plain" "$o/crlf" "$p/lf" "$p/crlf"
    done
  done
done
echo "$npass checks passed"
exit $fail
