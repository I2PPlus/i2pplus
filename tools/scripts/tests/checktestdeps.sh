#!/usr/bin/env bash
#
# Self-test for tools/scripts/ensure-testdeps.sh, run offline against a local HTTP
# fixture so the fetch path is exercised without touching Maven Central. The
# coordinates come from `ensure-testdeps.sh --list`, so a version bump cannot
# leave this test asserting the old ones.
#
# Three cases, each one a failure mode the fetch used to have:
#
#   1  every artifact served - the cache is built and every group records its pin,
#      so the next run is a no-op that touches no network.
#   2  one artifact missing - the run must fail, name the artifact and the URL, and
#      the group that landed nothing must NOT record its pin. Recording it makes
#      the next run's version comparison read "current", and on a host with no
#      unzip the only probe left is a two-byte magic check that a truncated
#      download passes.
#   3  the first host serves nothing - the second host in MAVEN_TEST_MIRRORS has to
#      carry the run. This is the CI case: Maven Central rate-limits the shared
#      egress IP a runner comes from, `curl -f` treats that as fatal, and all 13
#      jars fail at once, which is how a green tree started running zero tests.
#
# Usage: checktestdeps.sh
#
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
# This script is in tools/scripts/tests, three levels below the root. Going up
# only once makes ENSURE tools/tools/scripts/... and the fixture never runs.
REPO_ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
ENSURE="$REPO_ROOT/tools/scripts/ensure-testdeps.sh"
PORT=$(( (RANDOM % 20000) + 20000 ))
WORK="$(mktemp -d "${TMPDIR:-/tmp}/checktestdeps.XXXXXX")"
SERVER_PID=""
PASS=0
FAIL=0

cleanup() {
  [ -n "$SERVER_PID" ] && kill "$SERVER_PID" 2>/dev/null
  wait "$SERVER_PID" 2>/dev/null
  rm -rf "$WORK"
}
trap cleanup EXIT

check() { if [ "$1" = 0 ]; then PASS=$((PASS + 1)); echo "  ok   $2";
          else FAIL=$((FAIL + 1)); echo "  FAIL $2"; fi; }

if [ ! -f "$ENSURE" ]; then
  echo "checktestdeps: FAIL no script at $ENSURE"
  exit 1
fi

# --- fixture ------------------------------------------------------------------
"$ENSURE" --list > "$WORK/deps.txt" 2>"$WORK/list.err"
if [ ! -s "$WORK/deps.txt" ]; then
  echo "checktestdeps: FAIL --list produced nothing"
  cat "$WORK/list.err"
  exit 1
fi
ARTIFACTS=$(wc -l < "$WORK/deps.txt")
DEP_GROUPS=$(cut -d'|' -f1 "$WORK/deps.txt" | sort -u | wc -l)

mkdir -p "$WORK/serve/maven2" "$WORK/serve/empty/maven2"
python3 - "$WORK/deps.txt" "$WORK/serve/maven2" <<'PY'
import os, sys, zipfile
deps, root = sys.argv[1], sys.argv[2]
made = 0
for line in open(deps, encoding='utf-8'):
    line = line.strip()
    if not line:
        continue
    group_path, artifact, version, _cached = line.split('|')[2].split(':')
    out = os.path.join(root, group_path, artifact, version,
                       artifact + '-' + version + '.jar')
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with zipfile.ZipFile(out, 'w') as zf:
        zf.writestr('META-INF/MANIFEST.MF', 'Manifest-Version: 1.0\n\n')
    made += 1
print('fixtures: %d' % made)
PY

python3 -m http.server "$PORT" --directory "$WORK/serve" > "$WORK/server.log" 2>&1 &
SERVER_PID=$!
up=false
for _ in $(seq 1 50); do
  if curl -sf -o /dev/null "http://127.0.0.1:$PORT/maven2/" 2>/dev/null; then
    up=true; break
  fi
  sleep 0.1
done
if [ "$up" != true ]; then
  echo "checktestdeps: FAIL the fixture server never came up"
  cat "$WORK/server.log"
  exit 1
fi

PRIMARY="http://127.0.0.1:$PORT/maven2"
EMPTY="http://127.0.0.1:$PORT/empty/maven2"

# --- 1: every artifact served --------------------------------------------------
dest="$WORK/cache1"
out=$(MAVEN_TEST_MIRRORS="$PRIMARY" TEST_DEPS_DIR="$dest" "$ENSURE" 2>&1)
rc=$?
check "$rc" "case 1 exits 0 with every artifact served"
check "$([ "$(find "$dest" -name '*.jar' | wc -l)" = "$ARTIFACTS" ] && echo 0 || echo 1)" \
      "case 1 writes all $ARTIFACTS jars under the names the classpaths use"
check "$([ "$(find "$dest" -name version.txt | wc -l)" = "$DEP_GROUPS" ] && echo 0 || echo 1)" \
      "case 1 records the pin for all $DEP_GROUPS groups"
check "$([ -f "$dest/junit/junit4.jar" ] && echo 0 || echo 1)" \
      "case 1 renames junit-$("$ENSURE" --list | awk -F'|' '/^junit\|/{split($3,a,":");print a[3]}').jar to junit4.jar"
grep -q 'Downloaded .* jar(s)' <<< "$out"
check "$?" "case 1 reports what it downloaded"

out=$(MAVEN_TEST_MIRRORS="$PRIMARY" TEST_DEPS_DIR="$dest" "$ENSURE" --check 2>&1)
check "$?" "case 1 a repeat run against the same cache reports no work to do"

# --- 2: one artifact missing ---------------------------------------------------
# junit is the group whose cached name differs from the artifact name, so a broken
# name mapping fails here rather than only in a CI compile error.
junit_line=$(grep '^junit|' "$WORK/deps.txt" | head -1)
IFS='|' read -r _ _ junit_coord <<< "$junit_line"
IFS=':' read -r j_path j_artifact j_version _ <<< "$junit_coord"
junit_fixture="$WORK/serve/maven2/$j_path/$j_artifact/$j_version/$j_artifact-$j_version.jar"
rm -f "$junit_fixture"

dest="$WORK/cache2"
out=$(MAVEN_TEST_MIRRORS="$PRIMARY" TEST_DEPS_DIR="$dest" "$ENSURE" 2>&1)
rc=$?
check "$([ "$rc" != 0 ] && echo 0 || echo 1)" "case 2 exits non-zero when an artifact is missing"
grep -q "FAIL: $j_artifact-" <<< "$out"
check "$?" "case 2 names the artifact that failed"
grep -q "tried: http" <<< "$out"
check "$?" "case 2 names the URL it tried"
check "$([ ! -f "$dest/junit/version.txt" ] && echo 0 || echo 1)" \
      "case 2 does not record the pin of the group that landed nothing"
check "$([ -f "$dest/hamcrest/version.txt" ] && echo 0 || echo 1)" \
      "case 2 still records the groups that did land"
check "$([ "$(find "$dest" -name '*.jar' | wc -l)" = "$((ARTIFACTS - 1))" ] && echo 0 || echo 1)" \
      "case 2 keeps the jars that did download"

# The pin is what the next run compares against, so a group that failed has to be
# fetched again rather than read as current: put the fixture back, run against the
# same cache, and the missing jar has to arrive.
mkdir -p "$(dirname "$junit_fixture")"
python3 - "$junit_fixture" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], 'w') as zf:
    zf.writestr('META-INF/MANIFEST.MF', 'Manifest-Version: 1.0\n\n')
PY
out=$(MAVEN_TEST_MIRRORS="$PRIMARY" TEST_DEPS_DIR="$dest" "$ENSURE" 2>&1)
rc=$?
check "$rc" "case 2 the run after a failure refetches the group that has no pin"
check "$([ -f "$dest/junit/junit4.jar" ] && [ -f "$dest/junit/version.txt" ] && echo 0 || echo 1)" \
      "case 2 the refetch lands the jar and only then records the pin"

# --- 3: the first host serves nothing -----------------------------------------
dest="$WORK/cache3"
out=$(MAVEN_TEST_MIRRORS="$EMPTY $PRIMARY" TEST_DEPS_DIR="$dest" "$ENSURE" 2>&1)
rc=$?
check "$rc" "case 3 exits 0 when only the second host serves the jars"
check "$([ "$(find "$dest" -name '*.jar' | wc -l)" = "$ARTIFACTS" ] && echo 0 || echo 1)" \
      "case 3 falls back to the mirror for every artifact"
grep -qF "$ARTIFACTS artifact(s) came from $PRIMARY" <<< "$out"
check "$?" "case 3 reports that every artifact came from the fallback host"
grep -qF "$EMPTY served none of them" <<< "$out"
check "$?" "case 3 names the host that served nothing"

echo "---"
echo "checktestdeps: $((PASS + FAIL)) case(s), $FAIL failure(s)"
[ "$FAIL" -eq 0 ] || exit 1
exit 0
