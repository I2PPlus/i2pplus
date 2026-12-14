#!/usr/bin/env python3
"""Generate I2P javadoc with the modern generator, without editing build.xml.

This is a *test harness* for the staged plan in wip/javadoc-fork-proposal.md. It
runs the same configuration as the real ``ant javadoc`` target (build.xml:1649)
but with the modern-generator settings, so the two can be compared side by side
before anything in the build is changed.

Rather than duplicating the 25 package groups, the source path and the classpath
in this file - where they would silently drift from build.xml - the configuration
is read out of build.xml and translated to javadoc command line arguments.

What differs from ``ant javadoc`` in --mode modern (the default):

  * ``-stylesheetFile`` becomes ``--add-stylesheet``. The old form *replaces* the
    JDK stylesheet, and on JDK 9+ the substituted CSS is inlined into every
    generated page. ``--add-stylesheet`` layers it on top of the JDK's own
    stylesheet and links it as a separate file, which is what you want when the
    custom sheet is meant to extend rather than replace.

What does not differ: ``-source 1.8``, the package groups, the classpath and the
offline links are all taken verbatim from build.xml, so the two runs document
exactly the same things.

Usage:

  tools/javadoc/scripts/javadoc-modern.py                      # modern output
  tools/javadoc/scripts/javadoc-modern.py --legacy             # reproduce build.xml as-is
  tools/javadoc/scripts/javadoc-modern.py --dry-run            # print the command only
  tools/javadoc/scripts/javadoc-modern.py --out /tmp/x --jdk /usr/lib/jvm/java-25.../bin/javadoc

Output goes to ${java.io.tmpdir}/build-i2p/javadoc-modern by default, i.e. outside
the workspace, matching build.root. Nothing in the repository is written.
"""

import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
import xml.dom.minidom

REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
BUILD_XML = os.path.join(REPO, "build.xml")

# Every sourcepath/classpath entry build_args found missing, filled in by each
# build_args() call and empty otherwise. A module list rather than a return value
# because the argument list is what callers want, and javadoc-fork.py reuses that
# list verbatim for its fallback run. The driver reads it to explain a failed run:
# a classpath hole shows up as "cannot access <class>" in an unrelated source file.
MISSING_PATHS = []

# Consolidated stylesheet: the JDK 27 stylesheet with the I2P theme merged in, so
# only one sheet is linked instead of the JDK default plus an override.
SHEET = "tools/javadoc/assets/css/javadoc.css"

# The language level the documentation is READ at, which is not the level the
# project SHIPS at.
#
# I2P still targets Java 8 for what it builds, so build.xml says -source 1.8 and
# the fork honours that for the legacy ant path. But the generator itself runs on
# JDK 27, and the fork already implements the record kind - the icon, the layout,
# the tree entry - which is unreachable while javadoc parses at 1.8 and rejects
# `record` as a syntax error. So the modern path reads at 18 rather than 8: high
# enough for records, and high enough that {@snippet} works, which is what makes
# an embedded source example into something a highlighter can act on.
#
# Restricted words are what make this safe rather than a guess: record, var,
# yield and permits are identifiers everywhere except type declarations, so this
# tree's `record(...)` methods and its `var` fields still parse at 18 - they are
# calls and assignments, not declarations.
DOC_SOURCE_LEVEL = "18"


def version_constants():
    """release.number, api.version, i2p.build.number, build.extra - as Ant computes them.

    The getReleaseNumber and getBuildNumber targets scrape these out of source
    with loadfile/regex rather than reading build.properties, so a plain
    properties parse leaves ${release.number} unresolved in every page title.
    Fall back to "unknown", which is what the Ant targets do when the scrape
    finds nothing.
    """
    out = {"release.number": "unknown", "api.version": "unknown",
           "i2p.build.number": "", "build.extra": ""}
    sources = [
        ("core/java/src/net/i2p/CoreVersion.java",
         'public static final String VERSION = "', "release.number"),
        ("core/java/src/net/i2p/CoreVersion.java",
         'public static final String PUBLISHED_VERSION = "', "api.version"),
        ("router/java/src/net/i2p/router/RouterVersion.java",
         'public static final String EXTRA = "', "build.extra"),
        ("router/java/src/net/i2p/router/RouterVersion.java",
         'public static final long BUILD = ', "i2p.build.number"),
    ]
    for relative, marker, key in sources:
        path = os.path.join(REPO, relative)
        if not os.path.exists(path):
            continue
        with open(path, encoding="utf-8", errors="replace") as handle:
            for line in handle:
                if marker not in line:
                    continue
                if key == "i2p.build.number":
                    match = re.search(r"=\s*([0-9]+)\s*;", line)
                    out[key] = match.group(1) if match else ""
                else:
                    match = re.search(r'"([^"]*)"\s*;', line)
                    if match:
                        out[key] = match.group(1)
                break
    return out


def load_properties():
    """Read build.properties then override.properties, the way Ant does."""
    props = {
        "java.io.tmpdir": tempfile.gettempdir(),
        "build.root": os.path.join(tempfile.gettempdir(), "build-i2p") + os.sep,
        # Passed to the apps/jetty sub-build rather than set in a properties file;
        # the javadoc classpath references it.
        "core.java.build.dir": os.path.join(
            os.path.join(tempfile.gettempdir(), "build-i2p"), "core/java/build/"),
    }
    for name in ("build.properties", "override.properties"):
        path = os.path.join(REPO, name)
        if not os.path.exists(path):
            continue
        with open(path, encoding="utf-8") as handle:
            for line in handle:
                line = line.strip()
                if not line or line.startswith(("#", "!")):
                    continue
                if "=" not in line:
                    continue
                key, value = line.split("=", 1)
                props[key.strip()] = value.strip()
    props.update(version_constants())
    return props


def expand(value, props):
    """Substitute ${...} references; leave unknown ones visible rather than blank."""
    def repl(match):
        key = match.group(1)
        return props.get(key, "${%s}" % key)
    return re.sub(r"\$\{([^}]+)\}", repl, value)


def find_javadoc_task(doc):
    """Return the <javadoc> element the fork documents the same set as.

    That is the stock generator's task, `javadoc-stock`: `javadoc` is the wrapper
    that runs the fork and calls the stock target when the fork cannot, so it holds
    no <javadoc> element at all. The old spelling is still accepted, for a build.xml
    that has not been split.
    """
    for wanted in ("javadoc-stock", "javadoc"):
        for target in doc.getElementsByTagName("target"):
            if target.getAttribute("name") != wanted:
                continue
            for task in target.getElementsByTagName("javadoc"):
                return task
    raise SystemExit("could not find a <javadoc> task in the 'javadoc-stock' target")


def path_list(task, props, tag):
    """Join the <pathelement> children of one <sourcepath>/<classpath> holder."""
    out = []
    for holder in task.childNodes:
        if holder.nodeType != holder.ELEMENT_NODE:
            continue
        if holder.tagName != tag:
            continue
        for element in holder.getElementsByTagName("pathelement"):
            location = expand(element.getAttribute("location"), props)
            out.append(os.path.normpath(os.path.join(REPO, location)))
    return out


def scan_packages(sourcepath):
    """Every package that has at least one .java file under the source path."""
    found = set()
    for root in sourcepath:
        if not os.path.isdir(root):
            continue
        for dirpath, dirnames, filenames in os.walk(root):
            if not any(name.endswith(".java") for name in filenames):
                continue
            rel = os.path.relpath(dirpath, root)
            if rel == ".":
                continue
            found.add(rel.replace(os.sep, "."))
    return found


def split_package_list(value):
    """Split an ant package-list attribute into its patterns.

    Ant separates these attributes with commas (build.xml writes
    ``excludepackagenames="com.mpatric.mp3agic,test.junit.*"``) while javadoc's own
    ``-exclude`` wants a colon-separated list, so the attribute as written matches
    nothing in either language: splitting it on one separator and passing the raw
    string on leaves the excluded packages documented, which for the i2pcontrol
    test sources means a wall of "package org.junit does not exist" errors.
    """
    return [pat.strip() for pat in re.split(r"[,:]", value or "") if pat.strip()]


def package_matches(pattern, pkg):
    """True if a package-list pattern names this package.

    A trailing ``.*`` is the subpackage wildcard, the same one the group lists use.
    """
    if pattern.endswith(".*"):
        prefix = pattern[:-2]
        return pkg == prefix or pkg.startswith(prefix + ".")
    if pattern.endswith("*"):
        head = pattern[:-1].rstrip(".")
        return pkg == head or pkg.startswith(head + ".")
    return pkg == pattern


def expand_packages(patterns, available):
    """Turn group patterns into concrete package names, the way Ant's javadoc task does.

    Ant resolves packages against the source tree and only emits ones that exist,
    so every pattern is validated here - not just the wildcards. A group may name a
    package that is not on the source path at all (the Apache Commons group names
    org.apache, which lives only under tools/codeql), and passing it through would
    document a package that does not exist.
    """
    out = []
    for pattern in patterns:
        if pattern.endswith(".*"):
            prefix = pattern[:-2]
            out.extend(sorted(p for p in available
                              if p.startswith(prefix + ".") or p == prefix))
        elif "*" in pattern:
            head = pattern.split("*", 1)[0].rstrip(".")
            out.extend(sorted(p for p in available
                              if p == head or p.startswith(head + ".")))
        elif pattern in available:
            out.append(pattern)
        else:
            print("  note: group names %r, which has no sources on the source path"
                  % pattern)
    seen = set()
    ordered = []
    for name in out:
        if name not in seen:
            seen.add(name)
            ordered.append(name)
    return ordered


def build_args(task, props, out_dir, mode, access=None, all_packages=False):
    """Translate the ant javadoc task into javadoc arguments.

    access overrides the task's access= attribute - one of public, protected,
    package, private. all_packages documents the packages build.xml lists in
    excludepackagenames instead of dropping them, so a run can cover the whole
    workspace rather than only the shipped set.
    """
    args = []
    args += ["-d", out_dir]
    # Ant spells these differently from the tool: access="package" is -package, and
    # excludepackagenames is -exclude. build.xml runs at -package deliberately,
    # because the audit tooling (javadoc-scan.py, jdcheck.sh) only counts warnings
    # for package-private members - checking at the default -protected would hide them.
    args.append("-%s" % (access or task.getAttribute("access") or "protected"))

    source = expand(task.getAttribute("source") or "${javac.version}", props)
    if mode == "modern":
        # Read at DOC_SOURCE_LEVEL, not at the level build.xml declares - see the
        # comment on the constant. --release rather than -source: a bare -source
        # compiles against whatever the host JDK has, which javadoc warns about,
        # and --release carries the language level and the platform signature
        # together.
        # -source, not --release: --release brings the modular platform with it,
        # and javadoc then warns that the linked documentation - a Java 8 tree,
        # which is what this build links against - is in the unnamed module. The
        # warning is unfixable from our side and permanent, and -source gives the
        # same language level without it.
        args += ["-source", DOC_SOURCE_LEVEL]
    elif source and source != "${javac.version}":
        args += ["-source", source]

    if task.getAttribute("use") == "true":
        args.append("-use")

    charset = task.getAttribute("charset")
    if charset:
        args += ["-charset", charset]

    # Ant's author="no" means "do not pass -author"; only an affirmative value passes it.
    if task.getAttribute("author") == "true":
        args.append("-author")

    for flag, attr in (("-doctitle", "doctitle"), ("-windowtitle", "windowtitle"),
                       ("-exclude", "excludepackagenames")):
        if all_packages and attr == "excludepackagenames":
            continue
        value = task.getAttribute(attr)
        if value:
            if attr == "excludepackagenames":
                # ant wrote this with commas; javadoc reads a colon-separated list.
                value = ":".join(split_package_list(value))
            args += [flag, expand(value, props)]

    # additionalparam is a free-form flag string; only the stylesheet form changes.
    # The modern build always installs javadoc.css - the JDK 27 stylesheet with the
    # I2P theme merged in - as *the* stylesheet, so the documentation links one file
    # instead of two. build.xml names no stylesheet at any more: the stock target is
    # the fallback and ships javadoc's own themes, and the consolidated sheet belongs
    # to the forked generator, so the modernizer supplies it instead of translating a
    # flag only the themed path used to carry.
    extra = task.getAttribute("additionalparam").split()
    rebuilt = []
    skip_next = False
    for token in extra:
        if skip_next:
            skip_next = False
            continue
        if token == "-stylesheetFile" and mode == "modern":
            skip_next = True
            continue
        else:
            rebuilt.append(token)
    if mode == "modern" and "--main-stylesheet" not in rebuilt:
        rebuilt += ["--main-stylesheet", SHEET]
    args += rebuilt

    # -group takes THREE tokens: the switch, the group title, then the package list.
    # Verified against `ant -v javadoc`, which prints exactly that shape. Emitting
    # the title and packages as one combined argument misaligns the pairs and
    # javadoc rejects the next title as an illegal package name.
    for group in task.getElementsByTagName("group"):
        packages = group.getAttribute("packages")
        if packages:
            args += ["-group", group.getAttribute("title"), packages]

    sourcepath = path_list(task, props, "sourcepath")
    if sourcepath:
        args += ["-sourcepath", os.pathsep.join(sourcepath)]

    classpath = path_list(task, props, "classpath")
    if classpath:
        args += ["-classpath", os.pathsep.join(classpath)]

    # A missing entry is not fatal to javadoc - it just cannot resolve the
    # classes that jar holds, and the run dies later with a "cannot find symbol"
    # in some source file that looks nothing like a classpath problem. The usual
    # cause is a cleaned build dir: build.xml points at ${core.java.build.dir},
    # so `ant clean` alone breaks the documentation build.
    #
    # The names are also recorded in MISSING_PATHS for the caller's use: the fork
    # driver prints them again in its failure summary, where the reader has only a
    # count of errors and no reason.
    missing = [entry for entry in sourcepath + classpath
               if not os.path.exists(entry)]
    del MISSING_PATHS[:]
    MISSING_PATHS.extend(missing)
    for entry in missing:
        sys.stderr.write(
            "warning: %s is on the javadoc path but does not exist - build "
            "it first, or its classes will not resolve\n" % entry)

    for link in task.getElementsByTagName("link"):
        href = expand(link.getAttribute("href"), props)
        packagelist = expand(link.getAttribute("packagelistLoc"), props)
        if href and packagelist:
            args += ["-linkoffline", href, packagelist]

    # The documented set is every package found on the source path, not just the
    # grouped ones - the <group> entries only control presentation, and javadoc
    # files ungrouped packages under "Other Packages". Verified against
    # `ant -v javadoc`, which passes org.jfree.svg even though no group names it.
    # -exclude (from excludepackagenames) filters afterwards.
    if sourcepath:
        available = scan_packages(sourcepath)
        # Ant drops excludepackagenames before it builds the command line, so
        # filter here too rather than leaning on javadoc's -exclude to drop a
        # package that is also listed positionally. --all keeps them in, which is
        # the only way an excluded package gets documented at all.
        excluded = None if all_packages else task.getAttribute("excludepackagenames")
        if excluded:
            patterns = split_package_list(excluded)
            available = {p for p in available
                         if not any(package_matches(pat, p) for pat in patterns)}
        args += sorted(available)

    return args


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--mode", choices=("modern", "legacy"), default="modern",
                        help="modern: --main-stylesheet javadoc.css (default). "
                             "legacy: as build.xml stands.")
    parser.add_argument("--out", help="output directory (default: build.root/javadoc-modern)")
    parser.add_argument("--jdk", help="path to the javadoc binary")
    parser.add_argument("--dry-run", action="store_true", help="print the command and exit")
    options = parser.parse_args()

    doc = xml.dom.minidom.parse(BUILD_XML)
    task = find_javadoc_task(doc)
    props = load_properties()

    build_root = props.get("build.root", os.path.join(tempfile.gettempdir(), "build-i2p") + os.sep)
    suffix = "javadoc-modern" if options.mode == "modern" else "javadoc-legacy"
    out_dir = options.out or os.path.join(build_root, suffix)

    javadoc = options.jdk or os.path.join(os.path.dirname(sys.executable), "javadoc")
    if not options.jdk:
        javadoc = shutil.which("javadoc") or javadoc

    args = [javadoc] + build_args(task, props, out_dir, options.mode)

    if options.dry_run:
        print(" ".join(args))
        return 0

    if not shutil.which(javadoc) and not os.path.isfile(javadoc):
        raise SystemExit("javadoc not found: %s (use --jdk)" % javadoc)

    version = subprocess.run([javadoc, "--version"], capture_output=True, text=True)
    if options.mode == "modern":
        print("%s -> %s" % (version.stdout.strip() or version.stderr.strip(), out_dir))

    if os.path.isdir(out_dir):
        shutil.rmtree(out_dir)
    os.makedirs(out_dir, exist_ok=True)

    result = subprocess.run(args, cwd=REPO)
    log = result.stdout or ""

    # Counted the same way as .opencode/skills/javadoc-audit/jdcheck.sh so the two
    # runs are comparable. javadoc writes diagnostics to stderr.
    warnings = len(re.findall(r"warning:", result.stderr or ""))
    errors = len(re.findall(r"^error:", result.stderr or "", re.M))

    print("\n=== %s ===" % options.mode)
    print("  output   : %s (%d files)" % (out_dir, sum(len(f) for _, _, f in os.walk(out_dir))))
    print("  warnings : %d" % warnings)
    print("  errors   : %d" % errors)
    if result.returncode != 0:
        print("  javadoc exited %d - the log above is unreliable until that is fixed"
              % result.returncode)
    return result.returncode


if __name__ == "__main__":
    sys.exit(main())
