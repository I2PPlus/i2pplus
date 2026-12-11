#!/usr/bin/env python3
"""Print the candidate sources that `ant javadoc` actually publishes.

  javadoc-scope.py <build.xml> <candidates-file>

The package list is read from build.xml rather than hardcoded, so it cannot drift
from the build. The selectors come from the <javadoc> TASK, not from the target
named `javadoc`: that target is the wrapper which runs the local fork and falls
back to the stock generator, while the ant task carrying the <group> elements and
excludepackagenames lives in `javadoc-stock`. Reading the old target name finds
no groups at all, and an empty scope is a tool failure, not a clean tree.

Both tasks count - `javadoc-stock` publishes the API and `javadoc-test` the test
sources - so their groups and excludes are unioned. A `<javadoc>` mention inside
an XML comment is not a task, which is why this parses the document instead of
searching its text.

One selector per token: "net.i2p" and "net.i2p.*" both mean the net.i2p prefix.
excludepackagenames is the one deliberate carve-out in the javadoc task.
"""
import os
import re
import sys
import xml.dom.minidom
from concurrent.futures import ThreadPoolExecutor

PKG = re.compile(r'^\s*package\s+([\w.]+)\s*;', re.M)


def selectors(build_xml):
    """(package prefixes, excluded prefixes) from every <javadoc> task."""
    doc = xml.dom.minidom.parse(build_xml)
    tasks = doc.getElementsByTagName('javadoc')
    if not tasks:
        sys.exit('no <javadoc> task in %s' % build_xml)
    pkgs = set()
    excl = set()
    for task in tasks:
        for group in task.getElementsByTagName('group'):
            for p in (group.getAttribute('packages') or '').split(':'):
                p = p.strip()
                if p:
                    pkgs.add(p[:-2] if p.endswith('.*') else p)
        for p in (task.getAttribute('excludepackagenames') or '').split(':'):
            if p.strip():
                excl.add(p.strip())
    return tuple(sorted(pkgs)), tuple(sorted(excl))


def in_scope(pkg, prefixes, excludes):
    for e in excludes:
        if pkg == e or pkg.startswith(e + '.'):
            return False
    for p in prefixes:
        if pkg == p or pkg.startswith(p + '.'):
            return True
    return False


def read_pkg(path):
    # Only the head of the file is needed; the package declaration cannot appear
    # after the imports, so 4 KB is ample and keeps this cheap over ~2000 files.
    try:
        with open(path, encoding='utf-8', errors='replace') as fh:
            m = PKG.search(fh.read(4096))
        return m.group(1) if m else None
    except OSError:
        return None


def main():
    if len(sys.argv) != 3:
        sys.stderr.write(__doc__)
        return 2
    prefixes, excludes = selectors(sys.argv[1])
    paths = [p.strip() for p in open(sys.argv[2], encoding='utf-8') if p.strip()]
    # Same knob the shell phases use, so --cores moves all of them together. The
    # old min(16, cpu*4) ceiling made the worker count a lottery on a big box:
    # capped at 16 whatever the machine could do, and 4x cpu elsewhere, which is
    # too many threads for what is a few thousand short file reads.
    workers = max(2, int(os.environ.get('CORES') or (os.cpu_count() or 4)))
    with ThreadPoolExecutor(max_workers=workers) as pool:
        for path, pkg in zip(paths, pool.map(read_pkg, paths)):
            if pkg and in_scope(pkg, prefixes, excludes):
                print(path)
    return 0


if __name__ == '__main__':
    sys.exit(main())
