#!/usr/bin/env python3
"""Check that every package the javadoc build documents has a package doc.

A package with no `package.html` and no documented `package-info.java` shows up
in the generated API reference as a bare class list with no explanation, and
doclint never says so: it checks the comments that exist, not the ones that do
not. So this is the check the warning count cannot make.

The scope is the javadoc build's own sourcepath, read out of build.xml, so the
vendored trees that build documents - zxing, cybergarage, bouncycastle, mp3agic
and the rest - are covered exactly as our own are, and a directory the javadoc
build never reads (a patch staging dir outside the build, a generated tree) is
not reported as a documentation gap. `--tests` switches to the sourcepath of
`ant javadoc-test`, the unit-test docs, which is a separate published surface.

  python3 tools/javadoc/scripts/javadoc-pkgs.py --all
  python3 tools/javadoc/scripts/javadoc-pkgs.py --all --tests
  python3 tools/javadoc/scripts/javadoc-pkgs.py <package-dir>...
  python3 tools/javadoc/scripts/javadoc-pkgs.py --all --min-chars 40

Kinds reported:

  missing       no package.html and no package-info.java in any source root
  duplicate     the same package has a package doc twice in ONE javadoc run:
                javadoc warns "Multiple sources of package comments found" and
                picks one, so the other is dead text that reads as if it were live
  empty         a package.html with no prose worth reading
  no-title      a package.html without the <title> the house format carries
  both          a package.html and a package-info.java: javadoc reads the
                package-info and ignores the html, so one of them is stale
  pkginfo-empty a package-info.java with no description above the declaration

A package that spans source roots - net.i2p.servlet.filters is split between the
Jetty layer and the router console - is ONE package to javadoc, so it needs
exactly one package doc between its directories, not one each.

The two published surfaces are separate: `ant javadoc` reads the API sourcepath
and `ant javadoc-test` reads the unit-test one, and neither sees the other's
roots. A package documented in both - every test package that mirrors a main
package - is documented twice on purpose, once per surface, and is not a
duplicate. Only two comments inside the same run are.

Exit 0 when there are no findings, 1 when there are, 2 on a usage error.
"""
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, '..', '..', '..'))
SKIP_DIRS = {'bin', 'build', 'obj', 'target', '.git', '.gradle', '.settings', 'node_modules'}
# The floor is "there is a sentence at all". A description that is a bare
# restatement of the package name is the prose scanner's business
# (javadoc-boilerplate.py), not this tool's, so a real if terse description
# like "Message digest classes." passes here.
DEFAULT_MIN = 10


# The ant target that holds the `<javadoc>` task, and with it the `<sourcepath>`.
# `javadoc` is the wrapper that runs the forked generator and falls back to the
# stock one, so it carries no task of its own; the task lives in `javadoc-stock`.
# The old spelling is still tried, for a build file that has not been split.
JAVADOC_TARGET = ('javadoc-stock', 'javadoc')
TEST_TARGET = 'javadoc-test'


def sourcepath(build_xml, target=JAVADOC_TARGET):
    """
    The source roots of one javadoc task.

    @param build_xml path to the top-level build file
    @param target ant target, or targets in preference order, to read: the
            published API docs or javadoc-test for the unit-test docs
    @return the roots that exist, relative to the build file's directory,
            in the order build.xml lists them
    """
    with open(build_xml, encoding='utf-8') as f:
        text = f.read()
    for name in (target if isinstance(target, tuple) else (target,)):
        start = text.find('<target name="%s"' % name)
        if start < 0:
            continue
        end = text.find('</target>', start)
        block = text[start:end]
        sp = block.find('<sourcepath>')
        if sp < 0:
            continue
        ep = block.find('</sourcepath>', sp)
        return re.findall(r'<pathelement\s+location="([^"]+)"\s*/>', block[sp:ep])
    return []


def prose(html):
    """
    The readable text of a package.html, head and tags removed.

    @param html the file contents
    @return the prose, whitespace collapsed
    """
    body = re.sub(r'(?is)<head>.*?</head>', '', html)
    body = re.sub(r'(?is)<!--.*?-->', '', body)
    body = re.sub(r'(?s)<[^>]*>', ' ', body)
    return ' '.join(body.split())


def pkginfo_text(src):
    """
    The description of a package-info.java, the text of the comment above the
    package declaration.

    @param src the file contents
    @return the description with the comment markers stripped, whitespace
            collapsed, empty if there is no block comment up front
    """
    body = re.sub(r'(?s)/\*.*?\*/', lambda m: m.group(0) if m.group(0).startswith('/**') else '', src)
    m = re.search(r'(?s)/\*\*(.*?)\*/\s*(?:@[\w.]+(?:\([^)]*\))?\s*)*package\s', body)
    if not m:
        return ''
    lines = [re.sub(r'(?s)\s*\*\s?', ' ', ln) for ln in m.group(1).splitlines()]
    text = ' '.join(lines)
    # a block that is only tags carries no description
    text = re.sub(r'@(?:param|return|throws|since|author|version|deprecated|see) \w*[\w.(){}<>]*',
                  ' ', text)
    return ' '.join(text.split())


def has_doc(path):
    """
    Whether one package directory carries a package comment at all.

    @param path the directory, expected to hold .java files
    @return true if it holds a package.html or a package-info.java
    """
    return (os.path.isfile(os.path.join(path, 'package.html')) or
            os.path.isfile(os.path.join(path, 'package-info.java')))


def check_doc(path, min_chars):
    """
    The findings against the one package comment a package has.

    @param path the directory holding it
    @param min_chars the least prose a package doc must carry to count
    @return the findings, each a (kind, detail) pair, empty when the doc is sound
    """
    html = os.path.join(path, 'package.html')
    info = os.path.join(path, 'package-info.java')
    has_html = os.path.isfile(html)
    has_info = os.path.isfile(info)
    rv = []
    if has_html and has_info:
        rv.append(('both', 'javadoc reads package-info.java and ignores package.html'))
    if has_html:
        with open(html, encoding='utf-8', errors='replace') as f:
            text = f.read()
        if len(prose(text)) < min_chars:
            rv.append(('empty', 'package.html carries no prose'))
        if not re.search(r'(?i)<title>', text):
            rv.append(('no-title', 'package.html has no <title>'))
    if has_info and not has_html:
        with open(info, encoding='utf-8', errors='replace') as f:
            text = f.read()
        if len(pkginfo_text(text)) < min_chars:
            rv.append(('pkginfo-empty', 'package-info.java has no description'))
    return rv


def pkg_of(path):
    """
    The package a directory declares, read off the package line of its sources.
    Two source roots holding the same package name hold one package as far as
    javadoc is concerned, which is what makes the package comment a per-package
    fact rather than a per-directory one.

    @param path the directory
    @return the package name, empty when no source in it declares one
    """
    try:
        names = sorted(os.listdir(path))
    except OSError:
        return ''
    for f in names:
        if not f.endswith('.java'):
            continue
        try:
            with open(os.path.join(path, f), encoding='utf-8', errors='replace') as f_h:
                for line in f_h:
                    m = re.match(r'\s*package\s+([\w.]+)\s*;', line)
                    if m:
                        return m.group(1)
        except OSError:
            continue
    return ''


def run_of(path, roots, base):
    """
    Which published surface reads a directory.

    The API docs and the unit-test docs are two javadoc runs over two disjoint
    sourcepaths, so a package comment is only ever compared with the comments in
    its own run. A directory outside both - one named on the command line that
    the build never documents - has no run and is compared with nothing.

    @param path the directory to classify
    @param roots (root, run) pairs, the run being 'main' or 'test'
    @param base the directory the roots are relative to
    @return the run name, or 'named' when no root contains the directory
    """
    key = os.path.normpath(os.path.abspath(path))
    for root, run in roots:
        absroot = os.path.normpath(os.path.abspath(os.path.join(base, root)))
        if key == absroot or key.startswith(absroot + os.sep):
            return run
    return 'named'


def packages(roots, base):
    """
    Every package directory under the given roots.

    @param roots the source roots, relative to base
    @param base the directory to resolve the roots against
    @return (dir, class count) pairs, sorted by path
    """
    rv = []
    for root in roots:
        absroot = os.path.join(base, root)
        for dirpath, dirnames, filenames in os.walk(absroot):
            dirnames[:] = sorted(d for d in dirnames
                                 if d not in SKIP_DIRS and not d.startswith('.'))
            n = sum(1 for f in filenames if f.endswith('.java'))
            if n:
                rv.append((dirpath, n))
    return sorted(rv)


def main(argv):
    args = [a for a in argv if not a.startswith('--')]
    build_xml = os.path.join(REPO, 'build.xml')
    for i, a in enumerate(argv):
        if a == '--build-xml' and i + 1 < len(argv):
            build_xml = argv[i + 1]
    if '--all' in argv:
        if not os.path.isfile(build_xml):
            print('no build.xml at %s' % build_xml)
            return 2
        want_tests = '--tests' in argv
        roots = [(r, 'test' if want_tests else 'main')
                 for r in sourcepath(build_xml, TEST_TARGET if want_tests else JAVADOC_TARGET)]
        if not roots:
            print('no <sourcepath> in %s' % build_xml)
            return 2
        base = os.path.dirname(build_xml)
        dirs = [(p, n, run_of(p, roots, base))
                for p, n in packages([r for r, _ in roots], base)]
    elif args:
        base = os.path.dirname(build_xml)
        # Both published surfaces are read here, because a named directory is
        # judged as the package it declares: a doc living in one of the package's
        # other source roots still documents it. The run tag keeps the two javadoc
        # runs apart - only comments inside one run can shadow each other.
        roots = ([(r, 'main') for r in sourcepath(build_xml)] +
                 [(r, 'test') for r in sourcepath(build_xml, TEST_TARGET)])
        # Absolute paths, so a directory named relatively and the same directory
        # found below as a sibling root are one directory, not a duplicate.
        dirs = []
        seen = set()
        for a in args:
            ap = os.path.abspath(a)
            if ap in seen or not os.path.isdir(ap):
                continue
            seen.add(ap)
            dirs.append((ap, sum(1 for f in os.listdir(ap) if f.endswith('.java')),
                         run_of(ap, roots, base)))
        for a, _, _ in list(dirs):
            name = pkg_of(a)
            if not name:
                continue
            for r, run in roots:
                cand = os.path.normpath(os.path.join(base, r, name.replace('.', os.sep)))
                if cand in seen or not os.path.isdir(cand):
                    continue
                seen.add(cand)
                dirs.append((cand, sum(1 for f in os.listdir(cand) if f.endswith('.java')),
                             run))
        # A directory holding no Java classes is not a package as far as javadoc is
        # concerned - it publishes no class list and reads no package comment for it -
        # and --all skips such a directory the same way. A scala-only test tree under a
        # name the Java half documents is what gets found here: naming a Java file in that
        # package pulled the scala directory in as a package of its own, with no
        # package-info.java to find and no classes it could ever have had.
        dirs = [(p, n, run) for p, n, run in dirs if n]
    else:
        print(__doc__)
        return 2
    min_chars = DEFAULT_MIN
    for i, a in enumerate(argv):
        if a == '--min-chars' and i + 1 < len(argv):
            min_chars = int(argv[i + 1])
    # One entry per package, not per directory: a package held by two source roots
    # is one package comment to javadoc.
    groups = {}
    seen_dirs = set()
    for path, n, run in dirs:
        key = os.path.normpath(path)
        if key in seen_dirs:
            continue
        seen_dirs.add(key)
        groups.setdefault(pkg_of(path) or path, []).append((path, n, run))
    total = 0
    documented = 0
    kinds = {}
    for name, members in sorted(groups.items()):
        docs = sorted((p, run) for p, _, run in members if has_doc(p))
        # Only two comments inside one javadoc run shadow each other: the API docs
        # and javadoc-test read disjoint sourcepaths, so a package documented once
        # per surface is documented twice on purpose, not dead text.
        by_run = {}
        for p, run in docs:
            by_run.setdefault(run, []).append(p)
        clash = next((v for v in sorted(by_run.values(), key=len, reverse=True)
                      if len(v) > 1), None)
        if clash:
            hits = [('duplicate', 'package comment in %d source roots: %s'
                     % (len(clash), ', '.join(clash)))]
        elif not docs:
            hits = [('missing', 'no package.html, no package-info.java')]
        else:
            # Each published comment is judged on its own - the API page and the
            # unit-test page are two pages, so a bare one is a gap wherever it is.
            hits = []
            for p, _run in docs:
                for kind, detail in check_doc(p, min_chars):
                    if all(kind != k for k, _ in hits):
                        hits.append((kind, detail))
        if not hits:
            documented += 1
            continue
        lead = docs[0][0] if docs else members[0][0]
        classes = sum(c for _, c, _ in members)
        for kind, detail in hits:
            total += 1
            kinds[kind] = kinds.get(kind, 0) + 1
            print('%s: %s: %s (%d classes)' % (lead, kind, detail, classes))
    print('packages: %d  documented: %d  findings: %d  %s'
          % (len(groups), documented, total,
             ' * '.join('%s: %d' % kv for kv in sorted(kinds.items()))))
    print('### PACKAGES: %s' % ('OK' if not total else 'FAIL'))
    return 1 if total else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
