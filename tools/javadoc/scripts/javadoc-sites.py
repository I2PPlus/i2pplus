#!/usr/bin/env python3
"""Print the sites still outstanding, with enough context to write a line.

Companion to javadoc-worklist.py: walks files.tsv in the same order the sweep
uses, skips anything listed in the done file, and shows each finding with its
declaration and the line above it - which is where a `//` comment waiting to be
folded into the new block shows up.

    python3 tools/javadoc/scripts/javadoc-sites.py [-n N] [--dir DIR]
            [--done FILE] [--msg SUBSTRING]

  -n N            how many files to show (default 20)
  --msg SUBSTRING only findings whose message contains this, e.g.
                  "use of default constructor" for the constructor pass
  --limit SITES   stop after this many findings instead of after -n files;
                  pairs with --full for authoring large batches
  --big           walk the densest files first instead of the sparsest
  --full          print the whole declaration (joined up to its '{' or ';')
                  instead of a truncated first line, so method parameters
                  and throws clauses are visible for authoring
"""
import argparse
import collections
import io
import os
import sys

REPO = os.path.dirname(os.path.dirname(os.path.dirname(
        os.path.dirname(os.path.abspath(__file__)))))
DEFAULT_DIR = os.path.join('/tmp', 'javadoc-worklist')


def load(out_dir, done_path):
    """(done set, findings by file, file order) from the work directory."""
    done = set()
    if done_path and os.path.exists(done_path):
        done = {l.strip() for l in io.open(done_path, encoding='utf-8') if l.strip()}
    wl = collections.defaultdict(list)
    for raw in io.open(os.path.join(out_dir, 'worklist.tsv'), encoding='utf-8'):
        parts = raw.rstrip('\n').split('\t')
        if len(parts) == 4:
            wl[parts[0]].append((int(parts[1]), parts[2], parts[3]))
    order = []
    path = os.path.join(out_dir, 'files.tsv')
    if os.path.exists(path):
        for l in io.open(path, encoding='utf-8'):
            if l.strip():
                order.append(l.split('\t')[1].strip())
    else:
        order = sorted(wl, key=lambda f: (len(wl[f]), f))
    return done, wl, order


def full_decl(lines, ln, max_lines=8):
    """The declaration starting at ln, joined up to its opening '{' or ';'."""
    parts = []
    for i in range(ln - 1, min(ln - 1 + max_lines, len(lines))):
        seg = lines[i].strip()
        parts.append(seg)
        # a trailing // comment ends the declaration when the code before
        # it already does - joining past it drags the NEXT declaration in
        if '//' in seg:
            code = seg.split('//')[0].rstrip()
            if '{' in code or code.endswith(';'):
                break
        elif '{' in seg or seg.endswith(';'):
            break
    return ' '.join(parts)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument('-n', type=int, default=20, help='files to show')
    ap.add_argument('--dir', default=DEFAULT_DIR, help='work directory')
    ap.add_argument('--done', default=None, help='file of completed file names')
    ap.add_argument('--msg', default=None, help='only messages containing this')
    ap.add_argument('--limit', type=int, default=None,
                    help='stop after this many findings instead of after -n files')
    ap.add_argument('--big', action='store_true',
                    help='walk the densest files first instead of the sparsest')
    ap.add_argument('--full', action='store_true',
                    help='print the whole joined declaration, not a truncated line')
    ap.add_argument('--compact', action='store_true',
                    help='one line per finding: file, line, message, declaration, '
                         'and the line above only when it is a // comment')
    ap.add_argument('--repo', default=REPO,
                    help='tree the declarations are read from')
    opts = ap.parse_args(argv)

    worklist = os.path.join(opts.dir, 'worklist.tsv')
    if not os.path.exists(worklist):
        print('no worklist in %s - run javadoc-worklist.py first' % opts.dir)
        return 1
    done, wl, order = load(opts.dir, opts.done)
    if opts.big:
        order = sorted(order, key=lambda f: -len(wl.get(f, ())))
    shown = 0
    printed = 0
    for f in order:
        if f in done or f not in wl:
            continue
        hits = [s for s in wl[f] if not opts.msg or opts.msg in s[2]]
        if not hits:
            continue
        try:
            lines = io.open(os.path.join(opts.repo, f), encoding='utf-8',
                            errors='replace').read().split('\n')
        except OSError:
            continue
        if opts.compact:
            for ln, kind, msg in sorted(hits):
                if 1 <= ln <= len(lines):
                    dec = full_decl(lines, ln) if opts.full \
                        else lines[ln - 1].strip()[:76]
                else:
                    dec = ''
                up = ''
                if ln >= 2 and lines[ln - 2].strip().startswith('//'):
                    up = '  ^up: %s' % lines[ln - 2].strip()[:40]
                print('%s\t%d\t%s\t%s%s' % (f, ln, msg, dec, up))
                printed += 1
                if opts.limit and printed >= opts.limit:
                    return 0
            shown += 1
            if shown >= opts.n:
                break
            continue
        print('==== %s  (%d)' % (f, len(hits)))
        for ln, kind, msg in sorted(hits):
            print('  %d\t%s\t%s' % (ln, kind, msg))
            if ln >= 2 and lines[ln - 2].strip():
                print('      up: %s' % lines[ln - 2].strip()[:88])
            if 1 <= ln <= len(lines):
                print('      dec: %s' % (full_decl(lines, ln) if opts.full
                                         else lines[ln - 1])[:88])
            printed += 1
            if opts.limit and printed >= opts.limit:
                return 0
        shown += 1
        if shown >= opts.n:
            break
    return 0


if __name__ == '__main__':
    sys.exit(main())
