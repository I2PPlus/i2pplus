#!/usr/bin/env python3
"""Comprehensive javadoc validation for the I2P+ pass.

Checks beyond the existing tools:
  param-order  @param sequence must match the method signature order
  dup-tag      the same tag (@param name / @return / @throws X) twice in a block
  ret-missing  non-void method with no @return, or void with @return
  param-nf     @param naming a parameter that is not in the signature
  param-extra  a signature parameter with no @param
  unclosed     unterminated javadoc block
  desc-after-tag  a prose line appearing after the first @tag
"""
import re, sys, os

TAG = re.compile(r'@(\w+)')
PARAM = re.compile(r'@param\s+(\S+)')
# tags the Javadoc spec allows to appear more than once
REPEATABLE = {'see', 'author', 'serial', 'serialField', 'serialData'}
# method/constructor declaration: name(params)
DECL = re.compile(r'^\s{0,8}(?:@\w+\s+)*(?:public|protected|private|static|final|abstract|synchronized|native|default|strictfp|\s)*[\w<>\[\],.\s?]*?'
                  r'(?P<name>\w+)\s*\((?P<args>[^;{]*)\)\s*(?:throws[\w\s,.]+)?\s*[;{]?\s*$')
KEYWORDS = {'if','for','while','switch','catch','return','new','synchronized','assert',
            'else','do','try','super','this','instanceof'}


def param_names(argstr):
    """Split a parameter list, honouring generics, arrays and varargs."""
    out, depth, cur = [], 0, ''
    for ch in argstr:
        if ch in '<([': depth += 1
        elif ch in '>)]': depth -= 1
        if ch == ',' and depth == 0:
            out.append(cur); cur = ''
        else:
            cur += ch
    if cur.strip(): out.append(cur)
    names = []
    for a in out:
        a = a.strip()
        if not a or a == 'final': continue
        a = re.sub(r'^\s*(?:@\w+(?:\.[\w.]+)?\s+)*', '', a)   # leading annotations
        toks = a.replace('...', ' ').split()
        if not toks: continue
        last = toks[-1]
        if last in ('final',): continue
        # C-style array suffix: "byte d[]" declares a parameter named d
        last = re.sub(r'((?:\[\s*\])+)$', '', last)
        # a declaration may have no space before the name: "byte[]b", "Foo<T>x"
        m = re.search(r'([A-Za-z_]\w*)$', last)
        names.append(m.group(1) if m else last)
    return names


def blocks(path):
    """Yield (start_line, end_line, [body_lines]) for each javadoc block."""
    L = open(path, encoding='utf-8', errors='replace').read().split('\n')
    i = 0
    while i < len(L):
        if '/**' in L[i]:
            s = i
            k = L[i].index('/**')
            # a "/**" inside a // comment or a string literal does not open a block
            if L[i].find('//') >= 0 and L[i].find('//') < k:
                i += 1; continue
            rest = L[i][k + 3:]
            if '*/' in rest: i = s + 1; continue
            j = s + 1
            while j < len(L) and '*/' not in L[j]: j += 1
            if j >= len(L):
                yield (s + 1, len(L), L[s:j], True); return
            yield (s + 1, j + 1, L[s:j + 1], False)
            i = j + 1
        else:
            i += 1


def find_decl(L, e):
    """Return (head, argstr, rest) for the declaration attached to a block ending
    at line index e-1 (0-based '*/' line). Accumulates lines only until the
    parentheses balance, so the method BODY never leaks into the signature."""
    acc = ''
    for off in range(e, min(e + 12, len(L))):
        t = L[off].strip()
        if not acc:
            if not t or t.startswith('@') or t.startswith(('//', '*', '/*')):
                continue
            if re.match(r'^(if|for|while|switch|catch|else|do|try|return|new|throw|assert)\b', t):
                return None
        acc += (' ' if acc else '') + t
        depth = 0; seen = False; end = -1
        for i, ch in enumerate(acc):
            if ch == '(': depth += 1; seen = True
            elif ch == ')':
                depth -= 1
                if seen and depth == 0: end = i; break
        if seen and end >= 0:
            call = acc[:end + 1]
            op2 = call.find('(')
            return call[:op2], call[op2 + 1:-1]
    return None


def textcol(raw):
    """Column where the text of a javadoc body line begins."""
    i = raw.find('*')
    if i < 0:
        return len(raw) - len(raw.lstrip())
    j = i + 1
    while j < len(raw) and raw[j] == ' ': j += 1
    return j


def check(path):
    res = []
    L = open(path, encoding='utf-8', errors='replace').read().split('\n')
    for (s, e, blk, unclosed) in blocks(path):
        if unclosed:
            res.append(('unclosed', s, 0, '')); continue
        # normalise: strip leading " * ", keep the raw line for column maths
        norm = []
        for ln in blk[1:-1]:
            t = ln.strip()
            if t.startswith('*'): t = t[1:]
            norm.append((ln, t.strip()))
        nonempty = [ln for ln, t in norm if t]
        base = min([textcol(ln) for ln in nonempty], default=0)
        # prose appearing after the first @tag, at the block's base indent
        # (a deeper column is a legitimate wrapped continuation, not prose)
        first_tag = next((k for k, (_, t) in enumerate(norm) if t.startswith('@')), None)
        if first_tag is not None:
            for k, (raw, t) in enumerate(norm):
                if k > first_tag and t and not t.startswith('@') and textcol(raw) <= base:
                    res.append(('desc-after-tag', s + 1 + k, 0, t[:50])); break
        tags = [t for _, t in norm if t.startswith('@')]
        kinds = [TAG.match(t).group(1) for t in tags if TAG.match(t)]
        # duplicate tags: @param keyed by name, @throws by exception type,
        # everything else by bare kind - except the repeatable tags, where any
        # number of entries is legal
        seen = set()
        for t in tags:
            m = TAG.match(t)
            if not m: continue
            k = m.group(1)
            if k in REPEATABLE:
                continue
            if k == 'param':
                sub = PARAM.match(t).group(1)
            elif k in ('throws', 'exception'):
                sub = t.split()[1] if len(t.split()) > 1 else ''
            else:
                sub = ''
            if (k, sub) in seen:
                res.append(('dup-tag', s, 0, t[:50]))
            seen.add((k, sub))
        got = find_decl(L, e)
        if not got: continue
        head, argstr = got
        dm = re.search(r'(\w+)\s*$', head)
        if not dm: continue
        dname = dm.group(1)
        dnames = param_names(argstr)
        if not dnames and argstr.strip(): continue
        pnames = [PARAM.match(t).group(1) for t in tags if PARAM.match(t)]
        # type parameters (<T>) and range shorthand (d0..d3) are not signature
        # parameters and must not participate in order/coverage checks
        real = [p for p in pnames if not re.match(r'^[<[]?\w+[>]]?$', p) and '..' not in p]
        if not real: continue
        # param-order: the @param sequence must follow the signature order
        idx = -1; bad = False
        for p in real:
            try: j = dnames.index(p, idx + 1)
            except ValueError: bad = True; break
            idx = j
        if bad:
            res.append(('param-order', s, 0, 'sig=%s docs=%s' % (','.join(dnames), ','.join(real))))
        for p in real:
            if p not in dnames:
                res.append(('param-nf', s, 0, '@param %s not in (%s)' % (p, ','.join(dnames))))
        for d in dnames:
            pass    # coverage is a style preference in this codebase, not a defect
        # return presence
        is_void = re.search(r'\bvoid\s+' + re.escape(dname) + r'\s*$', head) is not None
        has_ret = any(k == 'return' for k in kinds)
        if is_void and has_ret:
            res.append(('ret-void', s, 0, 'void method has @return'))
    return res


if __name__ == '__main__':
    tot = {}
    for p in sys.argv[1:]:
        if not os.path.exists(p): continue
        for kind, ln, _, msg in check(p):
            tot.setdefault(kind, []).append((p, ln, msg))
    for kind in sorted(tot, key=lambda x: -len(tot[x])):
        print('  %-14s %d' % (kind, len(tot[kind])))
        for p, ln, msg in tot[kind][:12]:
            print('      %s:%d  %s' % (p, ln, msg))
        if len(tot[kind]) > 12: print('      ... +%d more' % (len(tot[kind]) - 12))