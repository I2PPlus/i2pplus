#!/usr/bin/env python3
"""Find detached javadoc blocks: a `/** ... */` followed by another one.

A javadoc block documents the next declaration. When the next thing after a
block is another block, the first one documents nothing at all - it is detached.
It happens when a block is written above an existing one instead of merged into
it, and the reader gets two descriptions for one member, the first of them
usually stale.

The check is deliberately narrow: blank lines between the two blocks are
allowed, anything else (a declaration, an annotation, a `//` comment, code)
means the first block is attached to something and is not reported.

`--all` covers the vendored trees as fully as our own code - they are published
by the same javadoc build, and a detached block reads as broken documentation
wherever it came from. `--no-vendored` narrows the run to our own sources.

    python3 tools/javadoc/scripts/javadoc-detached.py <file>...
    python3 tools/javadoc/scripts/javadoc-detached.py --all
    python3 tools/javadoc/scripts/javadoc-detached.py --all --no-vendored
"""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from padmodel import all_paths  # noqa: E402


def blocks(lines):
    """Yield (start, end) 1-based line numbers of every javadoc block.

    A block starts on a line whose stripped text opens with `/**` and ends on
    the first line at or after that which contains `*/`. A line inside a string
    literal is not tracked: a `/**` in a literal would have to close on a later
    line, and the pairs here are balanced by construction in Java sources.
    """
    i = 0
    n = len(lines)
    while i < n:
        if lines[i].lstrip().startswith('/**'):
            j = i
            while j < n and '*/' not in lines[j]:
                j += 1
            yield (i + 1, min(j, n - 1) + 1)
            i = j + 1
        else:
            i += 1


def scan(path):
    """Return [(line, next_doc_line)] for each detached javadoc block in path."""
    with open(path, encoding='utf-8', errors='replace') as f:
        lines = f.read().split('\n')
    out = []
    found = list(blocks(lines))
    for idx, (start, end) in enumerate(found):
        # `end` is 1-based, so the line after it is index `end`
        k = end
        while k < len(lines) and not lines[k].strip():
            k += 1
        if k >= len(lines):
            continue
        if lines[k].lstrip().startswith('/**'):
            nxt = found[idx + 1][0] if idx + 1 < len(found) else k + 1
            out.append((start, nxt))
    return out


def main(argv):
    if '--all' in argv:
        paths = all_paths(include_vendored='--no-vendored' not in argv)
    else:
        paths = [a for a in argv if not a.startswith('--')]
    if not paths:
        print(__doc__)
        return 2
    total = 0
    files = 0
    for p in paths:
        if not p.endswith('.java'):
            continue
        hits = scan(p)
        if hits:
            files += 1
        for ln, nxt in hits:
            total += 1
            print('%s:%d: detached javadoc block above the block at %d' % (p, ln, nxt))
    print('files with detached javadoc: %d   findings: %d' % (files, total))
    return 1 if total else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
