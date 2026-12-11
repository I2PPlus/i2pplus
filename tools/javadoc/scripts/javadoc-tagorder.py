#!/usr/bin/env python3
"""Javadoc tag-order checker and fixer.

House rule: within one javadoc block the tags run

    @param (in method-signature order) -> @return -> @throws -> @since

Anything else is out of order. This script reports blocks that violate it
(`--check`, the default) and rewrites them (`--fix`).

Reordering is comment-only: the tag lines and their continuation lines are
moved as whole units, never rewritten, and the `*` column of every moved line
is preserved exactly. The main description and any untagged prose lines stay
where they are, above the tag block.
"""
import re
import sys

ORDER = {'param': 0, 'return': 1, 'throws': 2, 'since': 3}


def blocks(lines):
    i, n = 0, len(lines)
    while i < n:
        if re.search(r'/\*\*(?!\*)', lines[i]):
            if '*/' in lines[i][lines[i].index('/**') + 3:]:
                i += 1
                continue
            j = i + 1
            while j < n and '*/' not in lines[j]:
                j += 1
            if j < n:
                yield (i, j)
                i = j + 1
                continue
        i += 1


def param_order(decl):
    """Parameter names in signature order, or None if not parseable."""
    m = re.search(r'\(([^)]*)\)', decl)
    if not m:
        return None
    raw = m.group(1).strip()
    if not raw:
        return []
    out = []
    for part in re.split(r',(?![^<>]*>)', raw):
        part = part.strip()
        if not part:
            continue
        pm = re.match(r'.*?(\w+)\s*(\[\s*\])*\s*$', part)
        if pm:
            out.append(pm.group(1))
    return out


def tag_groups(lines, start, end):
    """[(kind, [line indices])] for the tag section of a block."""
    groups, cur = [], None
    for k in range(start + 1, end):
        body = lines[k].strip()
        if not body.startswith('*'):
            continue
        m = re.match(r'\*\s*@(\w+)\b', body)
        if m and m.group(1) in ORDER:
            if cur:
                groups.append(cur)
            cur = (m.group(1), [k])
        elif cur:
            cur[1].append(k)          # continuation of the current tag
    if cur:
        groups.append(cur)
    return groups


def decl_after(lines, end):
    for k in range(end + 1, min(len(lines), end + 12)):
        s = lines[k].strip()
        if s and not s.startswith(('*', '/*', '//')):
            return s
    return ''


def analyse(path):
    lines = open(path, encoding='utf-8').read().split('\n')
    fixes = []
    for start, end in blocks(lines):
        groups = tag_groups(lines, start, end)
        if len(groups) < 2:
            continue
        kinds = [g[0] for g in groups]
        sig = param_order(decl_after(lines, end))

        def sortkey(g):
            kind, idxs = g
            base = ORDER[kind]
            if kind == 'param' and sig:
                m = re.match(r'\*\s*@param\s+(\w+)', lines[idxs[0]].strip())
                name = m.group(1) if m else None
                pos = sig.index(name) if name in sig else len(sig)
                return (base, pos)
            return (base, 0)

        want = sorted(groups, key=sortkey)
        if [g[0] for g in want] != kinds:
            fixes.append((start, end, groups, want))
    return lines, fixes


def apply_fix(lines, start, end, groups, want):
    """Move whole tag groups into house order, preserving every line verbatim.

    Rebuilds the tag region as a fresh list and splices it back in ONCE. An
    earlier version assigned and inserted while walking a mutating index, which
    duplicated tag lines; nothing here mutates `lines` until the final splice.
    """
    involved = sorted({i for _, idxs in groups for i in idxs})
    if not involved:
        return lines, False
    lo, hi = involved[0], involved[-1]
    if involved != list(range(lo, hi + 1)):
        return lines, False           # tag block is not one unbroken run
    unit = []
    for _kind, idxs in want:
        unit.extend(lines[i] for i in idxs)
    if len(unit) != hi - lo + 1:
        return lines, False           # nothing dropped or added
    return lines[:lo] + unit + lines[hi + 1:], True


def main():
    fix = '--fix' in sys.argv
    paths = [a for a in sys.argv[1:] if not a.startswith('--')]
    total = 0
    for p in paths:
        lines, fixes = analyse(p)
        if not fixes:
            continue
        for (start, end, groups, want) in fixes:
            kinds = [g[0] for g in groups]
            print('%s:%d  %s -> %s' % (p, start + 1,
                                       ' '.join(kinds),
                                       ' '.join(g[0] for g in want)))
            total += 1
        if fix:
            # apply back-to-front so earlier line numbers stay valid
            written = 0
            for (start, end, groups, want) in reversed(fixes):
                lines, ok = apply_fix(lines, start, end, groups, want)
                if ok:
                    written += 1
                else:
                    print('   skipped (tag block not contiguous)')
            if written:
                open(p, 'w', encoding='utf-8').write('\n'.join(lines))
    print('TOTAL %d block(s) %s' % (total, 'fixed' if fix else 'DRY RUN'))
    return 0


if __name__ == '__main__':
    sys.exit(main())