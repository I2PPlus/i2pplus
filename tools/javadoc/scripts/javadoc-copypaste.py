#!/usr/bin/env python3
"""Flag copy-pasted tag descriptions across mismatched members.

A real bug this catches: `@return the executor, never null` attached to a method
returning a display String. The text is well-formed and passes every quality
check, because the defect is that it belongs to a DIFFERENT member.

Heuristic: a `@return` description seen on two or more methods whose return
types differ is almost certainly copy-paste, not a genuine shared description.
Same for `@param` text repeated across different parameter names is weaker, so
this reports only `@return`, and only where the return types disagree.

Run:  python3 tools/javadoc/scripts/javadoc-copypaste.py <files...>
      python3 tools/javadoc/scripts/javadoc-copypaste.py --all
Exit 0 when clean, 1 when findings.
"""
import os
import re
import sys

DESC = re.compile(r'^\s*\*\s*@return\s+(\S.*?)\s*(?:\{@link\s+\S+\s*\}\s*)?\.?\s*$')
SIGNATURE = re.compile(r'^\s*(?:public|protected|private|static|final|abstract|synchronized|native|strictfp|\s)*'
                       r'[\w.<>\[\],\s?]+?\s+(\w+)\s*\(([^)]*)\)')


def ret_type_after(lines, closer):
    """Return type of the declaration following a javadoc block."""
    for k in range(closer + 1, min(len(lines), closer + 8)):
        s = lines[k].strip()
        if not s or s.startswith(('*', '/*', '//')):
            continue
        if s.startswith(('@', '}')):
            continue
        # drop a trailing throws clause and any body brace
        s = s.split('{')[0].strip()
        s = re.sub(r'\bthrows\b.*$', '', s).strip()
        if not s.endswith(')') and '(' not in s:
            continue
        m = re.search(r'([\w.<>\[\],?]+)\s*[\w.]*\s*\(', s)
        return m.group(1) if m else None
    return None


def scan(path):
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
                rt = ret_type_after(lines, j)
                for k in range(i + 1, j):
                    m = DESC.match(lines[k])
                    if m:
                        out.append((k + 1, m.group(1), rt))
            i = j
        i += 1
    return out


def main():
    args = sys.argv[1:]
    if args and args[0] == '--all':
        paths = []
        for r in ['core/java/src', 'router/java/src', 'apps']:
            for dp, _dn, fn in os.walk(r):
                if '/test' in dp:
                    continue
                paths += [os.path.join(dp, f) for f in fn if f.endswith('.java')]
    else:
        paths = [a for a in args if not a.startswith('--')]
    import collections
    bytext = collections.defaultdict(list)
    for p in paths:
        for ln, desc, rt in scan(p):
            bytext[desc].append((p, ln, rt))
    bad = 0
    for desc, uses in sorted(bytext.items()):
        types = {u[2] for u in uses}
        if len(uses) > 1 and len(types) > 1:
            bad += len(uses)
            print('@return %r  -> %d uses across return types %s'
                  % (desc[:70], len(uses), sorted(t for t in types if t)))
            for p, ln, rt in uses[:6]:
                print('    %s:%d   returns %s' % (p, ln, rt))
    print('copy-paste suspects: %d' % bad)
    return 1 if bad else 0


if __name__ == '__main__':
    sys.exit(main())