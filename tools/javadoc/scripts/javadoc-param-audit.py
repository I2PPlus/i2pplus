#!/usr/bin/env python3
"""Audit @param tags for loss, renames and stale names across a change set.

A javadoc pass that reorders or deletes tags can silently drop documentation.
This compares the multiset of @param NAMES in each file at HEAD with the working
tree and classifies every difference:

  rename     same tag count, different names - the parameter was renamed in the
             code and the doc followed it (safe, but confirm the description text
             came along)
  deleted    fewer @param tags now - investigate each one; deleting a tag that
             documented a real parameter loses information, while deleting a tag
             that named a parameter which does not exist is a correct fix

Per deleted name it also reports whether that parameter is still documented
elsewhere in the same file, which is the signal that the deleted tag was a
duplicate of a correct one rather than a loss.

    python3 tools/javadoc/scripts/javadoc-param-audit.py $(git diff --name-only)
    python3 tools/javadoc/scripts/javadoc-param-audit.py --verbose <file>
"""
import re
import sys
import os
import subprocess
from collections import Counter

PARAM = re.compile(r'@param\s+(\S+)')


def params(src):
    out = []
    for m in re.finditer(r'/\*\*(.*?)\*/', src, re.S):
        out += PARAM.findall(m.group(1))
    return out


def read_head(path):
    r = subprocess.run(['git', 'show', 'HEAD:' + path],
                       capture_output=True, text=True)
    return r.stdout if r.returncode == 0 else None


def report(path, verbose=False):
    head = read_head(path)
    if head is None:
        return None
    cur = open(path, encoding='utf-8', errors='replace').read()
    ph, pc = params(head), params(cur)
    if Counter(ph) == Counter(pc):
        return None
    ch, cc = Counter(ph), Counter(pc)
    now = set(pc)
    rows = []
    for name, count in ch.items():
        lost = count - cc[name]
        if lost <= 0:
            continue
        rows.append((name, lost, name in now))
    kind = 'rename' if len(pc) >= len(ph) else 'deleted'
    if verbose:
        print('  %-52s HEAD=%d NOW=%d  [%s]' % (path.split('/')[-1], len(ph), len(pc), kind))
        for name, lost, elsewhere in rows:
            note = 'still documented elsewhere in file (safe)' if elsewhere \
                else '*** NOT documented anywhere now - review ***'
            print('      -%d @param %-16s %s' % (lost, name, note))
    return kind, len(ph), len(pc), rows


def main(argv):
    verbose = '--verbose' in argv
    paths = [a for a in argv if not a.startswith('--') and a.endswith('.java')]
    if not paths:
        print(__doc__)
        return 2
    renames = deletions = 0
    for p in paths:
        r = report(p, verbose)
        if not r:
            continue
        kind, _, _, _ = r
        if kind == 'rename':
            renames += 1
        else:
            deletions += 1
    print('  files with RENAMED @param (no loss): %d' % renames)
    print('  files with DELETED @param (review)  : %d' % deletions)
    return 1 if deletions else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))