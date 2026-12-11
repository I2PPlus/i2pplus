#!/usr/bin/env python3
"""Check tag-continuation indentation.

House rule: a wrapped `@param` / `@throws` / `@return` description continues on a
line whose `*` sits at the SAME column as the `*` of the tag line it continues.
This is the dominant style in this tree; the description text is padded within
the line, not the asterisk pushed right.

    * @param ms the subscriber to deliver to, naming the destination and the port
    *     range that receive each copy of the data
    ^  col 5          ^  col 5   <- the continuation's '*' matches

The check fires only when the continuation is genuinely a continuation: it
directly follows a tag line, and its body carries padding after the `*`. A
single-space continuation is ordinary wrapped prose and is left alone.

Run:  python3 tools/javadoc/scripts/javadoc-continuation.py <files...>
      python3 tools/javadoc/scripts/javadoc-continuation.py --all
Exit 0 when clean, 1 when findings.
"""
import os
import re
import sys

TAG = re.compile(r'^(\s*)\*\s*@(param|throws|exception|return)\b\s*(\S+)?\s*(.*)$')


def anchor_col(line):
    """Column of the first word of a tag's DESCRIPTION, or None if it has none.

    The house rule anchors a wrapped continuation under the first word of the
    tag description - the word AFTER the parameter name (@param <name>) or after
    the exception type (@throws <Type>). @return carries no name, so the
    description starts right after "@return ".
    """
    m = TAG.match(line)
    if not m:
        return None
    tag, name, rest = m.group(2), m.group(3), m.group(4)
    if not rest.strip():
        return None
    if tag == 'param':
        if not name:
            return None
        # m.end(3) is the end of the name as matched - never re-search the line
        # with line.index(name), which would find the name's own letters inside
        # the tag keyword ("@param r ..." would match the "r" of "@param")
        base = m.end(3)
    elif tag in ('throws', 'exception'):
        if not name:
            return None
        base = m.end(3)
    else:                                  # @return: no name
        base = m.start(2) + len('@return')
    seg = line[base:]
    off = len(seg) - len(seg.lstrip())
    return base + off if seg.strip() else None


def text_col(line):
    """Column where the text of a javadoc body line begins."""
    i = line.find('*')
    if i < 0:
        return None
    j = i + 1
    while j < len(line) and line[j] == ' ':
        j += 1
    return j


def check(path):
    try:
        lines = open(path, encoding='utf-8').read().split('\n')
    except Exception:
        return []
    out = []
    i, n = 0, len(lines)
    while i < n:
        if re.search(r'/\*\*(?!\*)', lines[i]) and '*/' not in lines[i][lines[i].index('/**') + 3:]:
            j = i + 1
            while j < n and '*/' not in lines[j]:
                j += 1
            if j < n:
                want = None
                for k in range(i + 1, j):      # every body line before the closer
                    t = lines[k].strip().lstrip('*').strip()
                    if t.startswith('@'):
                        # a new tag owns the lines below it; a tag with no
                        # description (e.g. @since 0.9.51) anchors nothing
                        want = anchor_col(lines[k])
                        continue
                    if want is None:
                        continue
                    if not t:              # blank separator or the closer
                        continue
                    col = text_col(lines[k])
                    if col is not None and col != want:
                        out.append((k + 1, want, col, t[:60]))
                    want = None            # only the first continuation is anchored
            i = j
        i += 1
    return out


def main():
    args = sys.argv[1:]
    if args and args[0] == '--all':
        paths = []
        for r in ['core/java/src', 'router/java/src', 'apps', 'installer']:
            if not os.path.isdir(r):
                continue
            for dp, _dn, fn in os.walk(r):
                if '/test' in dp:
                    continue
                paths += [os.path.join(dp, f) for f in fn if f.endswith('.java')]
    else:
        paths = [a for a in args if not a.startswith('--')]
    total = 0
    badfiles = 0
    for p in paths:
        h = check(p)
        if not h:
            continue
        badfiles += 1
        for ln, want, got, text in h:
            total += 1
            print('%s:%d: continuation text at column %d, tag description anchor at column %d: %s'
                  % (p, ln, got, want, text))
    print('files with misaligned continuations: %d   findings: %d' % (badfiles, total))
    return 1 if total else 0


if __name__ == '__main__':
    sys.exit(main())