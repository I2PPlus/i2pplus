#!/usr/bin/env python3
"""Split an inline javadoc opener onto its own line.

Pattern handled (multi-line block only):

      /** Text here
       *
       * @return x
       */

becomes

      /**
       * Text here
       *
       * @return x
       */

Single-line blocks (`/** foo */`) are left alone: the house rule only separates
opener/closer when the block spans more than one line. The body column is taken
from the following line's asterisk, so the block's own indentation is preserved.
"""
import re
import sys


def convert(text, path):
    lines = text.split('\n')
    out = []
    i = 0
    n = len(lines)
    changed = 0
    while i < n:
        line = lines[i]
        m = re.match(r'^(\s*)/\*\*\s+(\S.*?)\s*$', line)
        if not m:
            out.append(line)
            i += 1
            continue
        indent, first = m.group(1), m.group(2)
        # Is this really a javadoc block? Find the closer.
        j = i + 1
        closer = None
        while j < n and j < i + 200:
            if '*/' in lines[j]:
                closer = j
                break
            j += 1
        if closer is None or closer == i:
            out.append(line)          # single-line block: leave it
            i += 1
            continue
        # Body column = asterisk column of the next body line.
        nxt = lines[i + 1] if i + 1 < n else ''
        am = re.match(r'^(\s*)\*', nxt)
        if not am:
            out.append(line)
            i += 1
            continue
        body_col = am.group(1)
        # Refuse if the block has no room for a sensible indent relationship.
        if len(body_col) < len(indent):
            out.append(line)
            i += 1
            continue
        out.append(indent + '/**')
        out.append(body_col + '* ' + first)
        changed += 1
        i += 1
    return '\n'.join(out), changed


def main():
    apply = '--apply' in sys.argv
    paths = [a for a in sys.argv[1:] if a != '--apply']
    total = 0
    for p in paths:
        src = open(p, encoding='utf-8').read()
        new, k = convert(src, p)
        if not k:
            continue
        total += k
        print('%s: %d block(s)' % (p, k))
        if apply:
            open(p, 'w', encoding='utf-8').write(new)
    print('TOTAL %d block(s) %s' % (total, 'written' if apply else 'DRY RUN'))
    return 0


if __name__ == '__main__':
    sys.exit(main())