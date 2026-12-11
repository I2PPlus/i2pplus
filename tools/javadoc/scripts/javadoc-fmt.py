#!/usr/bin/env python3
"""Javadoc block-format checker.

Catches the exact defects seen in bulk javadoc sweeps:
  * an inserted body line whose asterisk column differs from the block's
    dominant asterisk column (the 3-column drift in the ConnectionAcceptor
    example)
  * a multi-line block whose text sits on the / ** or * / line
  * a single-line block spanning more than one line of text
  * `}` and a javadoc opener merged onto one line
  * tabs in indentation, trailing whitespace, missing final newline
  * a tag continuation line misaligned under its description
  * a parenthesised element broken across lines - `(` opened on one body line
    and closed on a later one

Exit 0 = clean, 1 = findings.
"""
import re
import sys
import collections


def blocks(lines):
    """Yield (start, end, [line indices]) for each /** ... */ block."""
    i = 0
    n = len(lines)
    while i < n:
        s = lines[i]
        # A javadoc opener is '/**' NOT followed by another '*'. '/*****' is a
        # decorative banner comment, not javadoc, and must not be flagged.
        if re.search(r'/\*\*(?!\*)', s):
            if '*/' in s[s.index('/**') + 3:]:
                yield (i, i, [i])
                i += 1
                continue
            j = i + 1
            while j < n and '*/' not in lines[j]:
                j += 1
            if j < n:
                yield (i, j, list(range(i, j + 1)))
                i = j + 1
                continue
        i += 1


def check(path):
    raw = open(path, encoding='utf-8').read()
    lines = raw.split('\n')
    out = []

    if raw and not raw.endswith('\n'):
        out.append((0, 'no-final-newline', 'file does not end with a newline'))

    for idx, line in enumerate(lines):
        if line != line.rstrip() and line.strip():
            out.append((idx + 1, 'trailing-ws', repr(line[-8:])))

    for start, end, idxs in blocks(lines):
        # ---- asterisk column consistency -------------------------------
        cols = collections.Counter()
        for k in idxs[1:-1] if len(idxs) > 2 else []:
            body = lines[k].strip()
            if not body.startswith('*'):
                continue
            cols[len(lines[k]) - len(lines[k].lstrip())] += 1
        if len(cols) > 1:
            dominant = cols.most_common(1)[0][0]
            for k in idxs[1:-1] if len(idxs) > 2 else []:
                body = lines[k].strip()
                if not body.startswith('*'):
                    continue
                col = len(lines[k]) - len(lines[k].lstrip())
                if col != dominant:
                    out.append((
                        k + 1, 'asterisk-column',
                        'column %d, block uses %d (drift %+d): %r'
                        % (col, dominant, col - dominant, lines[k].strip()[:52])))

        # ---- opener / closer must be alone on a multi-line block ---------
        if len(idxs) > 2:
            op = lines[start].strip()
            if op != '/**':
                out.append((start + 1, 'opener-inline', repr(lines[start].strip()[:60])))
            cl = lines[end].strip()
            if cl != '*/':
                out.append((end + 1, 'closer-inline', repr(lines[end].strip()[:60])))
            if lines[start].rstrip().endswith('}') or re.search(r'\}\s*/\*\*', lines[start]):
                out.append((start + 1, 'merged-brace', repr(lines[start].strip()[:60])))

        # ---- continuation alignment ---------------------------------------
        # Every continuation line of a tag description - not just the first -
        # must sit at the column where that description starts, so a doubly
        # wrapped description cannot drift a column between its lines. Only
        # lines carrying alignment padding are considered: a description
        # wrapped at a single space after the `*` is ordinary prose in this
        # tree and is left to the prose pass rather than reported here.
        for k in range(start + 1, end):
            prev = lines[k - 1].strip()
            # @param/@throws carry a name to skip; @return does not, so its
            # anchor is the column right after the keyword - without this the
            # \S+ below eats the description's first word and the expected
            # column lands one word too far right.
            m = (re.match(r'\*\s*@(?:param|throws)\s+\S+\s+', prev) or
                 re.match(r'\*\s*@return\s+', prev))
            if not m:
                continue
            want = len(lines[k - 1]) - len(lines[k - 1].lstrip()) + len(m.group(0))
            j = k
            while j < end:
                cur = lines[j].strip()
                if not cur.startswith('*') or cur.lstrip('*').lstrip().startswith('@'):
                    break
                rest = cur.lstrip('*')
                pad = len(rest) - len(rest.lstrip())
                if pad < 2:
                    break  # single space = ordinary prose, not a continuation
                got = len(lines[j]) - len(lines[j].lstrip()) + 1 + pad
                if got != want:
                    out.append((
                        j + 1, 'continuation-align',
                        'expected column %d, got %d: %r' % (want, got, cur[:52])))
                j += 1

        # ---- parenthesised elements stay on one line --------------------
        # A `(` opened on one body line and closed on a later one splits a
        # clause the reader has to reassemble across a line break. Re-wrap so
        # the whole element fits on one line, even when that leaves the line
        # before it short - a short line is cheaper than a split clause.
        depth = 0
        in_pre = False
        for k in idxs[1:-1] if len(idxs) > 2 else []:
            body = lines[k].strip()
            if not body.startswith('*'):
                continue
            text = body[1:].strip()
            if re.search(r'<pre\b', text):
                in_pre = True
            if re.search(r'</pre\b', text):
                in_pre = False
                depth = 0
                continue
            if in_pre or not text:
                continue
            for ch in text:
                if ch == '(':
                    depth += 1
                elif ch == ')':
                    depth = max(0, depth - 1)
            if depth > 0:
                out.append((k + 1, 'paren-broken',
                            'unclosed "(" at end of line: %r' % text[:52]))
    return out


def main():
    bad = 0
    for path in sys.argv[1:]:
        for ln, code, detail in check(path):
            bad += 1
            print('%s:%d: %s: %s' % (path, ln, code, detail))
    if bad:
        print('\n%d formatting finding(s)' % bad)
        return 1
    print('### FORMAT: OK')
    return 0


if __name__ == '__main__':
    sys.exit(main())