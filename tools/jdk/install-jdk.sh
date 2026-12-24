#!/bin/bash
#
# Install a Temurin JDK from the Adoptium GitHub release assets.
#
# This is the fallback for actions/setup-java in CI. That action resolves every
# Temurin version through api.adoptium.net before it downloads anything, so when
# Adoptium takes that one host offline the job dies before it compiles a line:
# on 2026-12-24 the API was pulled as a precaution during a security incident,
# both setup steps in .github/workflows/ant.yml answered the outage HTML page
# instead of a version, and no artifact was built. The binaries were never the
# problem - they are release assets on github.com - so this script asks for the
# same build there and the build stops depending on api.adoptium.net at all.
#
# Usage: install-jdk.sh <major> [--pin <tag>] [--dest <dir>] [--no-default]
#   major        the JDK major version to install: 8, 11, 17, 21, 25, 27
#   --pin <tag>  that release tag, with no version lookup at all
#                (e.g. jdk8u514-b01, jdk-27.0.1.1+4)
#   --dest <dir> install there instead of ${RUNNER_TEMP}/jdk<major>
#   --no-default install without pointing JAVA_HOME or PATH at it - for a JDK
#                the build compiles against but never runs on, where exporting
#                JAVA_HOME would move the build JDK
#
# The release tag comes from four sources, in order: the --pin argument, the
# Adoptium releases API on api.github.com, the releases web page, and the tag
# pinned in temurin<major>-version.txt beside this script. The first two need
# the network and api.github.com is rate limited, so the pinned tag is what
# makes the build survive an outage of both.
#
# What is installed is checked, not assumed: the tarball's sha256 against the
# release's own checksum asset, then the installed java's own -version output
# against the major that was asked for. A JDK that reports a different major is
# an error, not a warning - the doclet fork under tools/javadoc fails with nine
# errors naming two API methods when it is compiled on anything below 27, and
# the build itself is Java 8 bytecode.
#
# Exits 0 having installed the JDK, 1 when no source named a tag or what was
# installed is not that JDK. Prints java-home=<path> on success.
#
set -u

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

usage() {
    sed -n '3,32p' "$0" | sed 's/^# \{0,1\}//'
}

MAJOR=""
PIN_TAG=""
DEST=""
SET_DEFAULT=true
REQUESTED_TAG=""

while [ $# -gt 0 ]; do
    case "$1" in
        --pin)
            [ $# -ge 2 ] || { echo "ERROR: --pin needs a tag"; exit 1; }
            REQUESTED_TAG="$2"; shift 2 ;;
        --dest)
            [ $# -ge 2 ] || { echo "ERROR: --dest needs a path"; exit 1; }
            DEST="$2"; shift 2 ;;
        --no-default) SET_DEFAULT=false; shift ;;
        -h|--help) usage; exit 0 ;;
        -*) echo "ERROR: unknown option $1"; usage; exit 1 ;;
        *) [ -z "$MAJOR" ] || { echo "ERROR: one major version at a time"; exit 1; }
           MAJOR="$1"; shift ;;
    esac
done

case "$MAJOR" in
    ''|*[!0-9]*) echo "ERROR: a JDK major version is required (8, 11, 17, 21, 27)"; exit 1 ;;
esac

# The host's architecture, in the form Adoptium names its assets by. Only the
# Linux x64 and aarch64 builds are relevant here: the CI runner is x64 and a
# local build is one of these two.
case "$(uname -m)" in
    x86_64) ARCH=x64 ;;
    aarch64|arm64) ARCH=aarch64 ;;
    *) echo "ERROR: no Temurin asset naming for $(uname -m)"; exit 1 ;;
esac

# Overridable so the check script can point all three at fixtures with no
# network at all. The download address is the releases page address plus
# /download/<tag>/<asset>, which is how GitHub resolves a release asset.
API_URL="${JDK_API_URL:-https://api.github.com/repos/adoptium/temurin${MAJOR}-\
binaries/releases?per_page=100}"
PAGE_URL="${JDK_PAGE_URL:-https://github.com/adoptium/temurin${MAJOR}-binaries/releases}"
DL_URL="${JDK_DL_URL:-https://github.com/adoptium/temurin${MAJOR}-binaries/releases/download}"
PIN_FILE="${JDK_PIN_FILE:-${SCRIPT_DIR}/temurin${MAJOR}-version.txt}"
[ -n "$DEST" ] || DEST="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/jdk${MAJOR}"

# Authenticate the release query when the environment offers a token, for the
# same reason download-appimagetool.sh does: api.github.com allows 60 anonymous
# requests an hour per IP and a runner's egress IP is shared. curl is pointed at
# api.github.com only - it drops the header on a redirect to another host.
API_AUTH=()
if [ -n "${GITHUB_TOKEN:-}" ]; then
    API_AUTH=(-H "Authorization: Bearer ${GITHUB_TOKEN}")
fi

# The tags this major publishes, as a pattern. Temurin 8 tags its updates
# jdk8u<update>-b<build>; every later line tags them jdk-<version>+<build>.
# The interim and beta tags on the same repository (jdk27u-2026-11-16-10-25-beta)
# match neither form, which is what keeps a weekly build from being installed as
# a release.
tag_pattern() {
    if [ "$MAJOR" = "8" ]; then
        printf '^jdk8u[0-9]+-b[0-9]+$'
    else
        printf '^jdk-[0-9]+(\.[0-9]+)*\+[0-9]+$'
    fi
}

# The version a tag names and its build number, as separate fields: jdk-27.0.1.1+4
# is 27.0.1.1 build 4, and jdk8u514-b01 is 8.0.514 build 1. They cannot be
# flattened into one string and compared: jdk-27+35 is 27.0.0, and its build
# number 35 would sort above the 0 of 27.0.1.1, so the oldest GA of the line
# would win as the newest release.
tag_parts() {
    local ver build
    if [ "$MAJOR" = "8" ]; then
        ver="8.0.$(printf '%s' "${1#jdk8u}" | cut -d- -f1 | sed 's/^0*//')"
        build=$(printf '%s' "${1##*-b}" | sed 's/^0*//')
    else
        ver="${1#jdk-}"
        build="${ver##*+}"
        ver="${ver%%+*}"
    fi
    printf '%s\t%s\n' "$ver" "${build:-0}"
}

# True when the tag names the major that was asked for. A pin file copied from
# another line, or an API body for the wrong repository, is caught here rather
# than installing a JDK the build cannot compile with.
tag_is_this_major() {
    local parts
    parts=$(tag_parts "$1")
    [ "${parts%%.*}" = "$MAJOR" ]
}

# The newest of a list of tags: highest version, and for one version the highest
# build. An interim or beta tag, and a tag from another line, are dropped here.
newest_tag() {
    local tag parts
    while read -r tag; do
        printf '%s\n' "$tag" | grep -qE "$(tag_pattern)" || continue
        tag_is_this_major "$tag" || continue
        parts=$(tag_parts "$tag")
        printf '%s\t%s\n' "$parts" "$tag"
    done | sort -t "$(printf '\t')" -k1,1V -k2,2n | tail -1 | cut -f3-
}

# Source 1: the Adoptium releases on api.github.com. The releases list is asked
# for rather than /releases/latest, because "latest" is whatever the repository
# last published, and on these repositories that is often an interim build.
get_tag_from_api() {
    local body status
    body=$(mktemp)
    # The status is kept because a rate-limited or rejected query answers an
    # error body that parses as "no tags" with nothing to say why. Diagnostics
    # go to stderr; stdout stays the tag. A 000 from a curl that succeeded is a
    # non-HTTP address (a file:// fixture), not an error.
    if ! status=$(curl -sL -o "$body" -w '%{http_code}' --max-time 30 \
                  "${API_AUTH[@]}" "$API_URL" 2>/dev/null); then
        echo "  Releases API failed -> no response" >&2
    elif [ "$status" != "200" ] && [ "$status" != "000" ]; then
        echo "  Releases API failed -> HTTP $status" >&2
    fi
    grep -o '"tag_name": *"[^"]*"' "$body" | sed 's/.*"\([^"]*\)"$/\1/' | newest_tag
    rm -f "$body"
}

# Source 2, when the API gives nothing: the releases web page, which GitHub does
# not rate limit the way it limits api.github.com. The tags are read out of the
# links the page renders, and those are percent-encoded - the page shows
# jdk-27.0.1.1%2B4 for the tag jdk-27.0.1.1+4 - so the encoding is undone before
# the tag is matched or used to build an asset address.
get_tag_from_page() {
    curl -sL --max-time 30 "$PAGE_URL" 2>/dev/null |
        grep -o 'releases/tag/[^"<> ]*' | sed 's|releases/tag/||; s/%2B/+/g' |
        newest_tag
}

# Source 3, when neither network source answers: the tag pinned in this
# repository. No request at all, so an API outage, a spent rate limit and an
# offline checkout all still build. Stale by design - bump the file when a newer
# build is wanted, or when upstream drops the pinned tag.
get_pinned_tag() {
    if [ -f "$PIN_FILE" ]; then
        tr -d ' \t\r\n' < "$PIN_FILE"
    fi
}

# The tag to install, from the first source that answers, and what was used when
# it was not the API. A CI log that says which source produced the tag is the
# difference between "the build works" and "the build works and we know why".
resolve_tag() {
    local tag
    if [ -n "$REQUESTED_TAG" ]; then
        printf '%s\n' "$REQUESTED_TAG"
        return
    fi
    tag=$(get_tag_from_api)
    if [ -n "$tag" ]; then
        printf '%s\n' "$tag"
        return
    fi
    # A token GitHub rejects (revoked, or a workflow whose permissions block the
    # call) answers 401 with no tags at all, which would read as "this
    # repository has no releases". Retry anonymously before falling back.
    if [ ${#API_AUTH[@]} -gt 0 ]; then
        API_AUTH=()
        tag=$(get_tag_from_api)
        if [ -n "$tag" ]; then
            printf '%s\n' "$tag"
            return
        fi
    fi
    tag=$(get_tag_from_page)
    if [ -n "$tag" ]; then
        echo "  Newest Temurin $MAJOR release read from the releases web page: $tag" >&2
        printf '%s\n' "$tag"
        return
    fi
    tag=$(get_pinned_tag)
    if [ -n "$tag" ]; then
        echo "  Newest Temurin $MAJOR release read from the tag pinned in" \
             "$(basename "$PIN_FILE"): $tag" >&2
        printf '%s\n' "$tag"
    fi
}

# Why the chain came back empty, said once, for the caller that has to fail.
no_tag_reason() {
    echo "  Every source of the newest Temurin $MAJOR release failed: the releases"
    echo "  API, the releases web page, and the tag pinned in"
    echo "  tools/jdk/temurin${MAJOR}-version.txt."
    echo "  An anonymous api.github.com request is limited to 60 an hour per IP:"
    echo "  set GITHUB_TOKEN, or pass a tag as --pin."
}

# The asset name for a tag: jdk8u514-b01 ships
# OpenJDK8U-jdk_x64_linux_hotspot_8u514b01.tar.gz and jdk-27.0.1.1+4 ships
# OpenJDK27U-jdk_x64_linux_hotspot_27.0.1.1_4.tar.gz - the tag with its jdk
# prefix dropped, its + turned into _ and its - dropped.
asset_name() {
    local ver
    if [ "$MAJOR" = "8" ]; then
        ver="${1#jdk}"; ver="${ver//-/}"
    else
        ver="${1#jdk-}"; ver="${ver//+/_}"
    fi
    printf 'OpenJDK%sU-jdk_%s_linux_hotspot_%s.tar.gz' "$MAJOR" "$ARCH" "$ver"
}

# The version string that java -version prints for this major. Java 8 still
# prints "1.8.0_514"; every later line prints its own major.
version_pattern() {
    if [ "$MAJOR" = "8" ]; then
        printf '"1\.8\.'
    else
        printf '"%s\.' "$MAJOR"
    fi
}

# The JDK root inside an unpacked tree. A Temurin tarball unpacks to one
# directory named after the tag, but the fixture trees do not have to, so the
# bin/java is looked for rather than assumed.
find_java_home() {
    local java
    java=$(find "$1" -maxdepth 3 -type f -path '*/bin/java' 2>/dev/null | head -1)
    [ -n "$java" ] || return 1
    dirname "$(dirname "$java")"
}

install_tag() {
    local tag="$1" asset url url_tag tmp want got java_home
    asset=$(asset_name "$tag")
    url_tag=${tag//+/%2B}
    url="${DL_URL}/${url_tag}/${asset}"
    tmp=$(mktemp "${TMPDIR:-/tmp}/jdk${MAJOR}.tar.gz.XXXXXX")

    echo "Installing Temurin $MAJOR $tag ($ARCH)..."
    # -f: a tag or asset that does not exist answers 404 with an HTML page, and
    # without it curl reports success and that page is what gets unpacked.
    if ! curl -fsSL --max-time 600 -o "$tmp" "$url"; then
        echo "ERROR: could not download $url"
        rm -f "$tmp"
        return 1
    fi

    # The release's own checksum asset, when it is published: every Temurin
    # release carries <asset>.sha256.txt. A mismatch is fatal - the tarball is
    # not what the release says it is. A missing checksum is not: an outage that
    # takes the API down can take a companion asset with it, and a JDK that
    # reports the right major is still usable, so the install continues and says
    # it was not verified.
    want=$(curl -fsSL --max-time 60 "${DL_URL}/${url_tag}/${asset}.sha256.txt" 2>/dev/null |
           awk 'NR==1 {print $1}')
    if [ -n "$want" ]; then
        got=$(sha256sum "$tmp" | awk '{print $1}')
        if [ "$want" != "$got" ]; then
            echo "ERROR: checksum mismatch for $asset"
            echo "  expected: $want"
            echo "  got:      $got"
            rm -f "$tmp"
            return 1
        fi
        echo "  Checksum verified against the release's ${asset}.sha256.txt"
    else
        echo "  WARNING: no ${asset}.sha256.txt from the release -> not verified"
    fi

    rm -rf "$DEST"
    mkdir -p "$DEST"
    if ! tar -xzf "$tmp" -C "$DEST"; then
        echo "ERROR: could not unpack $asset"
        rm -f "$tmp"
        return 1
    fi
    rm -f "$tmp"

    java_home=$(find_java_home "$DEST") || {
        echo "ERROR: no bin/java under $DEST after unpacking $asset"
        return 1
    }

    # The installed JVM is asked what it is. This is the check that matters: the
    # download, the checksum and the unpack can all pass on a build that is not
    # the one the build needs.
    if ! "$java_home/bin/java" -version 2>&1 | grep -qE "$(version_pattern)"; then
        echo "ERROR: $tag installed a JDK that is not Temurin $MAJOR"
        "$java_home/bin/java" -version 2>&1 | sed 's/^/  /'
        return 1
    fi

    printf '%s\n' "$tag" > "$DEST/.jdk-tag"
    echo "Temurin $MAJOR $tag installed to $java_home"
    printf 'java-home=%s\n' "$java_home"

    # Hand the path to the workflow the way Actions reads it: as a step output,
    # and, unless this JDK must not become the default, as JAVA_HOME and PATH for
    # the steps that follow. The tool cache is not one of the directories
    # javadoc-fork.py scans and the driver never reads JAVA_HOME, so the doclet
    # fork's step takes the output instead and exports nothing.
    if [ -n "${GITHUB_OUTPUT:-}" ]; then
        printf 'java-home=%s\njdk-tag=%s\n' "$java_home" "$tag" >> "$GITHUB_OUTPUT"
    fi
    if $SET_DEFAULT; then
        if [ -n "${GITHUB_ENV:-}" ]; then
            printf 'JAVA_HOME=%s\n' "$java_home" >> "$GITHUB_ENV"
        fi
        if [ -n "${GITHUB_PATH:-}" ]; then
            printf '%s/bin\n' "$java_home" >> "$GITHUB_PATH"
        fi
    fi
    return 0
}

TAG=$(resolve_tag)
if [ -z "$TAG" ]; then
    echo "ERROR: could not determine a Temurin $MAJOR release to install."
    no_tag_reason
    exit 1
fi
if ! grep -qE "$(tag_pattern)" <<< "$TAG" || ! tag_is_this_major "$TAG"; then
    echo "ERROR: $TAG is not a Temurin $MAJOR release tag."
    echo "  Expected the form $(tag_pattern)."
    exit 1
fi

# Already installed at this tag: nothing to fetch. A rerun of the same job step,
# or a local build that ran this once, costs no download.
if [ -f "$DEST/.jdk-tag" ] && [ "$(cat "$DEST/.jdk-tag")" = "$TAG" ]; then
    if java_home=$(find_java_home "$DEST") &&
       "$java_home/bin/java" -version 2>&1 | grep -qE "$(version_pattern)"; then
        echo "Temurin $MAJOR $TAG already installed at $java_home"
        printf 'java-home=%s\n' "$java_home"
        if [ -n "${GITHUB_OUTPUT:-}" ]; then
            printf 'java-home=%s\njdk-tag=%s\n' "$java_home" "$TAG" >> "$GITHUB_OUTPUT"
        fi
        if $SET_DEFAULT; then
            [ -n "${GITHUB_ENV:-}" ] && printf 'JAVA_HOME=%s\n' "$java_home" >> "$GITHUB_ENV"
            [ -n "${GITHUB_PATH:-}" ] && printf '%s/bin\n' "$java_home" >> "$GITHUB_PATH"
        fi
        exit 0
    fi
fi

install_tag "$TAG"
