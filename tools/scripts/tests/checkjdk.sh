#!/bin/bash
#
# Check that tools/jdk/install-jdk.sh still finds and installs a Temurin JDK
# when api.adoptium.net will not answer.
#
# The CI build failed on exactly that. actions/setup-java resolves every Temurin
# version through api.adoptium.net before it downloads anything, so when
# Adoptium pulled that API offline as a precaution during a security incident,
# both setup steps in .github/workflows/ant.yml answered the outage HTML page
# where a version was expected, and the job died before compiling a line - while
# the binaries, release assets on github.com, were reachable the whole time. The
# workflow now falls back to install-jdk.sh, which reads the same release from
# api.github.com, then the releases web page, then the tag pinned in
# tools/jdk/temurin<major>-version.txt.
#
# Each way that chain goes is pinned here against fixtures, with no network:
#
#   api      the API body answers -> its newest release tag is used, and an
#            interim build or another major's tag is never chosen
#   status   the API answers an error -> the failure is named, then the page is
#            used
#   page     the API is dead -> the tag is read off the releases web page and
#            the fallback is named
#   pin      both network sources are dead -> the pinned tag is used and named
#   none     no source answers and nothing is pinned -> exit 1, and the message
#            names all three sources
#   install  nothing is installed -> the pinned tag is fetched from the release
#            assets and installed, so an API outage still gets a JDK
#   sum      the release's checksum asset is checked -> a mismatch stops the
#            install, and a missing checksum is said, not assumed
#   major    the installed java reports another major -> the install fails,
#            because the build is Java 8 bytecode and the doclet fork needs 27
#   tag      a tag that is not a release of this major -> refused before any
#            download
#   pinarg   --pin needs no version lookup at all
#   rerun    the same tag is asked for twice -> the second run downloads nothing
#   env      JAVA_HOME, PATH and the step output are written, and --no-default
#            writes the output without moving the build JDK
#   8        the Java 8 line: its tag and asset names are not the modern form
#   pins     the tags pinned in this repository are release tags of the major
#            each file names, so the offline path can be the one that answers
#
# With --online, the assets for both pinned tags are also HEADed on GitHub,
# which is what pins the asset naming and the %2B encoding of a + in a tag.
#
# Exits 0 with no findings, 1 otherwise.
#
set -u

REPO="$(cd "$(dirname "$0")/../../.." && pwd)"
TOOL="$REPO/tools/jdk/install-jdk.sh"
DEAD="http://127.0.0.1:1/releases"

if [ ! -f "$TOOL" ]; then
    echo "FAIL: $TOOL not found"
    exit 1
fi

SCRATCH="$(mktemp -d "${TMPDIR:-/tmp}/jdk-install-check.XXXXXX")" || exit 1
trap 'rm -rf "$SCRATCH"' EXIT

PASS=0
FAIL=0

# A scenario is a scratch directory holding its own pin file and its own install
# root, so every path the script resolves lands inside it and the repository is
# never written to.
sandbox() {
    SB="$SCRATCH/$1"
    rm -rf "$SB"
    mkdir -p "$SB/tmp"
}

pin_at() {
    printf '%s\n' "$1" > "$SB/pin.txt"
}

# A release asset tree for one tag: the tarball, unpacked from a fake JDK whose
# bin/java prints the version given, plus the release's checksum asset unless
# -nosum is asked for. -badsum writes a checksum that does not match, -java the
# version string a wrong-major build prints.
#
# The tag goes in the directory name exactly as the release tags it, and the
# script asks for it percent-encoded, which is how GitHub resolves an asset in a
# tag carrying a +.
# The asset a release ships for this host, named the way the release names it:
# jdk8u514-b01 ships OpenJDK8U-jdk_x64_linux_hotspot_8u514b01.tar.gz, and
# jdk-27.0.1.1+4 ships OpenJDK27U-jdk_x64_linux_hotspot_27.0.1.1_4.tar.gz. The
# script under test builds that name itself, so a fixture that does not use it is
# a fixture that tests nothing.
asset_for() {
    local major="$1" tag="$2" ver
    if [ "$major" = "8" ]; then
        ver="${tag#jdk}"; ver="${ver//-/}"
        printf 'OpenJDK8U-jdk_x64_linux_hotspot_%s.tar.gz' "$ver"
    else
        ver="${tag#jdk-}"; ver="${ver//+/_}"
        printf 'OpenJDK27U-jdk_x64_linux_hotspot_%s.tar.gz' "$ver"
    fi
}

# A checksum that matches nothing, for the scenario that checks the check.
ZERO_SHA=$(printf '0%.0s' $(seq 1 64))

release_tree() {
    local base="$1" major="$2" tag="$3" sum="$4" prints="$5"
    local asset stage tgz want
    asset=$(asset_for "$major" "$tag")
    stage="$SCRATCH/stage/$tag"
    rm -rf "$stage"
    mkdir -p "$stage/bin"
    printf '#!/bin/sh\ncat >&2 <<EOF\n%s\nEOF\n' "$prints" > "$stage/bin/java"
    chmod 755 "$stage/bin/java"
    mkdir -p "$base/$tag"
    tgz="$base/$tag/$asset"
    tar -czf "$tgz" -C "$stage" bin
    case "$sum" in
        nosum) return 0 ;;
        bad) want=$ZERO_SHA ;;
        *) want=$(sha256sum "$tgz" | awk '{print $1}') ;;
    esac
    printf '%s  %s\n' "$want" "$asset" > "$tgz.sha256.txt"
    printf '%s\n' "$asset" > "$SCRATCH/asset-name"
}

# Ask the script, with the three network sources and the pin file pointed
# wherever the scenario needs them. Output and exit status are left in OUT and
# RC for check(); the Actions files are left in $SB for the file assertions.
ask() {
    local api="$DEAD" page="$DEAD" dl="$DEAD" pin="$SB/no-such-pin.txt"
    local args=() extra=()
    while [ $# -gt 0 ]; do
        case "$1" in
            -api) api="$2"; shift 2 ;;
            -page) page="$2"; shift 2 ;;
            -dl) dl="$2"; shift 2 ;;
            -pin) pin="$2"; shift 2 ;;
            -no-default) extra+=(--no-default); shift ;;
            *) args+=("$1"); shift ;;
        esac
    done
    OUT="$(JDK_API_URL="$api" JDK_PAGE_URL="$page" JDK_DL_URL="$dl" \
           JDK_PIN_FILE="$pin" RUNNER_TEMP="$SB/tmp" \
           GITHUB_OUTPUT="$SB/output" GITHUB_ENV="$SB/env" GITHUB_PATH="$SB/path" \
           bash "$TOOL" "${args[@]}" "${extra[@]}" 2>&1)"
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

file_has() {
    local name="$1" file="$2" want="$3"
    if [ -f "$file" ] && grep -qF -- "$want" "$file"; then
        PASS=$((PASS + 1)); echo "ok       $name"
    else
        FAIL=$((FAIL + 1)); echo "FAIL     $name -> $file does not hold: $want"
        [ -f "$file" ] && sed 's/^/           /' "$file"
    fi
}

file_says() {
    local name="$1" file="$2" want="$3"
    if [ -f "$file" ] && [ "$(cat "$file")" = "$want" ]; then
        PASS=$((PASS + 1)); echo "ok       $name"
    else
        FAIL=$((FAIL + 1)); echo "FAIL     $name -> $(cat "$file" 2>/dev/null) is not $want"
    fi
}

no_file() {
    local name="$1" file="$2"
    if [ ! -s "$file" ]; then
        PASS=$((PASS + 1)); echo "ok       $name"
    else
        FAIL=$((FAIL + 1)); echo "FAIL     $name -> $file is not empty"
        sed 's/^/           /' "$file"
    fi
}

# Fixtures. The API body is trimmed to the field the parser reads. The newest
# release is not the first entry, and the interim build that these repositories
# publish last is never the answer.
cat > "$SCRATCH/api27.json" << 'EOF'
[
  {"tag_name": "jdk27u-2026-11-16-10-25-beta", "name": "Weekly interim build"},
  {"tag_name": "jdk-21.0.1+2", "name": "Another line"},
  {"tag_name": "jdk-27.0.1.0.2+1", "name": "27.0.1.0.2"},
  {"tag_name": "jdk-27+35", "name": "27.0.0"},
  {"tag_name": "jdk-27.0.1.1+4", "name": "27.0.1.1"}
]
EOF
cat > "$SCRATCH/api8.json" << 'EOF'
[
  {"tag_name": "jdk8u512-b09", "name": "8u512"},
  {"tag_name": "jdk8u514-b01", "name": "8u514"},
  {"tag_name": "jdk-21.0.1+2", "name": "not this line"}
]
EOF
# The releases web page, as the link form GitHub renders it.
mkdir -p "$SCRATCH/page27" "$SCRATCH/page8"
cat > "$SCRATCH/page27/releases" << 'EOF'
<a href="/adoptium/temurin27-binaries/releases/tag/jdk27u-2026-11-16-10-25-beta">interim</a>
<a href="/adoptium/temurin27-binaries/releases/tag/jdk-27.0.1.1%2B4">27.0.1.1</a>
<a href="/adoptium/temurin27-binaries/releases/tag/jdk-27.0.1.0.2%2B1">27.0.1.0.2</a>
<a href="/adoptium/temurin27-binaries/releases/tag/jdk-27%2B35">27.0.0</a>
EOF
cat > "$SCRATCH/page8/releases" << 'EOF'
<a href="/adoptium/temurin8-binaries/releases/tag/jdk8u512-b09">8u512</a>
<a href="/adoptium/temurin8-binaries/releases/tag/jdk8u514-b01">8u514</a>
EOF

# Release asset trees. The 27 tarball's java prints 27.0.1.1; the wrong-major
# fixture prints 11.0.25 as a current build of that line does.
DL27="$SCRATCH/dl27"; DL8="$SCRATCH/dl8"
release_tree "$DL27" 27 "jdk-27.0.1.1+4" ok '"27.0.1.1" 2026-10-20'
release_tree "$DL8" 8 "jdk8u514-b01" ok '"1.8.0_514"'
release_tree "$SCRATCH/dl27-badsum" 27 "jdk-27.0.1.1+4" bad '"27.0.1.1" 2026-10-20'
release_tree "$SCRATCH/dl27-nosum" 27 "jdk-27.0.1.1+4" nosum '"27.0.1.1" 2026-10-20'
release_tree "$SCRATCH/dl27-wrong" 27 "jdk-27.0.1.1+4" ok '"11.0.25" 2026-10-21'
ASSET="$(cat "$SCRATCH/asset-name")"

echo "> Temurin release resolution"

# api: the API answers, so neither fallback is reached. The newest release is
# picked by version, not by order, and the interim build and the other line's tag
# are both refused.
sandbox api-chain
ask 27 -api "file://$SCRATCH/api27.json" -page "$DEAD" -dl "file://$DL27"
check "api answers -> newest release installed" 0 \
      "Temurin 27 jdk-27.0.1.1+4 installed to"
not_said "api answers -> page not consulted" "releases web page"
not_said "api answers -> interim build never used" "jdk27u-2026-11-16"
not_said "api answers -> another line never used" "jdk-21.0.1+2"

# status: an API that will not answer is reported, not swallowed as "no tags".
sandbox api-status
ask 27 -api "file://$SCRATCH/no-such-body.json" -page "file://$SCRATCH/page27/releases" \
    -dl "file://$DL27"
check "api error -> the failure is named" 0 "Releases API failed"
check "api error -> the page still answers" 0 "Temurin 27 jdk-27.0.1.1+4 installed to"

# page: the API is unreachable, so the tag comes off the releases web page - and
# the log says which source produced it.
sandbox page-chain
ask 27 -api "$DEAD" -page "file://$SCRATCH/page27/releases" -dl "file://$DL27"
check "api dead -> newest tag off the web page" 0 "Temurin 27 jdk-27.0.1.1+4 installed to"
check "api dead -> the fallback is named" 0 \
      "Newest Temurin 27 release read from the releases web page: jdk-27.0.1.1+4"

# pin: both network sources are dead, the repository's own tag answers. This is
# the case the Adoptium outage is the case for.
sandbox pin-chain
pin_at "jdk-27.0.1.1+4"
ask 27 -api "$DEAD" -page "$DEAD" -dl "file://$DL27" -pin "$SB/pin.txt"
check "both sources dead -> pinned tag installed" 0 \
      "Temurin 27 jdk-27.0.1.1+4 installed to"
check "both sources dead -> the pin is named" 0 \
      "Newest Temurin 27 release read from the tag pinned in pin.txt: jdk-27.0.1.1+4"

# none: nothing answers and nothing is pinned, so the build is told why in one
# message that names all three sources.
sandbox no-chain
ask 27 -api "$DEAD" -page "$DEAD" -dl "$DEAD"
check "nothing answers -> exit 1" 1 "could not determine a Temurin 27 release"
check "nothing answers -> all three sources named" 1 "the tag pinned in"

echo "> installing from the release assets"

# The installed JDK is the one the build asked for, and the Actions files carry
# the path for the steps that follow.
sandbox install-checks
pin_at "jdk-27.0.1.1+4"
ask 27 -api "$DEAD" -page "$DEAD" -dl "file://$DL27" -pin "$SB/pin.txt"
check "install -> the checksum is verified" 0 "Checksum verified against the release's"
check "install -> the asset name is the release's own" 0 "$ASSET"
check "install -> java-home is printed" 0 "java-home=$SB/tmp/jdk27"
file_says "install -> the tag is recorded beside the JDK" \
          "$SB/tmp/jdk27/.jdk-tag" "jdk-27.0.1.1+4"
file_has "install -> JAVA_HOME is exported for later steps" "$SB/env" "JAVA_HOME=$SB/tmp/jdk27"
file_has "install -> the JDK's bin is on PATH" "$SB/path" "$SB/tmp/jdk27/bin"
file_has "install -> the step output carries the path" "$SB/output" "java-home=$SB/tmp/jdk27"
if [ -x "$SB/tmp/jdk27/bin/java" ]; then
    PASS=$((PASS + 1)); echo "ok       the installed java is executable"
else
    FAIL=$((FAIL + 1)); echo "FAIL     the installed java is not executable"
fi

# A JDK that reports a different major is refused: the build is Java 8 bytecode
# and the doclet fork needs 27, so a wrong major is a broken build several steps
# later, not a warning here.
sandbox wrong-major
pin_at "jdk-27.0.1.1+4"
ask 27 -api "$DEAD" -page "$DEAD" -dl "file://$SCRATCH/dl27-wrong" -pin "$SB/pin.txt"
check "installed java is another major -> the install fails" 1 \
      "installed a JDK that is not Temurin 27"
check "installed java is another major -> what it prints is shown" 1 '"11.0.25"'

# sum: a checksum that does not match stops the install.
sandbox bad-sum
pin_at "jdk-27.0.1.1+4"
ask 27 -api "$DEAD" -page "$DEAD" -dl "file://$SCRATCH/dl27-badsum" -pin "$SB/pin.txt"
check "checksum mismatch -> the install stops" 1 "checksum mismatch for $ASSET"

# A release with no checksum asset is installed and says so: an outage that takes
# the API down can take a companion asset with it, and a JDK that reports the
# right major is still the JDK the build needs.
sandbox no-sum
pin_at "jdk-27.0.1.1+4"
ask 27 -api "$DEAD" -page "$DEAD" -dl "file://$SCRATCH/dl27-nosum" -pin "$SB/pin.txt"
check "no checksum asset -> installed anyway" 0 "Temurin 27 jdk-27.0.1.1+4 installed to"
check "no checksum asset -> not verified is said" 0 \
      "no $ASSET.sha256.txt from the release -> not verified"

# A rerun of the same step costs no download: the tree is already there and is
# re-checked rather than refetched.
sandbox rerun
pin_at "jdk-27.0.1.1+4"
ask 27 -api "$DEAD" -page "$DEAD" -dl "file://$DL27" -pin "$SB/pin.txt"
check "first run installs" 0 "Installing Temurin 27"
ask 27 -api "$DEAD" -page "$DEAD" -dl "$DEAD" -pin "$SB/pin.txt"
check "second run downloads nothing" 0 "already installed at $SB/tmp/jdk27"
not_said "second run -> no second download" "Installing Temurin 27"

# --no-default: the doclet fork's JDK is compiled against and never run on, so
# exporting JAVA_HOME there would move the build JDK. The path still has to reach
# the step that uses it.
sandbox no-default
pin_at "jdk-27.0.1.1+4"
ask 27 -api "$DEAD" -page "$DEAD" -dl "file://$DL27" -pin "$SB/pin.txt" -no-default
check "--no-default -> still installs" 0 "Temurin 27 jdk-27.0.1.1+4 installed to"
check "--no-default -> the step output still carries the path" 0 \
      "java-home=$SB/tmp/jdk27"
no_file "--no-default -> JAVA_HOME is not moved" "$SB/env"
no_file "--no-default -> PATH is not changed" "$SB/path"

echo "> tag forms the build will not accept"

# An interim build is not a release, and a tag from another line is not this
# major: both are refused before anything is downloaded.
sandbox bad-pin-interim
pin_at "jdk27u-2026-11-16-10-25-beta"
ask 27 -api "$DEAD" -page "$DEAD" -dl "file://$DL27" -pin "$SB/pin.txt"
check "interim tag -> refused" 1 "is not a Temurin 27 release tag"

sandbox bad-pin-line
pin_at "jdk-21.0.1+2"
ask 27 -api "$DEAD" -page "$DEAD" -dl "file://$DL27" -pin "$SB/pin.txt"
check "another line's tag -> refused" 1 "is not a Temurin 27 release tag"

# --pin needs no version lookup at all, which is what a maintainer reaches for
# when every network source is down and the pin file is stale.
sandbox pin-arg
ask 27 --pin jdk-27.0.1.1+4 -api "$DEAD" -page "$DEAD" -dl "file://$DL27"
check "--pin -> no lookup, straight to the asset" 0 \
      "Temurin 27 jdk-27.0.1.1+4 installed to"
not_said "--pin -> no API query" "Releases API failed"

echo "> the Java 8 line"

# Temurin 8 tags its updates jdk8u<update>-b<build> and names its asset
# OpenJDK8U-jdk_x64_linux_hotspot_8u514b01.tar.gz - neither the modern form. The
# build JDK is 8, so this is the path a dead Adoptium API actually takes.
sandbox eight-api
ask 8 -api "file://$SCRATCH/api8.json" -page "$DEAD" -dl "file://$DL8"
check "api answers -> newest 8 update installed" 0 "Temurin 8 jdk8u514-b01 installed to"
check "api answers -> the 8 asset name form" 0 \
      "OpenJDK8U-jdk_x64_linux_hotspot_8u514b01.tar.gz"
not_said "api answers -> another line never used" "jdk-21.0.1+2"

sandbox eight-pin
pin_at "jdk8u514-b01"
ask 8 -api "$DEAD" -page "$DEAD" -dl "file://$DL8" -pin "$SB/pin.txt"
check "both sources dead -> pinned 8 tag installed" 0 "Temurin 8 jdk8u514-b01 installed to"
check "the 8 java version string is accepted" 0 "Temurin 8 jdk8u514-b01 installed to"

echo "> the tags pinned in this repository"

# The offline path only works if the pin files hold something installable: each
# tracked pin must be a release tag of the major its file names.
for m in 8 27; do
    pin="$REPO/tools/jdk/temurin${m}-version.txt"
    if [ ! -f "$pin" ]; then
        FAIL=$((FAIL + 1)); echo "FAIL     tools/jdk/temurin${m}-version.txt is missing"
        continue
    fi
    tag=$(tr -d ' \t\r\n' < "$pin")
    sandbox "repopin$m"
    pin_at "$tag"
    ask "$m" -api "$DEAD" -page "$DEAD" -dl "$DEAD" -pin "$SB/pin.txt"
    if [ "$RC" = 1 ] && printf '%s\n' "$OUT" | grep -qF "is not a Temurin $m release tag"; then
        FAIL=$((FAIL + 1))
        echo "FAIL     the tag pinned for $m is not a release tag of that line: $tag"
    else
        PASS=$((PASS + 1)); echo "ok       temurin${m}-version.txt pins a $m release tag: $tag"
    fi
done

if [ "${1:-}" = "--online" ]; then
    echo "> the pinned assets on GitHub (online)"
    for m in 8 27; do
        pin="$REPO/tools/jdk/temurin${m}-version.txt"
        [ -f "$pin" ] || continue
        tag=$(tr -d ' \t\r\n' < "$pin")
        asset=$(asset_for "$m" "$tag")
        urltag=${tag//+/%2B}
        base="https://github.com/adoptium/temurin${m}-binaries/releases/download/$urltag"
        for u in "$base/$asset" "$base/$asset.sha256.txt"; do
            code=$(curl -sIL -o /dev/null -w '%{http_code}' --max-time 30 "$u")
            if [ "$code" = "200" ]; then
                PASS=$((PASS + 1)); echo "ok       $m $(basename "$u") is published"
            else
                FAIL=$((FAIL + 1))
                echo "FAIL     $m $(basename "$u") answered $code - the pin has moved"
            fi
        done
    done
fi

echo
echo "$PASS passed, $FAIL failed"
[ "$FAIL" -eq 0 ] || exit 1
exit 0
