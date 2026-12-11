#!/bin/bash
# javadoc-warnings.sh - run javadoc directly (no ant) and report EVERY warning.
#
# By default this scans only the packages that `ant javadoc` actually publishes,
# so the warning list is exactly the debt that shows up in the released javadoc.
# The scope is read from build.xml's <javadoc> target rather than hardcoded here,
# so adding a group to that target widens this script with no change to it.
#
# Pass --all to scan the whole tree instead. That finds more, including code the
# javadoc target never documents (apps/pack200, for one), which is useful when
# auditing vendored or build-time-only trees but is NOT the list to fix from:
# a warning in a package we do not publish is not debt anyone sees.
#
# Why not just "ant javadoc"? ant's output is not greppable, and it caps warnings
# far lower. This script keeps the same package scope but reports per-warning.
#
# The important flag is -sourcepath. Without it, a {@link Foo} to a class in
# another package cannot resolve: per-file runs then report references that
# are fine and miss the ones that are genuinely broken.
#
# usage:
#   tools/javadoc/scripts/javadoc-warnings.sh                  # summary + headline kinds
#   tools/javadoc/scripts/javadoc-warnings.sh --verbose        # every warning kind, all of them
#   tools/javadoc/scripts/javadoc-warnings.sh --all            # every package in the tree
#   tools/javadoc/scripts/javadoc-warnings.sh --dir /path     # scan elsewhere
#   tools/javadoc/scripts/javadoc-warnings.sh --log FILE      # default /tmp/opencode/javadoc-all.log
#   tools/javadoc/scripts/javadoc-warnings.sh --by-file       # per-file breakdown
#   tools/javadoc/scripts/javadoc-warnings.sh --tests         # also scan unit-test sources
#   tools/javadoc/scripts/javadoc-warnings.sh --javadoc PATH  # javadoc to run (or $JAVADOC)
#   tools/javadoc/scripts/javadoc-warnings.sh --html          # write dist/javadoc-warnings.html
#   tools/javadoc/scripts/javadoc-warnings.sh --html --out F  # ...to F instead
#
# --javadoc exists because the right javadoc is the one matching the tree's language
# level, and it is not always the one on PATH. It is not a way to silence the probe:
# whichever binary is named still has to prove it sees a bare '>' in prose, so
# pointing this at a javadoc that cannot compile the tree fails here instead of
# reporting a clean tree.
#
# Output is a summary by default: a doclint run over this tree produces several
# thousand warnings and the per-kind tail is long enough to scroll the useful
# part off the screen. The default prints the headline kinds only; --verbose
# prints every distinct kind.
set -uo pipefail

ROOT=$PWD
LOG=/tmp/opencode/javadoc-all.log
BYFILE=0
TESTS=0
ALL=0
VERBOSE=0
HTML=0
HTML_OUT=
# The javadoc that matches the tree's language level is the only one whose counts
# mean anything; see the probe below. $JAVADOC lets a wrapper name it without
# rewriting PATH, and --javadoc does the same on the command line.
JAVADOC_BIN=${JAVADOC:-javadoc}
ARGS=()
while [ $# -gt 0 ]; do
  case "$1" in
    --dir=*)     ROOT=${1#*=} ;;
    --dir)       shift; ROOT=$1 ;;
    --log=*)     LOG=${1#*=} ;;
    --log)       shift; LOG=$1 ;;
    --by-file)   BYFILE=1 ;;
    --tests)     TESTS=1 ;;
    --all)       ALL=1 ;;
    --verbose|-v) VERBOSE=1 ;;
    --html)      HTML=1 ;;
    --javadoc=*) JAVADOC_BIN=${1#*=} ;;
    --javadoc)   shift; JAVADOC_BIN=$1 ;;
    --cores=*)   CORES=${1#*=} ;;
    --cores)     shift; CORES=$1 ;;
    --out=*)     HTML_OUT=${1#*=} ;;
    --out)       shift; HTML_OUT=$1 ;;
    -h|--help)   sed -n '2,42p' "$0"; exit 0 ;;
    *)           ARGS+=("$1") ;;
  esac
  shift
done
[ -d "$ROOT" ] || { echo "no such directory: $ROOT" >&2; exit 2; }
command -v "$JAVADOC_BIN" >/dev/null 2>&1 || {
  echo "no such javadoc: $JAVADOC_BIN" >&2
  echo "  name the one matching the tree's language level, e.g." >&2
  echo "  --javadoc /usr/lib/jvm/java-8-openjdk-amd64/bin/javadoc" >&2
  exit 2
}
mkdir -p "$(dirname "$LOG")"
OUT=$(mktemp -d)

# --- worker count -----------------------------------------------------------
# Every core unless told otherwise. The work here is not single-threaded, and
# an unexplainable ceiling - a literal 16 that outlived the machine it was
# measured on - just leaves cores idle on a bigger box. JAVADOC_JOBS stays an
# accepted spelling so any existing wrapper keeps working.
CORES=${CORES:-${JAVADOC_JOBS:-}}
[ -n "$CORES" ] || CORES=$(nproc 2>/dev/null || getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)
case "$CORES" in (*[!0-9]*|"") CORES=4 ;; esac
[ "$CORES" -ge 2 ] || CORES=2
export CORES

# Wall-clock start for the Time taken line at the end. Date rather than SECONDS
# so it survives the subshells this script runs its phases in.
T_START=$(date +%s)

# Human-readable duration between two `date +%s` stamps.
fmt_dur() {
  local s=$(( $2 - $1 ))
  printf '%dm %02ds' $(( s / 60 )) $(( s % 60 ))
}

# --- table rendering ---------------------------------------------------------
# The whole report is one table, not a table per section. A run produces several
# sections, and five separate borders is more chrome than data; the sections also
# share a column layout, so rendering them separately yields five different widths
# for what is one report.
#
# Row grammar, one per line, pipe-separated:
#   section|TEXT      full-width heading
#   header|A|B        column headings, centred
#   row|A|B|ALIGN     ALIGN is one char per column, each of r (right), l (left)
#                     or c (centred)
#   note|TEXT         full-width annotation line
#
# Alignment is stated per row rather than inferred from the cell contents.
# Inference cannot work here: one table means column one holds both labels
# ("sourcepath dirs") and counts ("3603"), so no column is uniformly numeric and
# a numeric-column rule would silently left-align every count.
#
# Splitting uses maxsplit so a cell may itself contain a pipe - follow-up
# commands are shell pipelines, and truncating them at the first pipe would
# render a wrong, unrunnable command.
#
# Colour only when stdout is a terminal, so redirected output and CI logs stay
# free of escape codes. NO_COLOR disables it, per the usual convention.
if [ -t 1 ] && [ -z "${NO_COLOR:-}" ]; then
  USE_COLOR=1
else
  USE_COLOR=0
fi

table() {
  # USE_COLOR is decided once, in the shell, and handed over. Re-testing isatty in
  # the renderer would let the two disagree about the same stream.
  python3 - "$1" "$USE_COLOR" <<'PYEOF'
import re, sys, unicodedata

COLOR_ON = sys.argv[2] == '1'
# Colour is the renderer's business. The rows carry R/G/Y tokens; if an escape
# sequence were written into the row data instead, every consumer of it inherits
# the escape - which is how "[32m0[0m" once ended up as visible text in the HTML.
COLOR = {'G': '\033[32m', 'Y': '\033[33m', 'R': '\033[31m'} if COLOR_ON else {}
RESET = '\033[0m' if COLOR_ON else ''
ANSI = re.compile(r'\033\[[0-9;]*m')


def w(s):
    """Display width, ignoring colour escapes; East Asian wide chars take 2."""
    s = ANSI.sub('', s)
    return sum(2 if unicodedata.east_asian_width(c) in 'WF' else 1 for c in s)


def put(s, width, align):
    # Clip to the column. Without this a single long value (a full file path in
    # an error row) runs past its cell and the row's closing border lands beyond
    # the column rule, which is exactly the ragged edge the grid exists to stop.
    if w(s) > width:
        out = ''
        for ch in s:
            if w(out + ch) > width - 1:
                break
            out += ch
        s = out + '…'
    pad = ' ' * (width - w(s) + 1)
    if align == 'r':
        return pad + s + ' '
    if align == 'c':
        left = (width - w(s)) // 2
        return ' ' + ' ' * left + s + ' ' * (width - w(s) - left + 1)
    return ' ' + s + pad


entries = []
for line in open(sys.argv[1], encoding='utf-8', errors='replace'):
    line = line.rstrip('\n')
    if not line:
        continue
    # maxsplit, so a cell may itself contain a pipe: follow-up commands are
    # shell pipelines and truncating at the first pipe renders a wrong command.
    parts = line.split('|', 3)
    kind = parts[0]
    rest = parts[1] if len(parts) > 1 else ''
    # The terminal shows no headings at all - neither the section titles nor the
    # COUNT|KIND column header. Inside a numeric grid every value already says
    # what it is, and a heading row costs a border and a line to say nothing the
    # adjacent numbers do not. The page keeps both: it has more room to label
    # things and no surrounding context to infer them from.
    if kind in ('section', 'header'):
        continue
    if kind == 'section':
        # Kept in the data so the HTML renderer can use it; the terminal skips
        # section rows below.
        entries.append(('row', [rest.upper(), ''], 'll', ''))
    elif kind == 'bullet':
        entries.append(('bullet', [rest], '', ''))
    elif kind in ('note', 'more', 'error'):
        entries.append((kind, ['', rest], 'll', ''))
    elif kind == 'header':
        cells = parts[1:3]
        entries.append(('header', [c.upper() for c in cells], 'cc', ''))
    else:  # row|A|B|SPEC
        cells = parts[1:3]
        cells += [''] * (2 - len(cells))
        spec = parts[3] if len(parts) > 3 else 'll'
        entries.append(('row', cells, spec[:2], spec[2:]))

ncol = 2
# Every kind that renders into a cell sizes that cell. Leaving note/error rows
# out makes the column narrower than its own content, and a cell wider than its
# column pushes the closing border out past the rule - a broken divider.
CELL_KINDS = ('row', 'header', 'note', 'more', 'error')
widths = [max((w(c[i]) for k, c, _a, _s in entries
               if k in CELL_KINDS and i < len(c)), default=0)
          for i in range(ncol)]
inner = sum(widths) + 2 * ncol + (ncol - 1)


def rule(l, m, r):
    return l + m.join('─' * (x + 2) for x in widths) + r


def cells_row(cells, align, style):
    # Only the value carries the colour; tinting the label too would colour the
    # whole row for no gain.
    tint = ''.join(COLOR[c] for c in style if c in COLOR)
    out = []
    for i in range(ncol):
        cell = cells[i] if i < len(cells) else ''
        mark = tint if (i == 1 and tint) else ''
        body = put(cell, widths[i], align[i] if i < len(align) else 'l')
        out.append(mark + body + (RESET if mark else ''))
    return '│' + '│'.join(out) + '│'


lines = [rule('┌', '┬', '┐')]
bullets = []
seen = 0
for kind, cells, align, style in entries:
    if kind == 'bullet':
        bullets.append(cells[0])
        continue
    if seen:
        lines.append(rule('├', '┼', '┤'))
    lines.append(cells_row(cells, align, style))
    seen += 1
lines.append(rule('└', '┴', '┘'))
print('\n'.join(lines))
# Bullets go below the grid. Prose given its own column inside a numeric table
# reads as data, and a table wide enough for a command is wide enough to push the
# numbers out of view.
if bullets:
    print('')
    for b in bullets:
        print('  • ' + b)
PYEOF
}
# The page groups warnings by subsystem, drives the filter from the navbar
# badges and carries its own stylesheet. That is a data transform rather than
# string interpolation, so it lives in Python: two inline heredocs here meant
# two parsers for the same row grammar, free to drift from each other and from
# the terminal table. The generator reuses tools/template/common.py when it can
# (same favicon, stylesheet and JS as the other analysis reports) and falls back
# to its own built-in template otherwise, so --html still works from a partial
# checkout.
render_html() {
  local rows=$1 out=$2
  [ -n "$out" ] || out="$ROOT/dist/javadoc-warnings.html"
  mkdir -p "$(dirname "$out")"

  python3 "$(dirname "$0")/javadoc-warnings-html.py" \
    "$rows" "$CLEAN_LOG" "$out" "$TOOL_INFO" || {
      echo "  falling back to the text report: HTML rendering failed" >&2
      return 1
    }
}

# --- discover sources under $ROOT -----------------------------------------
# Exclude build output, VCS, dependencies, any pre-generated javadoc, and
# third-party source trees. Those last two matter: installer/lib holds a
# wrapper distribution with its own module-info.java files, and passing those
# to javadoc yields "too many module declarations" and aborts the whole run.
PRUNE=( -name .git -o -name node_modules -o -name build -o -name dist
        -o -name javadoc -o -name '.gradle' -o -name '*.iml'
        -o -path '*/installer/lib/*' -o -path '*/installer/tools/*'
        -o -path '*/bench/*' -o -path '*/jmh/*' )
# wip/ is git-ignored scratch (audit notes, vendored snapshots such as
# zirc-snapshot). It is not our source and not published javadoc, so scanning it
# only injects errors from a third-party tree we are not maintaining.
PRUNE+=( -path './wip/*' )
# Excluded as vendored third-party code, not ours to document:
#   installer/lib  holds a wrapper distribution with its own module-info.java,
#                  which javadoc reports as "too many module declarations".
# NOTE: apps/pack200 is our own port and IS scanned. It used to abort the run
# with "unknown tag: init" because a comment quotes "<init>" in prose; that is
# fixed at source by escaping it, not by hiding the directory.
# Unit tests are EXCLUDED by default, matching `ant javadoc`: its javadoc target
# lists only main source roots, so tests never reach the published javadoc and
# have no external reader. Pass --tests to include them anyway.
[ "$TESTS" = 0 ] && PRUNE+=( -path '*/test/*' -o -path '*/tests/*' )

mapfile -t SRCFILES < <(
  find "$ROOT" \( "${PRUNE[@]}" \) -prune -o \
       -type f -name '*.java' -print 2>/dev/null | sort
)

# Keep the unfiltered list: sourcepath must cover every package we
# can reference, including the ones ant excludes from the javadoc target.
# wip/ is the one exception, and it has to be filtered here as well as below:
# find's -path './wip/*' never matches because $ROOT is absolute, so a scratch
# file there reaches this list, and a scratch file that declares a real package
# (a repro harness under net/i2p/i2ptunnel) makes its own directory a
# resolution root for that package. javadoc then compiles the scratch file,
# fails to, and the whole run reports no doclint at all.
mapfile -t ALLFILES < <(printf '%s\n' "${SRCFILES[@]}" | grep -vE '(^|/)wip/')
# Belt and braces: filter the paths again in bash, by DIRECTORY only. The
# find -path prune is easy to get subtly wrong (a path only matches if
# something follows the slash), and silently including 500 test files changes
# the numbers. Do NOT filter on the file name: main code contains classes like
# router/.../tunnel/pool/TestJob.java, which is not a test.
if [ "$TESTS" = 0 ]; then
  mapfile -t SRCFILES < <(printf '%s\n' "${SRCFILES[@]}" \
    | grep -vE '/(test|tests|junit|bench|jmh)/')
fi
# wip/ is git-ignored scratch: audit notes and vendored snapshots (zirc-snapshot
# is a third-party WebAppStarter we do not maintain). Filter on the path
# component rather than trusting find -path, which only matches when something
# follows the slash.
mapfile -t SRCFILES < <(printf '%s\n' "${SRCFILES[@]}" \
  | grep -vE '(^|/)wip/')
if [ "${#SRCFILES[@]}" -eq 0 ]; then echo "no *.java under $ROOT" >&2; exit 2; fi

# --- scope: restrict to the packages `ant javadoc` publishes ---------------
# The package list is read from build.xml rather than hardcoded, so it cannot
# drift from the javadoc target. --all skips this and keeps the whole tree,
# which is how apps/pack200 (our own port, but never published) is audited.
if [ "$ALL" = 0 ]; then
  BUILD_XML="$ROOT/build.xml"
  if [ ! -f "$BUILD_XML" ]; then
    echo "no $BUILD_XML -- cannot determine the ant javadoc package list" >&2
    echo "  re-run with --all to scan the whole tree instead" >&2
    exit 2
  fi
  BEFORE=${#SRCFILES[@]}
  printf '%s\n' "${SRCFILES[@]}" > "$OUT/candidates"
  mapfile -t SRCFILES < <(python3 - "$BUILD_XML" "$OUT/candidates" <<'PY'
import os, re, sys
from concurrent.futures import ThreadPoolExecutor

xml = open(sys.argv[1], encoding='utf-8').read()
m = re.search(r'<target name="javadoc".*?</target>', xml, re.S)
if not m:
    sys.exit('no <target name="javadoc"> in build.xml')
# One selector per token: "net.i2p" and "net.i2p.*" both mean the net.i2p prefix.
pkgs = set()
for g in re.findall(r'<group[^>]*packages="([^"]+)"', m.group(0)):
    for p in g.split(':'):
        p = p.strip()
        if p:
            pkgs.add(p[:-2] if p.endswith('.*') else p)
# excludepackagenames is the one deliberate carve-out in the javadoc target.
excl = set()
for e in re.findall(r'excludepackagenames="([^"]+)"', m.group(0)):
    excl.update(x.strip() for x in e.split(':') if x.strip())

PREFIXES = tuple(sorted(pkgs))
EXCLUDES = tuple(sorted(excl))

def in_scope(pkg):
    for e in EXCLUDES:
        if pkg == e or pkg.startswith(e + '.'):
            return False
    for p in PREFIXES:
        if pkg == p or pkg.startswith(p + '.'):
            return True
    return False

PKG = re.compile(r'^\s*package\s+([\w.]+)\s*;', re.M)
PATHS = [p.strip() for p in open(sys.argv[2], encoding='utf-8') if p.strip()]

def read_pkg(path):
    # Only the head of the file is needed; the package declaration cannot appear
    # after the imports, so 4 KB is ample and keeps this cheap over ~2000 files.
    try:
        with open(path, encoding='utf-8', errors='replace') as fh:
            m = PKG.search(fh.read(4096))
        return m.group(1) if m else None
    except OSError:
        return None

# Same knob the shell phases use, so --cores moves all of them together. The
# old min(16, cpu*4) ceiling made the worker count a lottery on a big box:
# capped at 16 whatever the machine could do, and 4x cpu elsewhere, which is
# too many threads for what is a few thousand short file reads.
workers = max(2, int(os.environ.get("CORES") or (os.cpu_count() or 4)))
with ThreadPoolExecutor(max_workers=workers) as pool:
    for path, pkg in zip(PATHS, pool.map(read_pkg, PATHS)):
        if pkg and in_scope(pkg):
            print(path)
PY
)
  AFTER=${#SRCFILES[@]}
  if [ "$AFTER" -eq 0 ]; then
    echo "scope filter matched no files -- build.xml package list may have changed" >&2
    exit 2
  fi
  SCOPE_NOTE="scope: ant javadoc packages only, $AFTER of $BEFORE java files scanned"
else
  SCOPE_NOTE="scope: --all, every package in the tree, including code ant javadoc never publishes"
fi

# --- sourcepath: every dir that directly contains a package declaration ----
  # Built from ALL discovered sources, not the filtered SRCFILES. The ant package
  # list scopes what gets *documented*, but a class outside it can still be
  # referenced: org.rrd4j imports org.jfree.svg, which ant excludes, so dropping
  # that directory from the sourcepath turns a clean scan into "package does not
  # exist" and zeroes the warning count.
  #
  # One threaded pass: this is a fork and a read per source file, and was 4.2s
  # serially over ~2600 files. Output order is irrelevant - javadoc takes a
  # sourcepath list and tolerates duplicates - so the tail just dedupes.
  # bash, not sh: the ${pkg//./\/} below is a bashism and dash rejects it.
  SP=$(
    printf '%s\n' "${ALLFILES[@]}" \
      | xargs -P "$CORES" -I{} bash -c '
          d=$(dirname "$1")
          pkg=$(grep -m1 -oE "^package[[:space:]]+[A-Za-z0-9_.]+" "$1" 2>/dev/null | awk "{print \$2}")
          [ -n "$pkg" ] || exit 0
          # javadoc resolves `package a.b.C` by looking for <sourcepath>/a/b/C, so
          # the entry is the file directory with the package path stripped off.
          # Using the directory as-is only works for default-package files.
          rel=${pkg//./\/}
          root=${d%/$rel}
          [ -z "$root" ] && root=/
          printf "%s\n" "$root"
        ' _ {} \
      | sort -u | paste -sd:
  )

# --- classpath: jars under $ROOT, corrupt ones skipped ---------------------
# A corrupt jar makes javadoc fail to compile its input and then emit NO
# warnings at all, which reads as a clean result. Verify each one.
#
# Threaded, and verified exactly once: unzip -tqq decompresses the whole archive
# to check CRCs, so this is ~450 forks doing real IO. It was 9.1s serially and
# 1.9s at -P 16, the slowest phase in the script. Each jar emits its status
# once; the good paths become the classpath and the bad ones are reported after,
# so the skips cannot interleave with xargs' own output.
JARS_ALL=$(mktemp)
find "$ROOT" \( "${PRUNE[@]}" \) -prune -o \
     -type f -name '*.jar' -print 2>/dev/null | sort -u > "$JARS_ALL"
JARS_OK=$(mktemp)
JARS_BAD=$(mktemp)
xargs -P "$CORES" -I{} sh -c '
        if unzip -tqq "$1" >/dev/null 2>&1; then
          printf "%s\n" "$1"
        else
          printf "%s\n" "$1" >&2
        fi
      ' _ {} < "$JARS_ALL" > "$JARS_OK" 2> "$JARS_BAD"
CP=$(sort -u "$JARS_OK" | paste -sd:)
while read -r j; do
  [ -n "$j" ] && echo "  skipping corrupt jar: $j" >&2
done < <(sort -u "$JARS_BAD")
rm -f "$JARS_ALL" "$JARS_OK" "$JARS_BAD"
# The service wrapper jar lives under installer/lib, which is pruned as
# third-party source - but its CLASSES are needed to compile the code that
# imports org.tanukisoftware.wrapper. Add it explicitly, or every reference to
# it becomes a "package does not exist" error and javadoc aborts.
for extra in installer/lib/wrapper/all/wrapper.jar; do
  [ -f "$extra" ] && unzip -tqq "$extra" >/dev/null 2>&1 && CP="${CP:+$CP:}$extra"
done


# One file per @arg keeps the command line well under ARG_MAX on a tree this
# size; javadoc is happy with an @file list.
# Does this javadoc actually run doclint's html group on this tree? A javadoc
# that cannot compile its input emits NO doclint findings at all, and javadoc
# newer than the tree's language level stops reporting whole check groups (a
# bare '>' in prose has not been an html error since JDK 21) - both read as a
# clean "0 errors, 0 warnings". Rather than pinning a version, ask the tool to
# catch a defect this tree's debt is full of. If it cannot, its verdict on the
# tree is worthless.
mkdir -p "$OUT/probe"
cat > "$OUT/probe/Probe.java" <<'PROBE'
/**
 * Doclint self-probe: one html defect and two missing tags.
 */
public class Probe {
    /**
     * Support for keys >256 bytes is not implemented.
     */
    public int probe(int unused) {return 0;}
}
PROBE
"$JAVADOC_BIN" -Xdoclint:all -package -quiet -d "$OUT/probe/doc" "$OUT/probe/Probe.java" > "$OUT/probe/log" 2>&1
if [ "$(grep -cE ': error:' "$OUT/probe/log")" -eq 0 ]; then
  echo "  !! TOOL FAILURE: $JAVADOC_BIN does not report the html defect in the probe" >&2
  echo "     (a bare '>' in prose), so it cannot see a large part of this tree's" >&2
  echo "     doclint debt and its counts are not a clean bill. Use the javadoc that" >&2
  echo "     matches the tree's language level (see build.xml's javac.version)." >&2
  echo "     javadoc: $(command -v "$JAVADOC_BIN") | $("$JAVADOC_BIN" -J-version 2>&1 | head -1)" >&2
  exit 3
fi

printf '%s\n' "${SRCFILES[@]}" > "$OUT/files"
"$JAVADOC_BIN" -Xdoclint:all -package -nodeprecated -nosince \
        -Xmaxwarns 1000000 -Xmaxerrs 1000000 -encoding utf-8 -quiet \
        -d "$OUT/doc" \
        -sourcepath "$SP" \
        -classpath "$CP" \
        "@$OUT/files" > "$LOG" 2>&1
RC=$?

# A javadoc that cannot compile its input emits NO doclint findings at all, so a
# broken classpath or an unusable javadoc reads as "0 errors, 0 warnings" - the
# exact false green that hid this debt for a whole audit cycle. javadoc also
# stops at 100 errors unless -Xmaxerrs is raised, which truncates the error count
# while leaving the warning count looking complete. Both cases are fatal here:
# the numbers below are only meaningful if javadoc actually parsed the tree.
TOOL_FAIL=$(grep -cE 'cannot find symbol|does not exist|error: error reading|bad source file|invalid flag|unknown option|^Usage:|^error: cannot access' "$LOG")
if [ "$TOOL_FAIL" -gt 0 ]; then
  echo "  !! TOOL FAILURE: javadoc could not compile its input ($TOOL_FAIL problem(s))." >&2
  echo "     doclint does not run on code it cannot parse, so any count below is meaningless." >&2
  grep -E 'cannot find symbol|does not exist|error: error reading|bad source file|invalid flag|unknown option|^Usage:|^error: cannot access' "$LOG" | head -5 >&2
  echo "     full log: $LOG" >&2
  exit 3
fi
if [ "$RC" -ne 0 ] && [ "$TOOL_FAIL" -eq 0 ] && [ "$(grep -cE ': (error|warning):' "$LOG")" -eq 0 ]; then
  echo "  !! javadoc exited $RC and reported nothing at all - it did not parse the tree." >&2
  echo "     Check $LOG before trusting a zero count." >&2
  exit 3
fi

# Quoted verbatim on the HTML page so the report names the run that produced it.
# The parser never sees argv: a flag added here is a flag the page keeps up with.
# The binary is part of the provenance for the same reason: a run with a javadoc
# that cannot compile this tree reports nothing, and the page must say which
# javadoc was asked.
TOOL_INFO="$JAVADOC_BIN -Xdoclint:all -package -Xmaxwarns 1000000 -Xmaxerrs 1000000"

  # --- report ----------------------------------------------------------------
ROOT_ABS=$(cd "$ROOT" && pwd)

# One "path:line  message" per line, repo-relative. javadoc wraps long messages
# across several output lines and a continuation line carries no "file.java:NN:"
# prefix, so it is appended to the warning above rather than dropped or mistaken
# for a warning of its own.
CLEAN_LOG="$LOG.clean"
awk '
  /\.java:[0-9]+:/ {
    if (buf != "") print buf
    buf = $0
    next
  }
  buf != "" { buf = buf " " $0 }
  END { if (buf != "") print buf }
' "$LOG" 2>/dev/null | sed -E 's|^'"$ROOT_ABS"'/||' > "$CLEAN_LOG"

# Count the diagnostic lines only. javadoc also prints a trailing summary line
# like "9 errors", and matching that too double-counts every error.
ERRS=$(grep -cE ': error:' "$LOG")
WARNS=$(grep -c 'warning:' "$LOG")

# The report is assembled as a list of rows and rendered once at the end, so the
# terminal table and the HTML page are produced from one description of the run
# and cannot drift apart.
ROWS=$(mktemp)
trap 'rm -f "$ROWS"' EXIT
emit() { printf '%s\n' "$1" >> "$ROWS"; }

# The table carries the results and nothing else. Everything that is advice,
# provenance, or timing is a bullet under it: those lines are prose, and prose
# given its own column inside a numeric grid reads as data.
LIMIT=1000000
[ "$VERBOSE" = 1 ] || LIMIT=8

emit "section|results"
emit "row|errors|$ERRS|lr\$R"
emit "row|warnings|$WARNS|lr\$W"

if [ "$ERRS" -gt 0 ]; then
  emit "section|first errors"
  emit "error|The counts above are UNRELIABLE while errors are present."
  grep -E ': error:' "$LOG" \
    | sed -E 's|^'"$ROOT_ABS"'/||' \
    | head -10 | sed 's/^/error|/' >> "$ROWS"
  extra=$(( $(grep -cE ': error:' "$LOG") - 10 ))
  [ "$extra" -gt 0 ] && emit "error|... and $extra more (full log: $LOG)"
fi

if [ "$WARNS" -gt 0 ]; then
  TOTAL_KINDS=$(grep -oE 'warning: .*' "$LOG" | sort -u | grep -c .)
  emit "section|warnings by kind"
  emit "header|count|kind"
  grep -oE 'warning: .*' "$LOG" \
    | sed -E 's/^warning: //; s/ for [A-Za-z0-9_<>]+$//; s/"[^"]*"/"X"/' \
    | sort | uniq -c | sort -rn | head -"$LIMIT" \
    | awk '{n=$1; $1=""; sub(/^ /,""); printf "row|%s|%s|rl\n", n, $0}' >> "$ROWS"
  [ "$VERBOSE" = 1 ] || [ "$TOTAL_KINDS" -le 8 ] \
    || emit "more|... and $(( TOTAL_KINDS - 8 )) more kinds, --verbose lists all"
fi

if [ "$BYFILE" = 1 ] && [ "$WARNS" -gt 0 ]; then
  emit "section|worst files"
  emit "header|count|file"
  grep -oE '[^ ]+\.java:[0-9]+: warning' "$LOG" \
    | sed -E 's/:[0-9]+: warning//; s|^'"$ROOT_ABS"'/||' \
    | sort | uniq -c | sort -rn | head -40 \
    | awk '{n=$1; $1=""; sub(/^ /,""); printf "row|%s|%s|rl\n", n, $0}' >> "$ROWS"
fi

# --- below the table -------------------------------------------------------
emit "bullet|$SCOPE_NOTE"
emit "bullet|javadoc: $JAVADOC_BIN ($("$JAVADOC_BIN" -J-version 2>&1 | head -1))"
if [ -f "$CLEAN_LOG" ]; then
  emit "bullet|$WARNS warnings written to $(basename "$CLEAN_LOG")"
  b=$(basename "$CLEAN_LOG")
  emit "bullet|count one kind: grep -c 'no @param' $b"
  emit "bullet|one file: grep 'Router.java:' $b"
  emit "bullet|one kind: grep 'no @throws' $b"
fi
emit "bullet|whole tree: $(basename "$0") --all"
emit "bullet|time taken: $(fmt_dur "$T_START" "$(date +%s)")"

if [ "$HTML" = 1 ]; then
  [ -n "$HTML_OUT" ] || HTML_OUT="$ROOT/dist/javadoc-warnings.html"
  render_html "$ROWS" "$HTML_OUT"
  printf '  report written: %s\n' "$HTML_OUT"
else
  table "$ROWS"
fi

rm -rf "$OUT"
exit 0
