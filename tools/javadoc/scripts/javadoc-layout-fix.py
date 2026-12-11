#!/usr/bin/env python3
"""Repair javadoc block layout: opener, closer, and star-column drift.

Dry-run by default; `--fix` writes. Every repair is line-preserving: no javadoc
text is added, removed or reworded, only re-laid-out.

  opener-inline : /** text          ->  /**        / * text
  closer-inline : * text */         ->  * text     / */
  star drift    : body line at the wrong asterisk column -> moved to the block's
                  dominant column
"""
import re
import sys
import collections

STYLE_ONLY = re.compile(r'^\s*\*(.*?)\s*\*/\s*$')


def find_blocks(lines):
    """[(opener_idx, closer_idx)] for multi-line javadoc blocks."""
    out, i, n = [], 0, len(lines)
    while i < n:
        if re.search(r'/\*\*(?!\*)', lines[i]):
            if '*/' in lines[i][lines[i].index('/**') + 3:]:
                i += 1
                continue
            j = i + 1
            while j < n and '*/' not in lines[j]:
                j += 1
            if j < n:
                out.append((i, j))
                i = j + 1
                continue
        i += 1
    return out


def repair(text):
    lines = text.split('\n')
    repairs = 0

    # 1. opener-inline and closer-inline
    for _ in range(4):                       # a few passes as columns settle
        changed = 0
        for s, e in find_blocks(lines):
            body = lines[s + 1:e] if e > s + 1 else []
            cols = [len(lines[k]) - len(lines[k].lstrip())
                    for k in range(s + 1, e) if lines[k].strip().startswith('*')]
            star = collections.Counter(cols).most_common(1)[0][0] if cols else 0
            m = re.match(r'^(\s*)/\*\*\s+(\S.*?)\s*$', lines[s])
            if m and body:
                ind, first = m.group(1), m.group(2)
                if not first.endswith('*/'):
                    lines[s:s + 1] = [ind + '/**', ' ' * star + '* ' + first]
                    e += 1
                    changed += 1
                    continue
            if e > s + 1:
                m = STYLE_ONLY.match(lines[e])
                if m and m.group(1).strip():
                    ind, rest = m.group(1), m.group(1).strip()
                    tail = re.search(r'\s+(@since\b.*)$', rest)
                    body_txt = rest[:tail.start()].strip() if tail else rest
                    new = [' ' * star + '* ' + body_txt]
                    if tail:
                        new.append(' ' * star + '* ' + tail.group(1).strip())
                    new.append(' ' * star + '*/')
                    lines[e:e + 1] = new
                    changed += 1
        repairs += changed
        if not changed:
            break

    # 2. asterisk-column drift
    for s, e in find_blocks(lines):
        cols = [len(lines[k]) - len(lines[k].lstrip())
                for k in range(s + 1, e) if lines[k].strip().startswith('*')]
        if not cols:
            continue
        want = collections.Counter(cols).most_common(1)[0][0]
        for k in range(s + 1, e + 1):
            if not lines[k].strip().startswith('*'):
                continue
            got = len(lines[k]) - len(lines[k].lstrip())
            if got != want:
                lines[k] = ' ' * want + lines[k].strip()
                repairs += 1
    return '\n'.join(lines), repairs


def main():
    fix = '--fix' in sys.argv
    paths = [a for a in sys.argv[1:] if a != '--fix']
    total = 0
    for p in paths:
        src = open(p, encoding='utf-8').read()
        new, n = repair(src)
        if not n:
            continue
        total += n
        print('%s: %d repair(s)' % (p, n))
        if fix:
            open(p, 'w', encoding='utf-8').write(new)
    print('TOTAL %d repair(s) %s' % (total, 'written' if fix else 'DRY RUN'))
    return 0


if __name__ == '__main__':
    sys.exit(main())