#!/bin/bash
# javadoc-dlint.sh - doclint over the files you touched, not the whole tree.
#
# tools/javadoc/scripts/javadoc-warnings.sh measures the tree; this measures a handful of
# files, which is what a change needs before it is committed. Two things make a
# per-file run trustworthy:
#
#   * -c DIR puts freshly compiled classes first on the classpath. A member or class
#     that only exists in the worktree is invisible to the deployed jars, and javadoc
#     then reports "error: cannot find symbol" for a {@link} to it - and a javadoc
#     that cannot compile its input emits NO doclint warnings at all, so the same
#     run also reads as "warnings: 0" for every real defect in the file.
#   * the run self-probes: a fixture with a known missing @param is checked first,
#     and a javadoc that does not report it exits 3 (TOOL FAILURE) instead of
#     certifying the files clean.
#
# usage: javadoc-dlint.sh [-c classes-dir]... file.java [file.java...]
# exit:  0 clean, 1 findings, 2 bad usage, 3 tool failure
set -u

ROOT="${I2P_ROOT:-$(cd "$(dirname "$0")/../../.." && pwd)}"
cd "$ROOT" || exit 2

CLASSES=""
while [ $# -gt 0 ] && [ "$1" = "-c" ]; do
  shift
  [ $# -gt 0 ] || { echo "usage: javadoc-dlint.sh [-c classes-dir]... file.java..." >&2; exit 2; }
  CLASSES="$CLASSES$1:"
  shift
done
[ $# -gt 0 ] || { echo "usage: javadoc-dlint.sh [-c classes-dir]... file.java..." >&2; exit 2; }

TMP=$(mktemp -d "${TMPDIR:-/tmp}/javadoc-dlint.XXXXXX") || exit 2
trap 'rm -rf "$TMP"' EXIT

# --- classpath: the tree's own jars, skipping the corrupt ones that make javadoc
# give up on its input and report nothing at all -----------------------------
JARS=""
BADJARS=0
while IFS= read -r j; do
  if unzip -tqq "$j" >/dev/null 2>&1; then
    JARS="$JARS$j:"
  else
    BADJARS=$((BADJARS + 1))
  fi
done < <(find "$ROOT" ${DLINT_JAR_DIRS:-/tmp/build-i2p} -type f -name '*.jar' \
           -not -path '*/build/*' -not -path '*/gradle/*' -not -path '*/installer/lib/*' \
           -print 2>/dev/null | sort -u)
for extra in installer/lib/wrapper/all/wrapper.jar; do
  [ -f "$extra" ] && unzip -tqq "$extra" >/dev/null 2>&1 && JARS="$JARS$extra:"
done
# a test source that imports a sibling test class cannot compile without the test
# libs, and javadoc then reports errors for a file with no defect in it
for tl in tools/test/junit/junit4.jar tools/test/hamcrest/hamcrest-core.jar \
          tools/test/hamcrest/hamcrest-library.jar; do
  [ -f "$tl" ] && JARS="$JARS$tl:"
done
for j in tools/test/mockito/*.jar; do
  [ -f "$j" ] && JARS="$JARS$j:"
done
CP="${CLASSES}${JARS%:}"

# --- self-probe: the javadoc on PATH must report a known defect -------------
cat > "$TMP/Probe.java" <<'EOF'
package probe;

/**
 * Fixture the checker runs against itself.
 */
public class Probe {

    /**
     * Takes one argument and must document it.
     */
    public void probe(int a) {}
}
EOF
javadoc -Xdoclint:all -package -quiet -nodeprecated -nosince -Xmaxwarns 8 \
        -d "$TMP/probe" -cp "$CP" "$TMP/Probe.java" > "$TMP/probelog" 2>&1
if ! grep -q 'warning:' "$TMP/probelog"; then
  echo "TOOL FAILURE: javadoc reported nothing for a known missing @param - it is" \
       "not checking, so no count from it can be trusted" >&2
  head -6 "$TMP/probelog" | sed 's/^/    /' >&2
  exit 3
fi

javadoc -Xdoclint:all -package -quiet -nodeprecated -nosince -Xmaxwarns 5000 \
        -d "$TMP/doc" -cp "$CP" "$@" > "$TMP/log" 2>&1

# awk, not grep -c: grep exits 1 on zero matches, which reads as a second zero line
WARN=$(awk '/warning:/{n++} END{print n+0}' "$TMP/log")
ERR=$(awk '/error:/{n++} END{print n+0}' "$TMP/log")
echo "files:    $#"
echo "warnings: $WARN"
echo "errors:   $ERR"
[ "$BADJARS" -gt 0 ] && echo "note:     $BADJARS corrupt jar(s) left off the classpath"
if [ "$WARN" -gt 0 ] || [ "$ERR" -gt 0 ]; then
  echo "  --- findings ---"
  # strip the path to the file and keep the site, so the output is greppable
  grep -E 'warning:|error:' "$TMP/log" |
      sed -E 's@^(.*/)?([^/]+\.java):([0-9]+): (warning|error):@\2:\3 \4@' |
      sort -u | head -40 | sed 's/^/    /'
  [ "$WARN" -gt 40 ] && echo "    ... and $((WARN - 40)) more"
  exit 1
fi
exit 0
