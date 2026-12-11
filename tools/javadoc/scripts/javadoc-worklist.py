#!/usr/bin/env python3
"""Turn a doclint run log into a worklist the sweep tools can walk.

Reads the fork's run.log (or any javadoc log in the same `<file>:<line>:
warning|error: <message>` shape) and writes three files into a work directory:

  worklist.tsv   file, line, kind, message - sorted by file then line
  files.tsv      finding count, file - ascending, so a grind banks whole small
                 files early and the tree stays correct as it goes
  open.txt       the files that still have findings, sorted
  state.txt      totals plus the category counts, to compare across runs

    python3 tools/javadoc/scripts/javadoc-worklist.py [--log run.log] [--dir DIR]
"""
import argparse
import collections
import os
import re
import sys
import tempfile

# javadoc-fork.py writes its log under the tree's build.root, which defaults to
# ${java.io.tmpdir}/build-i2p
DEFAULT_LOG = os.path.join(tempfile.gettempdir(), 'build-i2p', 'javadoc-fork',
                           'run.log')
DEFAULT_DIR = os.path.join(tempfile.gettempdir(), 'javadoc-worklist')
REPO = os.path.dirname(os.path.dirname(os.path.dirname(
        os.path.dirname(os.path.abspath(__file__)))))

FINDING = re.compile(r'^\s*(\S+\.java):(\d+): (error|warning): (.*)$')


def parse(log_path, repo=REPO):
    """Every finding in the log, as (repo-relative file, line, kind, message)."""
    rows = []
    with open(log_path, encoding='utf-8', errors='replace') as handle:
        for line in handle:
            m = FINDING.match(line)
            if m:
                path = m.group(1)
                if path.startswith(repo + os.sep):
                    path = path[len(repo) + 1:]
                rows.append((path, int(m.group(2)), m.group(3), m.group(4)))
    return rows


def write(rows, out_dir):
    """Write the four worklist files. Returns the summary text."""
    byfile = collections.defaultdict(list)
    for f, ln, kind, msg in rows:
        byfile[f].append((ln, kind, msg))
    if not os.path.isdir(out_dir):
        os.makedirs(out_dir)
    with open(os.path.join(out_dir, 'worklist.tsv'), 'w', encoding='utf-8') as o:
        for f in sorted(byfile):
            for ln, kind, msg in sorted(byfile[f]):
                o.write('%s\t%d\t%s\t%s\n' % (f, ln, kind, msg))
    with open(os.path.join(out_dir, 'files.tsv'), 'w', encoding='utf-8') as o:
        for f, v in sorted(byfile.items(), key=lambda x: (len(x[1]), x[0])):
            o.write('%d\t%s\n' % (len(v), f))
    with open(os.path.join(out_dir, 'open.txt'), 'w', encoding='utf-8') as o:
        for f in sorted(byfile):
            o.write(f + '\n')
    cats = collections.Counter(m for _, _, _, m in rows)
    errs = sum(1 for r in rows if r[2] == 'error')
    lines = ['findings %d  errors %d  files %d'
             % (len(rows), errs, len(byfile))]
    for m, n in cats.most_common(15):
        lines.append('  %6d  %s' % (n, m))
    summary = '\n'.join(lines) + '\n'
    with open(os.path.join(out_dir, 'state.txt'), 'w', encoding='utf-8') as o:
        o.write(summary)
    return summary


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument('--log', default=DEFAULT_LOG, help='doclint log to read')
    ap.add_argument('--dir', default=DEFAULT_DIR, help='work directory to write')
    opts = ap.parse_args(argv)
    if not os.path.exists(opts.log):
        print('no such log: %s' % opts.log)
        return 1
    sys.stdout.write(write(parse(opts.log), opts.dir))
    return 0


if __name__ == '__main__':
    sys.exit(main())
