#!/usr/bin/env python3
"""Build the forked javadoc generator and run it against the I2P javadoc target.

Two jobs, both driven from here so they stay in step:

1. **Build.** Compile ``tools/javadoc/src`` with javac and stage the module
   resources beside the classes. Running it means ``--patch-module
   jdk.javadoc=<classes>``, which overlays our build on the host JDK's module and
   leaves the JDK itself untouched.

2. **Generate.** Feed the patched generator the same configuration ``ant
   javadoc-stock`` uses, read out of build.xml by javadoc-modern.py rather than
   duplicated here.

The javadoc configuration is deliberately *not* restated in this file. build.xml
is the single source of truth for the package groups, source path and classpath;
javadoc-modern.py already translates that task faithfully, and this script reuses
it. See wip/javadoc-fork-proposal.md for why the fork exists.

Usage:

  tools/javadoc/scripts/javadoc-fork.py                 # build if needed, then generate
  tools/javadoc/scripts/javadoc-fork.py --build-only
  tools/javadoc/scripts/javadoc-fork.py --rebuild       # force a rebuild
  tools/javadoc/scripts/javadoc-fork.py --dry-run      # print the commands only
  tools/javadoc/scripts/javadoc-fork.py --zip           # also write dist/javadoc.zip
  tools/javadoc/scripts/javadoc-fork.py --zip --minify  # both; minify runs before publishing
  tools/javadoc/scripts/javadoc-fork.py --zip --zip-level 9  # Ant-parity deflate level
  tools/javadoc/scripts/javadoc-fork.py --include-source  # embed each class's source
  tools/javadoc/scripts/javadoc-fork.py --publish dist/other
  tools/javadoc/scripts/javadoc-fork.py --out /tmp/x    # generate elsewhere, still publishes
  tools/javadoc/scripts/javadoc-fork.py --clean         # remove build output
  tools/javadoc/scripts/javadoc-fork.py --all           # document excluded packages too
  tools/javadoc/scripts/javadoc-fork.py --private       # document private members too

The generator writes to ${java.io.tmpdir}/build-i2p/javadoc-fork/doc, outside the
workspace, and only on success copies the result into dist/ in the project root,
replacing whatever was there. Publishing is skipped if the generator exits
non-zero, so a failed run cannot destroy documentation that is already good.
The page scripts are always bundled into one classic script (with esbuild when
installed, otherwise the in-house rewriter), so the documentation also works
opened straight from the file system, where browsers load no ES modules.
"""

import argparse
import concurrent.futures
import errno
import fcntl
import functools
import os
import re
import resource
import shlex
import shutil
import subprocess
import sys
import tempfile
import time
import zipfile
import zlib

import importlib.util
from concurrent.futures.process import BrokenProcessPool
from xml.dom import minidom

HERE = os.path.dirname(os.path.abspath(__file__))
# The scripts live one level under tools/javadoc/, which is where src/ and
# assets/ are; the repository root is two levels above that.
TOOLS = os.path.dirname(HERE)
REPO = os.path.dirname(os.path.dirname(TOOLS))
SRC = os.path.join(TOOLS, "src")
ASSETS = os.path.join(TOOLS, "assets")
# Artwork authored once and bundled into the output at build time rather than
# duplicated into assets/img - see bundle_watermark.
TEMPLATE = os.path.join(os.path.dirname(TOOLS), "template")
# Optional manual overrides (package groups and a few options) that let the fork
# be tuned without editing the shared build.xml. See the file for the format.
CONFIG = os.path.join(TOOLS, "javadoc.config")
MAIN_CLASS = "jdk.javadoc.internal.tool.Main"

# The doclet finds every file it copies into the generated documentation by a
# classpath lookup under this package: HtmlDoclet.resolveResource() asks for
# "resources/<name>" relative to jdk.javadoc.internal.doclets.formats.html. The
# icons therefore have to land at that path in the staged classes, which is why
# assets/img is copied here rather than read from assets/ at run time - the
# generator runs under --patch-module and sees only the staged tree.
RESOURCE_PACKAGE = os.path.join("jdk", "javadoc", "internal", "doclets",
                                "formats", "html")

# The four console themes the router ships (installer/resources/console/themes/
# console). Each carries a javadoc.css holding only its palette. That file belongs
# to the theme, not to the documentation: it is deployed beside the theme as
# docs/themes/console/<theme>/javadoc.css and the console serves it from
# /themes/console/<theme>/javadoc.css. A --console build bakes no theme name at
# all: every page resolves the console's active theme at load and links that
# theme's own palette (see _CONSOLE_PALETTE_SCRIPT), so one build serves all four
# and a theme change needs no rebuild. The name stays in the URL rather than a
# "current" alias because the console caches its theme files as immutable for 30
# days, so one URL cannot mean four palettes.
CONSOLE_THEMES = ("classic", "dark", "light", "midnight")
CONSOLE_THEME_DIR = os.path.join(REPO, "installer", "resources", "console",
                                 "themes", "console")
CONSOLE_PALETTE_PATH = "/themes/console/"
# Fallback for a documentation page the console did not frame: the console's own
# default theme, what an install with nothing configured asks for
# (CSSHelper.DEFAULT_THEME).
CONSOLE_THEME_DEFAULT = "dark"
# The console's own copy of the framed-page half of its iFrame Resizer, and the
# marker its host page measures to size the frame. Both are console-only: a
# standalone build has no /js/iframeResizer/ to load and no host to size it.
CONSOLE_RESIZER_SCRIPT = "/js/iframeResizer/iframeResizer.contentWindow.js"
# The other half of the console's framing contract: the framed page tells the host
# document when a document in the frame has loaded, and the host adopts the frame
# on that event (initResizer.js). Without it the host never measures the frame and
# the frame keeps whatever height CSS gave it.
CONSOLE_UPDATED_SCRIPT = "/js/iframeResizer/updatedEvent.js"
# The palette-contract stylesheet: every colour is a --p-* primitive, so a console
# palette that sets the primitives recolours the whole document. The stylesheet the
# doclet ships paints its own colours and cannot be retoned from outside.
CONSOLE_STYLESHEET = os.path.join(ASSETS, "css", "javadoc-console.css")

# The directories a generator writes the documentation's own stylesheet into, in
# the order a build can be asked about them: the fork's doclet ships its assets
# under assets/css, the host javadoc of JDK 21 and later under resource-files, and
# earlier ones under stylesheetfiles. A console build replaces that file in place,
# so it has to find it wherever this run wrote it; exactly one of the three exists
# in a generated tree.
DOC_STYLESHEET_DIRS = ("assets/css", "resource-files", "stylesheetfiles")

# The asset subdirectories that flatten into that one resources directory, so
# filenames must be unique across all of them.
ASSET_SUBDIRS = ("css", "img", "js")

# The fork compiles as the jdk.javadoc module (src/module-info.java) and runs
# patched into the host's jdk.javadoc, so it reaches jdk.internal.opt,
# jdk.internal.md and jdk.compiler through that module's own `requires` and the
# host descriptor's module graph. Neither --add-modules nor --add-exports is
# needed: both only affect classpath (unnamed-module) code, which this never is.

# Minimum host JDK, set by the vendored source rather than by its module graph.
# src/ is OpenJDK's jdk.javadoc at 27+35, and it is written against that release's
# jdk.compiler: the one-argument SourcePositions.getStartPosition(Tree) and
# getEndPosition(Tree), and JCDiagnostic.DiagnosticPosition.getEndPosition(EndPosTable),
# all added after JDK 25. Measured on this tree: 27.0.1.1 and 28-ea compile, 25.0.5.1
# and 24.0.2 fail with nine errors naming those methods. JDK 21 fails earlier, at
# module-info, for want of jdk.internal.md, the Markdown API the doclet parses comment
# text with. The floor is the release actually verified, not the one that merely
# introduced the newest requirement. A host older than the source patched over it
# would also fail at runtime, since the fork runs --patch-module into the host's own
# jdk.javadoc. Older JDKs are not merely discouraged, they cannot build this source -
# and the host's own javadoc, which needs nothing of the sort, is what the fallback
# runs on.
MIN_JDK = 27

# A JDK kept where JDK_ROOTS does not look - a CI runner's tool cache, an image with
# the JDK under a path of its own - is named here instead of being hunted for.
# --jdk still wins over it, and both win over the scan.
JDK_ENV = "JAVADOC_FORK_JDK"

# Where JDKs tend to be installed. Probed in order; every candidate is verified
# by running it rather than trusting the directory name.
JDK_ROOTS = [
    "/usr/lib/jvm",
    "/usr/java",
    "/opt/java",
    "/opt/jdk",
    os.path.expanduser("~/.sdkman/candidates/java"),
    os.path.expanduser("~/.asdf/installs/java"),
    "/Library/Java/JavaVirtualMachines",          # macOS
    "/opt/homebrew/opt",                          # Homebrew openjdk formulae
]

# A directory only counts as a JDK if it has both of these.
JDK_MARKERS = (("bin", "javac"), ("bin", "java"))


# `java -version` carries the feature version in its quoted banner; the bare
# digit scan is the fallback for a directory name like jdk-17.0.9.
_JAVA_VERSION = re.compile(r'version "(\d+)(?:\.(\d+))?')
_DIGITS = re.compile(r"\d+")


def parse_version(text):
    """Pull the feature version out of `java -version` output or a directory name."""
    match = _JAVA_VERSION.search(text)
    if match:
        major = int(match.group(1))
        minor = match.group(2)
        # 1.8 style: the feature version is the minor number.
        return (8 if (major == 1 and minor) else major)
    for number in _DIGITS.findall(text):
        value = int(number)
        if value >= MIN_JDK:
            return value
    return None


def jdk_version(jdk):
    """Feature version of a JDK, from its own java, or None if it will not run."""
    java = os.path.join(jdk, "bin", "java")
    if not os.path.isfile(java):
        return None
    try:
        result = subprocess.run([java, "-version"], capture_output=True,
                                text=True, timeout=30)
    except (OSError, subprocess.SubprocessError):
        return None
    return parse_version((result.stderr or "") + (result.stdout or ""))


def discover_jdks():
    """Every usable JDK found, newest first, as a list of (version, path)."""
    found = {}
    seen = set()
    for root in JDK_ROOTS:
        if not os.path.isdir(root):
            continue
        candidates = []
        try:
            candidates.append(root)
            candidates.extend(os.path.join(root, name)
                              for name in sorted(os.listdir(root)))
        except OSError:
            continue
        for candidate in candidates:
            # macOS nests the JDK at <bundle>/Contents/Home
            home = os.path.join(candidate, "Contents", "Home")
            if all(os.path.isfile(os.path.join(home, *m)) for m in JDK_MARKERS):
                candidate = home
            elif not all(os.path.isfile(os.path.join(candidate, *m))
                         for m in JDK_MARKERS):
                continue
            real = os.path.realpath(candidate)
            if real in seen:
                continue
            seen.add(real)
            version = jdk_version(candidate)
            if version is not None:
                found[candidate] = version
    return sorted(((v, p) for p, v in found.items()), reverse=True)


def select_jdk(explicit):
    """Pick the host JDK: --jdk, then $JAVADOC_FORK_JDK, then the newest found.

    Returns (version, path, skipped, named), named being True when the caller
    pointed at this JDK rather than the scan choosing it.
    """
    named = explicit or os.environ.get(JDK_ENV)
    if named:
        where = "--jdk" if explicit else JDK_ENV
        if not os.path.isdir(named):
            raise SystemExit("not a JDK home: %s (%s)" % (named, where))
        version = jdk_version(named)
        if version is None:
            raise SystemExit("could not run %s/bin/java (%s)" % (named, where))
        if version < MIN_JDK:
            raise SystemExit(
                "building this fork needs JDK %d or later; %s is JDK %d (from %s).\n"
                "The vendored doclet calls jdk.compiler methods added in JDK %d, so "
                "an older host cannot compile it at all."
                % (MIN_JDK, named, version, where, MIN_JDK))
        # Empty skipped list: nothing was filtered out, the caller chose this one.
        return version, os.path.realpath(named), [], True

    available = discover_jdks()
    usable = [(v, p) for v, p in available if v >= MIN_JDK]
    if not usable:
        detail = ", ".join("%s (%d)" % (os.path.basename(p), v)
                           for v, p in available) or "none found"
        raise SystemExit(
            "no JDK %d or later found. Looked in: %s\nFound: %s\n"
            "Pass --jdk, set %s, or install a newer JDK."
            % (MIN_JDK, ", ".join(JDK_ROOTS), detail, JDK_ENV))
    skipped = [(v, p) for v, p in available if v < MIN_JDK]
    return usable[0][0], os.path.realpath(usable[0][1]), skipped, False


def load_config_module():
    """Import javadoc-modern.py for its build.xml parsing and flag translation."""
    path = os.path.join(HERE, "javadoc-modern.py")
    spec = importlib.util.spec_from_file_location("javadoc_modern", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def load_svg_module():
    """Import svg-minify.py for its svgo pass over the inline diagrams."""
    path = os.path.join(HERE, "svg-minify.py")
    spec = importlib.util.spec_from_file_location("svg_minify", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module




def java_bin(jdk, name):
    return os.path.join(jdk, "bin", name)


# Set from --verbose in main(). Off by default: the build prints one bullet per
# major phase as it completes, each with its timing, then a total and the result.
# --verbose adds the JDK chosen, the minor phases, and the per-step detail.
# Diagnostics are never hidden - a non-zero warning/error count always prints.
VERBOSE = False

# Leading marker for every progress and result line the build prints.
BULLET = "\u2022 "


def vprint(*args, **kwargs):
    """Print only when --verbose is set; the default run stays minimal."""
    if VERBOSE:
        print(*args, **kwargs)


def report_jdk(version, jdk, skipped, chosen_explicitly):
    vprint("JDK %d  %s" % (version, jdk))
    home = os.environ.get("JAVA_HOME")
    if not chosen_explicitly and home and os.path.realpath(home) != jdk:
        vprint("  Note: JAVA_HOME is set to %s, which differs from the JDK selected"
               % home)
    for old, path in skipped:
        vprint("  Skipped JDK %d at %s (below the JDK %d minimum)"
               % (old, path, MIN_JDK))


def sources():
    out = []
    for dirpath, _, filenames in os.walk(SRC):
        out.extend(os.path.join(dirpath, name)
                   for name in filenames if name.endswith(".java"))
    return sorted(out)


def stamp(classes, version=None):
    """Newest source or resource mtime, so --rebuild is not needed every run.

    The JDK is part of the key. The fork is compiled against one release's
    jdk.javadoc and loaded into another's, which fails inside javadoc with an
    InternalError naming neither the JDK nor the cache, so a marker beside the
    classes records what compiled them and a different JDK forces a rebuild.
    """
    if version is not None:
        try:
            with open(jdk_marker(classes), encoding="ascii") as handle:
                if handle.read().strip() != str(version):
                    return False
        except OSError:
            return False
    newest = 0.0
    for root in (SRC, ASSETS):
        for dirpath, _, filenames in os.walk(root):
            for name in filenames:
                newest = max(newest, os.path.getmtime(os.path.join(dirpath, name)))
    try:
        built = os.path.getmtime(os.path.join(classes, "jdk", "javadoc", "doclet", "Doclet.class"))
    except OSError:
        return False
    return built > newest


def jdk_marker(classes):
    """Path recording which JDK compiled the cached classes.

    Beside the classes, not inside them: build() wipes the classes directory on
    every rebuild, and a file inside it would be on the module path.
    """
    return os.path.join(os.path.dirname(classes), "jdk.version")


def read_properties(path):
    """Read a Java .properties file: comments, continuations and escapes.

    The bundle files use backslash continuations, so a line-by-line split is not
    enough; java.util.Properties is not reachable from here, and its syntax in
    miniature is shorter than a dependency on a jar.
    """
    def unescape(text):
        out, i = [], 0
        while i < len(text):
            ch = text[i]
            if ch != "\\":
                out.append(ch)
                i += 1
                continue
            i += 1
            if i >= len(text):
                break
            nxt = text[i]
            i += 1
            out.append({"n": "\n", "t": "\t", "r": "\r", "\\": "\\"}.get(nxt, nxt))
        return "".join(out)

    props = {}
    with open(path, encoding="utf-8") as handle:
        pending = None
        for raw in handle:
            line = raw.rstrip("\r\n")
            if pending is None:
                if not line.strip() or line.lstrip().startswith(("#", "!")):
                    continue
            else:
                line = line.lstrip()
            if line.endswith("\\") and not line.endswith("\\\\"):
                pending = (pending or "") + line[:-1]
                continue
            entry = (pending or "") + line
            pending = None
            if "=" in entry:
                key, value = entry.split("=", 1)
            elif ":" in entry:
                key, value = entry.split(":", 1)
            else:
                continue
            props[unescape(key.strip())] = unescape(value.strip())
    return props


def bundle_sources(gen_dir):
    """Compile the fork's resource bundles into the class form the host image uses.

    The host's jdk.javadoc ships each bundle as a precompiled <name>.class beside
    the .properties file, and ResourceBundle prefers the class form - so a patched
    module that carries only the properties never has its strings read, and the
    pages come out worded by the host. Generating a ListResourceBundle class for
    every properties file in src/ puts the same bundle in the patch, where it
    shadows the host's copy.

    @param gen_dir where to write the generated sources
    @returns the generated source paths, newest-first irrelevant
    """
    if os.path.isdir(gen_dir):
        shutil.rmtree(gen_dir)
    os.makedirs(gen_dir)
    generated = []
    for dirpath, _, filenames in os.walk(SRC):
        for name in sorted(filenames):
            if not name.endswith(".properties"):
                continue
            path = os.path.join(dirpath, name)
            package = os.path.relpath(dirpath, SRC).replace(os.sep, ".")
            base = name[: -len(".properties")]
            props = read_properties(path)
            out = os.path.join(gen_dir, package.replace(".", os.sep), base + ".java")
            os.makedirs(os.path.dirname(out), exist_ok=True)
            with open(out, "w", encoding="utf-8") as java:
                java.write("package %s;\n\n"
                           "import java.util.ListResourceBundle;\n\n"
                           "/**\n"
                           " * The fork's strings for this bundle, in the class form the\n"
                           " * runtime image uses. Generated from %s by javadoc-fork.py;\n"
                           " * edit the properties file, not this class.\n"
                           " */\n"
                           "public class %s extends ListResourceBundle {\n"
                           "    private static final Object[][] CONTENTS = {\n"
                           % (package, name, base))
                for key in sorted(props):
                    java.write("        {%s, %s},\n"
                               % (java_string(key), java_string(props[key])))
                java.write("    };\n\n"
                           "    @Override\n"
                           "    protected Object[][] getContents() {\n"
                           "        return CONTENTS;\n"
                           "    }\n"
                           "}\n")
            generated.append(out)
    return generated


def java_string(value):
    """A Java string literal for a properties value, newlines and quotes included."""
    out = ['"']
    for ch in value:
        if ch == '"':
            out.append('\\"')
        elif ch == "\\":
            out.append("\\\\")
        elif ch == "\n":
            out.append("\\n")
        elif ch == "\r":
            continue
        elif ch == "\t":
            out.append("\\t")
        else:
            out.append(ch)
    out.append('"')
    return "".join(out)


def build(jdk, classes, quiet=False):
    """Compile src/ and stage resources at their package-relative paths."""
    if os.path.isdir(classes):
        shutil.rmtree(classes)
    os.makedirs(classes)

    gen_dir = os.path.join(os.path.dirname(classes), "gen")
    files = sources() + bundle_sources(gen_dir)
    if not files:
        raise SystemExit("no Java sources under %s" % SRC)

    cmd = [java_bin(jdk, "javac"), "-d", classes]
    cmd += files

    if not quiet:
        vprint("  Compiling %d sources -> %s" % (len(files), classes))
    result = subprocess.run(cmd)
    if result.returncode != 0:
        raise SystemExit("javac failed with exit %d" % result.returncode)

    stage_resources(classes, quiet)


def stage_resources(classes, quiet=False):
    """Copy non-Java files to the path matching their package declaration.

    This is the step that is easy to get wrong and fails silently. A resource
    under src/jdk/javadoc/internal/... belongs to a package named
    jdk.javadoc.internal..., so it has to land at classes/jdk/javadoc/internal/...
    Copying it anywhere else leaves the patched stylesheet.css, script.js and the
    element-list tables unused, and the generator silently emits the host JDK's
    own resources instead of ours.
    """
    count = 0
    resource_dir = os.path.join(classes, RESOURCE_PACKAGE, "resources")
    # Names occupying resource_dir directly, so a genuine src-vs-asset name
    # clash is still fatal while re-staging (or a concurrent run) just
    # overwrites its own kind.
    claimed = set()
    for dirpath, _, filenames in os.walk(SRC):
        for name in filenames:
            if name.endswith(".java"):
                continue
            source = os.path.join(dirpath, name)
            relative = os.path.relpath(source, SRC)
            target = os.path.join(classes, relative)
            if os.path.dirname(target) == resource_dir:
                claimed.add(name)
            os.makedirs(os.path.dirname(target), exist_ok=True)
            shutil.copy2(source, target)
            count += 1

    # assets/ holds the icons and the two scripts we author, kept out of src/ so
    # they sit beside the stylesheet they belong to rather than inside the
    # doclet's package tree. They still have to reach the generator as classpath
    # resources, so they are staged into the html doclet's resources directory
    # alongside the ones the doclet ships itself. Every asset subdirectory lands
    # in that one place: the doclet looks each file up by bare name.
    os.makedirs(resource_dir, exist_ok=True)
    for subdir in ASSET_SUBDIRS:
        source_dir = os.path.join(ASSETS, subdir)
        if not os.path.isdir(source_dir):
            continue
        for name in sorted(os.listdir(source_dir)):
            source = os.path.join(source_dir, name)
            if not os.path.isfile(source):
                continue
            if name in claimed:
                raise SystemExit(
                    "asset %s/%s collides with a resource of the same name"
                    % (subdir, name))
            claimed.add(name)
            target = os.path.join(resource_dir, name)
            shutil.copy2(source, target)
            count += 1

    if not quiet:
        vprint("  Staged %d resources at their package-relative paths" % count)


def fallback(reason):
    """Print, once, that this run is not using the forked generator.

    The host JDK's own javadoc takes the same arguments and writes the same doc
    set - the fork is jdk.javadoc with our doclet patched in - so the run goes on.
    What is lost is the fork's own markup: its sidebar, and source embedded in
    each class page, which reverts to a src-html tree. The palette, stylesheets
    and minify passes are the driver's work, not the doclet's, so they still apply.

    @param reason why the fork is not being used, phrased to read after
            "the forked generator "
    """
    print("%sjavadoc: the forked generator %s - falling back to the host JDK's own "
          "javadoc. The stylesheets, palette and minify passes still apply; the "
          "fork's markup does not (no fork sidebar, source as a src-html tree)."
          % (BULLET, reason))


def run(jdk, classes, args, log_path, stock=False):
    """Run the generator, writing its output to log_path.

    @param stock run the host JDK's own javadoc instead of the patched one, which
            is what the ant targets fall back to: same arguments, no fork
    @return the generator's exit code

    Output goes to a file rather than a pipe: combining a working directory with
    stderr=PIPE raises EBADF in some sandboxed environments, and the log is
    useful to keep around when a run misbehaves.
    """
    # Generator JVM tuning, measured on this build: ParallelGC (the throughput
    # collector) with the heap capped at 4g generates ~8% faster than the host
    # default, and faster than an oversized heap, which wastes time zeroing pages
    # the doc set never touches. -Xmx is a ceiling, not a reservation, so a larger
    # doc set can still grow into it. Override the whole string with
    # JAVADOC_FORK_JVM_OPTS (set it empty to fall back to the host JVM defaults).
    jvm_opts = os.environ.get("JAVADOC_FORK_JVM_OPTS")
    if jvm_opts is None:
        jvm_opts = "-Xms1g -Xmx4g -XX:+UseParallelGC"
    if stock:
        # The javadoc launcher takes a JVM flag only behind -J; the same tuning
        # applies, because the doc set and the work are the same.
        cmd = [java_bin(jdk, "javadoc")] + ["-J" + opt for opt in jvm_opts.split()]
        cmd += args
        vprint("  Running the host javadoc, unpatched")
    else:
        # --patch-module ignores (and warns about) a module-info.class in the patch:
        # the host's jdk.javadoc descriptor governs the module graph, not ours.
        module_info = os.path.join(classes, "module-info.class")
        if os.path.exists(module_info):
            os.remove(module_info)
        cmd = [java_bin(jdk, "java")] + jvm_opts.split()
        cmd += ["--patch-module", "jdk.javadoc=%s" % classes]
        cmd += ["-m", "jdk.javadoc/%s" % MAIN_CLASS] + args
        vprint("  Running patched generator")
    # javadoc writes its diagnostics to stderr.
    with open(log_path, "w", encoding="utf-8", errors="replace") as log:
        return subprocess.run(cmd, cwd=REPO, stdout=log, stderr=subprocess.STDOUT).returncode


# The two shapes a javadoc diagnostic arrives in: the "warning: text" form and
# the "warning - text" form a newer tool writes. One alternation each, compiled
# once rather than per run log.
_LOG_WARNINGS = re.compile(r"\bwarning:|\bwarning - ")
_LOG_ERRORS = re.compile(r"\berror:|\berror - ")


def count_diagnostics(log):
    """Count javadoc errors/warnings in a captured run log.

    Diagnostics are prefixed with the file path (and sometimes indented),
    so match on the "error:"/"warning:" token itself, not a line anchor;
    an anchored pattern silently reports a false 0 for every real failure.
    """
    return len(_LOG_ERRORS.findall(log)), len(_LOG_WARNINGS.findall(log))


def diagnostic_lines(log):
    """The log lines behind those counts, in order.

    The same two patterns as count_diagnostics, and they have to stay the same:
    the summary prints a count and then these lines, so a filter that disagrees
    with the counter prints a number with nothing under it. javadoc writes a
    diagnostic as ``path:line: error: message``, so an anchored filter matches
    almost none of them - the count is right and the explanation is missing.
    """
    return [line for line in log.splitlines()
            if _LOG_ERRORS.search(line) or _LOG_WARNINGS.search(line)]


def copy_favicon(out_dir, quiet=False):
    """Copy the favicons, as the Ant javadoc target does for the light one.

    The Ant javadoc target puts favicon.ico in the documentation root so the docs
    look like part of the site when served from the console. It goes to
    assets/img here instead, so that that root holds nothing but HTML documents;
    Head.java links both icons from every page, which is what a browser uses when
    one is declared, so the icon still appears. The dark variant is authored in
    assets/img and staged only as a classpath resource, so it is copied here too.
    """
    dest_dir = os.path.join(out_dir, "assets", "img")
    copied = False
    source = os.path.join(REPO, "installer/resources/eepsite/docroot/favicon.ico")
    if os.path.exists(source):
        os.makedirs(dest_dir, exist_ok=True)
        shutil.copy2(source, os.path.join(dest_dir, "favicon.ico"))
        copied = True
    elif not quiet:
        vprint("  Note: no favicon at %s" % source)
    dark = os.path.join(ASSETS, "img", "favicon-dark.png")
    if os.path.exists(dark):
        os.makedirs(dest_dir, exist_ok=True)
        shutil.copy2(dark, os.path.join(dest_dir, "favicon-dark.png"))
        copied = True
    elif not quiet:
        vprint("  Note: no dark favicon at %s" % dark)
    return copied


def _svg_data_uri(svg):
    """Percent-encode an SVG for use inside a CSS url("...") data URI.

    The bytes encoded are the ones that would end the URI, end the CSS
    declaration, or be eaten by the minifier: angle brackets, a colour's
    hash, semicolons, commas, parentheses, ampersands and whitespace.
    Double quotes become single, so the URI can sit inside double quotes.
    """
    s = svg.strip().replace("\n", "").replace('"', "'")
    for ch, enc in ((" ", "%20"), ("<", "%3C"), (">", "%3E"), ("#", "%23"),
                    (";", "%3B"), (",", "%2C"), ("(", "%28"), (")", "%29"),
                    ("&", "%26")):
        s = s.replace(ch, enc)
    return s


# The watermark's own markup: the opacity attribute the build drops, and the
# property in the shipped sheet that names the artwork by file.
_SVG_OPACITY = re.compile(r'\s*opacity="[^"]*"')
_SVG_CANNON = re.compile(r'--svg-cannon:[ \t]*url\([^)]*\)')


def bundle_watermark(out_dir, quiet=False):
    """Bundle the cannon watermark, with its baked-in group opacity stripped.

    The artwork is authored once in tools/template and left untouched there. The
    search page paints it as a recolourable mask whose fill and opacity the
    stylesheet owns, so the opacity the file ships with would silently multiply the
    one the stylesheet sets. That attribute is removed here, at bundle time, and the
    result lands beside the other icons the stylesheet loads from assets/img.

    The stylesheet names the watermark by file so the artwork stays one authored
    file; but a CSS mask is fetched in CORS mode, which no file:// URL passes, so
    the build also replaces the reference in the shipped images.css with the
    encoded artwork, and the watermark paints from the file system too. The file
    is still copied: if the rewrite ever misses - a renamed property, a
    hand-edited sheet - the http site still paints the watermark from it.
    """
    source = os.path.join(TEMPLATE, "cannon.svg")
    if not os.path.exists(source):
        if not quiet:
            vprint("  Note: no watermark at %s" % source)
        return False
    with open(source, encoding="utf-8") as handle:
        svg = handle.read()
    svg = _SVG_OPACITY.sub("", svg)
    dest_dir = os.path.join(out_dir, "assets", "img")
    os.makedirs(dest_dir, exist_ok=True)
    with open(os.path.join(dest_dir, "cannon.svg"), "w", encoding="utf-8") as handle:
        handle.write(svg)
    images = os.path.join(out_dir, "assets", "css", "images.css")
    if os.path.isfile(images):
        with open(images, encoding="utf-8") as handle:
            css = handle.read()
        uri = 'url("data:image/svg+xml,%s")' % _svg_data_uri(svg)
        new = _SVG_CANNON.sub("--svg-cannon: " + uri, css, count=1)
        if new != css:
            with open(images, "w", encoding="utf-8") as handle:
                handle.write(new)
    return True


BLOCK_TAGS = frozenset((
    "address", "article", "aside", "blockquote", "body", "caption", "col",
    "colgroup", "dd", "details", "dialog", "div", "dl", "dt", "fieldset",
    "figcaption", "figure", "footer", "form", "h1", "h2", "h3", "h4", "h5",
    "h6", "head", "header", "hgroup", "hr", "html", "legend", "li", "main",
    "nav", "ol", "optgroup", "option", "p", "pre", "section", "summary",
    "table", "tbody", "td", "tfoot", "th", "thead", "tr", "ul",
))
# Text here is rendered exactly as written, so whitespace inside it is content
# and must survive. The whitespace between these is layout, not text.
VERBATIM_TAGS = frozenset(("pre", "code", "script", "style", "textarea", "samp", "kbd"))
# Document metadata. Whitespace between these is not rendered either, and it is
# the bulk of what is left between tags in a generated page.
METADATA_TAGS = frozenset(("title", "meta", "link", "base"))
BLOCK_TAGS = BLOCK_TAGS | METADATA_TAGS


def _next_html_chunk(text, i):
    """Return (is_text, chunk, position after it) for the chunk starting at i.

    A chunk is either a tag, from '<' to the matching '>', or the text between
    tags. A tag is anything from '<' to the matching '>', which is enough for
    generated javadoc: it emits no script or style bodies of its own, and those
    two are handled as verbatim text below."""
    lt = text.find("<", i)
    if lt < 0:
        return True, text[i:], len(text)
    if lt > i:
        return True, text[i:lt], lt
    # comments, doctype, and closing tags all end at the first '>'
    gt = text.find(">", lt)
    if gt < 0:
        return True, text[lt:], len(text)
    return False, text[lt:gt + 1], gt + 1


# The patterns the minifier asks for on every chunk, compiled once. A large page
# is a hundred thousand chunks and re.search() with a pattern string looks the
# pattern up in a cache on every call, which costs more than the match does.
# The alternation is sorted so the pattern, and the program compiled from it, is
# the same from run to run.
_VERBATIM_CLOSE = re.compile(r"</\s*(%s)\s*>" % "|".join(sorted(VERBATIM_TAGS)), re.I)
_VERBATIM_OPEN = re.compile(r"<\s*(%s)\b" % "|".join(sorted(VERBATIM_TAGS)), re.I)
_TAG_NAME = re.compile(r"</?\s*([a-z][a-z0-9-]*)", re.I)
_NEWLINE_GAP = re.compile(r"\s*\n\s*")


def _copy_verbatim(text, i, out):
    """Copy the verbatim run that starts at i and return where the document
    resumes after its closing tag.

    i sits just past the opening tag, which the caller has already written out:
    the run this appends is the body and the closing tag, never the opener a
    second time.

    The body goes across whole rather than chunk by chunk: inside a <pre>, a
    <code> or a <script> the whitespace is content, so there is nothing to
    decide, and a page that carries its own source keeps megabytes of Java in
    these elements. The run ends at the first closing verbatim tag, and that tag
    ends at the '>' which ends the match - a chunk never holds a '>' before its
    own end, so the match's '>' is the end of its chunk either way.
    """
    found = _VERBATIM_CLOSE.search(text, i)
    if found is None:
        out.append(text[i:])
        return len(text)
    gt = text.find(">", found.start())
    stop = len(text) if gt < 0 else gt + 1
    out.append(text[i:stop])
    return stop


def minify_html(text):
    """Collapse generated markup without changing what a reader sees.

    Javadoc writes its own markup bare and does not pretty-print it, but a doc
    comment is copied through verbatim, so the slack here is the whitespace
    between tags and the quoted values the generator left behind. Whitespace is
    dropped when it sits between two block-level tags, where it is layout and
    renders as nothing, and collapsed to a single space otherwise, where it is a
    word break that a reader would otherwise lose. Quoted values are unquoted
    where the tokenizer reads the same value either way - see _ATTR_QUOTED for
    the case where it does not."""
    out = []
    prev_tag = None      # name of the last tag, opening or closing
    in_svg = False       # inside <svg>, which is foreign content, not HTML
    pending_space = False
    pending_newline = False
    i = 0
    n = len(text)
    while i < n:
        is_text, chunk, next_i = _next_html_chunk(text, i)
        if is_text:
            i = next_i
            if _VERBATIM_OPEN.search(chunk):
                # Generated markup never reaches this branch - a text chunk
                # holds no '<' - but hand-written doc comments can open a
                # verbatim element inside a text node.
                out.append(chunk)
                i = _copy_verbatim(text, i, out)
                continue
            if not chunk.strip():
                # A gap containing a newline is indentation, not spacing: the
                # generator breaks lines between elements and never puts a
                # meaningful space on a line of its own. A gap with no newline is
                # a space a reader can see, so it is kept unless both the element
                # before it and the element after it are block level.
                pending_newline = "\n" in chunk
                pending_space = not pending_newline
                continue
            if pending_newline and out:
                pending_newline = False      # indentation: renders as nothing
            elif pending_space and out:
                out.append(" ")
            pending_space = False
            # Newlines only ever indent generated markup; the surrounding text
            # carries the spacing that matters. Leading space on a chunk of text
            # is spacing between it and the element beside it and is kept: in
            # "A</a> - Class in" the dash is joined to the A if it goes. A gap of
            # its own is handled above.
            body = _NEWLINE_GAP.sub(" ", chunk) if "\n" in chunk else chunk
            if body[:1].isspace() and out:
                out.append(" ")
            out.append(body.strip())
            if chunk[-1:].isspace():
                pending_space = True
            continue
        if chunk.startswith("<!--"):
            pending_space = False
            pending_newline = False
            i = next_i
            continue
        found = _TAG_NAME.match(chunk)
        name = found.group(1).lower() if found else None
        if name in BLOCK_TAGS or (prev_tag in BLOCK_TAGS and name in BLOCK_TAGS):
            pending_space = False       # nothing renders in the gap
        elif pending_space and out:
            out.append(" ")
        pending_space = False
        pending_newline = False
        if name == "svg":
            # Foreign content. An inline diagram is also an XML document, and
            # XML has no bare attribute values, so inside <svg> the quotes stay:
            # the element can then be lifted out of the page and still parse,
            # which is exactly what svg-minify.py and the render harness do.
            in_svg = not chunk.startswith("</")
        if name:
            prev_tag = name
        # The generator writes its attributes bare already, so the unquote pass
        # only earns its keep on a tag that still carries a quoted value.
        bare = not in_svg and ('"' in chunk or "'" in chunk)
        out.append(_ATTR_QUOTED.sub(_unquote_attr, chunk) if bare else chunk)
        # Every tag advances the scan, not just the ones that open a verbatim
        # element. A tag that left i where it stood was read again forever, and
        # the pass never ended: it just appended the same tag until the worker
        # ran the machine out of memory.
        i = next_i
        if _VERBATIM_OPEN.search(chunk) and not chunk.startswith("</"):
            # The opening tag went out above like any other, so the body is
            # copied from where that tag ends through its closing tag.
            i = _copy_verbatim(text, i, out)
    return "".join(out)


# An attribute value may be written without quotes only when it is non-empty and
# contains none of: space, tab, newline, quote, apostrophe, =, <, > or backtick.
# Anything else - a class list, a URL with a query string, a value carrying
# entities - keeps its quotes, because dropping them there would either change
# the markup or silently truncate the value at the first space.
#
# The lookahead is not decoration. A bare value runs to the first space or '>',
# so a '/' that closed the tag is swallowed INTO the value: rx="6"/ becomes
# rx=6/ and the value is "6/". Worse, that '/' was the self-closing flag, and
# with the tokenizer inside the value it never sets it - so in foreign content
# (SVG) the element stays open and every later sibling becomes its child, which
# is how a whole diagram loses all but its first box. The last attribute of a
# self-closing tag therefore keeps its quotes.
UNSAFE_IN_BARE_VALUE = frozenset(" \t\n\r\"'`=<>")
_ATTR_QUOTED = re.compile(r"(\s[A-Za-z_:][-\w:.]*)=(\"[^\"<>]*\"|'[^'<>]*')(?![/])")


# The viewport meta is the one value in the output whose spaces are decoration
# rather than content: browsers split it on commas and ignore blanks. Every
# other spaced value - a class list, a title, a data attribute - keeps its quotes,
# because a bare value ends at the first space and the attribute would silently
# be truncated.
def _unquote_attr(match):
    """Remove the quotes around one attribute value when the value can stand bare."""
    name, quoted = match.group(1), match.group(2)
    value = quoted[1:-1]
    if not value:
        return match.group(0)                 # empty: quotes are what makes it legal
    if UNSAFE_IN_BARE_VALUE.intersection(value) or "&" in value:
        return match.group(0)                 # entity or space or delimiter
    return name + "=" + value


def _end_of_css_string(text, i):
    """Return the index just past the string literal that starts at i.

    The opening quote sits at i and a backslash escapes whatever follows it, so
    the literal ends at its own closing quote - or at the end of the sheet when
    one is never closed - and nothing inside is scanned for comment or url()
    syntax."""
    quote = text[i]
    j = i + 1
    n = len(text)
    while j < n:
        if text[j] == "\\":
            j += 2
            continue
        if text[j] == quote:
            return j + 1
        j += 1
    return n


# The two collapses the scan below cannot make as it walks: the whitespace on
# either side of a rule's punctuation, and the empty rule that leaves behind.
_CSS_AROUND_PUNCT = re.compile(r"\s*([{};:,>~])\s*")
_CSS_EMPTY_RULE = re.compile(r";}")


def minify_css(text):
    """Strip comments and layout whitespace from a stylesheet.

    Whitespace is collapsed as the scan walks, not by a pass over the finished
    text, because a run of spaces inside a quoted value has to survive and a
    regex cannot tell it from layout. String literals and the body of a url()
    are copied out whole, so neither a '/* */' pair nor a run of spaces inside
    one is mistaken for something to collapse.

    The collapse is a flag and one space, not a substitution per character: a
    stylesheet is a hundred thousand characters and a sub() on each one costs
    more than the rest of this function put together."""
    out = []
    i = 0
    n = len(text)
    url_depth = 0
    pending_space = False

    while i < n:
        c = text[i]
        if url_depth:
            # The argument may be a quoted string that itself contains ')' - a
            # data: URI does - so the literal is copied whole before looking for
            # the closing parenthesis of the url() function itself.
            if c in "\"'":
                j = _end_of_css_string(text, i)
                out.append(text[i:j])
                i = j
                continue
            if c == ")":
                url_depth -= 1
            out.append(c)             # verbatim: spacing inside url() is content
            i += 1
            continue
        if c.isspace():
            pending_space = True      # a run of layout whitespace is one space
            i += 1
            continue
        if pending_space:
            out.append(" ")
            pending_space = False
        if c in "\"'":
            j = _end_of_css_string(text, i)
            out.append(text[i:j])      # verbatim: spacing inside is content
            i = j
            continue
        if c == "/" and i + 1 < n and text[i + 1] == "*":
            end = text.find("*/", i + 2)
            i = n if end < 0 else end + 2
            out.append(" ")           # so a comment does not fuse two tokens
            continue
        if c in "uU" and text[i:i + 4].lower() == "url(":
            url_depth = 1
            out.append(text[i:i + 4])
            i += 4
            continue
        out.append(c)
        i += 1
    s = "".join(out)
    s = _CSS_AROUND_PUNCT.sub(r"\1", s)
    s = _CSS_EMPTY_RULE.sub("}", s)
    return s.strip()


# A script that opens with a top-level import or export is an ES module and
# needs terser's module parser; the check is one anchored match, not a scan.
_JS_MODULE = re.compile(r"^\s*(?:import|export)\b", re.MULTILINE)


def _js_has_work(text):
    """True when a script has anything a minifier could take.

    The check is for the two things that make a file minifiable at all: a comment
    marker, and layout whitespace - indentation, a blank line, a space before a
    line break or at the end. Neither is present in the files the generator writes
    for itself: the search indexes and the inheritance-tree data are one line of
    data with no comment in it, and terser spends 1.2s parsing 4.3 MB of that
    (member-search-index.js) to return it byte for byte. Anything a human wrote
    has comments or indentation, so it still goes through the minifier.
    """
    return ("/" in text or " \n" in text or "\t\n" in text
            or "\n " in text or "\n\t" in text or "\n\n" in text
            or text.endswith((" ", "\t")))


def minify_js(text):
    """Minify a script with terser: compress and strip, but never rename.

    Terser does the token-level work a hand-rolled scanner can't safely do -
    comments, indentation and the whitespace between tokens all go - while
    ``--compress`` without ``--mangle`` leaves every identifier readable, so the
    shipped file is smaller, not obfuscated. ``--ecma 2020`` matches the source
    (optional chaining, nullish coalescing, template literals) so nothing is
    down-levelled into different code. Top-level names are left alone (terser's
    ``toplevel`` is off), which matters because the HTML calls these scripts'
    globals directly. When terser is absent or rejects the input, the
    conservative in-house stripper below keeps the build working without node.

    A file with nothing to take is returned as it came, before either tool is
    started - see _js_has_work.
    """
    if not _js_has_work(text):
        return text
    terser = shutil.which("terser")
    if terser:
        args = [terser, "--compress", "--ecma", "2020", "--comments", "false"]
        # ES modules need terser's module parser; classic scripts (search.js, the
        # index files) must NOT get --module, which would force strict-mode
        # assumptions on their bare global assignments.
        if _JS_MODULE.search(text):
            args.append("--module")
        try:
            proc = subprocess.run(
                    args,
                    input=text, capture_output=True, text=True, timeout=120)
            if proc.returncode == 0 and proc.stdout.strip():
                return proc.stdout
        except (OSError, subprocess.SubprocessError):
            pass
    return _minify_js_fallback(text)


# The two collapses the fallback stripper makes once the scan is done: the
# indentation on a line break, and the blank lines that leaves behind.
_JS_INDENT = re.compile(r"[ \t]*\n[ \t]*")
_JS_BLANK_LINES = re.compile(r"\n{2,}")


def _minify_js_fallback(text):
    """Strip comments from a script and drop its indentation.

    Deliberately conservative: identifiers are not renamed and expressions are
    not folded, because doing either without a parser risks changing behaviour in
    a way nothing downstream would catch. What is removed is comments and
    leading whitespace. The scanner tracks string, template and regex literals so
    a '//' inside one is not mistaken for a comment. minify_js has already
    returned the files with nothing to take, so this scan only ever runs on a
    script that has comments or layout whitespace in it."""
    out = []
    i = 0
    n = len(text)
    # True when a '/' starts a regex rather than a division: decided by the last
    # significant token, which is the usual heuristic and holds for this code.
    def regex_allowed():
        for ch in reversed(out):
            if ch in " \t\r\n":
                continue
            return ch not in ")]}" and not ch.isalnum() and ch not in "_$."
        return True
    while i < n:
        c = text[i]
        if c == "/" and i + 1 < n and text[i + 1] == "/":
            end = text.find("\n", i)
            i = n if end < 0 else end
            continue
        if c == "/" and i + 1 < n and text[i + 1] == "*":
            end = text.find("*/", i + 2)
            i = n if end < 0 else end + 2
            continue
        if c in "\"'`":
            j = i + 1
            while j < n:
                if text[j] == "\\":
                    j += 2
                    continue
                if text[j] == c:
                    j += 1
                    break
                j += 1
            out.append(text[i:j])
            i = j
            continue
        if c == "/" and regex_allowed():
            j = i + 1
            closed = False
            in_class = False
            while j < n:
                if text[j] == "\\":
                    j += 2
                    continue
                if text[j] == "[":
                    in_class = True
                elif text[j] == "]":
                    in_class = False
                elif text[j] == "/" and not in_class:
                    j += 1
                    closed = True
                    break
                elif text[j] == "\n":
                    break
                j += 1
            if closed:
                while j < n and text[j].isalpha():   # flags
                    j += 1
                out.append(text[i:j])
                i = j
                continue
        out.append(c)
        i += 1
    s = "".join(out)
    s = _JS_INDENT.sub("\n", s)       # indentation, but keep line breaks
    s = _JS_BLANK_LINES.sub("\n", s)
    return s.strip() + "\n"


# The page scripts are ES modules in the tool tree, but the generated pages ask
# for main.js as one classic deferred script. Browsers refuse to load an ES
# module over file:// - every file URL is its own opaque origin, so the module
# fetch fails the CORS check before it starts - and a double-clicked index.html
# would otherwise lose search, tabs, theme and sidebar. The import and export
# forms below are exactly what the shipped scripts use: single-line named
# imports from sibling files, and function/const exports.
JS_ENTRY = "main.js"
_JS_IMPORT_RE = re.compile(
        r'^[ \t]*import[ \t]*\{([^}]*)\}[ \t]*from[ \t]*"(\./[^"]+)";', re.MULTILINE)
_JS_EXPORT_RE = re.compile(
        r'^export[ \t]+(function|const|let|class)[ \t]+([A-Za-z_$][\w$]*)', re.MULTILINE)


def _js_module_graph(js_dir, entry_name):
    """Resolve the entry script's module graph from its import statements.

    The graph is read from the sources rather than kept as a list, so a module
    added to the scripts is bundled without also editing this file. Returns the
    module names with dependencies before their dependents.
    """
    order = []
    seen = set()

    def visit(name):
        if name in seen:
            return
        seen.add(name)
        path = os.path.normpath(os.path.join(js_dir, name))
        if not os.path.isfile(path):
            raise FileNotFoundError(path)
        with open(path, encoding="utf-8") as f:
            text = f.read()
        for m in _JS_IMPORT_RE.finditer(text):
            visit(m.group(2))
        order.append(name)

    visit(entry_name)
    return order


def _bundle_js_fallback(js_dir, order, entry_name):
    """Rewrite the module graph into one classic script, without node.

    Each module becomes a function in a tiny registry: its imports turn into
    __require calls and its exports are collected onto the module object, so
    every module keeps its own scope exactly as the ES module had, and no name
    from one file can collide with another. The registry is called in strict
    mode because ES module code is strict code.
    """
    parts = []
    for name in order:
        with open(os.path.join(js_dir, name), encoding="utf-8") as f:
            text = f.read()
        exports = [m.group(2) for m in _JS_EXPORT_RE.finditer(text)]
        body = _JS_IMPORT_RE.sub(
                lambda m: 'const {%s} = __require("%s");' % (m.group(1), m.group(2)),
                text)
        body = _JS_EXPORT_RE.sub(lambda m: "%s %s" % (m.group(1), m.group(2)), body)
        tail = "".join("exports.%s = %s;\n" % (n, n) for n in exports)
        parts.append('__define("%s", function (module, exports, __require) {\n%s\n%s});\n'
                     % (name, body.rstrip("\n"), tail))
    return (
            "/* One classic script bundled from the module sources by javadoc-fork.py.\n"
            " * The sources stay ES modules in the tool tree (tools/javadoc/assets/js);\n"
            " * this single file is what the pages load, so the documentation also runs\n"
            " * opened straight from the file system, where browsers load no modules. */\n"
            "(function () {\n"
            '  "use strict";\n'
            "  var __defs = {}, __cache = {};\n"
            "  function __define(id, fn) { __defs[id] = fn; }\n"
            "  function __require(id) {\n"
            "    var m = __cache[id];\n"
            "    if (!m) {\n"
            "      m = __cache[id] = { exports: {} };\n"
            "      __defs[id](m, m.exports, __require);\n"
            "    }\n"
            "    return m.exports;\n"
            "  }\n"
            + "".join(parts)
            + '  __require("%s");\n' % entry_name
            + "})();\n")


def bundle_js(out_dir):
    """Bundle the entry script's module graph into one classic main.js.

    The generator copies the module sources into the output and the HTML asks
    for main.js as a deferred classic script; this rewrites main.js into the
    single file that script needs and removes the module files it inlined. The
    search data (search.js and the five index files) is already classic and
    stays separate and lazily injected: it is megabytes of data, and folding it
    into the bundle would put it back on the critical path.

    esbuild does the job when it is installed; the in-house rewriter above
    covers the same graph with no dependencies. A main.js with no imports is
    already a classic script, and a build without the page scripts at all is
    left as it is.
    """
    js_dir = os.path.join(out_dir, "assets", "js")
    entry = os.path.join(js_dir, JS_ENTRY)
    if not os.path.isfile(entry):
        return
    with open(entry, encoding="utf-8") as f:
        text = f.read()
    if not _JS_IMPORT_RE.search(text):
        return
    order = _js_module_graph(js_dir, JS_ENTRY)
    bundle = None
    esbuild = shutil.which("esbuild")
    if esbuild:
        tmp = tempfile.NamedTemporaryFile(mode="r", suffix=".js", delete=False)
        tmp.close()
        try:
            proc = subprocess.run(
                    [esbuild, "--bundle", "--format=iife", "--target=es2020",
                     "--outfile=" + tmp.name, entry],
                    capture_output=True, text=True, timeout=120)
            if proc.returncode == 0 and os.path.getsize(tmp.name) > 0:
                with open(tmp.name, encoding="utf-8") as f:
                    bundle = f.read()
        except (OSError, subprocess.SubprocessError):
            pass
        finally:
            os.unlink(tmp.name)
    if bundle is None:
        bundle = _bundle_js_fallback(js_dir, order, JS_ENTRY)
    with open(entry, "w", encoding="utf-8") as f:
        f.write(bundle)
    for name in order:
        if name != JS_ENTRY:
            os.remove(os.path.join(js_dir, name))


MINIFIERS = {".html": minify_html, ".css": minify_css, ".js": minify_js}
# The HTML is minified in the same pass that rewrites its external links, so the
# separate asset pass has only the CSS and the scripts left to do.
ASSET_MINIFIERS = {".css": minify_css, ".js": minify_js}


# A pool sized to the cores and not to the memory is how this build takes the
# machine down. Every worker that runs long enough grows, and when the machine
# runs out the kernel kills whatever is cheapest to kill - which, with the whole
# user session sitting at oom_score_adj -500, is the desktop and not the build.
# So each worker gets a hard ceiling on its address space, is recycled often
# enough that allocator churn cannot accumulate across a run, and is made the
# OOM killer's first choice instead of the session it runs under.
# Overridable: JAVADOC_FORK_WORKER_MEM_MB, JAVADOC_FORK_WORKER_ITEMS.
WORKER_MEM_MB = int(os.environ.get("JAVADOC_FORK_WORKER_MEM_MB") or 3072)
# A child is recycled after this many work items - a chunk is chunksize files -
# so whatever a worker's allocator took, it cannot carry across a whole run.
WORKER_ITEMS = int(os.environ.get("JAVADOC_FORK_WORKER_ITEMS") or 64)
# Seconds one pool result may take before _pimap calls the pool dead. One item is
# one page through one minifier, or one file deflated for the archive - seconds of
# work - so this is a watchdog for a pool whose children are gone, not a limit any
# real pass approaches. Overridable: JAVADOC_FORK_RESULT_S.
POOL_RESULT_S = int(os.environ.get("JAVADOC_FORK_RESULT_S") or 900)


def _available_mib():
    """MemAvailable from procfs, or 0 where there is no procfs to ask."""
    try:
        with open("/proc/meminfo") as handle:
            for line in handle:
                if line.startswith("MemAvailable:"):
                    return int(line.split()[1]) // 1024
    except (OSError, ValueError, IndexError):
        pass
    return 0


def _bound_worker():
    """Run in a pool child to cap it: its address space, and its standing with
    the OOM killer.

    A worker that runs past its ceiling raises MemoryError on one file instead
    of pushing the machine into a global OOM, and the raised score means that if
    memory does run out, the build is what the kernel takes, not the session."""
    try:
        limit = WORKER_MEM_MB * 2**20
        resource.setrlimit(resource.RLIMIT_AS, (limit, limit))
    except (ValueError, OSError):
        pass
    try:
        with open("/proc/self/oom_score_adj", "w") as handle:
            handle.write("500")
    except OSError:
        pass


def _pimap(worker, jobs, chunksize=None):
    """Apply a top-level worker function to every job in parallel, yielding the
    results in job order.

    The HTML post-processing passes (minify, externalize) and the archive writer
    run a pure function over every generated file; that is CPU-bound Python, so a
    process pool (not threads - the GIL would serialize it) scales it across the
    cores. Falls back to a serial loop for a single core or a trivial job count,
    where pool startup would cost more than it saves. The worker must be a
    module-level function so it pickles to the children. Results come back in job
    order, which is what lets the zip writer lay its members down in a fixed
    order while the children run ahead of it.

    The pool is sized by what the machine can actually afford as well as by the
    cores, and every child is bounded by _bound_worker.

    A child that dies - taken by the OOM killer, by a memory cgroup's wall, by any
    signal - takes its chunk with it. The executor reports that as
    BrokenProcessPool, and in one failure mode (every child gone at once) it
    reports nothing and the map waits forever. Both are survivable here, because
    the work is a pure function over independent files: the remaining jobs are run
    in this process and the run finishes, slower. The timeout is the watchdog for
    the silent case - one item is one page through one minifier, seconds of work -
    so it sits far above any real pass and only fires on a wedged pool.

    The chunk is sized to the job count rather than fixed. One chunk per four
    workers keeps the task round-trips far below the work in them for a walk of
    thousands of pages, and still spreads a dozen assets over a dozen workers -
    which a fixed chunk of 32 did not: twelve jobs were one chunk, handed to one
    worker while the rest of the pool sat idle.
    """
    workers = int(os.environ.get("JAVADOC_FORK_JOBS") or os.cpu_count() or 1)
    free = _available_mib()
    if free:
        workers = max(1, min(workers, free // WORKER_MEM_MB))
    if len(jobs) < 2 or workers < 2:
        for job in jobs:
            yield worker(job)
        return
    if chunksize is None:
        chunksize = max(1, len(jobs) // (workers * 4))
    limits = {"initializer": _bound_worker}
    if sys.version_info >= (3, 11):
        # Recycling is the other half of the ceiling: a worker that never exits
        # keeps whatever its allocator took, however briefly it needed it.
        limits["max_tasks_per_child"] = WORKER_ITEMS
    pool = concurrent.futures.ProcessPoolExecutor(max_workers=workers, **limits)
    done = 0
    try:
        for result in pool.map(worker, jobs, chunksize=chunksize,
                               timeout=POOL_RESULT_S):
            done += 1
            yield result
    except (BrokenProcessPool, TimeoutError) as exc:
        # chunksize batches the calls, not the results: map yields one result per
        # job in job order, so `done` is exactly how many jobs are finished and
        # jobs[done:] is the rest of them.
        print("%spool: %s after %d of %d items - finishing in this process"
              % (BULLET, type(exc).__name__, done, len(jobs)))
        for job in jobs[done:]:
            yield worker(job)
    finally:
        # wait=False: a wedged child must not hold the run open once its work has
        # already been done here.
        pool.shutdown(wait=False, cancel_futures=True)


def _pmap(worker, paths, chunksize=None):
    """_pimap, collected into a list, for callers that need every result."""
    return list(_pimap(worker, paths, chunksize))


# An external link is one whose href is an absolute http(s) URL: it leaves the
# generated documentation. Internal links are relative and left alone.
_HTTP_URL = re.compile(r"https?://", re.I)
# Defensive scheme upgrade: build.properties already ships https, but an override
# or a hand-written URL in a doc comment could still carry http for Oracle's API.
_ORACLE_HTTP = re.compile(r"^http://(docs\.oracle\.com)", re.I)
_ANCHOR = re.compile(r"<a\b[^>]*>", re.I)
_ATTR = re.compile(r'''(href|rel|target)\s*=\s*("([^"]*)"|'([^']*)'|([^\s>]+))''', re.I)


def _attr_value(match):
    return match.group(3) or match.group(4) or match.group(5) or ""


def _externalize_anchor(tag):
    """Add a new-tab target and privacy rel to one external anchor."""
    attrs = list(_ATTR.finditer(tag))
    href = next((m for m in attrs if m.group(1).lower() == "href"), None)
    if href is None or not _HTTP_URL.match(_attr_value(href)):
        return tag                                   # no href, or a relative link
    url = _ORACLE_HTTP.sub(r"https://\1", _attr_value(href))
    tag = tag[:href.start()] + 'href="%s"' % url + tag[href.end():]
    attrs = list(_ATTR.finditer(tag))
    rel = next((m for m in attrs if m.group(1).lower() == "rel"), None)
    if rel is not None:
        tokens = _attr_value(rel).split()
        tokens += [t for t in ("noopener", "noreferrer") if t not in tokens]
        tag = tag[:rel.start()] + 'rel="%s"' % " ".join(tokens) + tag[rel.end():]
    else:
        tag = tag[:2] + ' rel="noopener noreferrer"' + tag[2:]
    if not any(m.group(1).lower() == "target" for m in _ATTR.finditer(tag)):
        tag = tag[:2] + ' target="_blank"' + tag[2:]
    return tag


def _externalize_text(text):
    """Return the text with every external anchor given a new tab target and a
    no-referrer relationship."""
    return _ANCHOR.sub(lambda m: _externalize_anchor(m.group(0)), text)


# A pre holding one line is a sample a sentence names, not a block of code. The
# stylesheet pads a pre for a multi-line sample - the padding is a share of the
# block's width, so a one-liner ends up with more space below its line than beside
# it. The generator cannot tell the two apart: both are a <pre> written in a doc
# comment. The pass that already reads every page marks the single-line ones, and
# the stylesheet gives them the padding of an inline code span.
_PRE_BLOCK = re.compile(r"(<pre\b[^>]*>)(.*?</pre>)", re.S)


def _one_line_pre(text):
    """Return the text with a class on every pre whose content is a single line.

    A pre already carrying a class is left alone: whatever marked it knows something
    about it. A trailing newline is not a second line - a doc comment's <pre> ends
    with one - so the content is stripped before it is counted, and a pre left empty
    by that strip holds no sample to mark.
    """
    def mark(match):
        tag, body = match.group(1), match.group(2)
        content = body[:-len("</pre>")].strip()
        if "class=" in tag or not content or "\n" in content:
            return match.group(0)
        return tag[:-1] + ' class="oneLine">' + body
    return _PRE_BLOCK.sub(mark, text)


# The page marks itself framed, before the first stylesheet, so the framed layout
# is in force from the first paint rather than arriving with the page scripts.
_FRAMED_MARK = ('<script>if(top!==self)document.documentElement.className+=" framed"'
                '</script>')
# The documentation's own stylesheet link, the anchor the palette goes after. The
# href is not matched - the file it names is unique on the page - so the directory
# the generator wrote it to does not matter, and it differs by generator: the fork
# ships its assets under assets/css, the host javadoc under resource-files (JDK 21
# and later) or stylesheetfiles (earlier).
_DOC_STYLESHEET = re.compile(r"<link\b[^>]*javadoc\.css[^>]*>", re.I)
_BODY_CLOSE = re.compile(r"</body>", re.I)
# The favicon pair the doclet declares for itself: a light ICO and a dark PNG, told
# apart by the reader's OS media query, and re-pointed by the standalone theme
# switcher when that script is on the page. A console build carries no switcher and
# no colours of its own - the palette resolver below declares the favicon of
# whichever console theme is active, which is the same mark the title bar wears.
# Three icon links in one head only give the browser a choice to make on its own
# terms, so a console build drops the declared pair and the theme's is the only one.
_FAVICON_LINK = re.compile(r'<link\b[^>]*\bid=["\']?favicon-(?:light|dark)\b[^>]*>',
                          re.I)

# The palette resolver a console build bakes into every page's head. The console
# writes its theme name on its own window (head.jsi) and the frame shares that
# origin, so the page asks its host which of the four palettes to load; nothing is
# baked but the path. document.write puts the link in source order, where it
# outranks the stylesheet it recolours, and settles the colours before the first
# paint, so there is no flash of the wrong theme. A page the console did not frame,
# or one framed by a host on another origin, falls back to the console's default
# theme - what an install with nothing configured asks for (CSSHelper.DEFAULT_THEME).
#
# The same answer carries the site mark. Each theme ships its own favicon.svg, so the
# tab icon and the title bar's glyph are the one for the theme in use rather than a
# single PNG baked into the documentation.
def _console_palette_script():
    """The palette resolver: which palette sheet and which site mark a framed page
    loads."""
    return (
        '<script>(function(){var t;'
        'try{t=parent.theme}catch(e){}'
        'if(!/^(%s)$/.test(t)){t="%s"}'
        'var p="%s",f=p+t+"/images/favicon.svg";'
        """document.write('<link rel=stylesheet href="'+p+t+'/javadoc.css">'"""
        """+'<link rel=icon href="'+f+'">');"""
        """document.documentElement.style.setProperty("--svg-site-mark",'url("'+f+'")')"""
        '})()</script>') % ("|".join(CONSOLE_THEMES), CONSOLE_THEME_DEFAULT,
                            CONSOLE_PALETTE_PATH)

# The console's display font: Sora or Open Sans, chosen on its settings page
# (CSSHelper.PROP_ENABLE_SORA_FONT), plus Fira Code for code. A console build points
# @font-face rules at the woff2 files the router already ships rather than carrying a
# second copy of the fonts, and it asks the same question the palette does - what is
# this console configured to? - at load, so one build serves either choice.
#
# The console's own font CSS is NOT linked. Alongside its @font-face rules it carries
# `font-weight: 600 !important` for a, b, h3, pre and th, which in a documentation
# page would restyle every link, code block and table header.
CONSOLE_FONT_PATH = "/themes/fonts/"
CONSOLE_FONTS = ("sora", "opensans")
# CSSHelper.DEFAULT_ENABLE_SORA_FONT - what an install with nothing configured uses.
CONSOLE_FONT_DEFAULT = "opensans"
# family name, normal face, italic face - the names the console's own faces declare,
# FiraCode spelled without a space because that is what it declares.
CONSOLE_FONT_FACES = {
    "sora": ("Sora", "Sora/Sora.woff2", "Sora/Sora-Italic.woff2"),
    "opensans": ("Open Sans", "OpenSans/OpenSans.woff2", "OpenSans/OpenSans-Italic.woff2"),
}

# The faces are declared under the names the documentation's own stacks ask for:
# --font-body and --font-block name the body font, --font-code asks for "Fira Code"
# with a space - not the name the console's own face declares, which is why the code
# face is declared here under the docs' spelling rather than assumed.
_CONSOLE_FONT_SCRIPT = (
    '<script>(function(){'
    # The console writes its font choice as a class on its own document (head.jsi),
    # the same route the palette script takes for the theme, so one build serves
    # either choice. A page the console did not frame cannot ask and takes the
    # console's own default.
    'var f;try{f=(parent.document.documentElement.className'
    '.match(/(^|\\s)(%s)(\\s|$)/)||0)[2]}catch(e){}'
    'if(!f){f="%s"}'
    'var m={sora:%s,opensans:%s}[f],p="%s",s=document.createElement("style");'
    's.textContent="@font-face{font-family:\'Fira Code\';font-display:swap;'
    'font-style:normal;font-weight:300 700;src:url(\'"+p+"%s\') format(\'woff2\')}"'
    '+("@font-face{font-family:\'"+m[0]+"\';font-display:swap;font-style:normal;'
    'font-weight:100 800;src:url(\'"+p+m[1]+"\') format(\'woff2\')}")'
    '+("@font-face{font-family:\'"+m[0]+"\';font-display:swap;font-style:italic;'
    'font-weight:100 800;src:url(\'"+p+m[2]+"\') format(\'woff2\')}")'
    # Sora is the only choice that needs a stack changed: the sheets already name
    # Open Sans first, and the face above is what makes that name resolve.
    '+(f=="sora"?":root{--font-body:Sora,\'Open Sans\',\'Segoe UI\',\'Noto Sans\','
    'sans-serif;--font-block:var(--font-body)}":"");'
    'document.head.appendChild(s)})()</script>') % (
        "|".join(CONSOLE_FONTS), CONSOLE_FONT_DEFAULT,
        repr(list(CONSOLE_FONT_FACES["sora"])), repr(list(CONSOLE_FONT_FACES["opensans"])),
        CONSOLE_FONT_PATH, "FiraCode.woff2")



# The console paints its own progress bar on its own pages; a framed documentation
# page inside the console would draw a second one over it, so a console build drops
# the doclet's script tag and its call. main.js only touches the bar when it is
# present, so nothing else has to know it is gone.
_PROGRESSX = re.compile(
    r"<script[^>]*progressx\.js[^>]*>\s*</script>"
    r"|<script[^>]*>[^<]*\bprogressx\.[^<]*</script>", re.I)


def _console_page(text, console):
    """Add what only a console build carries: the mark that the page is framed, the
    console palette for whichever theme the console is on, the console's display
    font, and the framed-page half of the console's iFrame Resizer, its load signal,
    and the marker the console host page measures. A standalone build carries none of
    it, and carries the console's own progress bar and its own favicon pair, both of
    which a console build drops: the bar would sit over the console's, and the tab
    icon comes from the console theme the palette resolver picks.

    The palette must follow the stylesheet it recolours. It sets the same custom
    properties, and at the equal specificity the two blocks share the later one
    wins, so a palette copied into the documentation would be the only way to order
    them - and then it would exist twice. Which palette that is cannot be decided at
    build time: the console's settings page changes theme at any moment and the
    documentation is not regenerated for it. So the page asks at load - the console
    writes its theme name on its own window (head.jsi), the frame shares that
    origin, and all four palettes are deployed - and writes the link there, before
    the first paint. The display font is asked the same way, from the class the
    console writes beside that name, and points at the woff2 files the router
    already ships. The framed mark goes before the stylesheet so the framed layout
    is decided at the first paint too. The resizer script, the load signal and the
    height marker go before </body>, where they see a finished document.
    """
    if not console:
        return text
    text = _PROGRESSX.sub("", text)
    text = _FAVICON_LINK.sub("", text)
    match = _DOC_STYLESHEET.search(text)
    if match:
        text = (text[:match.start()] + _FRAMED_MARK + text[match.start():match.end()]
                + _console_palette_script() + _CONSOLE_FONT_SCRIPT
                + text[match.end():])
    match = _BODY_CLOSE.search(text)
    if match:
        text = (text[:match.start()]
                + '<span data-iframe-height></span>'
                + '<script src="%s"></script>' % CONSOLE_UPDATED_SCRIPT
                + '<script src="%s"></script>' % CONSOLE_RESIZER_SCRIPT
                + text[match.start():])
    return text


# The diagram shrinker lives in its own module and is loaded by path, so the worker
# processes load it once each rather than once per page.
_SVG_MODULE = None


def _minify_diagrams(text, svgo):
    """Shrink every diagram in one page's markup; see scripts/svg-minify.py."""
    global _SVG_MODULE
    if _SVG_MODULE is None:
        _SVG_MODULE = load_svg_module()
    return _SVG_MODULE.minify_text(text, svgo)


def _page_pass(path, console, minify, svgo):
    """One page, one read and one write: shrink its diagrams, give its external
    links a new tab, mark its single-line code blocks, add what a console build
    carries, and collapse its markup.

    Returns (externalized, diagrams, diagram_bytes_before, diagram_bytes_after,
    before, after, collapsed).

    Every one of those jobs rewrites the page, and they used to be four walks over
    the same 6,600 files - four opens, four reads and up to four writes each. One
    pass reads and writes the file once. The before size is taken after the diagram
    and link work so that the minify tally says what minify alone did."""
    with open(path, encoding="utf-8", errors="surrogateescape") as f:
        text = f.read()
    original = text
    diagrams = diagram_before = diagram_after = 0
    if svgo is not None:
        text, diagrams, diagram_before, diagram_after = _minify_diagrams(text, svgo)
    plain = _externalize_text(text)
    externalized = plain != text
    text = _console_page(_one_line_pre(plain), console)
    before = after = 0
    collapsed = False
    if minify:
        before = len(text.encode("utf-8", "surrogateescape"))
        small = minify_html(text)
        collapsed = small != text
        text = small
    after = len(text.encode("utf-8", "surrogateescape"))
    if text != original:
        with open(path, "w", encoding="utf-8", errors="surrogateescape") as f:
            f.write(text)
    return externalized, diagrams, diagram_before, diagram_after, before, after, collapsed


def postprocess_pages(out_dir, minify, console=False, svgo=None):
    """Walk the generated HTML once, in the pool, and return the run's tallies.

    Every external link gets a new tab and a no-referrer relationship: opening an
    outside site in the same tab strands the reader's own documentation, and the
    default referrer leaks which internal page linked out. Internal (relative)
    links are untouched. That runs regardless of --minify; with --minify the markup
    is collapsed in the same read of the same file, and the diagrams ride along for
    the same reason - one read and one write per page.

    The console flag and the svgo path are bound into the worker instead of left in
    module globals for the children to inherit: a process pool makes no promise that
    a value set after import is there when the worker runs, and a silently false one
    drops the palette, the frame marker and the resizer from every page.

    Returns (externalized, diagram_pages, diagrams, diagram_bytes_before,
    diagram_bytes_after, html_bytes_before, html_bytes_after, collapsed)."""
    paths = [os.path.join(dirpath, name)
             for dirpath, _, files in os.walk(out_dir)
             for name in files if name.endswith(".html")]
    worker = functools.partial(_page_pass, console=console, minify=minify, svgo=svgo)
    totals = [0] * 8
    for (externalized, diagrams, d_before, d_after,
         before, after, collapsed) in _pmap(worker, paths):
        totals[0] += externalized
        totals[1] += bool(diagrams)
        totals[2] += diagrams
        totals[3] += d_before
        totals[4] += d_after
        totals[5] += before
        totals[6] += after
        totals[7] += collapsed
    vprint("  External:  %d files given target=_blank rel=noopener noreferrer" % totals[0])
    return tuple(totals)



def _minify_one(path):
    """Minify one file in place; return (before, after, changed)."""
    fn = MINIFIERS.get(path[path.rfind("."):])
    if fn is None:
        return (0, 0, False)
    with open(path, encoding="utf-8", errors="surrogateescape") as f:
        text = f.read()
    before = len(text.encode("utf-8", "surrogateescape"))
    small = fn(text)
    after = len(small.encode("utf-8", "surrogateescape"))
    if small != text:
        with open(path, "w", encoding="utf-8", errors="surrogateescape") as f:
            f.write(small)
        return (before, after, True)
    return (before, after, False)


def minify_assets(out_dir):
    """Minify the CSS and the scripts in place and return (before, after, touched).

    Strips comments and layout whitespace from the CSS and the scripts. The HTML is
    the one worth having: javadoc writes it unquoted but leaves a space between every
    pair of tags, which is most of a megabyte on the index pages and nothing at all
    on screen. The HTML is collapsed in the page pass, which reports its own tally;
    the two are printed as one line.

    Off by default. It rewrites every file in place, which makes the output much
    harder to read and diff against stock javadoc - so it stays opt-in.
    """
    paths = [os.path.join(dirpath, name)
             for dirpath, _, files in os.walk(out_dir)
             for name in files if name[name.rfind("."):] in ASSET_MINIFIERS]
    before_bytes = after_bytes = touched = 0
    for before, after, changed in _pmap(_minify_one, paths):
        before_bytes += before
        after_bytes += after
        if changed:
            touched += 1
    return before_bytes, after_bytes, touched


def publish(source, dest):
    """Replace dist/javadoc with the freshly generated documentation.

    Any pre-existing copy is removed first rather than merged into: a stale file
    left behind by an earlier run would survive and ship. The directory is
    replaced wholesale, which is what makes the result a function of this run
    alone.
    """
    dest = os.path.normpath(dest)
    if os.path.abspath(source) == os.path.abspath(dest):
        return dest, 0
    if os.path.isdir(dest):
        shutil.rmtree(dest)
    shutil.copytree(source, dest)
    return dest, sum(len(f) for _, _, f in os.walk(dest))


# Default deflate level. 9 is what `ant javadoc-zip` asks for, and the parallel
# writer below is what makes its cost tolerable; 6 is the default here because it
# halves the deflate pass for 2 MiB on a 105 MiB archive. --zip-level 9 restores
# byte-for-byte parity with the Ant target.
ZIP_LEVEL = 6


def _zip_member(job):
    """Compress one file for the archive, in a worker process.

    Returns the entry (its name, timestamp and permissions read from the file,
    with the CRC and both sizes filled in) and the deflated bytes. Reading the
    file and deflating it is the entire cost of the archive; laying the finished
    members into the file in the parent is a memory copy. The level travels with
    the job so every worker deflates at the level the run asked for.
    """
    path, arcname, level = job
    entry = zipfile.ZipInfo.from_file(path, arcname)
    with open(path, "rb") as handle:
        data = handle.read()
    entry.file_size = len(data)
    entry.CRC = zlib.crc32(data) & 0xFFFFFFFF
    entry.compress_type = zipfile.ZIP_DEFLATED
    compressor = zlib.compressobj(level, zlib.DEFLATED, -zlib.MAX_WBITS)
    packed = compressor.compress(data) + compressor.flush()
    entry.compress_size = len(packed)
    return entry, packed


def _zip_parallel(files, zip_path, level=ZIP_LEVEL):
    """Write the members with the children doing the deflating.

    `ZipFile.write()` compresses inside the calling process, so a 650 MiB
    documentation set spends the better part of a minute on one core. Deflating
    one file has nothing to do with deflating the next, so the workers do that
    and the parent writes the local header and the already-compressed bytes -
    the same bytes zipfile would have produced itself, since it deflates the same
    way at the same level.

    The header and central-directory bookkeeping is zipfile's own: the parent
    tracks the running offset and the member list exactly as `write()` would, and
    `close()` still writes the central directory.
    """
    jobs = [(path, arcname, level) for path, arcname in files]
    with zipfile.ZipFile(zip_path, "w") as archive:
        for entry, packed in _pimap(_zip_member, jobs, chunksize=8):
            entry.header_offset = archive.fp.tell()
            archive.fp.write(entry.FileHeader())
            archive.fp.write(packed)
            archive.filelist.append(entry)
            archive.start_dir = archive.fp.tell()


def _zip_sequential(files, zip_path, level=ZIP_LEVEL):
    """Write the members the plain way, one file and one deflate at a time."""
    with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED,
                         compresslevel=level) as archive:
        for path, arcname in files:
            archive.write(path, arcname)


def zip_output(out_dir, zip_path, level=ZIP_LEVEL):
    """Write the documentation to a zip, leaving out_dir in place.

    Mirrors `ant javadoc-zip`, which uses basedir="dist" with includes="javadoc\\**",
    so every entry is prefixed with "javadoc/" and unpacking the archive yields the
    same directory the unzipped form lives in. The level is the run's `--zip-level`;
    9 matches the Ant target, 6 is the default. javadoc compresses well because of
    the repeated markup, so the level moves the size by about two percent and the
    time by a factor of two.

    Entries are laid down in name order rather than directory-walk order, so the
    archive is the same file run after run. The parallel writer is checked by
    reading the finished archive back and verifying every entry's CRC, which also
    proves each member's bytes sit where its header says they do; if that check
    ever fails, or a Python change takes away the attributes the assembly uses,
    the archive is rewritten the plain way.
    """
    if os.path.exists(zip_path):
        os.remove(zip_path)
    parent = os.path.dirname(os.path.normpath(out_dir))
    files = sorted((os.path.join(dirpath, name), os.path.relpath(
        os.path.join(dirpath, name), parent))
        for dirpath, _, filenames in os.walk(out_dir) for name in filenames)
    try:
        _zip_parallel(files, zip_path, level)
    except (AttributeError, TypeError):
        # The assembly reaches for the attributes zipfile uses to write a member;
        # if they move, fall back rather than fail the build.
        _zip_sequential(files, zip_path, level)
    with zipfile.ZipFile(zip_path) as archive:
        bad = archive.testzip()
        entries = len(archive.namelist())
    if bad is not None or entries != len(files):
        vprint("  Zip:       rewritten sequentially (parallel archive rejected: %s)"
               % (bad if bad is not None else "%d of %d entries" % (entries, len(files))))
        _zip_sequential(files, zip_path, level)
        with zipfile.ZipFile(zip_path) as archive:
            bad = archive.testzip()
            entries = len(archive.namelist())
        if bad is not None or entries != len(files):
            raise SystemExit("zip verification failed for %s (%s)" % (zip_path, bad))
    return entries


# Options that take a single value. A `set` line removes build.xml's occurrence
# with its value before adding its own, and a `flag` line naming one of these is
# an error: dropping the flag would strand build.xml's value as a bare argument.
SINGLE_VALUE_FLAGS = {
    "-doctitle", "-windowtitle", "-footer", "-top", "-bottom", "-header",
    "-encoding", "-charset", "-docencoding", "-docroot", "--title-suffix",
    # -exclude takes one token: a colon-separated package list.
    "-exclude",
    # Each takes one token: a colon-separated package list.
    "--app-package", "--bundled-package",
}

# The options the fork's doclet declares and the host JDK's javadoc does not - the
# three are what javadoc.config and build.xml add on top of stock javadoc's own set.
# Proven, not assumed: every option the fork's two option classes declare was handed
# to the host generator, and these are the only ones it rejects. --add-stylesheet,
# --add-script, --main-stylesheet and --snippet-path are named beside them in
# javadoc.config and look like ours, but stock javadoc has taken them since JDK 21,
# so they stay in the fallback's arguments.
FORK_ONLY_FLAGS = ("--app-package", "--bundled-package", "--title-suffix")


def stock_args(args):
    """Rewrite the fork's argument list for the host JDK's javadoc.

    The host generator stops at "invalid flag" on an option it does not declare,
    and a fallback that fails for that reason produces no documentation at all, so
    the fork's own options come out - flag and value together.

    The html doclint group goes off with them. The package docs carry inline SVG
    diagrams, and the fork's doclint Checker treats everything below an <svg> root
    as foreign content, which stock javadoc's does not: it reports every svg,
    rect, text and path element as "unknown tag" - 100 errors over the tree today -
    and exits non-zero. Turning off just that group keeps the reference, syntax and
    missing-doc groups linting, which is where a fallback's findings would come
    from. `ant javadoc-stock` passes the same flag for the same reason.

    @param args the arguments derived for the forked generator
    @return the same list with the fork-only options removed and the html group off
    """
    for flag in FORK_ONLY_FLAGS:
        args = _strip_flag(args, flag)
    return args + ["-Xdoclint:-html"]


def read_config(path):
    """Parse javadoc.config into (groups, sets, adds, flags).

    ``groups`` is a list of ``(title, packages)``; the others are lists of token
    lists. A missing file yields empty lists, so build.xml stays authoritative.
    """
    groups, sets, adds, flags = [], [], [], []
    if not os.path.isfile(path):
        return groups, sets, adds, flags
    with open(path, encoding="utf-8") as handle:
        for lineno, raw in enumerate(handle, 1):
            line = raw.strip()
            if not line or line.startswith("#"):
                continue
            if "=" not in line:
                raise SystemExit("%s:%d: expected 'key = value': %r"
                                 % (path, lineno, line))
            key, value = (part.strip() for part in line.split("=", 1))
            key = key.lower()
            if key == "group":
                if "|" not in value:
                    raise SystemExit("%s:%d: group needs 'Title | packages': %r"
                                     % (path, lineno, line))
                title, packages = value.split("|", 1)
                groups.append((title.strip(), packages.strip()))
            elif key == "set":
                sets.append(shlex.split(value))
            elif key == "add":
                adds.append(shlex.split(value))
            elif key == "flag":
                flags.append(shlex.split(value))
            else:
                raise SystemExit("%s:%d: unknown key %r (want group/set/add/flag)"
                                 % (path, lineno, key))
    return groups, sets, adds, flags


def _strip_groups(args):
    """Drop every '-group title packages' triple from an argument list."""
    out, i = [], 0
    while i < len(args):
        if args[i] == "-group":
            i += 3
            continue
        out.append(args[i])
        i += 1
    return out


def _strip_flag(args, flag):
    """Drop a flag (and its value, when it is a single-value flag) from args."""
    out, i = [], 0
    while i < len(args):
        if args[i] == flag:
            i += 2 if flag in SINGLE_VALUE_FLAGS else 1
            continue
        out.append(args[i])
        i += 1
    return out


def apply_config(args, path):
    """Apply the javadoc.config overrides to the build.xml-derived arguments."""
    groups, sets, adds, flags = read_config(path)
    if groups:
        args = _strip_groups(args)
        for title, packages in groups:
            args += ["-group", title, packages]
    for tokens in sets:
        if not tokens or not tokens[0].startswith("-"):
            raise SystemExit("javadoc.config: 'set' needs a -flag: %r" % (tokens,))
        args = _strip_flag(args, tokens[0])
        args += tokens
    for tokens in adds:
        args += tokens
    for tokens in flags:
        if not tokens or not tokens[0].startswith("-"):
            raise SystemExit("javadoc.config: 'flag' needs a -flagname: %r"
                             % (tokens,))
        if len(tokens) > 1:
            raise SystemExit("javadoc.config: 'flag' takes a flag name only; "
                             "'set' is the key for an option with a value: %r"
                             % (tokens,))
        if tokens[0] in SINGLE_VALUE_FLAGS:
            raise SystemExit("javadoc.config: %s takes a value, so 'flag' would "
                             "leave build.xml's value stranded beside it; use "
                             "'set'" % tokens[0])
        args = _strip_flag(args, tokens[0])
        args += tokens
    return args


# A trailing bracketed version: `[0.9.71-14+]`, `[2.14.1-14+]`. The digit is what
# makes it a version rather than part of the title's own wording.
_VERSION_TAIL = re.compile(r"\s*\[[^\]]*\d[^\]]*\]\s*$")


def console_title(args):
    """Drop the bracketed version from ``-doctitle``, the overview's heading.

    build.xml's title is ``I2P+ Javadocs [${release}-${build}${extra}]``. A console
    build is framed by a console page that already names the router, and the
    documentation ships with the release, so a build number baked into the heading
    is a second copy of a number that goes stale the moment the router updates
    under it. Only a trailing bracket holding a digit goes: a title that carries a
    bracket in its middle, or one with no number in it, is left exactly as written.
    """
    out, i = [], 0
    while i < len(args):
        if args[i] == "-doctitle" and i + 1 < len(args):
            out += ["-doctitle", _VERSION_TAIL.sub("", args[i + 1])]
            i += 2
            continue
        out.append(args[i])
        i += 1
    return out


def enforce_cli_flags(args, private, everything, source):
    """Make the --private, --all and --include-source command-line choices win.

    javadoc.config's contract is that it beats build.xml; a flag typed at the
    prompt is the more immediate instruction, so it beats the config file too.
    None of these overrides is in javadoc.config today, so this is a guard
    against a later ``flag = -package`` or ``flag = -linksource`` line quietly
    undoing one of these runs. javadoc accepts exactly one access level, so every
    level already present is dropped before ours is appended; -linksource is
    dropped unconditionally because the only way to ask for it here is the flag.
    """
    if private:
        for level in ("-public", "-protected", "-package", "-private"):
            args = _strip_flag(args, level)
        args.append("-private")
    if everything:
        args = _strip_flag(args, "-exclude")
    args = _strip_flag(args, "-linksource")
    if source:
        args.append("-linksource")
    return args


class PhaseTimer:
    """Print each build phase as a bullet the moment it completes, with its
    wall-clock cost, and close the run on a total.

    The build has several distinct costs - compiling the fork, running the
    generator, post-processing the HTML, publishing, zipping - and only measuring
    them separately shows which one is worth optimizing. The major phases print by
    default; the quick post-processing ones are recorded and shown only under
    --verbose, so a routine run lists just the phases that carry real time.

    The close is a reconciliation, not just a total: whatever the recorded phases
    do not account for is printed as its own line, so the numbers on screen always
    add up to the total instead of leaving the reader to find the missing seconds.
    """

    def __init__(self):
        self.marks = []

    def add(self, name, secs, major=True):
        self.marks.append((name, secs, major))
        if major or VERBOSE:
            print("%s%-12s %6.1fs" % (BULLET, name.capitalize(), secs))

    def report(self, elapsed=None):
        recorded = sum(secs for _, secs, _ in self.marks)
        total = elapsed if elapsed is not None else recorded
        minor = [(name, secs) for name, secs, major in self.marks if not major]
        if minor and not VERBOSE:
            # Hidden individually, but never from the arithmetic: without this
            # line the printed phases fall short of the total.
            print("%s%-12s %6.1fs" % (BULLET, "Post-process", sum(s for _, s in minor)))
        unaccounted = total - recorded
        if unaccounted > 0.05:
            # Reading build.xml, resolving the source path, starting the process:
            # real time that no phase owns, and worth seeing when it is not trivial.
            print("%s%-12s %6.1fs" % (BULLET, "Other", unaccounted))
        print("%s%-12s %6.1fs" % (BULLET, "Total", total))


def use_console_theme(out_dir):
    """Theme the generated documentation for the router console.

    Two things have to change for a console palette to take effect. The stylesheet
    the doclet ships paints its own colours, so it is replaced by the palette
    contract stylesheet, which reads every colour from a --p-* primitive. And the
    palettes stay with the console themes that own them - they are never copied
    into the documentation, which would leave two copies to keep in step - so every
    page loads one from the console at run time, after the documentation's
    stylesheet, where equal specificity settles in its favour. No theme is baked in:
    the page asks the console it is framed by which of the four to wear. See
    _console_page().

    A console build also cooperates with the console's frame sizing: it loads the
    framed-page half of the console's iFrame Resizer and its load signal, and
    carries the marker the host page measures. All of it goes in the same page pass.

    @returns True, so the caller can bind it into the page workers
    """
    missing = [name for name in CONSOLE_THEMES
               if not os.path.isfile(os.path.join(CONSOLE_THEME_DIR, name,
                                                  "javadoc.css"))]
    if missing:
        print("%sConsole themes with no documentation palette: %s"
              % (BULLET, " ".join(missing)))
    # Replaced in place, at whatever path this generator wrote its own sheet to:
    # the fork ships its assets under assets/css, the host javadoc under
    # resource-files (JDK 21 and later) or stylesheetfiles (earlier). Only one of
    # those directories exists in a given tree, and the pages link the file inside
    # it by name, so overwriting the file is what rethemes the build.
    dirs = [d for d in DOC_STYLESHEET_DIRS
            if os.path.isdir(os.path.join(out_dir, d))] or [DOC_STYLESHEET_DIRS[0]]
    for directory in dirs:
        css_dir = os.path.join(out_dir, directory)
        os.makedirs(css_dir, exist_ok=True)
        shutil.copy2(CONSOLE_STYLESHEET, os.path.join(css_dir, "javadoc.css"))
    return True


def acquire_build_lock(build_root):
    """Take the exclusive lock on the build root, or stop with the reason.

    The build root is one fixed path shared by every run, and a run empties and
    refills it as it goes. Two runs there at once delete each other's half-written
    tree, and a later pass dies on a page the other run has already removed - a
    FileNotFoundError in the middle of a build that looks otherwise healthy. The lock
    is held for the life of the process, so it is released on any exit, including a
    crash.
    """
    path = os.path.join(build_root, "javadoc-fork.lock")
    try:
        os.makedirs(build_root, exist_ok=True)
        handle = open(path, "a+")
        fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError as exc:
        if exc.errno in (errno.EACCES, errno.EAGAIN):
            sys.exit("%sAnother javadoc-fork build holds %s. Both runs write the same "
                     "tree, so let it finish." % (BULLET, path))
        raise
    handle.seek(0)
    handle.truncate()
    handle.write(str(os.getpid()))
    handle.flush()
    return handle


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--build-only", action="store_true", help="compile, do not generate")
    parser.add_argument("--rebuild", action="store_true", help="force a recompile")
    parser.add_argument("--clean", action="store_true", help="remove build output and exit")
    parser.add_argument("--out", help="documentation output directory")
    parser.add_argument("--all", action="store_true",
                        help="document every package on the source path, ignoring the "
                             "excludepackagenames build.xml passes as -exclude")
    parser.add_argument("--private", action="store_true",
                        help="document private members too, overriding the access level "
                             "build.xml runs at (package)")
    parser.add_argument("--include-source", action="store_true",
                        help="embed each documented class's source at the foot of its "
                             "own page, with a source button on every member, the "
                             "source stylesheet and the syntax highlighter; reading it "
                             "needs script, and no second copy of the source is "
                             "written (javadoc -linksource)")
    parser.add_argument("--zip", action="store_true",
                        help="also write <out>.zip alongside the output, leaving it in place")
    parser.add_argument("--zip-out", help="zip path (default: <published>.zip)")
    parser.add_argument("--zip-level", type=int, default=ZIP_LEVEL, metavar="0-9",
                        choices=range(10),
                        help="deflate level for --zip (default: " + str(ZIP_LEVEL) +
                             "; 9 matches the ant javadoc-zip target and costs about "
                             "twice the time for 2%% less archive)")
    parser.add_argument("--publish", default="dist/javadoc",
                        help="published directory, replaced on every "
                             "successful run (default: dist/javadoc; a relative "
                             "path is read from the repo root, not from dist/)")
    parser.add_argument("--minify", action="store_true",
                        help="minify the output in place (default off; strips "
                             "html/head/body tags, so it is harder to diff)")
    parser.add_argument("--console", action="store_true",
                        help="build the console's variant of the documentation: use "
                             "the palette-contract stylesheet, load the console's "
                             "active theme's palette on every page, and carry the "
                             "console's frame-sizing scripts and marker")
    parser.add_argument("--stock", action="store_true",
                        help="generate with the host JDK's own javadoc instead of the "
                             "forked one - what the build systems fall back to; the "
                             "palette, page and minify passes still run")
    parser.add_argument("--no-fallback", action="store_true",
                        help="stop if the forked generator cannot run, rather than "
                             "retrying with the host JDK's javadoc")
    parser.add_argument("--jdk",
                        help="host JDK home (default: $%s, else the newest JDK %d+ "
                             "found under the usual install directories)"
                             % (JDK_ENV, MIN_JDK))
    parser.add_argument("--dry-run", action="store_true", help="print commands and exit")
    parser.add_argument("--verbose", action="store_true",
                        help="show the JDK, every phase, and per-step detail "
                             "(default: major-phase timings, total, and result)")
    options = parser.parse_args()

    global VERBOSE
    VERBOSE = options.verbose

    version, jdk, skipped, named = select_jdk(options.jdk)

    config = load_config_module()
    build_root = config.load_properties().get(
        "build.root", os.path.join(tempfile.gettempdir(), "build-i2p") + os.sep)
    classes = os.path.join(build_root, "javadoc-fork", "classes")
    publish_dir = options.publish if os.path.isabs(options.publish) \
        else os.path.join(REPO, options.publish)
    out_dir = options.out or os.path.join(build_root, "javadoc-fork", "doc")
    # Held for the rest of the run: the tree below this point is this process's alone.
    _build_lock = acquire_build_lock(build_root)

    if options.clean:
        shutil.rmtree(os.path.join(build_root, "javadoc-fork"), ignore_errors=True)
        print("%sRemoved: %s" % (BULLET, os.path.join(build_root, "javadoc-fork")))
        return 0

    report_jdk(version, jdk, skipped, named)

    if options.dry_run:
        files = sources()
        cmd = [java_bin(jdk, "javac"), "-d", classes]
        cmd += files
        print(" ".join(cmd))
        return 0

    timer = PhaseTimer()
    wall0 = time.perf_counter()

    # The arguments are derived before anything is compiled: they are the same for
    # the fork and for the host javadoc, and a run that falls back has to reuse them.
    t = time.perf_counter()
    task = config.find_javadoc_task(minidom.parse(config.BUILD_XML))
    props = config.load_properties()
    args = config.build_args(task, props, out_dir, "modern",
                             access="private" if options.private else None,
                             all_packages=options.all)

    # Manual overrides from javadoc.config (groups and a few options), applied
    # over the build.xml-derived arguments. No-op when the file is absent.
    args = apply_config(args, CONFIG)

    # A command-line request outranks javadoc.config, whose contract is only to
    # beat build.xml.
    args = enforce_cli_flags(args, options.private, options.all, options.include_source)

    # A console build carries no version in its heading.
    if options.console:
        args = console_title(args)

    # English only. The documentation is shipped in English alone, so pin the
    # locale rather than inherit whatever the build machine is set to; the
    # localized resource bundles have been removed from the fork.
    args += ["-locale", "en"]
    timer.add("config", time.perf_counter() - t, major=False)

    # The fork is the generator and the host JDK's javadoc is the fallback, the same
    # pair the ant targets use. A fork that cannot be compiled or that exits
    # non-zero is a broken build, not a reason to ship nothing, so the run continues
    # with the host generator and says so; --no-fallback keeps the failure fatal for
    # whoever is developing the fork.
    stock = options.stock
    fell_back = False
    if stock and options.build_only:
        raise SystemExit("--build-only compiles the fork; with --stock there is "
                         "nothing to compile")
    if stock:
        vprint("  Generating with the host javadoc, by request (--stock)")
    else:
        t = time.perf_counter()
        built = options.rebuild or not stamp(classes, version)
        try:
            if built:
                build(jdk, classes)
                with open(jdk_marker(classes), "w", encoding="ascii") as handle:
                    handle.write("%d\n" % version)
            else:
                vprint("  Up to date (%s)" % classes)
        except SystemExit as exc:
            # build() exits with the reason (no sources, or javac's exit code);
            # javac has already printed its own diagnostics.
            stock = True
            fallback("could not be compiled (%s)" % exc)
        timer.add("compile", time.perf_counter() - t)
        if options.build_only:
            timer.report(time.perf_counter() - wall0)
            print("%s%s: %s" % (BULLET, "Compiled" if built else "Up to date", classes))
            return 1 if stock else 0

    t = time.perf_counter()
    if os.path.isdir(out_dir):
        shutil.rmtree(out_dir)
    os.makedirs(out_dir, exist_ok=True)
    copy_favicon(out_dir)
    timer.add("setup", time.perf_counter() - t, major=False)

    log_path = os.path.join(build_root, "javadoc-fork", "run.log")
    os.makedirs(os.path.dirname(log_path), exist_ok=True)
    t = time.perf_counter()
    returncode = run(jdk, classes, args if not stock else stock_args(args),
                     log_path, stock=stock)
    timer.add("generate", time.perf_counter() - t)
    log = open(log_path, encoding="utf-8", errors="replace").read()

    # A generator that fails partway has usually written a partial tree, so the
    # retry starts from an empty one. The exit code is kept out of the fallback
    # decision: javadoc exits non-zero for a lint error as well as for a crash, and
    # the host generator gets the same arguments either way.
    if returncode != 0 and not stock:
        if options.no_fallback:
            print("%sjavadoc: the forked generator failed (exit %d) and --no-fallback "
                  "was given - not trying the host javadoc" % (BULLET, returncode))
            return returncode
        stock = True
        fell_back = True
        fallback("failed (exit %d)" % returncode)
        shutil.rmtree(out_dir, ignore_errors=True)
        os.makedirs(out_dir, exist_ok=True)
        copy_favicon(out_dir)
        t = time.perf_counter()
        returncode = run(jdk, classes, stock_args(args), log_path, stock=True)
        timer.add("generate", time.perf_counter() - t)
        log = open(log_path, encoding="utf-8", errors="replace").read()

    # Console theming happens before the pages are rewritten and the assets are
    # minified: the stylesheet swap is a file copy, and the palette resolver, the
    # frame marker and the two resizer scripts are added in the page pass, where the
    # markup is still the generator's own rather than the minifier's. A standalone
    # build carries none of it.
    console = False
    if options.console:
        t = time.perf_counter()
        console = use_console_theme(out_dir)
        timer.add("console", time.perf_counter() - t, major=False)
        vprint("  Console: palette resolved per page, frame sizing on")

    # Counted from the captured log, never from a stream that was not captured:
    # reporting 0 warnings when the tool emitted some is a false green.
    errors, warnings = count_diagnostics(log)

    t = time.perf_counter()
    bundle_watermark(out_dir)
    timer.add("watermark", time.perf_counter() - t, major=False)
    # The assets are made final before any page is touched: the bundle the pages
    # name has to exist before the pass that rewrites them. Doing the assets first is
    # what lets one pass over the pages carry the diagrams, the console plumbing, the
    # link work and the minify - one read and one write per page instead of four of
    # each.
    t = time.perf_counter()
    bundle_js(out_dir)
    timer.add("bundle", time.perf_counter() - t, major=False)
    if options.minify:
        t = time.perf_counter()
        asset_before, asset_after, asset_touched = minify_assets(out_dir)
        timer.add("assets", time.perf_counter() - t, major=False)
    else:
        asset_before = asset_after = asset_touched = 0
    svgo = load_svg_module().find_svgo()
    t = time.perf_counter()
    (externalized, diagram_pages, diagrams, diagram_before, diagram_after,
     html_before, html_after, collapsed) = postprocess_pages(
        out_dir, options.minify, console, svgo)
    timer.add("pages", time.perf_counter() - t, major=options.minify)
    # Diagrams are authored one element per line in the source package.html files
    # so that a reviewer can read them and a diff can show them; the shipped pages
    # do not need that. Runs whether or not --minify was asked for, and does
    # nothing when the machine has no svgo, which costs bytes and nothing else.
    if diagrams:
        vprint("  Diagrams:  %d in %d page(s), %d -> %d bytes"
               % (diagrams, diagram_pages, diagram_before, diagram_after))
    if options.minify:
        before, after = html_before + asset_before, html_after + asset_after
        if before:
            vprint("  Minify:    %d files, %.1f MiB -> %.1f MiB (%.0f%% smaller)"
                   % (collapsed + asset_touched, before / 1048576, after / 1048576,
                      100 * (before - after) / before))
        else:
            vprint("  Minify:    nothing to do")

    # Publish only once the generator has finished, so a failed run cannot
    # destroy documentation that is already good.
    t = time.perf_counter()
    if returncode == 0:
        published, count = publish(out_dir, publish_dir)
    else:
        published, count = out_dir, 0
    timer.add("publish", time.perf_counter() - t)

    if options.zip:
        # Zipped from the published directory so the archive is named after it,
        # which is what the Ant javadoc-zip target produces.
        source = publish_dir if returncode == 0 else out_dir
        zip_path = options.zip_out or (os.path.normpath(source) + ".zip")
        entries = zip_output(source, zip_path, options.zip_level)
        vprint("%sZip: %s (%d entries, %.1f MiB, level %d)"
               % (BULLET, zip_path, entries, os.path.getsize(zip_path) / 1048576.0,
                  options.zip_level))

    # Total, then the two lines that always print: the lint counts and where the
    # output went. A non-zero count is never hidden - that is the whole point of
    # the gate.
    timer.report(time.perf_counter() - wall0)
    if returncode == 0:
        print("%sStatus: %d errors, %d warnings" % (BULLET, errors, warnings))
        print("%sOutput dir: %s" % (BULLET, published))
        vprint("%sFiles: %d" % (BULLET, count))
    else:
        print("%sStatus: %s failed (exit %d): %d errors, %d warnings"
              % (BULLET, "the host javadoc" if stock else "the forked generator",
                 returncode, errors, warnings))
        print("%sOutput dir: %s (dist left untouched)" % (BULLET, out_dir))
        # The most common cause of a whole-tree failure is not in the tree: the
        # arguments come from build.xml, whose classpath names the built jars, so a
        # cleaned build root fails in an unrelated source file with "cannot access"
        # or "package ... does not exist". Name the holes and the fix.
        missing = getattr(config, "MISSING_PATHS", [])
        if missing:
            print("%sCause: %d javadoc path %s missing - the classpath comes from "
                  "build.xml and points at the built jars"
                  % (BULLET, len(missing),
                     "entry is" if len(missing) == 1 else "entries are"))
            for entry in missing[:6]:
                print("    %s" % entry)
            if len(missing) > 6:
                print("    ... and %d more" % (len(missing) - 6))
            print("    Build the tree first: `ant jar` (or `ant buildCore` for a "
                  "core-only failure).")
    vprint("%sLog: %s" % (BULLET, log_path))

    # Diagnostics are never hidden: a non-zero count prints the lines behind it,
    # so a bare number is always actionable.
    if warnings or errors:
        for line in diagnostic_lines(log):
            print("    " + line)

    # Exit 3 says the host javadoc was already the second attempt, so a build
    # system that answers a non-zero exit by running it again would repeat a
    # command that has just failed.
    if returncode != 0 and fell_back:
        return 3
    return returncode


if __name__ == "__main__":
    sys.exit(main())
