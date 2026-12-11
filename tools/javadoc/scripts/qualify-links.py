#!/usr/bin/env python3
"""Rewrite {@link} targets in package docs so every generator resolves them.

An unqualified {@link Foo} in a class comment is resolved against that class's
imports, but a package doc has no imports, and JDK 8 javadoc - the one ant
javadoc runs - resolves the name against nothing and reports
"Tag @link: reference not found". JDK 9 and later resolve it against the package
being documented, so the forked generator in tools/javadoc reads clean while the
shipped build does not. The same trap catches a qualified-but-wrong target: a
name that looks right and matches no class in the tree is a dead link in every
generator, and only the JDK 8 run says so.

This tool rewrites both forms to the fully-qualified name of a real class,
resolved from each source file's own `package` declaration rather than from its
path, and preferring a class in the package being documented when a simple name
is used by more than one package. It is idempotent: a link that already names an
existing class is left alone.

A target that resolves to more than one package and none of them is the one
being documented is reported on stderr and left unqualified - a guess there is
worse than a warning.

  tools/javadoc/scripts/qualify-links.py <package.html>...
  tools/javadoc/scripts/qualify-links.py --check <package.html>...   # report only
  tools/javadoc/scripts/qualify-links.py --all                       # every tracked package.html

`--all` walks the tree the javadoc build documents, so it can be run as a gate
over the whole published surface rather than over the files one pass touched.
"""

import os
import re
import subprocess
import sys

REPO = os.path.dirname(os.path.dirname(os.path.dirname(
    os.path.dirname(os.path.abspath(__file__)))))

# Trees that are not on the javadoc build's sourcepath, so a class in them is
# never a valid link target from router or app source.
SKIP_DIRS = {'.git', 'build', 'dist', 'bin', 'node_modules', 'tools', 'wip'}

_LINK = re.compile(r'\{@(?:link|linkplain|linkplain)\s+([^}]+?)\}')
_PKG_DECL = re.compile(r'^\s*package\s+([\w.]+)\s*;', re.M)


def class_index():
    """simple name -> {fully qualified name}, from every .java in the tree.

    The package comes from the file's own declaration, not its path: this tree
    has sources under java/src, java/test/junit, src/src and apps/<mod>/java/src,
    and a path-derived package turns into "src.net.i2p..." often enough to be a
    bug rather than a curiosity.
    """
    try:
        out = subprocess.run(['git', '-C', REPO, 'grep', '-l', '', '--', '*.java'],
                             stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                             check=False).stdout.decode()
        paths = [p for p in out.splitlines() if p]
    except OSError:
        paths = []
    if not paths:
        for root, dirs, files in os.walk(REPO):
            dirs[:] = [d for d in dirs if d not in SKIP_DIRS]
            paths.extend(os.path.relpath(os.path.join(root, f), REPO)
                         for f in files if f.endswith('.java'))
    index = {}
    for rel in paths:
        top = rel.split('/', 1)[0]
        if top in SKIP_DIRS:
            continue
        try:
            text = open(os.path.join(REPO, rel), encoding='utf-8',
                        errors='replace').read(4096)
        except OSError:
            continue
        m = _PKG_DECL.search(text)
        if not m:
            continue
        simple = os.path.basename(rel)[:-5]
        pkg = m.group(1)
        index.setdefault(simple, set()).add(pkg + '.' + simple)
    return index


def known(index, packages, target):
    """True when the head of a link names a class, nested class or package
    the index holds, or a JDK class the build links to with -link."""
    head = target.split('#')[0]
    if not head:
        return False
    if head.startswith('java.') or head.startswith('javax.'):
        return True
    if head in packages:
        return True
    parts = head.split('.')
    # A reference to a nested class names its outer class first, and the index
    # holds only top-level classes, so accept any prefix that is itself a class.
    for i in range(len(parts), 0, -1):
        prefix = '.'.join(parts[:i])
        if prefix in packages or prefix in index.get(parts[i - 1], ()):
            return True
    return False


def package_of_dir(pkgdir):
    """The package a directory holds, from a source file's own declaration.

    This tree documents packages with package.html rather than
    package-info.java, so the doc itself carries no package name and a path
    guess turns "apps/mod/java/src/net/i2p/x" into a wrong answer often enough
    to be a bug.
    """
    info = os.path.join(pkgdir, 'package-info.java')
    names = ['package-info.java'] if os.path.exists(info) else sorted(os.listdir(pkgdir))
    for name in names:
        if name.endswith('.java'):
            decl = _PKG_DECL.search(
                open(os.path.join(pkgdir, name), encoding='utf-8',
                     errors='replace').read(4096))
            if decl:
                return decl.group(1)
    return None


def rewrite(path, index, packages, check):
    text = open(path, encoding='utf-8').read()
    pkg = package_of_dir(os.path.dirname(path))
    out, last, notes = [], 0, []
    for m in _LINK.finditer(text):
        out.append(text[last:m.start()])
        last = m.end()
        target = m.group(1)
        head = target.split('#')[0]
        if known(index, packages, target):
            out.append(m.group(0))
            continue
        if not head:
            out.append(m.group(0))
            continue
        # A qualified-but-wrong target is repaired by its last segment: that is
        # how a bad prefix such as "src.net.i2p..." gets put right rather than
        # reported as a name that exists nowhere.
        cands = index.get(head) or index.get(head.rsplit('.', 1)[-1])
        if not cands:
            notes.append('no class named %r' % head)
            out.append(m.group(0))
            continue
        same = [c for c in cands if c.rsplit('.', 1)[0] == pkg] if pkg else []
        if not same and len(cands) == 1:
            same = list(cands)
        if not same:
            notes.append('ambiguous %r: %s' % (head, ', '.join(sorted(cands))))
            out.append(m.group(0))
            continue
        out.append('{@link %s%s}' % (same[0], target[len(head):]))
    out.append(text[last:])
    new = ''.join(out)
    for note in notes:
        print('%s: %s' % (path, note), file=sys.stderr)
    if new == text:
        return False
    if not check:
        with open(path, 'w', encoding='utf-8') as handle:
            handle.write(new)
    return True


def main(argv):
    check = '--check' in argv
    argv = [a for a in argv if a != '--check']
    if '--all' in argv:
        argv = [a for a in argv if a != '--all']
        out = subprocess.run(['git', '-C', REPO, 'ls-files', '*package.html'],
                             stdout=subprocess.PIPE, check=True).stdout.decode()
        argv += [p for p in out.splitlines() if p]
    if not argv:
        print(__doc__.splitlines()[-3])
        return 2
    index = class_index()
    packages = {fqn.rsplit('.', 1)[0] for cands in index.values() for fqn in cands}
    # A package holding only a package.html has no source to read it from, and
    # a {@link some.package} to one of those is a valid link, not a dead one.
    for path in argv:
        pkg = package_of_dir(os.path.dirname(path))
        if pkg:
            packages.add(pkg)
    changed = [p for p in argv if rewrite(p, index, packages, check)]
    for p in changed:
        print('%s %s' % ('would fix' if check else 'fixed', p))
    print('%s: %d of %d file(s)%s'
          % ('check' if check else 'fixed', len(changed), len(argv),
             '' if not check else ' need qualifying'))
    return 1 if (check and changed) else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
