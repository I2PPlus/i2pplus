#!/bin/bash
#
# Check that tools/appimage/download-appimagetool.sh still finds a release tag
# when GitHub's API will not answer.
#
# The AppImage build failed in CI on exactly that. The job asked api.github.com
# for the newest appimagetool release, the runner's shared egress IP had spent its
# 60 anonymous requests for the hour, the API answered a rate-limit body with no
# tags in it, and the script had one source - so it exited 1 and no artifact was
# built. It now asks the API, then the releases web page (not rate limited the
# same way), then the tag pinned in tools/appimage/appimagetool-version.txt.
#
# Each way that chain goes is pinned here against fixtures, with no network:
#
#   api      the API body answers -> its newest numeric tag is used, and the
#            rolling continuous build is never chosen
#   page     the API is dead -> the newest numeric tag is read off the releases
#            web page and the log says so
#   status   the API answers an error -> the HTTP status is named, then the page
#            is used
#   pin      both network sources are dead -> the pinned tag is used and named
#   install  nothing is installed -> the pinned tag is fetched and installed, so
#            a rate-limited checkout still gets the packer
#   floor    the pinned tag is below the floor -> the build stops, not installs
#   none     no source answers and nothing is installed -> exit 1, and the
#            message names all three sources
#   arg      an explicit tag argument needs no network at all
#   never    update disabled with a binary present -> nothing is queried
#   token    the Actions step that runs ant maps GITHUB_TOKEN into its env, so
#            the API query is authenticated instead of one of 60 an hour
#   repo pin the tag pinned in the repository exists and is at or above the
#            script's floor, so the offline path can be the one that answers
#
# With --online, the real API and the real releases page are also asked, against
# an installed copy new enough that nothing is downloaded.
#
# Exits 0 with no findings, 1 otherwise.
#
set -u

REPO="$(cd "$(dirname "$0")/../../.." && pwd)"
TOOL="$REPO/tools/appimage/download-appimagetool.sh"
DEAD="http://127.0.0.1:1/releases"
MIN_VERSION="1.9.0"

if [ ! -f "$TOOL" ]; then
    echo "FAIL: $TOOL not found"
    exit 1
fi

SCRATCH="$(mktemp -d "${TMPDIR:-/tmp}/appimagetool-check.XXXXXX")" || exit 1
trap 'rm -rf "$SCRATCH"' EXIT

PASS=0
FAIL=0

# A sandbox is a copy of tools/appimage holding its own binary, version.txt and
# pin file, so every path the script resolves lands inside it and the repository
# is never written to.
sandbox() {
    SB="$SCRATCH/$1"
    rm -rf "$SB"
    mkdir -p "$SB"
    cp "$TOOL" "$SB/download-appimagetool.sh"
}

# Pretend a working copy is installed, at a version new enough that resolving the
# newest release needs no download.
install_at() {
    printf '#!/bin/sh\nexit 0\n' > "$SB/appimagetool"
    chmod 755 "$SB/appimagetool"
    printf '%s' "$1" > "$SB/version.txt"
}

pin_at() {
    printf '%s\n' "$1" > "$SB/appimagetool-version.txt"
}

# Ask the script, with the two network sources pointed wherever the scenario
# needs them. Output and exit status are left in OUT and RC for check().
ask() {
    local api="$DEAD" page="$DEAD"
    while [ $# -gt 1 ]; do
        case "$1" in
            -api) api="$2"; shift 2 ;;
            -page) page="$2"; shift 2 ;;
            *) break ;;
        esac
    done
    OUT="$(APPIMAGETOOL_API_URL="$api" APPIMAGETOOL_PAGE_URL="$page" \
           bash "$SB/download-appimagetool.sh" "$@" 2>&1)"
    RC=$?
}

check() {
    local name="$1" want_rc="$2" want="$3"
    if [ "$RC" = "$want_rc" ] && printf '%s\n' "$OUT" | grep -qF -- "$want"; then
        PASS=$((PASS + 1))
        echo "ok       $name"
    else
        FAIL=$((FAIL + 1))
        echo "FAIL     $name -> exit $RC (wanted $want_rc), expected: $want"
        printf '%s\n' "$OUT" | sed 's/^/           /'
    fi
}

not_said() {
    local name="$1" unwanted="$2"
    if printf '%s\n' "$OUT" | grep -qF -- "$unwanted"; then
        FAIL=$((FAIL + 1))
        echo "FAIL     $name -> said the unwanted: $unwanted"
    else
        PASS=$((PASS + 1))
        echo "ok       $name"
    fi
}

# Fixtures. The API body is trimmed to the fields the parser reads; the page is
# the link form GitHub renders, continuous first, newest numeric before older.
cat > "$SCRATCH/api.json" << 'EOF'
[
  {"tag_name": "continuous", "name": "Continuous build"},
  {"tag_name": "1.9.1", "name": "1.9.1"},
  {"tag_name": "1.9.0", "name": "1.9.0"}
]
EOF
mkdir -p "$SCRATCH/page"
cat > "$SCRATCH/page/releases" << 'EOF'
<a href="/AppImage/appimagetool/releases/tag/continuous">continuous</a>
<a href="/AppImage/appimagetool/releases/download/1.9.1/appimagetool-x86_64.AppImage">
  /AppImage/appimagetool/releases/tag/1.9.1</a>
<a href="/AppImage/appimagetool/releases/tag/1.9.0">1.9.0</a>
EOF
# A directory holding only the asset tree: the page fetch of it finds no tag, so
# the pinned tag has to carry the install.
mkdir -p "$SCRATCH/dl/releases/download/1.9.1"
printf 'ELF fixture\n' > "$SCRATCH/dl/releases/download/1.9.1/appimagetool-x86_64.AppImage"

echo "> appimagetool release resolution"

# api: the API answers, so neither fallback is reached.
sandbox api-chain
install_at 1.9.1
ask -api "file://$SCRATCH/api.json" -page "$DEAD"
check "api answers -> newest numeric tag" 0 "appimagetool 1.9.1 is up to date."
not_said "api answers -> page not consulted" "releases web page"
not_said "api answers -> pin not consulted" "pinned in"

# continuous is never the answer: it carries no version to compare against, so
# the chain moves on to the next source instead of installing it.
cat > "$SCRATCH/api-continuous.json" << 'EOF'
[{"tag_name": "continuous", "name": "Continuous build"}]
EOF
sandbox continuous
install_at 1.9.1
pin_at 1.9.1
ask -api "file://$SCRATCH/api-continuous.json" -page "$DEAD"
check "continuous only -> the next source answers" 0 "appimagetool 1.9.1 is up to date."
not_said "continuous only -> never installed as a version" "installing continuous"

# page: the API is unreachable, the web page names the tag.
sandbox page-chain
install_at 1.9.1
ask -api "$DEAD" -page "file://$SCRATCH/page/releases"
check "api dead -> newest tag off the web page" 0 "appimagetool 1.9.1 is up to date."
check "api dead -> the fallback is named" 0 \
      "Newest release read from the releases web page: 1.9.1"

# status: an API error is reported as an HTTP status, not as silence.
sandbox api-status
install_at 1.9.1
ask -api "file://$SCRATCH/no-such-file.json" -page "file://$SCRATCH/page/releases"
check "api error -> the failure is named" 0 "Releases API failed"
check "api error -> page still used" 0 "appimagetool 1.9.1 is up to date."

# pin: both network sources are down, the repository's own tag answers.
sandbox pin-chain
install_at 1.9.1
pin_at 1.9.1
ask -api "$DEAD" -page "$DEAD"
check "both sources dead -> pinned tag used" 0 "appimagetool 1.9.1 is up to date."
check "both sources dead -> the pin is named" 0 "appimagetool-version.txt: 1.9.1"

# install: nothing is installed and the network is down, so the pinned tag is
# fetched from the asset tree and installed. This is the CI case.
sandbox pin-install
pin_at 1.9.1
ask -api "$DEAD" -page "file://$SCRATCH/dl/releases"
check "nothing installed, network dead -> pinned tag installed" 0 \
      "appimagetool 1.9.1 installed to"
if [ -x "$SB/appimagetool" ]; then
    PASS=$((PASS + 1)); echo "ok       the installed packer is executable"
else
    FAIL=$((FAIL + 1)); echo "FAIL     the installed packer is not executable"
fi
if [ "$(cat "$SB/version.txt" 2>/dev/null)" = "1.9.1" ]; then
    PASS=$((PASS + 1)); echo "ok       the installed version is recorded"
else
    FAIL=$((FAIL + 1)); echo "FAIL     the installed version is not recorded"
fi

# floor: a pinned tag below the floor stops the build rather than installing a
# packer the build script cannot drive.
sandbox pin-floor
pin_at 1.8.0
ask -api "$DEAD" -page "$DEAD"
check "pinned tag below the floor -> build stops" 1 "older than the minimum $MIN_VERSION"

# none: no source answers and nothing is installed.
sandbox no-source
ask -api "$DEAD" -page "$DEAD"
check "no source and nothing installed -> exit 1" 1 "ERROR: Could not determine latest"
check "the failure names every source" 1 "Every source of the newest release failed"

# arg: an explicit tag needs no network at all.
sandbox explicit-arg
install_at 1.9.1
ask -api "$DEAD" -page "$DEAD" 1.9.1
check "explicit tag -> no network needed" 0 "appimagetool 1.9.1 is up to date."

# never: a binary is there, so nothing is queried.
sandbox keep
install_at 1.9.1
ask -api "$DEAD" -page "$DEAD" never
check "update disabled -> nothing queried" 0 "appimagetool kept (update disabled)."

# The token mapping. GITHUB_TOKEN is a secret, not one of the runner's default
# GITHUB_* variables, so the step that runs ant has to map it into the step env
# or the release query is anonymous and the runner's shared IP gets 60 an hour.
# That mapping, not the download, is what failed the CI build.
WORKFLOW="$REPO/.github/workflows/ant.yml"
if [ -f "$WORKFLOW" ]; then
    STEP="$(awk '/name: Build AppImage/{f=1} f{print}
                 /run: ant buildAppImage/{exit}' "$WORKFLOW")"
    if printf '%s\n' "$STEP" | grep -qF 'GITHUB_TOKEN: ${{ secrets.GITHUB_TOKEN }}'; then
        PASS=$((PASS + 1)); echo "ok       the AppImage step maps GITHUB_TOKEN"
    else
        FAIL=$((FAIL + 1)); echo "FAIL     the AppImage step does not map GITHUB_TOKEN"
    fi
else
    FAIL=$((FAIL + 1)); echo "FAIL     $WORKFLOW not found"
fi

# The repository's own pin has to be usable: a tag that exists upstream and is at
# or above the floor, or every offline build stops on the floor check.
PINNED="$(tr -d ' \t\r\n' < "$REPO/tools/appimage/appimagetool-version.txt")"
NEWEST="$(printf '%s\n%s\n' "$MIN_VERSION" "$PINNED" | sort -V | head -1)"
if [ "$NEWEST" = "$MIN_VERSION" ]; then
    PASS=$((PASS + 1)); echo "ok       repo pin $PINNED is at or above the floor $MIN_VERSION"
else
    FAIL=$((FAIL + 1)); echo "FAIL     repo pin $PINNED is below the floor $MIN_VERSION"
fi

if [ "${1:-}" = "--online" ]; then
    echo "> online: the real API and the real releases page"
    # Installed far newer than any real release, so resolving the newest tag
    # costs two requests and no download.
    sandbox online
    install_at 99.99.99
    ask -api 'https://api.github.com/repos/AppImage/appimagetool/releases?per_page=100' \
        -page 'https://github.com/AppImage/appimagetool/releases'
    check "the real chain resolves a release" 0 "is up to date."
    FALLBACK="$(printf '%s\n' "$OUT" | grep -E 'API failed|web page|pinned in')"
    if [ -n "$FALLBACK" ]; then
        echo "note     a fallback was used: $(printf '%s' "$FALLBACK" | tr '\n' ' ')"
    fi
fi

echo "---"
echo "checks: $((PASS + FAIL)) * passed: $PASS * failed: $FAIL"
[ "$FAIL" -eq 0 ] || exit 1
exit 0
