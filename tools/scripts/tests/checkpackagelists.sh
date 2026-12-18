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
#   online    with --online, every entry resolves at its configured href;
#             --skip-online <list> leaves one list's entries unfetched, for a
#             site that refuses the CI runner outright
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
SKIP=""
while [ $# -gt 0 ]; do
  case "$1" in
    --online) ONLINE=1 ;;
    --skip-online)
      shift
      if [ $# -eq 0 ]; then
        echo "! ERROR: --skip-online needs a list name"
        exit 2
      fi
      SKIP="$SKIP
$1"
      ;;
    -h|--help)
      echo "usage: $0 [--online] [--skip-online <list>]..."
      echo "  --online             fetch every entry at its href (needs network)"
      echo "  --skip-online <list> leave that list's entries unfetched (repeatable)"
      exit 0
      ;;
    *)
      echo "! ERROR: unknown argument: $1"
      exit 2
      ;;
  esac
  shift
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

# A skip that names no list silences the fetch of nothing, which is a typo in the
# command line - caught whether or not --online was asked for too.
for s in $SKIP; do
  [ -d "$LISTDIR/$s" ] || warn "--skip-online $s names no list under $LISTDIR"
done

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
    # A WAF in front of a doc site refuses a bare curl, or answers part of a
    # burst with 403, and on a shared CI runner it can refuse every request it
    # gets. That is the site declining to talk to us, not a list that names
    # packages the site dropped, so it must not read as one. Ask the way a
    # browser asks, and ask three times before believing the answer.
    UA='Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36'
    fetch_page() {
      for try in 1 2 3; do
        code=$(curl -s -o /dev/null -w '%{http_code}' -L --max-time 30 \
          -A "$UA" -H 'Accept: text/html,*/*' "$1")
        [ "$code" = "200" ] && break
        [ "$try" -lt 3 ] && sleep $((try * 3))
      done
      printf '%s' "$code"
    }
    TAB=$(printf '\t')
    urls=$(mktemp) # list name, then the page's url
    # A site that refuses every request from the CI runner is not a stale list,
    # and only the caller knows that is what it is doing: --skip-online names the
    # lists to leave unfetched, so the reason lives in the command line that runs
    # the check rather than in a suppression here.
    skipped=0
    for f in $LISTDIR/*/package-list; do
      name=$(basename "$(dirname "$f")")
      skipit=0
      for s in $SKIP; do
        [ "$s" = "$name" ] && skipit=1
      done
      if [ "$skipit" -eq 1 ]; then
        skipped=$((skipped + $(grep -c . "$f")))
        continue
      fi
      # The href this list belongs to, from the build files' own link elements.
      url=$(sed -n "s#^$name	##p" "$MAP" | head -1)
      [ -n "$url" ] || continue
      sed 's#\.#/#g' "$f" | while read -r path; do
        printf '%s\t%s%s/package-summary.html\n' "$name" "$url" "$path"
      done
    done > "$urls"
    total=$(grep -c . "$urls")
    echo "> Fetching $total package pages ..."
    [ "$skipped" -eq 0 ] ||
      echo "> skipped $skipped entries for: $(printf '%s\n' $SKIP | tr '\n' ' ')"
    gone=$(mktemp)
    refused=$(mktemp)
    n=0
    while IFS="$TAB" read -r name u; do
      (
        code=$(fetch_page "$u")
        case "$code" in
          200) ;;
          404 | 410) printf '%s\t%s %s\n' "$name" "$code" "$u" >> "$gone" ;;
          *) printf '%s\t%s %s\n' "$name" "$code" "$u" >> "$refused" ;;
        esac
      ) &
      n=$((n + 1))
      [ $((n % 4)) -eq 0 ] && wait
    done < "$urls"
    wait
    # 404 and 410 are the whole point of the check: the list names a package the
    # site no longer serves, so javadoc links to a page that is not there.
    if [ -s "$gone" ]; then
      head -20 "$gone"
      warn "$(grep -c . "$gone") of $total package pages are gone - the list names packages its site no longer serves"
    fi
    # Anything else: ask the site's own root. Up at the root and refusing the
    # page is the site refusing us; down at the root is a doc site that moved,
    # which is exactly what this check is meant to catch.
    if [ -s "$refused" ]; then
      cut -f1 "$refused" | sort -u | while read -r name; do
        href=$(sed -n "s#^$name	##p" "$MAP" | head -1)
        count=$(grep -c "^$name$TAB" "$refused")
        codes=$(grep "^$name$TAB" "$refused" | cut -f2 | cut -d' ' -f1 | sort -u | tr '\n' ',' | sed 's/,$//')
        root=$(fetch_page "$href")
        if [ "$root" = "200" ]; then
          echo "> note: $name - $count of $total pages answered $codes and the site answers at $href - the site is refusing the check, the list is not stale"
        else
          warn "$name - $count pages answered $codes and $href answered $root - its javadoc has moved or is unreachable"
        fi
      done
    fi
    rm -f "$urls" "$gone" "$refused"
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
