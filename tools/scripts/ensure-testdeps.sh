#!/usr/bin/env bash
#
# Download or update the test libraries used by `ant test` (JUnit, Hamcrest,
# Mockito, Scala). Fetches from Maven Central into tools/test/{hamcrest,junit,
# mockito,scala} under the exact names the build files put on the classpath, and
# records the version in version.txt per group, so repeat runs are a no-op and
# the jars stay gitignored.
#
# The versions pinned below are the source of truth. Nothing already current is
# ever refetched: a group is fetched only when its pinned version is newer than
# the one recorded in version.txt, or when a cached jar is not a readable
# archive, and the new jar then replaces the old one in place. `ant test` runs
# the check every time, which costs a version comparison when the cache is good,
# so a fresh clone works and a stale or partial cache cannot survive into a build.
#
# Two hosts serve every jar: Maven Central, then the Google Cloud Storage replica
# of the same repository. Central rate-limits the shared egress IP a CI runner
# comes from, and `curl -f` treats a 429 as fatal, so one limiter trip takes all
# 13 jars down at once and the suite compiles nothing - which is what a green tree
# looked like on 2026-12-14. Each host is retried on the transient codes before
# the next host is tried, and a group's version.txt is written only when its jars
# actually landed. MAVEN_TEST_MIRRORS (space-separated) and TEST_DEPS_DIR override
# the hosts and the destination, which is how the self-test runs this offline.
#
# Usage: ensure-testdeps.sh [--force] [--check] [--quiet]
#
#   --force    refetch every group even when the cache looks good
#   --check    report status without downloading
#   --quiet    suppress per-file output
#   --list     print one dependency per line, with every version variable
#              expanded: group|groupPin|groupPath:artifact:version:cachedName.
#              The pins are bash variables in this file, so anything that needs
#              the list has to ask rather than re-read the source itself.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
# This script lives in tools/scripts, so the repo root is two levels up. Going up
# only once makes TEST_DIR tools/tools/test, which silently downloads the jars
# where nothing looks for them: `ant test` then runs with -Djunit.home pointing at
# an empty tools/test/junit and every module reports zero tests.
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
FORCE=false
CHECK_ONLY=false
QUIET=false
LIST=false

case "${1:-}" in
  -h|--help)
    sed -n '2,/^$/s/^# \?//p' "$0"
    exit 0
    ;;
  --force) FORCE=true ;;
  --check) CHECK_ONLY=true ;;
  --quiet) QUIET=true ;;
  --list) LIST=true ;;
esac

# Mirrors, tried in order. Maven Central rate-limits the shared egress IP a CI
# runner comes from, and `curl -f` treats a 429 as a hard failure, so one limiter
# trip takes every artifact down at once: 13 download failures and a suite that
# compiles nothing. The Google Cloud Storage bucket is a read replica of the same
# repository, so the fallback serves the identical jar.
# Override the list for a test or an offline mirror: MAVEN_TEST_MIRRORS is a
# space-separated list, and TEST_DEPS_DIR moves where the jars land.
MAVEN_MIRRORS_DEFAULT="https://repo1.maven.org/maven2 "
MAVEN_MIRRORS_DEFAULT+="https://maven-central.storage-download.googleapis.com/maven2"
read -r -a MAVEN_MIRRORS <<< "${MAVEN_TEST_MIRRORS:-$MAVEN_MIRRORS_DEFAULT}"
TEST_DIR="${TEST_DEPS_DIR:-${REPO_ROOT}/tools/test}"

# Version pins per group
HAMCREST_VERSION="1.3"
JUNIT_VERSION="4.13.2"
MOCKITO_VERSION="2.28.2"
SCALA_VERSION="2.12.18"

# Only the artifacts the test classpaths name. Hamcrest is core plus library:
# junit needs core at runtime (org.hamcrest.Matcher, Description), and the tests
# that use org.hamcrest.Matchers need library. -integration is not imported
# anywhere, and -all is a superset of the two we already fetch.
DEPS=(
  # Hamcrest
  "hamcrest|${HAMCREST_VERSION}|org/hamcrest:hamcrest-core:${HAMCREST_VERSION}:hamcrest-core.jar"
  "hamcrest|${HAMCREST_VERSION}|org/hamcrest:hamcrest-library:${HAMCREST_VERSION}:hamcrest-library.jar"
  # JUnit
  "junit|${JUNIT_VERSION}|junit:junit:${JUNIT_VERSION}:junit4.jar"
  # Mockito
  "mockito|${MOCKITO_VERSION}|org/mockito:mockito-core:${MOCKITO_VERSION}:mockito-core.jar"
  "mockito|${MOCKITO_VERSION}|net/bytebuddy:byte-buddy:1.9.7:byte-buddy.jar"
  "mockito|${MOCKITO_VERSION}|net/bytebuddy:byte-buddy-agent:1.9.7:byte-buddy-agent.jar"
  "mockito|${MOCKITO_VERSION}|org/objenesis:objenesis:3.1:objenesis.jar"
  # Scala
  "scala|${SCALA_VERSION}|org/scala-lang:scala-compiler:${SCALA_VERSION}:scala-compiler.jar"
  "scala|${SCALA_VERSION}|org/scala-lang:scala-library:${SCALA_VERSION}:scala-library.jar"
  "scala|${SCALA_VERSION}|org/scala-lang:scala-reflect:${SCALA_VERSION}:scala-reflect.jar"
  "scala|${SCALA_VERSION}|org/scala-lang/modules:scala-xml_2.12:1.0.6:scala-xml.jar"
  "scala|${SCALA_VERSION}|org/scalactic:scalactic_2.12:3.0.1:scalactic.jar"
  "scala|${SCALA_VERSION}|org/scalatest:scalatest_2.12:3.0.1:scalatest.jar"
)

# The coordinates, with every version variable expanded. tools/scripts/tests/
# checktestdeps.sh builds its HTTP fixture from this, so a pin bump cannot leave
# a test asserting the old coordinates while the build asks for the new ones.
if [ "$LIST" = true ]; then
  for dep in "${DEPS[@]}"; do
    echo "$dep"
  done
  exit 0
fi

# A jar counts as present only if it is a readable archive. curl -o leaves
# whatever bytes it managed to write when a transfer dies, and ant silently
# ignores a classpath entry it cannot read, so a truncated jar reads as a green
# run with zero tests. Testing the archive rather than the filename makes the
# gitignored cache self-healing: a bad entry is simply fetched again.
jar_ok() {
  local f="$1"
  [ -s "$f" ] || return 1
  if command -v unzip > /dev/null 2>&1; then
    unzip -tqq "$f" > /dev/null 2>&1
  else
    # No unzip: fall back to the zip local-file-header magic.
    [ "$(head -c 2 "$f" 2>/dev/null | od -An -tx1 | tr -d ' \n')" = "504b" ]
  fi
}

# curl's own retry covers the transient codes (408, 429, 500, 502, 503, 504) and a
# refused connection, and --retry-delay keeps the retry off the same instant the
# limiter tripped. The User-Agent is not decoration: a CDN in front of a mirror
# 403s the bare curl default, and -f turns that 403 into a silent failure.
CURL_ARGS=(-sfL --retry 3 --retry-delay 2 --retry-connrefused
           --connect-timeout 15 --max-time 600
           -A 'i2p.i2p ensure-testdeps.sh (https://geti2p.net)')

download() {
  local group_path="$1" artifact="$2" version="$3" dest="$4"
  local tmp="${dest}.part" mirror url tried=""
  # Fetch aside and only then move it into place, so replacing a prior version
  # can never leave a half-written jar where a usable one was. A jar is only
  # accepted if it opens as an archive, so a mirror serving an error page under a
  # 200 cannot land in the cache.
  FETCH_HOST=""
  for mirror in "${MAVEN_MIRRORS[@]}"; do
    url="${mirror}/${group_path}/${artifact}/${version}/${artifact}-${version}.jar"
    tried="${tried}${tried:+ }${url}"
    if curl "${CURL_ARGS[@]}" -o "$tmp" "$url" && jar_ok "$tmp"; then
      mv -f "$tmp" "$dest"
      FETCH_HOST="$mirror"
      return 0
    fi
  done
  rm -f "$tmp"
  # Name what was tried: "FAIL: junit-4.13.2.jar" in a CI log says nothing about
  # whether the host, the path or the pin is the problem.
  echo "    tried: $tried" >&2
  return 1
}

get_installed_version() {
  local version_file="$1"
  if [ -f "$version_file" ]; then
    cat "$version_file"
  else
    echo "none"
  fi
}

missing=0
downloaded=0
fallbacks=0
fallback_host=""
stale_groups=()

# Check version files first
declare -A group_versions
for dep in "${DEPS[@]}"; do
  subdir="${dep%%|*}"
  rest="${dep#*|}"
  version="${rest%%|*}"
  group_versions["$subdir"]="$version"
done

for group in "${!group_versions[@]}"; do
  version_file="${TEST_DIR}/${group}/version.txt"
  expected="${group_versions[$group]}"
  installed=$(get_installed_version "$version_file")

  if [ "$CHECK_ONLY" = true ]; then
    if [ "$installed" != "$expected" ]; then
      if [ "$QUIET" = false ]; then echo "  STALE: ${group} (${installed} -> ${expected})"; fi
      missing=$((missing + 1))
    fi
    continue
  fi

  if [ "$installed" != "$expected" ] || [ "$FORCE" = true ]; then
    stale_groups+=("$group")
  fi
done

if [ "$CHECK_ONLY" = true ]; then
  # Also check individual jars exist
  for dep in "${DEPS[@]}"; do
    subdir="${dep%%|*}"
    rest="${dep#*|}"
    rest="${rest#*|}"
    IFS=: read -r group_path artifact version dest_name <<< "$rest"
    dest="${TEST_DIR}/${subdir}/${dest_name}"
    if ! jar_ok "$dest"; then
      if [ -f "$dest" ]; then kind=CORRUPT; else kind=MISSING; fi
      if [ "$QUIET" = false ]; then echo "  ${kind}: ${subdir}/${dest_name}"; fi
      missing=$((missing + 1))
    fi
  done

  if [ "$missing" -gt 0 ]; then
    echo "---"
    echo "FAIL: $missing issue(s). Run $0 to download."
    exit 1
  else
    if [ "$QUIET" = false ]; then echo "OK: all test dependencies present and up to date"; fi
    exit 0
  fi
fi

# Determine which groups need downloading
declare -A needs_download
declare -A group_failed
for group in "${stale_groups[@]}"; do
  needs_download["$group"]=true
done

# Mark any group holding an unusable jar for download, so a truncated or empty
# entry in the cache is refetched rather than trusted.
for dep in "${DEPS[@]}"; do
  subdir="${dep%%|*}"
  rest="${dep#*|}"
  rest="${rest#*|}"
  IFS=: read -r group_path artifact version dest_name <<< "$rest"
  dest="${TEST_DIR}/${subdir}/${dest_name}"
  if ! jar_ok "$dest"; then
    needs_download["$subdir"]=true
  fi
done

# Download stale/missing groups
for dep in "${DEPS[@]}"; do
  subdir="${dep%%|*}"
  rest="${dep#*|}"
  group_version="${rest%%|*}"
  rest="${rest#*|}"
  IFS=: read -r group_path artifact version dest_name <<< "$rest"
  dest_dir="${TEST_DIR}/${subdir}"
  dest="${dest_dir}/${dest_name}"

  [ -z "${needs_download[$subdir]+x}" ] && continue

  mkdir -p "$dest_dir"

  if [ "$QUIET" = false ]; then echo "  ${artifact}-${version}.jar"; fi
  if download "$group_path" "$artifact" "$version" "$dest"; then
    downloaded=$((downloaded + 1))
    # One line when only a fallback host served a jar: a run that quietly
    # succeeds from the mirror hides that the primary is rate limiting us, which
    # is the difference between a transient hiccup and a pin to move.
    if [ "$FETCH_HOST" != "${MAVEN_MIRRORS[0]}" ]; then
      fallbacks=$((fallbacks + 1))
      fallback_host="$FETCH_HOST"
    fi
  else
    echo "  FAIL: ${artifact}-${version}.jar"
    group_failed["$subdir"]=1
    missing=$((missing + 1))
  fi
done

# Update version.txt for the groups that really landed. Recording the pin for a
# group whose jars are still missing makes the next run's version comparison read
# "current", and only the archive probe can rescue it - on a host with no unzip
# that probe is a two-byte magic check, which a truncated download passes.
for group in "${!needs_download[@]}"; do
  [ -n "${group_failed[$group]+x}" ] && continue
  version="${group_versions[$group]}"
  echo -n "$version" > "${TEST_DIR}/${group}/version.txt"
done

# Printed even under --quiet: this is a note about the host, not per-file chatter,
# and run-tests.sh calls this script with --quiet.
if [ "$fallbacks" -gt 0 ]; then
  echo "note: $fallbacks artifact(s) came from $fallback_host -" \
       "${MAVEN_MIRRORS[0]} served none of them"
fi

if [ "$missing" -gt 0 ]; then
  echo "---"
  echo "FAIL: $missing download failure(s)"
  exit 1
fi

if [ "$QUIET" = false ] && [ "$downloaded" -gt 0 ]; then
  echo "---"
  echo "Downloaded $downloaded jar(s) to tools/test/"
fi
