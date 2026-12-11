#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Wrap bare Foo.bar() code references in javadoc prose with {@link} or {@code}.

Resolution order for the head type: this file's imports, a type declared in
this file, any class found in the source tree (unique simple names only),
java.lang builtins. Resolvable -> {@link Head#member()}; the tail of a chain
gets {@code}. Unresolvable -> whole ref in {@code}.

Never touches: inline {@tags}, <pre>/<code> blocks, refs already linked or
coded, inline /** */ comments sharing a line with code.

  Usage:
    javadoc-reflink-fix.py PATH ...      # dry-run preview (DEFAULT)
    javadoc-reflink-fix.py --apply PATH ...
    javadoc-reflink-fix.py --all         # whole tree, our code only

Always run verify-comment-only.py and the javadoc-fork gate after --apply.
"""
import os, re, sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
DOC = re.compile(r'/\*\*(.*?)\*/', re.S)
VEND = ('bouncycastle', 'jrobin', 'noise', 'pack200', 'i2pcontrol', 'metanotion',
        'maxmind', 'minidns', 'jbcrypt', 'json/simple', 'gnu/getopt', 'jetty',
        'cybergarage', 'xlattice', 'freenet', 'zxing', 'vuze', 'mindrot',
        'tools/javadoc', 'installer/lib')
def vendored(p):
    return any(v in p for v in VEND)

BARE_REF = re.compile(r'\b[A-Z][A-Za-z0-9]*(?:\.[a-z][A-Za-z0-9]*(?:\(\))?)+\(?')
# bare config property keys: known namespaces, one or more dots
PROP_NS = ('tunnel', 'stream', 'i2p', 'jobQueue', 'ntcp', 'router', 'transport',
           'udp', 'peer', 'i2ptunnel', 'stat', 'codel', 'console', 'netdb',
           'netDb', 'routerconsole', 'logger', 'i2np', 'i2cp', 'sam', 'crypto',
           'clients', 'jsp', 'webapps', 'tuner', 'outproxyUsername',
           'outproxyPassword', 'sun', 'android')
PROP_REF = re.compile(r'(?<![./])(?<!\w)(' + '|'.join(PROP_NS) + r')\.[A-Za-z][A-Za-z0-9]*'
                      r'(?:-[A-Za-z0-9]+)*(?:\.[A-Za-z0-9]+(?:-[A-Za-z0-9]+)*)*')
JAVALENG = {'System', 'String', 'Integer', 'Long', 'Boolean', 'Thread', 'Object',
            'Math', 'Exception', 'RuntimeException', 'IllegalArgumentException',
            'UnsupportedOperationException', 'NullPointerException', 'StringBuilder',
            'StringBuffer', 'Character', 'Byte', 'Short', 'Float', 'Double', 'Class'}

PKG = re.compile(r'^\s*package\s+([\w.]+)\s*;', re.M)
IMP = re.compile(r'^\s*import\s+(static\s+)?([\w.]+)\s*;', re.M)
TYPE = re.compile(r'^\s*(?:public\s+|private\s+|protected\s+|static\s+|final\s+|abstract\s+)*'
                  r'(?:class|interface|enum|record|@interface)\s+([A-Z]\w*)', re.M)

_tree_index = None
def tree_index():
    """simple name -> fqcn for classes in our source tree (unique names only)."""
    global _tree_index
    if _tree_index is not None:
        return _tree_index
    counts, fqcns = {}, {}
    for root, dirs, fs in os.walk(ROOT):
        dirs[:] = [d for d in dirs if d not in ('.git', 'wip', 'dist', 'build-i2p', 'tools')]
        if os.path.basename(root) == 'java' and 'test' in dirs:
            dirs.remove('test')  # test sources are not on the javadoc sourcepath
        for fn in fs:
            if not fn.endswith('.java'):
                continue
            p = os.path.join(root, fn)
            if vendored(p):
                continue
            try:
                t = open(p, encoding='utf-8', errors='replace').read(4000)
            except OSError:
                continue
            pm = PKG.search(t)
            tm = TYPE.search(t)
            if not pm or not tm:
                continue
            fq = pm.group(1) + '.' + tm.group(1)
            counts[tm.group(1)] = counts.get(tm.group(1), 0) + 1
            fqcns[tm.group(1)] = fq
    _tree_index = {k: v for k, v in fqcns.items() if counts[k] == 1}
    return _tree_index

def resolve(head, imports, local_types, pkg):
    if head in JAVALENG:
        return 'java.lang.' + head
    if head in imports:
        return imports[head]
    if head in local_types:
        return pkg + '.' + head
    return tree_index().get(head)

def fix_doc(doc, imports, local_types, pkg):
    # protect inline tags and pre/code blocks
    prot, parts = [], []
    def stash(m):
        parts.append(m.group(0))
        return '\x00%d\x00' % (len(parts) - 1)
    work = re.sub(r'\{@[a-z]+[^}]*\}'
                  r'|<pre\b.*?</pre>'
                  r'|<code\b.*?</code>', stash, doc, flags=re.S)

    # wrap bare config property keys first, stashing the inserted tags so the
    # method-ref pass below cannot see (or double-wrap) them
    prop_n = [0]
    def wrap_prop(m2):
        before = work[:m2.start()]
        if re.search(r'=\s*"[^"]*$', before):
            return m2.group(0)  # inside an HTML attribute value, leave alone
        parts.append('{@code %s}' % m2.group(0))
        prop_n[0] += 1
        return '\x00%d\x00' % (len(parts) - 1)
    work = PROP_REF.sub(wrap_prop, work)

    out, last, n = [], 0, 0
    for m in BARE_REF.finditer(work):
        if '(' not in m.group(0):
            continue
        prev = work[m.start() - 1] if m.start() else ' '
        if prev in '#@.\x00':
            continue
        ref = m.group(0)
        if ref.endswith('('):
            continue  # call text continues past the match; leave it alone
        segs = ref.split('.')
        head = segs[0]
        fq = resolve(head, imports, local_types, pkg)
        if fq:
            # link head#member without () so javadoc resolves by name and
            # renders parens itself (avoids "reference not found" on
            # parameterized methods); chain tail can't be linked (its type
            # is unknown) so code-wrap it
            if len(segs) > 1:
                rep = '{' + '@link %s#%s}' % (fq, segs[1].rstrip('()'))
                rest = '.'.join(segs[2:])
                if rest:
                    rep += '{' + '@code %s}' % rest
            else:
                rep = '{' + '@link %s}' % fq
        else:
            rep = '{' + '@code %s}' % ref
        out.append(work[last:m.start()])
        out.append(rep)
        last = m.end()
        n += 1
    if not n and not prop_n[0]:
        return None, 0
    out.append(work[last:])
    result = ''.join(out)
    for i, p in enumerate(parts):
        result = result.replace('\x00%d\x00' % i, p)
    return result, n + prop_n[0]

def process(path, apply):
    try:
        t = open(path, encoding='utf-8', errors='replace').read()
    except OSError:
        return 0
    if '/**' not in t:
        return 0
    pm = PKG.search(t)
    pkg = pm.group(1) if pm else ''
    imports = {}
    for m in IMP.finditer(t):
        if not m.group(1):  # skip static imports for head resolution
            imports[m.group(2).rsplit('.', 1)[-1]] = m.group(2)
    local_types = set(TYPE.findall(t))
    n = 0
    out = []
    last = 0
    for m in DOC.finditer(t):
        ls = t.rfind('\n', 0, m.start()) + 1
        if t[ls:m.start()].strip():
            continue  # inline /** */ on a code line
        new, k = fix_doc(m.group(1), imports, local_types, pkg)
        if new is not None:
            out.append(t[last:m.start(1)])
            out.append(new)
            last = m.end(1)
            n += k
    if not n:
        return 0
    out.append(t[last:])
    if apply:
        with open(path, 'w', encoding='utf-8') as f:
            f.write(''.join(out))
    else:
        print('%s: %d' % (path, n))
    return n

def walk(prefixes):
    for pre in prefixes:
        if os.path.isfile(pre):
            yield os.path.dirname(pre), [], [os.path.basename(pre)]
            continue
        for root, dirs, fs in os.walk(pre):
            dirs[:] = [d for d in dirs if d not in ('.git', 'wip', 'dist', 'build-i2p')]
            yield root, dirs, fs

def main():
    args = sys.argv[1:]
    apply = '--apply' in args
    args = [a for a in args if not a.startswith('-')]
    prefixes = args or [ROOT]
    total = files = 0
    for root, _d, fs in walk(prefixes):
        for fn in fs:
            if not fn.endswith('.java'):
                continue
            p = os.path.join(root, fn)
            if vendored(p):
                continue
            k = process(p, apply)
            if k:
                total += k
                files += 1
    print('%s: %d ref(s) in %d file(s)%s' %
          ('APPLIED' if apply else 'WOULD FIX', total, files,
           '' if apply else ' (dry-run; use --apply)'))

if __name__ == '__main__':
    main()
