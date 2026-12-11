#!/bin/sh
#
# Keep the offline javadoc link inventories under
# installer/resources/package-lists/ in step with the doc URLs in
# build.properties and the <link> elements in the build files.
#
# Both ways these go stale are silent. A list that no longer matches its site
# costs nothing to keep: javadoc just emits plain text where it could have
# linked. A list that names a package the site dropped produces a link to a 404
# page, which is worse than no link. At one point four of the five lists here
# were wrong: the java list was a Java 7 list, the javaee list named twelve
# packages the site had removed, the junit list was three majors behind the jar
# in tools/test/junit, and junitdocs.url pointed at a site that had closed.
#
# What is checked:
#
#   wiring    every <link offline="true"> in the build files names a property
#             that exists and a packagelistLoc that does, and every list under
#             package-lists/ is named by some link
#   shape     no blank, duplicate, malformed or unterminated lines
#   coverage  every package our sources import from a linked doc family is in
#             some list, so javadoc can actually link it
#   pin       junitdocs.url names the same junit as tools/test/junit/junit4.jar
#   online    with --online, every entry resolves at its configured href
#
# Jetty is deliberately not covered: no host serves the Jetty 9.3.30 javadoc we
# compile against, so there is no list for it. See build.properties.
#
# Exits 0 with no findings, 1 otherwise.
#
# zzz 2026-12
# public domain
#

# this script lives in tools/scripts/tests, so the repo root is three levels up
cd "$(dirname "$0")/../../.." || exit 1

LISTDIR=installer/resources/package-lists
PROPS=build.properties
BUILDFILES="
  ./build.xml
  ./core/java/build.xml
  ./apps/jetty/build.xml
"

# Packages our sources import that no doc site documents at all. Keep the
# reason with the entry - an allow list without a reason is where a stale list
# goes to hide. junit.framework is the JUnit 3.8 API still shipped in
# tools/test/junit/junit4.jar; junit.org/junit4/javadoc/4.13.2 does not cover
# it, so those imports link nowhere.
UNDOCUMENTED="
  junit.framework
"

# Import prefixes of the doc families we link. Anything outside these prefixes
# is not this script's business - an unlinked family has no list to be missing
# from.
LINKED_PREFIXES="
  java.
  javax.
  junit.
  org.junit.
  org.hamcrest.
  org.tanukisoftware.
"

ONLINE=0
for arg in "$@"; do
  case "$arg" in
    --online) ONLINE=1 ;;
    -h|--help)
      echo "usage: $0 [--online]"
      echo "  --online  fetch every entry at its href (needs network)"
      exit 0
      ;;
    *)
      echo "! ERROR: unknown argument: $arg"
      exit 2
      ;;
  esac
done

FIND=$(mktemp) || exit 1
MAP=$(mktemp) || exit 1
USED=$(mktemp) || exit 1
ALLOW=""
COVERED=""
trap 'rm -f "$FIND" "$MAP" "$USED" "$ALLOW" "$COVERED"' EXIT

warn() {
  echo "! WARN: $*" >> "$FIND"
}

# ---------------------------------------------------------------------------
# 1. wiring: the build files and the list directories name each other
# ---------------------------------------------------------------------------

# One <link> element per line. The elements are split across lines in
# apps/jetty/build.xml, so each file is joined before the tags are matched.
LINKCOUNT=0
for file in $BUILDFILES; do
  if [ ! -e "$file" ]; then
    warn "$file is missing - update this script"
    continue
  fi
  tr '\n' ' ' < "$file" |
    grep -oE '<link[^>]*offline="true"[^>]*>' |
    while read -r tag; do
      href=$(printf '%s' "$tag" | sed -n 's/.*href="\([^"]*\)".*/\1/p')
      loc=$(printf '%s' "$tag" | sed -n 's/.*packagelistLoc="\([^"]*\)".*/\1/p')
      if [ -z "$href" ] || [ -z "$loc" ]; then
        warn "$file has an offline link with no href or packagelistLoc: $tag"
        continue
      fi
      # ${prop} has to resolve out of build.properties, or the link is built
      # from an empty string and javadoc links nothing.
      case "$href" in
        '${'*)
          prop=$(printf '%s' "$href" | sed 's/^\${\(.*\)}$/\1/')
          url=$(sed -n "s#^$prop=##p" "$PROPS" | tr -d '\r' | head -1)
          if [ -z "$url" ]; then
            warn "$file links \${$prop} but $PROPS does not define it"
            continue
          fi
          ;;
        *)
          url=$href
          ;;
      esac
      # packagelistLoc is relative to the build file that carries it.
      dir=$(dirname "$file")/$loc
      if [ ! -f "$dir/package-list" ] && [ ! -f "$dir/element-list" ]; then
        warn "$file names packagelistLoc $loc - no list under $dir"
        continue
      fi
      name=$(basename "$loc")
      printf '%s\t%s\n' "$name" "$url" >> "$MAP"
      printf '%s\n' "$name" >> "$USED"
    done
done

# Every list on disk has to be named by a link, or it is a copy nothing reads -
# the failure mode that let the jetty list outlive its URL.
LISTS=0
ENTRIES=0
for d in $LISTDIR/*/; do
  name=$(basename "$d")
  LISTS=$((LISTS + 1))
  if ! grep -qxF "$name" "$USED"; then
    warn "$LISTDIR/$name is not named by any offline link in the build files"
  fi
done

# ---------------------------------------------------------------------------
# 2. shape of each list
# ---------------------------------------------------------------------------

for f in $LISTDIR/*/package-list $LISTDIR/*/element-list; do
  [ -f "$f" ] || continue
  ENTRIES=$((ENTRIES + $(grep -c . "$f")))
  if [ "$(tail -c1 "$f" | wc -l)" -eq 0 ]; then
    warn "$f has no final newline"
  fi
  if grep -q "$(printf '\r')" "$f"; then
    warn "$f has CR line endings"
  fi
  blanks=$(grep -c '^$' "$f")
  [ "$blanks" -eq 0 ] || warn "$f has $blanks blank line(s)"
  dups=$(sort "$f" | uniq -d | grep -c .)
  if [ "$dups" -ne 0 ]; then
    warn "$f has $dups duplicate entries"
  fi
  bad=$(grep -cvE '^[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)*$' "$f")
  [ "$bad" -eq 0 ] || warn "$f has $bad line(s) that are not package names"
done

# ---------------------------------------------------------------------------
# 3. coverage: an import javadoc cannot link is a silent loss
# ---------------------------------------------------------------------------

# The package of an import is everything before the trailing capitalized
# segments; a static import also drops its last segment, which is the member.
COVERED=$(mktemp)
ALLOW=$(mktemp)
cat $LISTDIR/*/package-list $LISTDIR/*/element-list 2>/dev/null |
  sed '/^$/d' | sort -u > "$COVERED"
# shellcheck disable=SC2086
printf '%s\n' $UNDOCUMENTED | sed '/^$/d' > "$ALLOW"

IMPORTFINDINGS=$(
  git grep -h -E '^import (static )?[a-z]' -- '*.java' 2>/dev/null |
    awk '{
      line = $0
      isstatic = (line ~ /^import static /)
      if (isstatic) sub(/^import static /, "", line)
      else sub(/^import /, "", line)
      sub(/;.*$/, "", line)
      sub(/\.\*$/, "", line)
      n = split(line, p, "\\.")
      if (isstatic) n--
      while (n > 1 && p[n] ~ /^[A-Z]/) n--
      out = p[1]
      for (j = 2; j <= n; j++) out = out "." p[j]
      print out
    }' |
    sort -u |
    while read -r pkg; do
      [ -n "$pkg" ] || continue
      hit=0
      for p in $LINKED_PREFIXES; do
        case "$pkg" in
          "$p"*) hit=1 ;;
        esac
      done
      [ "$hit" -eq 1 ] || continue
      grep -qxF "$pkg" "$ALLOW" && continue
      grep -qxF "$pkg" "$COVERED" || echo "$pkg"
    done
)
if [ -n "$IMPORTFINDINGS" ]; then
  while read -r pkg; do
    [ -n "$pkg" ] || continue
    warn "no package-list covers $pkg, imported by our sources"
  done <<EOF
$IMPORTFINDINGS
EOF
fi
rm -f "$COVERED"

# ---------------------------------------------------------------------------
# 4. the junit pin has to track the jar we test against
# ---------------------------------------------------------------------------

JUNITURL=$(sed -n 's#^junitdocs\.url=##p' "$PROPS" | tr -d '\r' | head -1)
JUNITJAR=tools/test/junit/junit4.jar
if [ -n "$JUNITURL" ] && [ -f "$JUNITJAR" ]; then
  jarver=$(unzip -p "$JUNITJAR" META-INF/MANIFEST.MF 2>/dev/null |
    tr -d '\r' | sed -n 's/^Implementation-Version: //p' | head -1)
  if [ -n "$jarver" ] && ! printf '%s' "$JUNITURL" | grep -q "$jarver"; then
    warn "junitdocs.url does not name $jarver, the version in $JUNITJAR"
  fi
fi

# ---------------------------------------------------------------------------
# 5. --online: every entry resolves at its href
# ---------------------------------------------------------------------------

if [ "$ONLINE" -eq 1 ]; then
  if ! command -v curl >/dev/null 2>&1; then
    warn "--online needs curl"
  else
    urls=$(mktemp)
    for f in $LISTDIR/*/package-list; do
      name=$(basename "$(dirname "$f")")
      # The href this list belongs to, from the build files' own link elements.
      url=$(sed -n "s#^$name	##p" "$MAP" | head -1)
      [ -n "$url" ] || continue
      sed 's#\.#/#g' "$f" | while read -r path; do
        printf '%s%s/package-summary.html\n' "$url" "$path"
      done
    done > "$urls"
    total=$(grep -c . "$urls")
    echo "> Fetching $total package pages ..."
    bad=$(mktemp)
    # Four at a time: quick enough to finish in a couple of minutes, few enough
    # that no site starts refusing us.
    n=0
    while read -r u; do
      (
        code=$(curl -s -o /dev/null -w '%{http_code}' -L --max-time 30 "$u")
        [ "$code" = "200" ] || printf '%s %s\n' "$code" "$u" >> "$bad"
      ) &
      n=$((n + 1))
      [ $((n % 4)) -eq 0 ] && wait
    done < "$urls"
    wait
    badcount=$(grep -c . "$bad")
    if [ "$badcount" -gt 0 ]; then
      head -20 "$bad"
      warn "$badcount of $total package pages did not return 200"
    fi
    rm -f "$urls" "$bad"
  fi
fi

LINKCOUNT=$(grep -c . "$MAP")
if [ -s "$FIND" ]; then
  sort -u "$FIND"
  findings=$(sort -u "$FIND" | grep -c .)
  echo "! ${findings} finding(s) in ${LISTS} lists, ${ENTRIES} entries"
  exit 1
fi
echo "> ${LISTS} lists, ${ENTRIES} entries, ${LINKCOUNT} links, no findings"
exit 0
