#!/usr/bin/env python3
"""Check javadoc asterisk padding: the space run after each body `*`.

House rule: ONE space after the `*` - ` * text`. The pad is a property of the
block, not of one line, because the run after the `*` carries both the pad and
content indentation. The model - and the fixer that mirrors it - lives in
padmodel.py; read that first.

  * a block whose minimum run is 2+ is two-spaced THROUGHOUT: every body line
    at 2+ is reported as `block`, and the fix shifts each down by exactly one
    space, which keeps nested lists and hanging paragraphs aligned;
  * a block whose minimum run is 1 has a one-space prose column: a body line at
    exactly 2 is a stray pad, reported as `prose` or `tag`;
  * anything deeper than that is alignment - the interior of a `<pre> ... </pre>`
    verbatim block, a wrapped tag description lined up under its own description
    column, a line continued under a `- ` bullet, a line indented inside an open
    HTML element, a deliberately indented paragraph - and is not a defect;
  * vendored / third-party code keeps its upstream style and is skipped by --all.

    python3 tools/javadoc/scripts/javadoc-pad.py <file>...
    python3 tools/javadoc/scripts/javadoc-pad.py --all
    python3 tools/javadoc/scripts/javadoc-pad.py --all --vendored
"""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from padmodel import all_paths, scan  # noqa: E402


def main(argv):
    if '--all' in argv:
        paths = all_paths(include_vendored='--vendored' in argv)
    else:
        paths = [a for a in argv if not a.startswith('--')]
    if not paths:
        print(__doc__)
        return 2
    total = 0
    files = 0
    kinds = {}
    for p in paths:
        if not p.endswith('.java'):
            continue
        hits = scan(p)
        if hits:
            files += 1
        for ln, kind, text in hits:
            total += 1
            kinds[kind] = kinds.get(kind, 0) + 1
            print('%s:%d: extra space before %s: %s' % (p, ln, kind, text))
    print('files with asterisk padding defects: %d   findings: %d   %s'
          % (files, total, ' * '.join('%s: %d' % kv for kv in sorted(kinds.items()))))
    return 1 if total else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
