"""Text-loss detector: did a javadoc pass DROP words instead of rewording?

Rewording and reflowing preserve words. Deleting a description - because an agent
hoisted a wrapped `@param` and discarded its opening words, or regenerated a block
from a template - loses them. The 6,206-warning pass did exactly that in a few
places, leaving fragments like:

    /**
     * sequence, or {@link #NO_DEADLINE} to rely on the cycle caps
     * alone
     *
     * @param deadlineMs absolute wall-clock deadline
     */

Nothing else in the tree flags this: doclint is clean, the block parses, the code
is comment-only, and the description is still "present". Only the missing words
betray it.

METHOD
------
For each javadoc block in the BASELINE, take every N-word phrase (default 5). If a
phrase appears nowhere in the BASELINE file outside its own block, and nowhere in
the CURRENT file, it was dropped rather than reworded.

The "nowhere else in the baseline" clause is what removes the noise: a phrase that
also occurs in a sibling block was merely duplicated, not lost.

A reworded sentence legitimately loses its exact N-grams, so a hit is a CANDIDATE,
not a verdict. Read the block and confirm. N=5 keeps the candidate list small
enough to read; raise N for a stricter, higher-confidence sweep.

USAGE
    python3 tools/javadoc/scripts/javadoc-loss.py <file>...        # compare file vs BASELINE
    python3 tools/javadoc/scripts/javadoc-loss.py --baseline DIR    # default: git HEAD
    python3 tools/javadoc/scripts/javadoc-loss.py --git             # baseline = git show HEAD:<file>
    python3 tools/javadoc/scripts/javadoc-loss.py --git HEAD~1 -N 6 <file>...
    python3 tools/javadoc/scripts/javadoc-loss.py --all             # every published source file

Exit status is 1 when candidates are found, else 0.
"""
import argparse
import os
import re
import subprocess
import sys

# Roots that `ant javadoc` publishes. Tests are excluded: they carry no released
# javadoc, so prose quality there is not user-visible.
ROOTS = ['core/java/src', 'router/java/src', 'apps', 'installer/java/src']
DEFAULT_N = 5

# A word is a token of 4+ characters starting with a letter. Shorter tokens are
# noise ("a", "of", "the"); numbers are dropped because a dropped "0" is rarely a
# description loss and a retained one is rarely a gain.
WORD = re.compile(r"[A-Za-z][A-Za-z'_\-]{3,}")
BLOCK_OPEN = re.compile(r'/\*\*(?!\*)')


def javadoc_blocks(text):
    """Yield (start_line, block_text) for each multi-line javadoc block."""
    lines = text.split('\n')
    i = 0
    while i < len(lines):
        if BLOCK_OPEN.search(lines[i]):
            head = lines[i]
            if '*/' in head[head.index('/**') + 3:]:
                i += 1
                continue
            j = i + 1
            while j < len(lines) and '*/' not in lines[j]:
                j += 1
            yield i + 1, '\n'.join(lines[i:min(j + 1, len(lines))])
            i = j + 1
        else:
            i += 1


def words_of(block):
    """Prose words of a block: delimiters stripped, @tags removed.

    Dropping the @tag line entirely keeps a description's own vocabulary intact,
    so a phase that moved a tag between lines is not reported as a loss.
    """
    t = re.sub(r'(?s)/\*\*|\*/', '', block)
    t = re.sub(r'^\s*\*', '', t, flags=re.M)
    t = re.sub(r'@\w+\s*\S+', '', t)
    return WORD.findall(t)


def phrases(seq, n):
    return {' '.join(seq[i:i + n]) for i in range(len(seq) - n + 1)}


def read(path):
    try:
        with open(path, encoding='utf-8', errors='replace') as fh:
            return fh.read()
    except OSError:
        return None


def read_baseline(root, path):
    """Find the baseline copy of `path` under a mirrored tree at `root`.

    Candidate layouts, most specific first:
      1. root/<path>                      - relative path, mirrored tree
      2. root/<basename>                  - flattened tree, path given absolutely
      3. root/<tail of path>              - walk up the path components
    The first readable candidate wins. A candidate that resolves to the SAME file
    as `path` is skipped - otherwise passing the current file compares it to
    itself and reports nothing - but an identical-content file at a DIFFERENT
    path is a valid baseline and must be compared.
    """
    candidates = []
    if not os.path.isabs(path):
        candidates.append(os.path.join(root, path))
    tail = path
    parts = []
    while True:
        head, tail = os.path.split(tail)
        if not head:
            break
        parts.append(tail)
    candidates.append(os.path.join(root, parts[0]))
    for i in range(1, len(parts) + 1):
        candidates.append(os.path.join(root, *parts[:i][::-1]))
    for c in candidates:
        if not os.path.isfile(c):
            continue
        try:
            if os.path.samefile(c, path):
                continue
        except OSError:
            pass
        data = read(c)
        if data is not None:
            return data
    return None


def git_show(rev, path):
    r = subprocess.run(['git', 'show', '%s:%s' % (rev, path)],
                       capture_output=True, text=True)
    return r.stdout if r.returncode == 0 else None


def scan(baseline_text, current_text, n):
    """Return [(line, phrase)] of baseline phrases absent from the current file.

    The baseline is searched with its OWN blocks removed, so the block under
    examination cannot vouch for its own phrases. What remains is the rest of the
    file: a phrase that also occurs in a sibling block was duplicated, not lost.
    """
    cur_all = ' '.join(words_of(current_text))
    hits = []
    for line, block in javadoc_blocks(baseline_text):
        w = words_of(block)
        if len(w) < n:
            continue
        outside = baseline_text.replace(block, ' ')
        outside_all = ' '.join(words_of(outside))
        for p in phrases(w, n):
            if p in cur_all or p in outside_all:
                continue
            hits.append((line, p))
            break
    return hits


def all_sources():
    out = []
    for root in ROOTS:
        for dirpath, dirnames, filenames in os.walk(root):
            if '/test' in dirpath:
                dirnames[:] = []
                continue
            for f in filenames:
                if f.endswith('.java'):
                    out.append(os.path.join(dirpath, f))
    return sorted(out)


def main():
    ap = argparse.ArgumentParser(add_help=True)
    ap.add_argument('paths', nargs='*')
    ap.add_argument('--baseline', help='directory holding the pre-pass tree')
    ap.add_argument('--git', nargs='?', const='HEAD',
                    help='read the baseline from git, e.g. --git HEAD~1')
    ap.add_argument('-N', '--ngrams', type=int, default=DEFAULT_N)
    ap.add_argument('--all', action='store_true')
    args = ap.parse_args()

    paths = all_sources() if args.all else args.paths
    if not paths:
        ap.stderr.write('usage: javadoc-loss.py [--all|--git REV] [-N n] <file>...\n')
        return 2

    files = 0
    total = 0
    for p in paths:
        cur = read(p)
        if cur is None:
            continue
        if args.git:
            base = git_show(args.git, p)
            if base is None:
                continue
        elif args.baseline:
            # Resolve the baseline copy of this path. Try the mirroring relative
            # path first; an absolute path argument is re-rooted on the tree layout
            # it came from, not blindly joined.
            base = read_baseline(args.baseline, p)
            if base is None:
                continue
        else:
            base = cur
            continue
        files += 1
        hits = scan(base, cur, args.ngrams)
        if not hits:
            continue
        total += len(hits)
        for line, phrase in hits:
            print('%s:%d: lost-%dgram: %s' % (p, line, args.ngrams, phrase))
    print('files compared: %d   blocks with lost text: %d' % (files, total))
    return 1 if total else 0


if __name__ == '__main__':
    sys.exit(main())
