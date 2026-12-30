#!/bin/bash
#
# Self-test for check-runtime-artifacts.sh.
#
# The checker is the thing that turns "a JVM built an I2PAppContext in the wrong
# directory" into a build failure, so its own rules are pinned here against a fake
# tree: what it flags, what it prunes, and - the part that was missing when a build
# step's leak got blamed on a test - the baseline that separates what a run created
# from what was already there when it started.
#
# Returns nonzero on failure.
#
# public domain
#

set -u

here="$(cd "$(dirname "$0")" && pwd)"
CHECKER="${here}/check-runtime-artifacts.sh"
TOTAL=0
FAIL=0

pass() { echo "  ok   - $1"; }
fail() { echo "  FAIL - $1"; FAIL=$((FAIL + 1)); }
check() {
  TOTAL=$((TOTAL + 1))
  if [ "$1" = "$2" ]; then pass "$3"; else fail "$3 (expected '$1', got '$2')"; fi
}
has() {
  TOTAL=$((TOTAL + 1))
  if printf '%s\n' "$2" | grep -q "$1"; then pass "$3"; else fail "$3"; fi
}
hasnt() {
  TOTAL=$((TOTAL + 1))
  if printf '%s\n' "$2" | grep -q "$1"; then fail "$3"; else pass "$3"; fi
}

[ -x "$CHECKER" ] || { echo "not executable: $CHECKER"; exit 1; }

tmp="$(mktemp -d "${TMPDIR:-/tmp}/check-runtime-artifacts-test.XXXXXX")"
trap 'rm -rf "$tmp"' EXIT
repo="${tmp}/repo"
build="${tmp}/build-i2p"
testroot="${tmp}/test-i2p"
mkdir -p "$repo" "$build" "$testroot"

run() { ( cd "$repo" && "$CHECKER" --repo "$repo" --build-root "$build" --test-root "$testroot" "$@" ); }
clean() { rm -rf "${repo:?}/logs" "${repo:?}/run" "${repo:?}/PrivateKeys" "${repo:?}/netDb" \
                 "${repo:?}/peerProfiles" "${repo:?}/installer" "${repo:?}/docs"; }

# 1. a clean tree passes
run > "${tmp}/out" 2>&1
check 0 $? "clean tree passes"

# 2. --list is the single source of the watched names, and docs/GIT.md documents
#    every one of them: the checker, .gitignore and distclean are meant to stay in
#    step, and the document is where a reader goes to learn what each name is.
run --list > "${tmp}/list" 2>&1
check 0 $? "--list exits 0"
for n in logs run PrivateKeys netDb debian; do
  TOTAL=$((TOTAL + 1))
  grep -qx "$n" "${tmp}/list" && pass "--list names $n" || fail "--list omits $n"
done
doc="$(cd "${here}/../../.." && pwd)/docs/GIT.md"
if [ -f "$doc" ]; then
  while IFS= read -r n; do
    [ -n "$n" ] || continue
    # The glob characters are dropped: the document names the entry, and the
    # checker's pattern is the same name with a wildcard around it.
    lit="${n//\*/}"
    TOTAL=$((TOTAL + 1))
    grep -qF -- "$lit" "$doc" && pass "docs/GIT.md documents ${n}" \
      || fail "docs/GIT.md does not name ${n}"
  done < "${tmp}/list"
else
  TOTAL=$((TOTAL + 1))
  fail "docs/GIT.md not found from ${here}"
fi

# 3. the directories a context creates are flagged, by their path in the tree, and
#    the nested destinations/ is reported once, under its parent
mkdir -p "$repo/PrivateKeys/destinations" "$repo/logs" "$repo/run"
out="$(run 2>&1)"; rc=$?
check 1 $rc "logs/, run/ and PrivateKeys/ fail the scan"
for p in logs run PrivateKeys; do
  has "^  ${p}\$" "$out" "reports ${p}"
done
hasnt 'destinations' "$out" "reports the parent, not every directory under it"
clean

# 4. a root-level history.txt is the deb build's copy, and is flagged; the tracked
#    docs/history.txt is not
: > "$repo/history.txt"
out="$(run 2>&1)"
has '^  history\.txt$' "$out" "reports a root history.txt"
mkdir -p "$repo/docs" && echo x > "$repo/docs/history.txt"
out="$(run 2>&1)"
hasnt 'docs/history.txt' "$out" "leaves docs/history.txt alone"
rm -f "$repo/history.txt"

# 5. the installer's tracked sample data is pruned, but a leak beside it is not
mkdir -p "$repo/installer/resources/eepsite/logs"
: > "$repo/installer/resources/eepsite/logs/.placeholder"
out="$(run 2>&1)"; rc=$?
check 0 $rc "installer/resources/eepsite/logs is pruned"
mkdir -p "$repo/installer/resources/logs"
out="$(run 2>&1)"; rc=$?
check 1 $rc "a leak directly under installer/resources is caught"
has 'installer/resources/logs' "$out" "names installer/resources/logs"
clean

# 6. the build and test scratch roots are pruned
mkdir -p "$build/i2p-scratch/logs" "$testroot/logs"
out="$(run 2>&1)"; rc=$?
check 0 $rc "the build and test scratch roots are pruned"
rm -rf "$build/i2p-scratch" "$testroot/logs"

# 7. baseline: what was already there when the run started is reported as predating
#    it, and does not fail the run
mkdir -p "$repo/netDb"
run --save "${tmp}/baseline" > /dev/null 2>&1
out="$(run --baseline "${tmp}/baseline" 2>&1)"; rc=$?
check 0 $rc "a pre-existing path does not fail the run"
has 'before this run' "$out" "labels the pre-existing path"
has '  netDb$' "$out" "still names the pre-existing path"

# 8. baseline: what appeared during the run still fails it, and only that is named
mkdir -p "$repo/peerProfiles"
out="$(run --baseline "${tmp}/baseline" 2>&1)"; rc=$?
check 1 $rc "a path created during the run still fails it"
err="$(printf '%s\n' "$out" | sed -n '/^ERROR:/,/^Something built/p')"
has 'peerProfiles' "$err" "names the new path"
hasnt 'netDb' "$err" "does not re-report the pre-existing path as new"
clean

# 9. bad usage is an error, not a silent pass
run --nonsense > /dev/null 2>&1
check 2 $? "an unknown argument exits 2"

# 10. --clean hands the tree back the way it found it: what appeared during the run
#     is removed, what predates it is left alone, and the run still fails because the
#     leak is the finding - cleaning it up is not a pass
mkdir -p "$repo/netDb"
run --save "${tmp}/baseline2" > /dev/null 2>&1
mkdir -p "$repo/run"
out="$(run --baseline "${tmp}/baseline2" --clean 2>&1)"; rc=$?
check 1 $rc "--clean still fails a run that leaked"
has 'removed: run' "$out" "--clean reports what it removed"
[ ! -e "$repo/run" ]; check 0 $? "the path the run created is gone from the tree"
[ -e "$repo/netDb" ]; check 0 $? "--clean leaves a pre-existing path alone"
clean

# 11. a tracked path that carries a watched name is part of the tree, not runtime
#     state - installer/resources/platform-specific/debian is exactly this in the real
#     repo, and reporting it sends the reader hunting for a context that never ran
if command -v git > /dev/null 2>&1; then
  gitrepo="${tmp}/gitrepo"
  mkdir -p "$gitrepo/installer/resources/platform-specific/debian"
  : > "$gitrepo/installer/resources/platform-specific/debian/control.in"
  ( cd "$gitrepo" && git init -q && git add -A &&
    git -c user.email=test@example.com -c user.name=test commit -qm fixture ) > /dev/null 2>&1
  ( cd "$gitrepo" && "$CHECKER" --repo "$gitrepo" --build-root "$build" \
      --test-root "$testroot" ) > "${tmp}/gitout" 2>&1
  check 0 $? "a tracked path carrying a watched name is not a finding"
  mkdir -p "$gitrepo/logs"
  ( cd "$gitrepo" && "$CHECKER" --repo "$gitrepo" --build-root "$build" \
      --test-root "$testroot" ) > "${tmp}/gitout" 2>&1
  check 1 $? "an untracked leak in a git tree is still caught"
else
  echo "  skip - no git, the tracked-path case cannot run"
fi

echo "check-runtime-artifacts-test: $((TOTAL - FAIL))/$((TOTAL)) passed"
[ "$FAIL" -eq 0 ] || exit 1
exit 0
