# Shared by smoke.sh and env.sh (sourced).
if command -v cygpath >/dev/null 2>&1; then SEP=';'; native() { cygpath -m "$1"; }; else SEP=':'; native() { echo "$1"; }; fi
cpof() { local out="" l; while IFS= read -r l; do [[ -n "$l" ]] && out+="${out:+$SEP}$(native "$l")"; done < "$1"; echo "$out"; }
# .class files are not compared: the portable build has no JVM backend (the reference writes them too); logs are compared apart (see samelog)
hashes() { (cd "$1" && find . -type f ! -name '*.class' ! -name '*.log' | LC_ALL=C sort | xargs md5sum | sed -E 's/^([0-9a-f]+) [ *]/\1  /'); }
# samelog <log> <log>: equal ignoring CR (the JVM writes CRLF line ends on Windows, Node does not)
samelog() { diff -q <(tr -d '\015' < "$1") <(tr -d '\015' < "$2") >/dev/null; }
