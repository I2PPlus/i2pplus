#!/bin/bash
#
# Download or update appimagetool for the I2P+ AppImage build.
# Checks the installed version against the latest release and downloads if the
# installed copy is older. The tool is not in the repository (tools/ is
# gitignored), so a fresh checkout has nothing to run until this has run.
#
# Usage: download-appimagetool.sh [version|never]
#   version  pin that release tag (e.g. 1.9.1)
#   never    keep what is installed; fetch only when nothing is there
#   (empty)  use the latest release, updating an older installed copy
#
# The newest release is read from three sources, in order: the GitHub releases
# API, the releases web page, and the tag pinned in appimagetool-version.txt
# beside this script. The first two need the network and the API is rate limited,
# so the pinned tag is what makes the AppImage build survive both.
#
set -e

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
VERSION_FILE="${SCRIPT_DIR}/version.txt"
PIN_FILE="${SCRIPT_DIR}/appimagetool-version.txt"
BINARY="${SCRIPT_DIR}/appimagetool"
# Overridable so the check script can point them at fixtures. The download
# address is the page address plus /download/<tag>/<asset>, which is how GitHub
# resolves a release asset.
DOWNLOAD_URL="${APPIMAGETOOL_PAGE_URL:-https://github.com/AppImage/appimagetool/releases}"
API_URL="${APPIMAGETOOL_API_URL:-\
https://api.github.com/repos/AppImage/appimagetool/releases?per_page=100}"
REQUEST="${1:-}"

# The floor. 1.9.0 is the first release of the rewritten appimagetool: the oldest
# tag this script can fetch from this repository (the v13-era builds live in
# AppImageKit and are not tagged here), the first that ships a static binary and
# fetches the type 2 runtime itself, and the line where the
# "SOURCE [DESTINATION]" form build-appimage.sh calls it with settled. Anything
# older is not a tool we know how to drive.
MIN_VERSION="1.9.0"

# Authenticate the release query when the environment offers a token. GitHub
# Actions creates a per-job GITHUB_TOKEN for every workflow run - scoped to this
# repository, gone when the job ends - but it is a secret, not one of the runner's
# default GITHUB_* variables, so it reaches this script only because the workflow
# maps secrets.GITHUB_TOKEN into the step's env. Without it the query is
# anonymous, and api.github.com allows 60 anonymous requests an hour per IP -
# one runner's egress IP serves many concurrent jobs, so a 403 that leaves this
# script with no tags is a real way for a fresh checkout to fail. With the token
# the limit is 5000 an hour.
# Read from the environment rather than taken as an argument, so the value never
# reaches the process command line (visible in ps) or ant's exec output, and curl
# is pointed at api.github.com only: it drops the Authorization header on a
# redirect to a different host. With the variable unset nothing is sent, so a
# local build behaves exactly as it did before.
API_AUTH=()
if [ -n "${GITHUB_TOKEN:-}" ]; then
    API_AUTH=(-H "Authorization: Bearer ${GITHUB_TOKEN}")
fi

# The newest release, as its tag. The rolling "continuous" build is skipped: it
# is not marked as a pre-release, so the API's own "latest" resolves to it, and
# it carries no version number to compare against. Only numeric tags are
# releases, and the highest of those is the newest.
fetch_tags() {
    local body status
    body=$(mktemp)
    # The status is kept because a rate-limited or rejected query answers an
    # error body that parses as "no tags" with nothing to show why, so the caller
    # could not tell a spent token from a repository with no releases. Diagnostics
    # go to stderr; stdout stays the tag. A 000 from a curl that succeeded is a
    # non-HTTP address (a file:// fixture), not an error.
    if ! status=$(curl -sL -o "$body" -w '%{http_code}' --max-time 30 \
                  "$@" "$API_URL" 2>/dev/null); then
        echo "  Releases API failed -> no response" >&2
    elif [ "$status" != "200" ] && [ "$status" != "000" ]; then
        echo "  Releases API failed -> HTTP $status" >&2
    fi
    grep -o '"tag_name": *"[^"]*"' "$body" | sed 's/.*"\([^"]*\)"$/\1/' |
        grep -E '^[0-9]+(\.[0-9]+)*$' | sort -V | tail -1
    rm -f "$body"
}

get_latest_version() {
    local tags
    tags=$(fetch_tags "${API_AUTH[@]}")
    # A token GitHub rejects (revoked, or from a workflow whose permissions
    # block the call) answers 401 with no tags at all, which would read as
    # "this repository has no releases". Fall back to the anonymous query: a
    # token problem should not cost the build a tool it could still fetch.
    if [ -z "$tags" ] && [ ${#API_AUTH[@]} -gt 0 ]; then
        tags=$(fetch_tags)
    fi
    echo "$tags"
}

# Source 2, when the API gives nothing: the releases web page. GitHub does not
# rate limit it the way it rate limits api.github.com, so a runner that has spent
# its 60 anonymous API calls can still read the newest tag off the page. The page
# is HTML, so the tags are pulled out of the asset links rather than a JSON field.
get_latest_from_page() {
    curl -sL --max-time 30 "$DOWNLOAD_URL" 2>/dev/null |
        grep -o 'releases/tag/[0-9][0-9A-Za-z.+-]*' | sed 's|releases/tag/||' |
        grep -E '^[0-9]+(\.[0-9]+)*$' | sort -V | tail -1
}

# Source 3, when neither network source answers: the tag pinned in this
# repository. No request at all, so a rate limit, an API outage or an offline
# checkout still builds. Stale by design - bump the file when a newer packer is
# wanted, or when upstream drops the pinned tag.
get_pinned_version() {
    if [ -f "$PIN_FILE" ]; then
        tr -d ' \t\r\n' < "$PIN_FILE"
    fi
}

# The newest release, from the first source that answers, and what was used if it
# was not the API. A CI log that says which of the three produced the tag is the
# difference between "the build works" and "the build works and we know why".
latest_release() {
    local v
    v=$(get_latest_version)
    if [ -n "$v" ]; then
        echo "$v"
        return
    fi
    v=$(get_latest_from_page)
    if [ -n "$v" ]; then
        echo "  Newest release read from the releases web page: $v" >&2
        echo "$v"
        return
    fi
    v=$(get_pinned_version)
    if [ -n "$v" ]; then
        echo "  Newest release read from the tag pinned in $(basename "$PIN_FILE"): $v" >&2
        echo "$v"
    fi
}

# Why the chain came back empty, said once, for the caller that has to fail.
no_tags_reason() {
    echo "  Every source of the newest release failed: the releases API, the"
    echo "  releases web page, and the tag pinned in"
    echo "  tools/appimage/appimagetool-version.txt."
    echo "  An anonymous api.github.com request is limited to 60 an hour per IP:"
    echo "  set GITHUB_TOKEN, or pin a tag as an argument."
}

# The version we installed, as recorded in version.txt at install time. The
# tool's own --version output cannot be used for this: every appimagetool
# release asset is built by the rolling continuous pipeline and prints
# "continuous build (git version ...)", with no release number in it.
get_installed_version() {
    if [ -f "$VERSION_FILE" ]; then
        cat "$VERSION_FILE"
    else
        echo "none"
    fi
}

# True when $1 is at least $2, compared as version numbers rather than strings.
at_least() {
    [ "$(printf '%s\n%s\n' "$2" "$1" | sort -V | head -1)" = "$2" ]
}

install_version() {
    local version="$1"
    local tmp
    tmp=$(mktemp)
    local url="${DOWNLOAD_URL}/download/${version}/appimagetool-x86_64.AppImage"

    echo "Downloading appimagetool ${version} (~15MB)..."
    # -f: a tag that does not exist answers 404 with an HTML body, and without it
    # curl reports success and we would install that page as the binary.
    if ! curl -fsSL --max-time 300 -o "$tmp" "$url"; then
        echo "ERROR: Could not download appimagetool ${version}."
        rm -f "$tmp"
        exit 1
    fi
    chmod 755 "$tmp"
    mv "$tmp" "$BINARY"
    echo -n "$version" > "$VERSION_FILE"
    echo "appimagetool ${version} installed to ${SCRIPT_DIR}"
    echo "Binary: ${BINARY}"
}

echo "Checking appimagetool version..."

INSTALLED=$(get_installed_version)

if [ "$REQUEST" = "never" ]; then
    if [ -x "$BINARY" ]; then
        echo "appimagetool kept (update disabled)."
        exit 0
    fi
    LATEST=$(latest_release)
    if [ -z "$LATEST" ]; then
        echo "ERROR: Could not determine latest appimagetool version and nothing is installed."
        no_tags_reason
        exit 1
    fi
    install_version "$LATEST"
    exit 0
fi

if [ -n "$REQUEST" ]; then
    LATEST="$REQUEST"
else
    LATEST=$(latest_release)
fi

if [ -z "$LATEST" ]; then
    if [ -x "$BINARY" ]; then
        echo "WARNING: Could not determine latest version. Using installed: $INSTALLED"
        exit 0
    fi
    echo "ERROR: Could not determine latest appimagetool version."
    no_tags_reason
    exit 1
fi

if ! at_least "$LATEST" "$MIN_VERSION"; then
    echo "ERROR: appimagetool $LATEST is older than the minimum $MIN_VERSION."
    exit 1
fi

# Up to date means exactly the pinned tag when one is asked for, and the newest
# release or newer for the default.
up_to_date=false
if [ -x "$BINARY" ] && [ "$INSTALLED" != "none" ]; then
    if [ -n "$REQUEST" ]; then
        if [ "$INSTALLED" = "$LATEST" ]; then
            up_to_date=true
        fi
    elif at_least "$INSTALLED" "$LATEST"; then
        up_to_date=true
    fi
fi

if $up_to_date; then
    echo "appimagetool $INSTALLED is up to date."
    exit 0
fi

if [ ! -x "$BINARY" ]; then
    echo "appimagetool not found -> installing $LATEST"
elif [ "$INSTALLED" = "none" ]; then
    # The binary is there but nothing recorded what it is, so it cannot be
    # vouched for; the newest release replaces it.
    echo "Installed copy has no recorded version -> replacing with $LATEST"
elif [ -n "$REQUEST" ]; then
    echo "Pinned version requested: $INSTALLED -> $LATEST"
else
    echo "Update available: $INSTALLED -> $LATEST"
fi

install_version "$LATEST"
