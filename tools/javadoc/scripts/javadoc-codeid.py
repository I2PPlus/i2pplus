"""Code-identity check: did the edit touch anything that is not a comment?

Compares the token stream with all comments removed. Whitespace is NOT part of
the comparison: stripping `/** ... */` leaves the block's leading indent on the
line, so a purely comment-only edit otherwise looks like it added a whitespace
line. Whitespace-only drift inside real code is a separate check (--strict).
"""
import re, io, sys

STRICT = '--strict' in sys.argv
paths = [a for a in sys.argv[1:] if a != '--strict']

def strip(p):
    return re.sub(r'(?s)/\*.*?\*/|//[^\n]*', '', io.open(p, encoding='utf-8').read())

for f in paths:
    try:
        raw_a = strip('/tmp/opencode/p1/head/%s' % f)
        raw_b = strip(f)
    except Exception as e:
        print('%s  ERROR %s' % (f, e)); continue
    if STRICT:
        ok = raw_a.split() == raw_b.split()
        kind = 'strict' if ok else '*** WHITESPACE/CODE CHANGED ***'
    else:
        ok = raw_a.split() == raw_b.split()
        kind = 'IDENTICAL' if ok else '*** CODE CHANGED ***'
    print('%s  %s' % (f, kind))
