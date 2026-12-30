#!/bin/bash
#
# Fail if router runtime state is sitting in the source tree.
#
# Something built an I2PAppContext without i2p.dir.* set, and the context creates a
# logs/, a run/ and a PrivateKeys/ (with a destinations/ inside it) under its base
# directory - which is the directory the JVM was started in, the repo root for a
# forked ant <java> task. Those names are gitignored, so `git status` never shows
# them and one `git add -A` is all that stands between a stray netDb/ and a commit.
#
# The scan is separate from the test runner so it can also be run on its own, and
# so a leak from a build step is not blamed on a test: pass --save before the suites
# and --baseline after, and only what appeared in between is reported as new. What
# was already there is still reported, labelled as predating the run.
#
# The prunes are not leaks: the installer's eepsite sample data is tracked (it holds
# a logs/.placeholder), a logs/ under a vendored tool distribution belongs to that
# tool, and the build and test scratch roots land in the workspace only when TMPDIR
# points there.
#
# The same names are ignored by git (.gitignore) and removed by ant's distclean
# (cleanTestArtifacts); keep the three sets in step.
#
# Usage:
#   check-runtime-artifacts.sh                     scan, report, exit 1 on findings
#   check-runtime-artifacts.sh --save FILE         record the current findings, exit 0
#   check-runtime-artifacts.sh --baseline FILE     report only findings not in FILE
#   check-runtime-artifacts.sh --clean             also remove what this run created
#   check-runtime-artifacts.sh --list              print the watched names, exit 0
#   --repo DIR | --build-root DIR | --test-root DIR    override a root
#
# Exit: 0 clean (or nothing new since the baseline), 1 findings, 2 bad usage.
#
# public domain
#

set -u

repo="$(cd "$(dirname "$0")/../../.." && pwd)"
build_root="${TMPDIR:-/tmp}/build-i2p"
test_root="${TMPDIR:-/tmp}/test-i2p"
baseline=""
save=""
mode="check"
clean=false
cleaned=false

# Watched names, kept in one list so --list, the scan and the self-test agree.
NAMES=(autotune.config sessionbans peerProfiles netDb logs dht.dat '*.config.d'
       test-i2psnark-lookup PrivateKeys run debian)

while [ $# -gt 0 ]; do
  case "$1" in
    --repo) repo="$2"; shift 2 ;;
    --build-root) build_root="$2"; shift 2 ;;
    --test-root) test_root="$2"; shift 2 ;;
    --baseline) baseline="$2"; mode="baseline"; shift 2 ;;
    --save) save="$2"; mode="save"; shift 2 ;;
    --clean) clean=true; shift ;;
    --list) mode="list"; shift ;;
    -h|--help) sed -n '3,31p' "$0"; exit 0 ;;
    *) echo "check-runtime-artifacts: unknown argument: $1" >&2; exit 2 ;;
  esac
done

if [ "$mode" = list ]; then
  printf '%s\n' "${NAMES[@]}"
  exit 0
fi

[ -d "$repo" ] || { echo "check-runtime-artifacts: no such repo: $repo" >&2; exit 2; }

# The find expression, built from NAMES so the list above is the only source.
args=()
first=1
for n in "${NAMES[@]}"; do
  if [ $first -eq 1 ]; then args+=(-name "$n"); first=0
  else args+=(-o -name "$n"); fi
done

scan() {
  find "$repo" -maxdepth 5 \
    \( -name .git -o -name dist -o -name node_modules -o -name sonarqube \
       -o -name 'jetty-distribution-*' -o -path "${repo}/installer/resources/eepsite" \
       -o -path "$build_root" -o -path "$test_root" \) -prune -o \
    \( "${args[@]}" \) -print 2>/dev/null |
    sed "s|^${repo}/||" |
    while IFS= read -r artifact; do
      # A path git tracks is part of the tree, never runtime state: the deb build's
      # sample data under installer/resources/platform-specific/debian carries the
      # watched name debian, and a checker that reports it sends the reader off to
      # find a context that never existed.
      if [ -n "$(git -C "$repo" ls-files -- "$artifact" 2>/dev/null)" ]; then continue; fi
      printf '%s\n' "$artifact"
    done |
    sort
  # A root-level history.txt is the deb build's copy, not the tracked docs/ one.
  [ -e "${repo}/history.txt" ] && echo history.txt
  return 0
}

found="$(scan)"

if [ "$mode" = save ]; then
  printf '%s\n' "$found" | sed '/^$/d' > "$save"
  exit 0
fi

new="$found"
pre=""
if [ "$mode" = baseline ] && [ -n "$baseline" ] && [ -f "$baseline" ]; then
  pre="$(sed '/^$/d' "$baseline" | sort -u)"
  new="$(printf '%s\n' "$found" | sed '/^$/d' | sort -u | comm -23 - <(printf '%s\n' "$pre"))"
fi

# --clean takes the mess away as well as naming it: the tree is the deliverable,
# and a gitignored logs/ left behind makes the next git status lie about a clean
# workspace. Only what this run created is removed - what predates it may be
# somebody's in-progress run - and a tracked path never is, because scan() drops
# those before they reach here.
if [ -n "$new" ] && [ "$clean" = true ]; then
  cleaned=true
  while IFS= read -r artifact; do
    [ -n "$artifact" ] || continue
    rm -rf "${repo}/${artifact}" && echo "removed: ${artifact}" >&2
  done <<< "$new"
  found="$(scan)"
  if [ "$mode" = baseline ] && [ -n "$baseline" ] && [ -f "$baseline" ]; then
    new="$(printf '%s\n' "$found" | sed '/^$/d' | sort -u | comm -23 - <(printf '%s\n' "$pre"))"
  else
    new="$found"
  fi
fi

if [ -n "$new" ]; then
  echo "ERROR: runtime state in the source tree:" >&2
  while IFS= read -r artifact; do
    [ -n "$artifact" ] || continue
    echo "  ${artifact}" >&2
  done <<< "$new"
  echo "Something built an I2PAppContext without i2p.dir.* set - point it at a" >&2
  echo "scratch directory under the build root, as RouterTestHelper.dataDir() does." >&2
  exit 1
fi

# Cleaning is not a pass. The leak happened, and this run is the one place its
# producer can still be named: the tree is clean now, the exit status still says
# why it was not.
if [ "$cleaned" = true ]; then
  echo "Something built an I2PAppContext without i2p.dir.* set - point it at a" >&2
  echo "scratch directory under the build root, as RouterTestHelper.dataDir() does." >&2
  exit 1
fi

if [ -n "$pre" ]; then
  echo "note: $(printf '%s\n' "$pre" | grep -c .) runtime path(s) were already in the" \
       "tree before this run and are not its output:" >&2
  while IFS= read -r artifact; do
    [ -n "$artifact" ] || continue
    echo "  ${artifact}" >&2
  done <<< "$pre"
fi

exit 0
