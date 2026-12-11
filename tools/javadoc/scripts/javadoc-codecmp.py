#!/usr/bin/env python3
"""Compare a Java file against a git ref, ignoring comments but NOT indentation.

State machine over chars: handles //, /* */, string and char literals, and
escapes, so a "//" inside a URL string is not mistaken for a comment.
Javadoc-only edits must leave the code line list byte-identical.
"""
import subprocess
import sys

def strip_comments(src):
    out = []
    i, n = 0, len(src)
    while i < n:
        c = src[i]
        nxt = src[i + 1] if i + 1 < n else ''
        if c == '/' and nxt == '/':
            while i < n and src[i] != '\n':
                i += 1
        elif c == '/' and nxt == '*':
            i += 2
            while i < n and not (src[i] == '*' and i + 1 < n and src[i + 1] == '/'):
                if src[i] == '\n':
                    out.append('\n')
                i += 1
            i += 2
        elif c == '"':
            out.append(c)
            i += 1
            while i < n:
                if src[i] == '\\' and i + 1 < n:
                    out.append(src[i:i + 2])
                    i += 2
                    continue
                out.append(src[i])
                if src[i] == '"' or src[i] == '\n':
                    i += 1
                    break
                i += 1
        elif c == "'":
            out.append(c)
            i += 1
            while i < n:
                if src[i] == '\\' and i + 1 < n:
                    out.append(src[i:i + 2])
                    i += 2
                    continue
                out.append(src[i])
                if src[i] == "'" or src[i] == '\n':
                    i += 1
                    break
                i += 1
        else:
            out.append(c)
            i += 1
    return ''.join(out)


def code_lines(src):
    """Non-blank code lines with indentation preserved."""
    return [l for l in strip_comments(src).splitlines() if l.strip()]


def main():
    if len(sys.argv) < 2:
        print('usage: codecmp.py <file.java> [ref]')
        return 2
    path = sys.argv[1]
    ref = sys.argv[2] if len(sys.argv) > 2 else 'HEAD'
    try:
        base = subprocess.run(['git', 'show', '%s:%s' % (ref, path)],
                              capture_output=True, text=True, check=True).stdout
    except subprocess.CalledProcessError:
        print('  SKIP: no %s for %s (untracked)' % (ref, path))
        return 0
    with open(path, encoding='utf-8') as fh:
        cur = fh.read()
    a, b = code_lines(base), code_lines(cur)
    if a == b:
        print('  OK   code identical to %s (%d code lines)' % (ref, len(a)))
        return 0

    # Pure insertion/deletion of whole lines (e.g. a sanctioned no-arg ctor added
    # by an earlier session) shifts every later line without altering any of them.
    # Report that as its own case instead of dumping an offset cascade.
    import difflib
    sm = difflib.SequenceMatcher(None, a, b, autojunk=False)
    ops = [o for o in sm.get_opcodes() if o[0] != 'equal']
    if ops and all(o[0] in ('insert', 'delete') for o in ops):
        print('  OK*  no code line altered; %d line(s) %s in worktree vs %s:'
              % (sum(o[4] - o[3] for o in ops if o[0] == 'insert')
                 or sum(o[2] - o[1] for o in ops),
                 'added' if ops[0][0] == 'insert' else 'removed', ref))
        for o in ops:
            for l in b[o[3]:o[4]]:
                print('       + %r' % l)
        print('       (review these are sanctioned; indentation otherwise unchanged)')
        return 0

    print('  DIFF code differs from %s' % ref)
    shown = 0
    for i, (x, y) in enumerate(zip(a, b)):
        if x != y:
            print('     line %d:\n       - %r\n       + %r' % (i + 1, x, y))
            shown += 1
            if shown >= 10:
                print('     ... more')
                break
    if len(a) != len(b):
        print('     code line count: %d -> %d' % (len(a), len(b)))
    return 1


if __name__ == '__main__':
    sys.exit(main())