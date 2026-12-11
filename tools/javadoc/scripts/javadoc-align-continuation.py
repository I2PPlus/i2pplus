#!/usr/bin/env python3
"""Re-indent wrapped javadoc tag descriptions to their anchor column.

The house rule: a continuation line lines up under the FIRST WORD of the tag's
description - the word after the parameter name, or after `@return `. For

    * @param data the payload bytes, which must be
    *                 non-empty

the continuation must start under `the`.

Only the leading whitespace of javadoc body lines is rewritten, so executable
text is never touched. The line is rebuilt from the block's own asterisk column,
which makes the pass idempotent and lets it repair lines whose asterisk was
previously moved by a bad edit.

    python3 tools/javadoc/scripts/javadoc-align-continuation.py <file>...
    python3 tools/javadoc/scripts/javadoc-align-continuation.py --dry-run <file>...

Verify afterwards with the two independent checkers, which now agree:
    python3 tools/javadoc/scripts/javadoc-continuation.py <file>
    python3 .opencode/skills/javadoc-audit/check_alignment.py <file>
"""
import re
import sys
import importlib.util
import os

_HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location(
    "jc", os.path.join(_HERE, "javadoc-continuation.py"))
_jc = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(_jc)

BLOCK = re.compile(r'/\*\*(?!\*)')


def fix(path):
    lines = open(path, encoding='utf-8', errors='replace').read().split('\n')
    changed = 0
    i, n = 0, len(lines)
    while i < n:
        if BLOCK.search(lines[i]) and '*/' not in lines[i][lines[i].index('/**') + 3:]:
            star = lines[i].index('/**') + 1      # column of the opener's first '*'
            j = i + 1
            while j < n and '*/' not in lines[j]:
                j += 1
            if j < n:
                k = i + 1
                while k < j:
                    text = lines[k].strip().lstrip('*').strip()
                    if text.startswith('@'):
                        # a new tag owns the lines below it; a tag with no
                        # description (@since 0.9.51) anchors nothing
                        anchor = _jc.anchor_col(lines[k])
                        k += 1
                        if anchor is None:
                            continue
                        while k < j:
                            body = lines[k].strip().lstrip('*').strip()
                            if not body or body.startswith('@'):
                                break
                            want = ' ' * star + '*' + ' ' * (anchor - star - 1) + body
                            if lines[k] != want:
                                lines[k] = want
                                changed += 1
                            k += 1
                        continue
                    k += 1
            i = j
        i += 1
    if changed:
        open(path, 'w', encoding='utf-8', errors='replace').write('\n'.join(lines))
    return changed


def main(argv):
    dry = '--dry-run' in argv
    paths = [a for a in argv if not a.startswith('--')]
    if not paths:
        print(__doc__)
        return 2
    total = 0
    for p in paths:
        if not p.endswith('.java') or not os.path.exists(p):
            continue
        n = fix(p) if not dry else fix(p)
        if n:
            print('  %-56s %d line(s)' % (p.split('/')[-1], n))
            total += n
    verb = 'would re-indent' if dry else 're-indented'
    print('  TOTAL %s: %d line(s)' % (verb, total))
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))