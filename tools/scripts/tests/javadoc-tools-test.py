#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Test harness for the javadoc tooling under tools/javadoc/scripts/.

Fixtures exercise the checks that matter: the prose scanner's findings
(including the corruption signatures that a broken bulk-edit script leaves
behind), the comment-only diff guard, and the gate's log counter.
Run: python3 tools/scripts/tests/javadoc-tools-test.py

Exit 0 = all pass; exit 1 = failures listed.
"""
import importlib.util
import contextlib
import io
import os
import re
import shutil
import subprocess
import sys
import tempfile
import xml.dom.minidom

# The scripts under test live in tools/javadoc/scripts while this test lives in
# tools/scripts/tests, so HERE names their directory rather than the test's own -
# every path below is still relative to the scripts, as it was when they were siblings.
HERE = os.path.join(os.path.dirname(os.path.dirname(os.path.dirname(
    os.path.abspath(__file__)))), 'javadoc', 'scripts')
FAILS = []

def ok(name, cond, detail=''):
    print('%-4s %s' % ('PASS' if cond else 'FAIL', name))
    if not cond:
        FAILS.append(name)
        if detail:
            print('      ' + detail.replace('\n', '\n      ')[:500])

def run(script, args, cwd=None):
    r = subprocess.run([sys.executable, os.path.join(HERE, script)] + args,
                       capture_output=True, text=True, cwd=cwd)
    return r

# ---------------------------------------------------------------- prose tool

BAD_JAVA = '''
package x;

/**
 * Purpose of this fixture class.
 */
public class Bad {

    /** @param a thing */
    public void emptyDesc(int a) {}

    /**
     * TODO fix this later.
     */
    public void todoDoc() {}

    /** Default constructor. */
    public Bad() {}

    /**
     * The theme name.
     *
     * @return the theme name
     */
    public String getThemeName() { return null; }

    /**
     * Duplicated declaration below the block.
     */
    public void dup() {
    /**
     * Duplicated declaration below the block.
     */
    public void dup() {
    }
}
'''

GOOD_JAVA = '''
package x;

/**
 * Purpose of this fixture class.
 */
public class Good {

    /**
     * Do the thing with a.
     *
     * @param a the thing
     */
    public void doIt(int a) {}

    /**
     * Create an instance.
     */
    public Good() {}

    /**
     * The theme used to render the console.
     *
     * @return the name, never null
     */
    public String getTheme() { return null; }

    /** Sets the name shown in the list.
     * @param name name shown, trimmed
     */
    public void setName(String name) {}

    private final Runnable a = new Runnable() {
        /** Runs the first job. */
        public void run() {}
    };
    private final Runnable b = new Runnable() {
        /** Runs the second job. */
        public void run() {}
    };

    public void body() {
        int x = 1;
        int y = 2;
    }
}
'''

def test_prose():
    with tempfile.TemporaryDirectory() as d:
        open(os.path.join(d, 'Bad.java'), 'w').write(BAD_JAVA)
        for kind in ('empty-desc', 'todo-markers', 'vacuous-ctor',
                     'dup-consec', 'ret-dup'):
            r = run('javadoc-prose.py', ['--kind', kind, d])
            ok('prose %s detected' % kind,
               'Bad.java' in r.stdout, r.stdout + r.stderr)
        r = run('javadoc-prose.py', ['--kind', 'ret-dup', d])
        ok('prose ret-dup text shown', 'The theme name.' in r.stdout,
           r.stdout)
        r = run('javadoc-prose.py', ['--kind', 'todo-markers', d])
        ok('prose todo text shown', 'fix this later' in r.stdout, r.stdout)
        r = run('javadoc-prose.py', ['--kind', 'dup-consec', d])
        ok('prose dup text shown', 'public void dup()' in r.stdout, r.stdout)

        d2 = tempfile.mkdtemp()
        open(os.path.join(d2, 'Good.java'), 'w').write(GOOD_JAVA)
        r = run('javadoc-prose.py', ['-v', d2])
        clean = all('Good.java' not in line
                    for line in r.stdout.split('\n')
                    if line.startswith('   '))
        ok('prose clean file has no findings', clean, r.stdout)

        # --check must fail (exit 1) when our code has findings
        r = run('javadoc-prose.py', ['--check', d])
        ok('prose --check exits 1 on findings', r.returncode == 1,
           'exit %d' % r.returncode)

        cruft = os.path.join(d, 'Cruft.java')
        with open(cruft, 'w') as f:
            f.write('''
package x;
public class Cruft {
    /**
     * Parses the frame. Thanks for the patch (2026-02-11).
     */
    public void parse() {}

    /**
     * Timeout for the handshake, 6 months.
     *
     * @since 0.9.71.
     */
    public void t() {}

    /**
     * As of 0.9.35, the default depends on cname.
     */
    public void h() {}

    /**
     * Ticket #1699 tracks this. Regenerate with date -u.
     */
    public void k() {}

    /**
     * The smoothed average passes the limit - 2000ms, 3000ms
     * on slow systems.
     */
    public void p() {}
}
''')
        for kind in ('thanks', 'dangling-tail', 'tag-trailing-dot',
                     'history-opener', 'ticket-ref', 'regenerate'):
            r = run('javadoc-prose.py', ['--kind', kind, '-v', cruft])
            ok('prose %s detected' % kind, 'Cruft.java' in r.stdout,
               r.stdout + r.stderr)
        r = run('javadoc-prose.py', ['--kind', 'dangling-tail', '-v', cruft])
        ok('prose dangling-tail skips paired values',
           '2000ms' not in r.stdout, r.stdout)

        clean = os.path.join(d, 'Clean.java')
        with open(clean, 'w') as f:
            f.write('''
package x;
public class Clean {
    /** Cap on the verify buffer; checking never
     * allocates a whole piece-sized buffer. */
    private static final int SZ = 1;

    /** How long the router was down, used to decide whether to
     * regenerate keys. */
    public long down() { return 0; }

    /** Whether the flood decision drops it. */
    boolean isDrop() { return _drop; }
    } else {mgr.addMessage("Enter valid name");}
    } else {mgr.addMessage("Enter valid name");}

    /**
     * Throttle check, legacy overload.
     */
    static boolean throttled(long now) { return false; }
    /**
     * Throttle check, full overload.
     */
    static boolean throttled(long now,
                             int extra) { return false; }
}
'''.replace('_drop', 'false'))
        r = run('javadoc-prose.py', ['-v', clean])
        ok('prose wrapped closer is not empty-desc',
           'Clean.java' not in r.stdout, r.stdout)
        r = run('javadoc-prose.py', ['--kind', 'regenerate', '-v', clean])
        ok('prose regenerate is not flagged as a recipe',
           'Clean.java' not in r.stdout, r.stdout)
        r = run('javadoc-prose.py', ['--kind', 'dup-consec', '-v', clean])
        ok('prose dup-consec ignores undocumented code lines',
           'addMessage' not in r.stdout, r.stdout)
        ok('prose dup-consec ignores same-first-line overloads',
           'throttled' not in r.stdout, r.stdout)

# ------------------------------------------------------- comment-only guard

def git(repo, *args):
    return subprocess.run(['git'] + list(args), cwd=repo, capture_output=True,
                          text=True,
                          env=dict(os.environ,
                                   GIT_AUTHOR_NAME='t', GIT_AUTHOR_EMAIL='t@t',
                                   GIT_COMMITTER_NAME='t', GIT_COMMITTER_EMAIL='t@t'))

BASE_JAVA = '''package x;
public class Foo {
    // a note
    public int f() {
        return 1;
    }
}
'''

def _repo():
    d = tempfile.mkdtemp()
    git(d, 'init', '-q')
    open(os.path.join(d, 'Foo.java'), 'w').write(BASE_JAVA)
    git(d, 'add', 'Foo.java')
    r = git(d, 'commit', '-q', '-m', 'base')
    assert r.returncode == 0, r.stderr
    return d

def test_verify_clean():
    d = _repo()
    r = run('verify-comment-only.py', ['--repo', d])
    ok('verify clean tree OK', r.returncode == 0 and 'OK' in r.stdout,
       r.stdout + r.stderr)

def test_verify_comment_only():
    d = _repo()
    open(os.path.join(d, 'Foo.java'), 'w').write(
        BASE_JAVA.replace('// a note', '// a better note\n        // added line'))
    r = run('verify-comment-only.py', ['--repo', d])
    ok('verify comment-only change OK', r.returncode == 0 and 'OK' in r.stdout,
       r.stdout + r.stderr)

def test_verify_code_change():
    d = _repo()
    open(os.path.join(d, 'Foo.java'), 'w').write(
        BASE_JAVA.replace('        return 1;\n', ''))
    r = run('verify-comment-only.py', ['--repo', d, '-v'])
    ok('verify code deletion flagged', r.returncode == 1 and 'CODE' in r.stdout
       and 'return 1;' in r.stdout, r.stdout + r.stderr)

def test_verify_dup_code():
    d = _repo()
    open(os.path.join(d, 'Foo.java'), 'w').write(
        BASE_JAVA.replace('        return 1;',
                          '        return 1;\n        return 1;'))
    r = run('verify-comment-only.py', ['--repo', d])
    ok('verify duplicated code flagged', r.returncode == 1 and 'CODE' in r.stdout,
       r.stdout + r.stderr)

def test_verify_block_comment_text():
    d = _repo()
    open(os.path.join(d, 'Foo.java'), 'w').write(
        BASE_JAVA.replace('    // a note',
                          '    /* Block comment\n       middle line text\n    */'))
    open(os.path.join(d, 'Foo.java'), 'a')  # no-op
    t = open(os.path.join(d, 'Foo.java')).read().replace(
        'middle line text', 'middle line text edited')
    open(os.path.join(d, 'Foo.java'), 'w').write(t)
    r = run('verify-comment-only.py', ['--repo', d, '-v'])
    ok('verify block-comment text not flagged',
       r.returncode == 0 and 'CODE' not in r.stdout, r.stdout + r.stderr)

def test_verify_eol_only():
    d = _repo()
    open(os.path.join(d, 'Foo.java'), 'wb').write(
        BASE_JAVA.replace('\n', '\r\n').encode())
    r = run('verify-comment-only.py', ['--repo', d])
    ok('verify EOL-only flagged', 'EOL' in r.stdout, r.stdout + r.stderr)

# ------------------------------------------------------------ gate counter

# Run the HTML pass in a child with a hard address-space cap and no pool: the
# scan bug this fixture pins did not fail, it looped, appending one tag forever
# until the worker had eaten the machine.
_MINIFY_CHILD = '''
import importlib.util, resource, sys
resource.setrlimit(resource.RLIMIT_AS, (512 * 2**20,) * 2)
spec = importlib.util.spec_from_file_location("javadoc_fork", sys.argv[1])
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)
text = open(sys.argv[2], encoding="utf-8").read()
once = mod.minify_html(text)
twice = mod.minify_html(once)
with open(sys.argv[3], "w", encoding="utf-8") as handle:
    handle.write(once)
sys.stdout.write("IDEM" if once == twice else "CHANGED")
'''

MINIFY_PAGE = '''<!DOCTYPE html>
<html lang="en">
<head><meta charset="utf-8"><title>T</title></head>
<body>
<main role="main">
<h1 id="foo">Foo</h1>
<div class="block-list">
<pre>
  int   x = 1 &lt; 2;
</pre>
</div>
<p>Some  text</p>
</main>
</body>
</html>
'''


def test_minify():
    """The HTML scan terminates, keeps verbatim bodies whole, and is idempotent."""
    mod = load_module('javadoc-fork')
    with tempfile.TemporaryDirectory() as tmp:
        src = os.path.join(tmp, 'page.html')
        dst = os.path.join(tmp, 'out.html')
        with open(src, 'w', encoding='utf-8') as handle:
            handle.write(MINIFY_PAGE)
        r = subprocess.run([sys.executable, '-c', _MINIFY_CHILD,
                            os.path.join(HERE, 'javadoc-fork.py'), src, dst],
                           capture_output=True, text=True, timeout=120)
        ok('html minify finishes inside 512MB', r.returncode == 0,
           'rc=%s %s' % (r.returncode, (r.stderr or '')[-300:]))
        if r.returncode != 0:
            return
        out = open(dst, encoding='utf-8').read()
        ok('html minify is idempotent', r.stdout == 'IDEM', r.stdout)
        ok('verbatim opener not doubled',
           out.count('<pre>') == 1 and '<pre><pre>' not in out, out)
        ok('verbatim body keeps its spacing',
           '\n  int   x = 1 &lt; 2;\n' in out, repr(out))
        ok('layout whitespace between block tags goes',
           '<h1 id=foo>Foo</h1>' in out and '\n\n' not in out, repr(out))
    css = mod.minify_css('a {\n  color:   red ;\n\n  top: 1px ;\n}\n')
    ok('css collapses a whitespace run', 'color:red' in css and 'top:1px' in css,
       repr(css))
    ok('css keeps spacing inside a quoted value',
       'content:"a  b"' in mod.minify_css('a { content: "a  b" ; }'),
       repr(mod.minify_css('a { content: "a  b" ; }')))


# _bound_worker runs in a pool child, so the check runs it in a child too: the
# ceiling is only worth having if it lands on the process that does the work.
_BOUND_CHILD = '''
import importlib.util, resource, sys
spec = importlib.util.spec_from_file_location("javadoc_fork", sys.argv[1])
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)
mod._bound_worker()
print("%d %s %d" % (resource.getrlimit(resource.RLIMIT_AS)[0],
                    open("/proc/self/oom_score_adj").read().strip(),
                    mod.WORKER_MEM_MB * 2**20))
'''


def _report_pid(_):
    """Report which process ran the job; the serial path runs it in the parent."""
    return os.getpid()


# An inline diagram plus a bare anchor outside it. The self-closing tags are the
# point: a bare value runs to the first space or '>', so a '/' that closed the
# tag is swallowed into the value (rx="6"/ -> rx=6/, value "6/"), and that '/'
# was also the self-closing flag. In foreign content an un-closed <rect> keeps
# the rest of the drawing as its children and renders none of it - the whole
# diagram loses every box but the first.
SVG_PAGE = '''<!DOCTYPE html>
<html lang="en">
<head><meta charset="utf-8"><title>T</title></head>
<body>
<main role="main">
<figure class="diagram">
<svg class="dgm" viewBox="0 0 100 60" xmlns="http://www.w3.org/2000/svg">
<defs>
<marker id="m-head" viewBox="0 0 10 10" refX="8"><path class="dgm-head" d="M 0 0 L 10 5 L 0 10 z"/></marker>
</defs>
<g class="dgm-arrow">
<line x1="1" y1="2" x2="3" y2="4" marker-end="url(#m-head)"/>
</g>
<rect class="dgm-node" x="4" y="5" width="6" height="7" rx="6"/>
<text class="dgm-name" x="7" y="9" text-anchor="middle">Box</text>
</svg>
<figcaption>Caption prose that
spans two source lines.</figcaption>
</figure>
<p class="block-list">A <a href="X.html" title="class in p">Link</a> outside the diagram.</p>
</main>
</body>
</html>
'''


def test_minify_svg():
    """Minifying a page leaves an inline diagram intact and still shrinks the rest.

    The corruption signature is a '/' absorbed into a bare value: it both breaks
    the value and drops the self-closing flag, and in SVG that swallows every
    later sibling. The check is at tokenizer level, because that is where the
    damage is done - a browser render of the same page loses all but one box.
    """
    mod = load_module('javadoc-fork')
    out = mod.minify_html(SVG_PAGE)
    ok('minify leaves no / inside a bare value',
       re.search(r'=[A-Za-z0-9][^ >"]*/', out) is None, repr(out))
    ok('minify keeps every self-closing flag', out.count('/>') == 3, repr(out))
    ok('minify keeps the marker reference whole',
       'marker-end="url(#m-head)"' in out, repr(out))
    ok('minify keeps the viewBox that sizes the drawing',
       'viewBox="0 0 100 60"' in out, repr(out))
    ok('minify keeps svg quotes so the element is still XML',
       'xmlns="http://www.w3.org/2000/svg"' in out and
       'class="dgm-node"' in out, repr(out))
    ok('minify still collapses caption prose onto one line',
       'Caption prose that spans two source lines.' in out, repr(out))
    ok('minify still strips quotes outside the diagram',
       'class=block-list' in out and 'href=X.html' in out, repr(out))
    once = mod.minify_html(SVG_PAGE)
    ok('svg minify is idempotent', mod.minify_html(once) == once, repr(once))


SVG_FIGURE = '''<svg class="dgm" viewBox="0 0 100 60" role="img" aria-labelledby="d-t d-d" xmlns="http://www.w3.org/2000/svg">
<title id="d-t">A figure</title>
<desc id="d-d">One box and one line.</desc>
<rect class="dgm-node" x="10" y="10" width="40" height="20" rx="6"/>
<text class="dgm-name" x="30" y="24" text-anchor="middle">Box</text>
<line class="dgm-arrow" x1="50" y1="20" x2="80" y2="20"/>
</svg>'''


def test_svgo_vendored():
    """svgo lives in the repo, and running it leaves the diagram contract intact.

    The failure this pins is the external one: the tool used to reach into a
    checkout outside the repository, so a machine without that folder shipped
    unminimized diagrams and nobody noticed. It also pins the trimmed
    `package.json` keeping `engines` - without it the vendored CLI dies with a
    TypeError before reading a file.
    """
    mod = load_module('svg-minify')
    cli = os.path.join(mod.REPO, 'tools', 'javadoc', 'svgo', 'bin', 'svgo.js')
    ok('svgo is vendored inside the repo', os.path.exists(cli), cli)
    pkg = os.path.join(mod.REPO, 'tools', 'javadoc', 'svgo', 'package.json')
    ok('vendored package.json keeps the engines key svgo reads',
       '"engines"' in open(pkg, encoding='utf-8').read(), pkg)
    for var in ('SVGO_BIN', 'SVGO_HOME'):
        os.environ.pop(var, None)
    found = mod.find_svgo()
    if found is None:
        ok('svgo resolves with no external folder', False, 'no node on this machine')
        return
    ok('svgo resolves to the vendored copy, not PATH', found[-1] == cli, str(found))
    out = mod.minify_texts([SVG_FIGURE], found)[0]
    ok('vendored svgo runs and shrinks the diagram', len(out) < len(SVG_FIGURE), out)
    ok('minified diagram keeps the ids aria-labelledby points at',
       'id="d-t"' in out and 'aria-labelledby="d-t d-d"' in out, out)
    ok('minified diagram keeps title, desc and role',
       '<title' in out and '<desc' in out and 'role="img"' in out, out)
    ok('minified diagram keeps viewBox and xmlns',
       'viewBox="0 0 100 60"' in out and 'xmlns="http://www.w3.org/2000/svg"' in out, out)
    ok('minified diagram keeps the role classes the stylesheet colours',
       'class="dgm-node"' in out and 'class="dgm-arrow"' in out, out)
    try:
        xml.dom.minidom.parseString(out)
        wellformed = True
    except Exception as exc:
        wellformed = str(exc)
    ok('minified diagram is still well-formed XML', wellformed is True, str(wellformed))


def test_diagram_slug():
    """Two packages whose names end the same way must not overwrite each other.

    `net.i2p.client` and `net.i2p.router.client` both end in `client`, and the
    second render silently replaced the first, so a review of the first figure
    was really a review of the second.
    """
    mod = load_module('diagram-render')
    a = mod.slug('core/java/src/net/i2p/client/package.html')
    b = mod.slug('router/java/src/net/i2p/router/client/package.html')
    ok('render output is named for the last two package segments',
       a == 'i2p_client' and b == 'router_client', '%s / %s' % (a, b))
    ok('a package doc at the source root still gets a name',
       mod.slug('package.html') != '', mod.slug('package.html'))


def test_diagram_geometry():
    """The geometry gate measures, and does not report a vacuous zero.

    A diagram is authored as coordinates, so the two failures that reach a
    reader are an element drawn on top of another one and a figure at a
    different scale from its neighbours. The page lays a figure out at its own
    content width, so a 660-unit viewBox renders every label 1.42x the size of
    the same 10px label in a 940-unit figure - which is how an arrow head ended
    up underneath a connector label.
    """
    mod = load_module('diagram-check')

    def fig(width, body, minw=None):
        return ('<svg class="dgm" viewBox="0 0 %d 200" role="img" '
                'xmlns="http://www.w3.org/2000/svg" style="min-width:%dpx">'
                '<title id="t">T</title><desc id="d">D</desc>'
                '<defs><marker id="h" viewBox="0 0 10 10" refX="8" refY="5" '
                'markerWidth="6" markerHeight="6" orient="auto-start-reverse">'
                '<path class="dgm-head" d="M 0 0 L 10 5 L 0 10 z"/></marker></defs>'
                + body + '</svg>') % (width, minw or width)

    boxes = ('<rect class="dgm-node" x="24" y="36" width="380" height="44" rx="6"/>'
             '<text class="dgm-name" x="214" y="54" text-anchor="middle">Left stage</text>'
             '<text class="dgm-sub" x="214" y="70" text-anchor="middle">LeftClass</text>'
             '<rect class="dgm-node" x="536" y="36" width="380" height="44" rx="6"/>'
             '<text class="dgm-name" x="726" y="54" text-anchor="middle">Right stage</text>'
             '<text class="dgm-sub" x="726" y="70" text-anchor="middle">RightClass</text>')
    clean = (boxes + '<g class="dgm-arrow"><line x1="404" y1="58" x2="536" y2="58" '
             'marker-end="url(#h)"/></g>'
             '<text class="dgm-label" x="470" y="62" text-anchor="middle">BITS</text>')

    ok('a well-spaced figure reports nothing', mod.check(fig(940, clean)) == [],
       str(mod.check(fig(940, clean))))
    ok('a namespaced svg is parsed, not skipped',
       any('viewbox-width' in f for f in mod.check(fig(660, clean))),
       str(mod.check(fig(660, clean))))
    ok('a figure narrower than the house width is named',
       any(f.startswith('viewbox-width: 660') for f in mod.check(fig(660, clean))),
       str(mod.check(fig(660, clean))))
    ok('min-width must equal the viewBox',
       any(f.startswith('min-width: 600') for f in mod.check(fig(940, clean, 600))),
       str(mod.check(fig(940, clean, 600))))

    short = (boxes + '<g class="dgm-arrow"><line x1="404" y1="58" x2="438" y2="58" '
             'marker-end="url(#h)"/></g>'
             '<text class="dgm-label" x="421" y="62" text-anchor="middle">BITS</text>')
    ok('a label that runs into the arrow head is named',
       any(f.startswith('label-hits-arrowhead') for f in mod.check(fig(940, short))),
       str(mod.check(fig(940, short))))

    off = (boxes + '<g class="dgm-arrow"><line x1="404" y1="58" x2="536" y2="58" '
           'marker-end="url(#h)"/></g>'
           '<text class="dgm-label" x="512" y="62" text-anchor="middle">BITS</text>')
    ok('a label shoved off the middle of its connector is named',
       any(f.startswith('label-off-connector') for f in mod.check(fig(940, off))),
       str(mod.check(fig(940, off))))

    wide = clean.replace('>RightClass<',
                         '>RightClass * AnotherClassName * YetMoreStillAndMoreAgainAndYetMore<')
    ok('a sub wider than the box it sits in is named',
       any(f.startswith('text-overflows-box') for f in mod.check(fig(940, wide))),
       str(mod.check(fig(940, wide))))

    crossing = (boxes + '<g class="dgm-arrow"><line x1="100" y1="58" x2="700" y2="58" '
                'marker-end="url(#h)"/></g>')
    ok('a connector drawn across a box it does not join is named',
       any(f.startswith('connector-crosses-box') for f in mod.check(fig(940, crossing))),
       str(mod.check(fig(940, crossing))))

    overlap = clean.replace('x="536" y="36"', 'x="300" y="36"')
    ok('two boxes drawn on top of each other are named',
       any(f.startswith('box-hits-box') for f in mod.check(fig(940, overlap))),
       str(mod.check(fig(940, overlap))))

    edge = clean.replace('x="470" y="62"', 'x="930" y="62"')
    ok('ink at the edge of the drawing is named',
       any(f.startswith('text-overflow') for f in mod.check(fig(940, edge))),
       str(mod.check(fig(940, edge))))

    # The frame: a figure drawn against the left edge leaves a gap on the right
    # that reads as a mistake, and one drawn past the edge has its ink clipped.
    lopsided = (clean.replace('x="536"', 'x="500"').replace('x="726"', 'x="690"')
                .replace('x2="536"', 'x2="500"').replace('x="470"', 'x="452"'))
    ok('a figure drawn off to one side of its own drawing is named',
       any(f.startswith('lopsided') for f in mod.check(fig(940, lopsided))),
       str(mod.check(fig(940, lopsided))))
    ok('a centred figure is not called lopsided',
       not any(f.startswith('lopsided') for f in mod.check(fig(940, clean))),
       str(mod.check(fig(940, clean))))

    cramped = clean.replace('x="24"', 'x="4"').replace('x="214"', 'x="194"')
    ok('ink inside the edge clearance is named',
       any(f.startswith('edge-margin') for f in mod.check(fig(940, cramped))),
       str(mod.check(fig(940, cramped))))


def test_missing_classpath_entry():
    """A path build.xml names but that is not there is reported, not swallowed.

    `ant clean` removes `core/java/build/i2p.jar`, which is on the javadoc
    classpath, and javadoc then fails in an unrelated source file with
    `cannot find symbol` - a classpath problem that reads like a code problem.
    """
    modern = load_module('javadoc-modern')
    doc = xml.dom.minidom.parseString(
        '<target name="javadoc"><javadoc destdir="doc" access="package" source="1.8">'
        '<sourcepath><pathelement location="core/java/src"/></sourcepath>'
        '<classpath><pathelement location="${core.build.dir}/i2p.jar"/></classpath>'
        '<group title="Core" packages="net.i2p"/></javadoc></target>')
    task = modern.find_javadoc_task(doc)
    err = io.StringIO()
    with contextlib.redirect_stderr(err):
        modern.build_args(task, {'core.build.dir': '/definitely/not/here'},
                          '/tmp/o', 'modern')
    ok('a missing path on the javadoc path is named',
       '/definitely/not/here/i2p.jar' in err.getvalue(), err.getvalue())
    # The driver re-prints these names in its failure summary, so a run that dies
    # with "cannot access <class>" says why. The list is the channel.
    ok('the missing path is recorded for the failure summary',
       modern.MISSING_PATHS == ['/definitely/not/here/i2p.jar'],
       str(modern.MISSING_PATHS))
    with tempfile.TemporaryDirectory() as d:
        open(os.path.join(d, 'i2p.jar'), 'w').close()
        err2 = io.StringIO()
        with contextlib.redirect_stderr(err2):
            modern.build_args(task, {'core.build.dir': d}, '/tmp/o', 'modern')
        ok('a path that exists produces no warning', err2.getvalue() == '',
           err2.getvalue())
        ok('the recorded list is cleared by the next call',
           modern.MISSING_PATHS == [], str(modern.MISSING_PATHS))


def test_stock_target_lookup():
    """Where the `<javadoc>` task is read from, and who supplies the stylesheet.

    `javadoc` in build.xml is the wrapper that runs the forked generator and falls
    back to the stock one, so the task, the sourcepath and the classpath now live in
    `javadoc-stock`, and that target names no stylesheet: the stock generator ships
    javadoc's own themes, and the consolidated I2P sheet belongs to the fork. The
    modernizer has to find the task in the new place and install the sheet itself -
    reading only the old name finds nothing, and waiting for build.xml to name the
    sheet would generate the fork's tree unthemed.
    """
    modern = load_module('javadoc-modern')
    doc = xml.dom.minidom.parseString(
        '<project>'
        '<target name="javadoc"><echo message="runs the fork"/></target>'
        '<target name="javadoc-stock"><javadoc destdir="doc" access="package">'
        '<sourcepath><pathelement location="core/java/src"/></sourcepath>'
        '</javadoc></target></project>')
    task = modern.find_javadoc_task(doc)
    ok('the task is read from the stock target',
       task.getAttribute('destdir') == 'doc', task.getAttribute('destdir'))
    with tempfile.TemporaryDirectory() as d:
        modern_args = modern.build_args(task, {}, os.path.join(d, 'o'), 'modern')
        legacy_args = modern.build_args(task, {}, os.path.join(d, 'o'), 'legacy')
    ok('the modern form installs the consolidated sheet although build.xml names none',
       '--main-stylesheet' in modern_args
       and modern_args[modern_args.index('--main-stylesheet') + 1]
       .endswith('assets/css/javadoc.css'), repr(modern_args))
    ok('the legacy form stays unthemed, which is the fallback contract',
       not any('stylesheet' in a for a in legacy_args), repr(legacy_args))


def test_pool_limits():
    """Pool children carry a memory ceiling and rank below the session."""
    mod = load_module('javadoc-fork')
    ok('available memory is readable', mod._available_mib() > 0,
       str(mod._available_mib()))
    r = subprocess.run([sys.executable, '-c', _BOUND_CHILD,
                        os.path.join(HERE, 'javadoc-fork.py')],
                       capture_output=True, text=True, timeout=120)
    limit, score, want = (r.stdout or '').split()
    ok('worker child gets a hard address-space ceiling',
       r.returncode == 0 and int(limit) == int(want), '%s %s' % (r.stdout, r.stderr))
    ok('worker child ranks below the session for the OOM killer',
       score == '500', score)
    # A machine already short of memory must not be handed a pool at all.
    real = mod._available_mib
    mod._available_mib = lambda: mod.WORKER_MEM_MB // 2
    try:
        where = list(mod._pmap(_report_pid, list(range(6))))
    finally:
        mod._available_mib = real
    ok('pool falls back to serial when memory is short',
       all(pid == os.getpid() for pid in where), str(where))


class _DyingPool:
    """Stand-in executor whose map dies partway, as a killed child's does.

    The real pool cannot be used here: its children re-import the worker by name
    and a spec-loaded module has no name to re-import. What matters for the
    contract is what _pimap does when map raises, so the pool is replaced with
    something that raises on schedule.
    """

    def __init__(self, dies_at, error):
        self.dies_at = dies_at
        self.error = error
        self.shutdown_calls = []

    def map(self, worker, jobs, chunksize=1, timeout=None):
        for index, job in enumerate(jobs):
            if index == self.dies_at:
                raise self.error('child gone')
            yield worker(job)

    def shutdown(self, wait=True, cancel_futures=False):
        self.shutdown_calls.append((wait, cancel_futures))


def test_pool_worker_death():
    """A killed pool child costs its chunk, not the run.

    The post-processing passes and the archive writer are pure functions over
    independent files, so a child taken by the OOM killer, by a memory cgroup's
    wall, or a pool that simply stops answering, is recoverable: _pimap finishes
    the remaining jobs in this process and says so, rather than raising through
    the build or waiting forever. The shutdown it asks for is the non-blocking
    one, so a wedged child cannot hold the run open behind it.
    """
    mod = load_module('javadoc-fork')
    # Force the serial path for the fallback loop and keep the pool branch live.
    mod._available_mib = lambda: 100 * mod.WORKER_MEM_MB
    jobs = list(range(40))
    want = [job * 2 for job in jobs]
    real = mod.concurrent.futures.ProcessPoolExecutor
    for name, error in (('BrokenProcessPool', mod.BrokenProcessPool),
                        ('TimeoutError', TimeoutError)):
        pool = _DyingPool(jobs.index(3), error)
        mod.concurrent.futures.ProcessPoolExecutor = lambda *a, **k: pool
        buf = io.StringIO()
        try:
            with contextlib.redirect_stdout(buf):
                got = list(mod._pimap(lambda job: job * 2, jobs, chunksize=1))
        finally:
            mod.concurrent.futures.ProcessPoolExecutor = real
        note = buf.getvalue()
        ok('a %s pool does not lose the run' % name, got == want, str(got[:8]))
        ok('%s is reported and finished in-process' % name,
           'pool: %s after 3 of 40 items' % name in note
           and 'finishing in this process' in note, note.strip()[:140])
        ok('%s shuts the pool down without waiting for it' % name,
           pool.shutdown_calls == [(False, True)], str(pool.shutdown_calls))


def test_one_line_pre():
    """A pre holding one line is marked so the stylesheet can pad it like code, not
    like a block.

    The generator writes both shapes the same way, and the block padding is a share of
    the width, so an unmarked one-liner gets more space below its line than beside it.
    The mark has to survive the minify pass that follows it, or the stylesheet rule
    never matches a published page.
    """
    mod = load_module('javadoc-fork')
    one = '<div class=block><pre> private static final Log _log = new Log(c); \n</pre></div>'
    marked = mod._one_line_pre(one)
    ok('a single-line pre is marked', 'class="oneLine"' in marked, marked)
    ok('the code it holds is untouched',
       marked.replace('<pre class="oneLine">', '<pre>') == one, marked)

    many = '<pre>first line\nsecond line\n</pre>'
    ok('a multi-line pre is left alone', mod._one_line_pre(many) == many,
       mod._one_line_pre(many))
    blank = '<pre>\n\n</pre>'
    ok('an empty pre is left alone', mod._one_line_pre(blank) == blank,
       mod._one_line_pre(blank))
    classed = '<pre class="snippet">one line only</pre>'
    ok('a pre that already carries a class is left alone',
       mod._one_line_pre(classed) == classed, mod._one_line_pre(classed))
    two = '<pre>a</pre><pre>b\nc</pre><pre>d</pre>'
    got = mod._one_line_pre(two)
    ok('each pre is judged on its own content',
       got == ('<pre class="oneLine">a</pre><pre>b\nc</pre>'
               '<pre class="oneLine">d</pre>'), got)
    if mod.minify_html(one) != one:
        small = mod.minify_html(mod._one_line_pre(one))
        ok('the mark survives the minify pass', 'oneLine' in small, small)


@contextlib.contextmanager
def _environ(**values):
    """Run with extra variables in os.environ, then put the environment back."""
    saved = dict(os.environ)
    os.environ.update(values)
    try:
        yield
    finally:
        os.environ.clear()
        os.environ.update(saved)


def _fake_jdk(root, version):
    """A directory that passes for a JDK of that feature version.

    select_jdk verifies a candidate by running its java rather than trusting the
    directory name, so the fixture is a two-tool shell printing the banner the
    version parser reads.
    """
    home = os.path.join(root, 'jdk-%d' % version)
    os.makedirs(os.path.join(home, 'bin'))
    for tool in ('java', 'javac'):
        path = os.path.join(home, 'bin', tool)
        with open(path, 'w', encoding='utf-8') as handle:
            handle.write('#!/bin/sh\n'
                         'echo \'openjdk version "%d.0.1" 2026-09-01\' >&2\n' % version)
        os.chmod(path, 0o755)
    return home


def test_jdk_floor():
    """The host JDK the fork builds on is one number, in the driver and in every doc.

    The floor is a property of the vendored source, not of its module graph: src/ is
    jdk.javadoc at 27+35 and calls jdk.compiler methods added in 27, so a 25 host
    fails the compile with nine errors naming them. CI installed 25 because the
    comment said 24, and the artifact shipped stock javadoc while the step stayed
    green. So the floor is pinned here, and every file that states it has to state
    the same number.
    """
    mod = load_module('javadoc-fork')
    ok('the floor is the release the vendored source needs',
       mod.MIN_JDK == 27, str(mod.MIN_JDK))
    for rel in ('build.xml', 'tools/javadoc/README.md',
                'tools/javadoc/scripts/README.md', 'tools/gradle/javadoc.gradle',
                '.github/workflows/ant.yml'):
        with open(os.path.join(mod.REPO, rel), encoding='utf-8') as handle:
            text = handle.read()
        stale = []
        for line in text.splitlines():
            # jpackage carries a floor of its own, unrelated to the fork's.
            if 'jpackage' in line.lower():
                continue
            stale += [n for n in re.findall(r'JDK (\d+)\+', line)
                      if int(n) < mod.MIN_JDK]
        ok('%s states the fork floor' % rel,
           ('JDK %d' % mod.MIN_JDK) in text and not stale, 'stale: %s' % stale)

    root = tempfile.mkdtemp(prefix='javadoc-jdk-')
    try:
        new = _fake_jdk(root, mod.MIN_JDK)
        old = _fake_jdk(root, mod.MIN_JDK - 2)
        with _environ(JAVADOC_FORK_JDK=new):
            version, jdk, _, named = mod.select_jdk(None)
        ok('JAVADOC_FORK_JDK names the host JDK',
           version == mod.MIN_JDK and jdk == os.path.realpath(new) and named,
           '%s %s' % (version, jdk))
        with _environ(JAVADOC_FORK_JDK=old):
            try:
                mod.select_jdk(None)
                message = ''
            except SystemExit as exc:
                message = str(exc)
        ok('a JDK below the floor is refused, naming the variable that set it',
           'JAVADOC_FORK_JDK' in message and str(mod.MIN_JDK) in message,
           message[:120])
        with _environ(JAVADOC_FORK_JDK=old):
            _, jdk, _, named = mod.select_jdk(new)
        ok('--jdk overrides JAVADOC_FORK_JDK',
           jdk == os.path.realpath(new) and named, jdk)
    finally:
        shutil.rmtree(root, ignore_errors=True)


def test_postprocess_and_zip_level():
    """One page pass externalizes and collapses; the zip level reaches the workers."""
    mod = load_module('javadoc-fork')
    # A spec-loaded module cannot be re-imported by a pool child, so this runs
    # the serial path: _available_mib is the knob that chooses it. The pool path
    # and its initializer are pinned by test_pool_limits.
    mod._available_mib = lambda: 1
    with tempfile.TemporaryDirectory() as d, tempfile.TemporaryDirectory() as zdir:
        page = os.path.join(d, 'index.html')
        css = os.path.join(d, 'a.css')
        with open(page, 'w', encoding='utf-8') as f:
            f.write('<!DOCTYPE html>\n<html>\n<body>\n'
                    '<a href="https://example.com/x">out</a>\n'
                    '<a href="rel/x.html">in</a>\n<p>a   b</p>\n</body>\n</html>\n')
        with open(css, 'w', encoding='utf-8') as f:
            f.write('a {\n  color:   red ;\n}\n')
        stats = mod.postprocess_pages(d, True)
        mod.minify_assets(d)
        ok('the page pass reports its own tallies',
           stats[0] == 1 and stats[7] == 1, repr(stats))
        out = open(page, encoding='utf-8').read()
        # The attributes the link pass adds are themselves bare-safe, so the
        # collapse in the same pass takes their quotes off too.
        ok('one pass externalizes and collapses the page',
           'target=_blank' in out and 'rel="noopener noreferrer"' in out
           and '\n' not in out.strip(), repr(out))
        ok('a relative link is left alone', out.count('target=_blank') == 1,
           repr(out))
        sheet = open(css, encoding='utf-8').read()
        ok('the asset pass takes the css', sheet == 'a{color:red}', repr(sheet))
        # A script with nothing to take is returned before any minifier starts:
        # that is the shape of the search indexes the generator writes, and
        # terser spends over a second on 4.3 MB of them to change nothing.
        data = 'memberSearchIndex=[{p:"net.i2p",c:"Hash",l:"x"}]\n'
        ok('a data script with no comment and no indentation is left alone',
           not mod._js_has_work(data) and mod.minify_js(data) == data, repr(data))
        ok('a script with a comment or indentation does go through',
           mod._js_has_work('var a = 1; // note\n')
           and mod._js_has_work('var a = 1;\n  var b = 2;\n'), 'both false')
        sizes = {}
        for level in (0, 9):
            zipped = os.path.join(zdir, 'z%d.zip' % level)
            entries = mod.zip_output(d, zipped, level)
            sizes[level] = (entries, os.path.getsize(zipped))
        ok('the zip level reaches the workers',
           sizes[0][0] == sizes[9][0] and sizes[0][1] > sizes[9][1] > 0, str(sizes))


def test_count_diagnostics():
    spec = importlib.util.spec_from_file_location(
        'javadoc_fork', os.path.join(HERE, 'javadoc-fork.py'))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    log = ('/repo/core/java/src/A.java:399: warning: no comment\n'
           '    /repo/core/java/src/B.java:10: warning: empty <p> tag\n'
           '/repo/apps/x/C.java:10: error: unexpected end tag: </p>\n'
           '1 error\n')
    ok('counter finds indented/prefixed diagnostics',
       mod.count_diagnostics(log) == (1, 2),
       str(mod.count_diagnostics(log)))
    ok('counter clean log', mod.count_diagnostics('nothing here\n') == (0, 0))
    ok('counter summary line not double-counted',
       mod.count_diagnostics('/x/A.java:1: error: boom\n2 errors\n') == (1, 0))


def test_diagnostic_lines():
    """The lines printed under a diagnostic count match how that count was taken.

    The summary prints "N errors" and then the lines behind it. An echo filter
    anchored at the start of the line matches none of javadoc's real diagnostics,
    which are written as ``path:line: error: message``, so the run reported a
    number with no explanation under it - the exact failure the echo exists to
    prevent.
    """
    spec = importlib.util.spec_from_file_location(
        'javadoc_fork', os.path.join(HERE, 'javadoc-fork.py'))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    log = ('/repo/apps/jetty/java/src/net/i2p/jetty/I2PRequestLog.java:22: error: '
           'package org.eclipse.jetty.util does not exist\n'
           '  class file for org.eclipse.jetty.util.Loader not found\n'
           '/repo/core/java/src/A.java:399: warning: no comment\n'
           '2 errors\n')
    lines = mod.diagnostic_lines(log)
    ok('a path-prefixed error is echoed',
       any('I2PRequestLog.java:22' in l for l in lines), str(lines))
    ok('a path-prefixed warning is echoed',
       any('A.java:399' in l for l in lines), str(lines))
    ok('a context line is not echoed',
       not any('class file for' in l for l in lines), str(lines))
    ok('the echo holds exactly the counted lines', len(lines) == 2, str(lines))
    ok('a path-prefixed warning is echoed',
       any('A.java:399' in l for l in lines), str(lines))
    ok('a context line is not echoed',
       not any('class file for' in l for l in lines), str(lines))
    ok('the summary line is not echoed', len(lines) == 2, str(lines))


def test_bundle_js():
    spec = importlib.util.spec_from_file_location(
        'javadoc_fork', os.path.join(HERE, 'javadoc-fork.py'))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    node = shutil.which('node')
    with tempfile.TemporaryDirectory() as d:
        js = os.path.join(d, 'assets', 'js')
        shutil.copytree(os.path.join(HERE, '..', 'assets', 'js'), js)
        order = mod._js_module_graph(js, mod.JS_ENTRY)
        ok('the graph orders dependencies before dependents',
           order.index('./storage.js') < order.index('./theme.js')
           and order.index('./table-tabs.js') < order.index('main.js'), str(order))
        bundle = mod._bundle_js_fallback(js, order, mod.JS_ENTRY)
        ok('the fallback bundle has no module syntax',
           not re.search(r'^\s*(?:import|export)\b', bundle, re.MULTILINE),
           bundle[:300])
        ok('the fallback bundle runs the entry', '__require("main.js")' in bundle)
        RUN_STUB = ('globalThis.document={addEventListener(){},querySelector'
                    '(){return null},documentElement:{classList:{add(){},'
                    'contains(){return false}},style:{setProperty(){}}},'
                    'readyState:"loading"};globalThis.addEventListener=()=>{};'
                    'globalThis.window=globalThis;'
                    'window.matchMedia=()=>({matches:false,addEventListener(){},'
                    'media:""});require(process.argv[1]);')
        if node:
            probe = os.path.join(d, 'fallback.js')
            with open(probe, 'w', encoding='utf-8') as f:
                f.write(bundle)
            r = subprocess.run([node, '--check', probe],
                               capture_output=True, text=True)
            ok('node parses the fallback bundle', r.returncode == 0, r.stderr[:300])
            r = subprocess.run([node, '-e', RUN_STUB, probe],
                               capture_output=True, text=True)
            ok('node runs the fallback bundle', r.returncode == 0, r.stderr[:300])
        mod.bundle_js(d)
        main = open(os.path.join(js, 'main.js'), encoding='utf-8').read()
        ok('bundle_js leaves no module syntax',
           not re.search(r'^\s*(?:import|export)\b', main, re.MULTILINE), main[:300])
        ok('bundle_js removes the inlined modules',
           not os.path.exists(os.path.join(js, 'theme.js'))
           and not os.path.exists(os.path.join(js, 'table-tabs.js')))
        ok('bundle_js keeps the classic scripts separate and lazy',
           os.path.exists(os.path.join(js, 'search.js'))
           and os.path.exists(os.path.join(js, 'progressx.js')))
        if node:
            r = subprocess.run([node, '--check', os.path.join(js, 'main.js')],
                               capture_output=True, text=True)
            ok('node parses the bundled main.js', r.returncode == 0, r.stderr[:300])
            r = subprocess.run([node, '-e', RUN_STUB, os.path.join(js, 'main.js')],
                               capture_output=True, text=True)
            ok('node runs the bundled main.js', r.returncode == 0, r.stderr[:300])
        # A second run must be a no-op: the bundle is already a classic script.
        before = main
        mod.bundle_js(d)
        ok('bundling twice is a no-op',
           open(os.path.join(js, 'main.js'), encoding='utf-8').read() == before)


def test_watermark_css():
    spec = importlib.util.spec_from_file_location(
        'javadoc_fork', os.path.join(HERE, 'javadoc-fork.py'))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    with tempfile.TemporaryDirectory() as d:
        css_dir = os.path.join(d, 'assets', 'css')
        os.makedirs(css_dir)
        images = os.path.join(css_dir, 'images.css')
        with open(images, 'w', encoding='utf-8') as f:
            f.write(':root {\n  --svg-cannon: url("../img/cannon.svg");\n}\n')
        ok('the watermark exists to bundle', mod.bundle_watermark(d, quiet=True))
        css = open(images, encoding='utf-8').read()
        ok('the mask reference became a data URI',
           '--svg-cannon: url("data:image/svg+xml,%3Csvg' in css, css[:200])
        uri = re.search(r'--svg-cannon: url\("([^"]*)"\)', css)
        ok('the data URI carries no bare spaces, semicolons or hashes',
           uri is not None and not re.search(r'[ ;#<>"]', uri.group(1)),
           (uri.group(1) if uri else css)[:200])
        ok('the file is still copied as the fallback',
           os.path.isfile(os.path.join(d, 'assets', 'img', 'cannon.svg')))
        # A second run must not double-encode or miss the already-inlined value.
        mod.bundle_watermark(d, quiet=True)
        ok('rewriting twice keeps one data URI',
           css == open(images, encoding='utf-8').read())

FIRSTSENT_IN = '''package x;
public class F {
    /** Single line no period */
    public void a() {}
    /** the quick brown fox */
    public void a2() {}
    /**
     * Multi line paragraph
     * that wraps over lines
     */
    public void b() {}
    /**
     * Ends with colon:
     */
    public void c() {}
    /**
     * the thing does a thing
     */
    public void d() {}
    /**
     * i2p routers do routing
     */
    public void e() {}
    /**
     * {@inheritDoc}
     */
    public void f() {}
    /**
     * A paragraph in a p tag
     * <p>
     */
    public void g() {}
    /**
     * <p>lower after p tag here</p>
     */
    public void k() {}
    /**
     * This first sentence is deliberately very long so that the split logic has
     * to kick in and it keeps on going and going with lots of filler words to
     * push it well past the two hundred and fifty character threshold that the
     * splitter uses — the clause after the dash should become its own
     * sentence after the fix runs on this fixture block.
     */
    public void h() {}
}
'''

def test_firstsent():
    d = tempfile.mkdtemp()
    p = os.path.join(d, 'F.java')
    open(p, 'w').write(FIRSTSENT_IN)
    r = run('javadoc-firstsent-fix.py', ['--apply', p])
    ok('firstsent applied', r.returncode == 0 and 'APPLIED: 8' in r.stdout,
       r.stdout + r.stderr)
    t = open(p).read()
    checks = [
        ('period single-line', '/** Single line no period. */' in t),
        ('single-line cap', '/** The quick brown fox. */' in t),
        ('period wrapped', 'that wraps over lines.' in t),
        ('colon untouched', 'Ends with colon:' in t and 'colon:.' not in t),
        ('cap + period', 'The thing does a thing.' in t),
        ('i2p stays lower', 'i2p routers do routing.' in t),
        ('inheritDoc untouched', '{@inheritDoc}\n' in t),
        ('period before bare <p>', 'in a p tag.\n     * <p>' in t),
        ('period inside p tag', '<p>Lower after p tag here.</p>' in t),
        ('em-dash split', 'splitter uses. The clause after the dash' in t),
    ]
    for name, cond in checks:
        ok('firstsent %s' % name, cond)
    # code must be untouched
    ok('firstsent code intact', t.count('public void') == 10)

REFLINK_IN = '''package x;
import net.i2p.router.RouterContext;
/**
 * Fixture.
 */
public class F {
    /**
     * Use RouterContext.commSystem().getStatus() to check status.
     */
    public void a() {}
    /**
     * Call Foo.bar() sometime.
     */
    public void b() {}
    /**
     * See {@link RouterContext#commSystem()} already done.
     */
    public void c() {}
    /**
     * Use <pre>RouterContext.commSystem()</pre> untouched.
     */
    public void d() {}
    /**
     * Primary signal: udp.sendConfirmTime (transport RTT).
     * Cross-refs: stream.con.lifetimeRTT (completed stream RTT).
     */
    public void e() {}
}
'''

def test_reflink():
    d = tempfile.mkdtemp()
    p = os.path.join(d, 'F.java')
    open(p, 'w').write(REFLINK_IN)
    r = run('javadoc-reflink-fix.py', ['--apply', p])
    ok('reflink applied', r.returncode == 0 and 'APPLIED: 4' in r.stdout,
       r.stdout + r.stderr)
    t = open(p).read()
    ok('reflink link+code chain',
       '{@link net.i2p.router.RouterContext#commSystem}'
       '{@code getStatus()}' in t, t)
    ok('reflink unresolvable -> code', '{@code Foo.bar()}' in t)
    ok('reflink prop keys -> code',
       '{@code udp.sendConfirmTime}' in t and '{@code stream.con.lifetimeRTT}' in t, t)
    ok('reflink existing link untouched',
       t.count('{@link RouterContext#commSystem()}') == 1)
    ok('reflink pre untouched', '<pre>RouterContext.commSystem()</pre>' in t)
    ok('reflink code intact', t.count('public void') == 5)

AUDIT_BAD = '''package x;
public class Foo {
    /**
     * Good sentence.
* lost indent continuation.
     *no space after star.
     *  double space padding.
     * Empty {@link } tag here.
     * Punct stack ., and ,, damage.
     * Blank run below.
     *
     *
     * after.
     * @param x
     */
    public void a() {}
    /**
     * Balanced {@link Foo#a} ok.
     * <ul><li>list</li></ul>
     */
    public void b() {}
}
'''

def test_audit_flags_damage():
    d = _repo()
    open(os.path.join(d, 'Foo.java'), 'w').write(AUDIT_BAD)
    r = run('audit-diff.py', ['--repo', d, '-v'])
    for kind in ('star-col0', 'star-no-space', 'star-double-space',
                 'empty-tag', 'bare-tag', 'double-comma', 'punct-stack',
                 'blank-run'):
        ok('audit flags %s' % kind, '== %s:' % kind in r.stdout,
           r.stdout + r.stderr)
    ok('audit balanced tags not flagged',
       'unbalanced-tag' not in r.stdout and 'unbalanced-html' not in r.stdout,
       r.stdout)

def test_audit_clean():
    d = _repo()
    open(os.path.join(d, 'Foo.java'), 'w').write(
        BASE_JAVA.replace('// a note',
                          '/**\n     * A clean sentence with {@link Foo#f()}.\n'
                          '     */'))
    r = run('audit-diff.py', ['--repo', d])
    ok('audit clean change no flags', 'TOTAL flags: 0' in r.stdout,
       r.stdout + r.stderr)

# ------------------------------------------------- asterisk padding (house rule)

PAD_JAVA = '''package x;
/**
 *  Class doc uses two spaces throughout - a defect even when consistent.
 *  Second line too.
 */
public class Pad {
    /**
     * Description that wraps under its tag's own description column.
     *
     * @param th1 build tries needed in the window before the override is
     *            considered, and the ratio that shortens the length by one
     *            hop
     * @return the value
     */
    public int f(int th1) {return th1;}

    /**
     * Verbatim block keeps its whitespace:
     * <pre>
     *   a  -&gt;  b
     *     c
     * </pre>
     */
    public void g() {}

    /**
     * Bullet list with a wrapped item:
     *
     * - first item that is quite long and wraps onto the following line
     *   continued under the bullet text
     */
    public void h() {}

    /**
     *  A two-space block whose tag is two-spaced as well.
     *
     *  @param a the a
     */
    public void i(int a) {}
}
'''


def _code_of(src):
    """The lines outside javadoc blocks - what a padding fix must never touch."""
    out, inblk = [], False
    for line in src.split('\n'):
        if inblk:
            if '*/' in line:
                inblk = False
            continue
        if '/**' in line:
            if '*/' not in line.split('/**', 1)[1]:
                inblk = True
            continue
        if line.strip():
            out.append(line)
    return out


def test_pad_house_rule():
    with tempfile.TemporaryDirectory() as d:
        p = os.path.join(d, 'Pad.java')
        open(p, 'w').write(PAD_JAVA)
        r = run('javadoc-pad.py', [p])
        hits = [l for l in r.stdout.split('\n') if ': extra space' in l]
        ok('pad flags consistent two-space prose',
           any('Class doc uses two spaces' in l for l in hits)
           and any('Second line too' in l for l in hits), r.stdout)
        ok('pad flags two-space tag line',
           any('@param a the a' in l for l in hits), r.stdout)
        ok('pad flags two-space prose above a tag',
           any('two-space block whose tag' in l for l in hits), r.stdout)
        ok('pad reports file and finding counts separately',
           'files with asterisk padding defects: 1   findings: 4' in r.stdout,
           r.stdout)
        for keep in ('considered', 'hop', '&gt;', 'continued under the bullet',
                     'first item that is quite long'):
            ok('pad leaves deliberate padding alone: %s' % keep.split()[0],
               not any(keep in l for l in hits), r.stdout)

        r = run('javadoc-pad-fix.py', ['--fix', p])
        ok('pad-fix fixes exactly the flagged lines',
           'fixed 4 line(s) in 1 file(s)' in r.stdout, r.stdout + r.stderr)
        r2 = run('javadoc-pad.py', [p])
        ok('pad clean after --fix', 'findings: 0' in r2.stdout, r2.stdout)
        fixed = open(p).read()
        ok('pad-fix leaves code identical', _code_of(fixed) == _code_of(PAD_JAVA))
        ok('pad-fix keeps the aligned tag continuation',
           '     *            considered, and the ratio' in fixed, fixed[:600])
        ok('pad-fix keeps the pre block', '     *   a  -&gt;  b' in fixed, '')
        ok('pad-fix keeps the bullet continuation',
           '     *   continued under the bullet text' in fixed, '')

# ------------------------------------------------- pad model: block scope

PAD_MODEL_JAVA = '''package x;
public class PadModel {

    /**
     * A nested list whose indentation is content, not pad.
     *
     * <ul>
     *     <li>First item, whose wrapped text lines up under itself
     *         and continues here.
     *     <li>Second item.
     * </ul>
     */
    public void nested() {}

    /**
     *  A block that is two-spaced THROUGHOUT, including its list.
     *
     *  <ul>
     *      <li>First item, whose wrapped text lines up under itself
     *          and continues here.
     *  </ul>
     *
     *  @param a the a
     */
    public void uniform(int a) {}

    /**
     * A tag group with a hanging paragraph after a blank line.
     *
     * @param a the a.
     *
     *               The buffer must contain at least n bytes starting at a.
     *
     * @see #nested()
     */
    public void hanging(int a) {}

    /**
     * One-space block with a single stray two-space line.
     *
     *  The stray line above the tags.
     *
     * @return the value
     */
    public int stray() {return 1;}
}
'''


def test_pad_model():
    """The pad is a property of the block; content indentation survives the fix."""
    with tempfile.TemporaryDirectory() as d:
        p = os.path.join(d, 'PadModel.java')
        open(p, 'w').write(PAD_MODEL_JAVA)
        r = run('javadoc-pad.py', [p])
        hits = [l for l in r.stdout.split('\n') if ': extra space' in l]
        flagged = [l for l in hits
                   if 15 <= int(l.split(':')[1]) <= 24]
        outside = [l for l in hits if l not in flagged]

        for keep in ('First item, whose wrapped', 'and continues here',
                     '<li>Second item', 'The buffer must contain at least',
                     'A nested list whose indentation'):
            ok('pad model leaves alignment alone: %s' % keep[:24],
               not any(keep in l for l in outside), r.stdout)
        ok('pad model flags every line of a two-spaced-throughout block',
           len(flagged) == 6, r.stdout)
        ok('pad model names the block kind',
           all('before block:' in l for l in flagged), r.stdout)
        ok('pad model flags a stray two-space line in a one-space block',
           any('The stray line above the tags' in l and 'before prose' in l
               for l in hits), r.stdout)

        r = run('javadoc-pad-fix.py', ['--fix', p])
        ok('pad model fix moves the block lines',
           'fixed 7 line(s) in 1 file(s)' in r.stdout, r.stdout + r.stderr)
        r2 = run('javadoc-pad.py', [p])
        ok('pad model clean after --fix', 'findings: 0' in r2.stdout, r2.stdout)
        fixed = open(p).read()
        ok('pad model keeps code identical',
           _code_of(fixed) == _code_of(PAD_MODEL_JAVA))
        # the whole block shifts by one; the list keeps its nesting
        ok('pad model shifts a two-spaced block without flattening its list',
           '     * <ul>\n     *     <li>First item, whose wrapped text lines up under itself\n'
           '     *         and continues here.\n     * </ul>\n     *\n     * @param a the a'
           in fixed, fixed)
        ok('pad model keeps the hanging paragraph aligned',
           '     *               The buffer must contain at least' in fixed, fixed)
        ok('pad model collapses the stray line to one space',
           '     * The stray line above the tags.' in fixed, fixed)


def test_pad_vendored_excluded():
    """Third-party trees keep their upstream comment style, so --all skips them."""
    sys.path.insert(0, HERE)
    import padmodel
    for vendored in ('apps/jetty/java/src/net/i2p/jetty/Foo.java',
                     'router/java/src/org/xlattice/crypto/filters/BloomSHA1.java',
                     'core/java/src/gnu/crypto/impl/Foo.java',
                     'router/java/src/com/southernstorm/noise/protocol/CipherState.java',
                     'apps/i2pcontrol/java/com/thetransactioncompany/jsonrpc2/JSONRPC2Response.java',
                     'installer/lib/wrapper/cache/wrapper_3.7.4_src/src/java/'
                     'org/tanukisoftware/wrapper/WrapperSimpleApp.java'):
        ok('pad model skips vendored: %s' % vendored.split('/')[-1],
           padmodel.is_vendored(vendored), vendored)
    for house in ('router/java/src/net/i2p/router/Tuner.java',
                  'core/java/src/net/i2p/util/ByteArrayStream.java',
                  'apps/routerconsole/java/src/net/i2p/router/web/DeadlockDetector.java',
                  'installer/java/src/net/i2p/installer/Main.java',
                  'installer/lib/izpack/5/patches/java/src/net/i2p/installer/'
                  'LocalizedHTMLInfoPanel.java'):
        ok('pad model checks house code: %s' % house.split('/')[-1],
           not padmodel.is_vendored(house), house)


# ------------------------------------------------- tag continuation alignment

FMT_GOOD = '''package x;
public class Fmt {
    /**
     * Description of f.
     *
     * @param th1 build tries needed in the window before the override is
     *            considered, and the ratio that shortens the length by
     *            one hop
     * @return the value, or 0 when the tunnel is not usable
     *         and never negative
     */
    public int f(int th1) {return th1;}
}
'''

# one space short of the description column on both continuations
FMT_BAD = FMT_GOOD.replace('     *            considered', '     *           considered') \
                          .replace('     *         and never', '     *        and never')


def test_fmt_continuation():
    with tempfile.TemporaryDirectory() as d:
        good = os.path.join(d, 'Good.java')
        bad = os.path.join(d, 'Bad.java')
        drift = os.path.join(d, 'Drift.java')
        open(good, 'w').write(FMT_GOOD)
        open(bad, 'w').write(FMT_BAD)
        # the SECOND continuation of a doubly wrapped description drifts a column
        open(drift, 'w').write(FMT_GOOD.replace(
            '     *            one hop', '     *           one hop'))
        r = run('javadoc-fmt.py', [good])
        ok('fmt accepts correctly aligned continuations',
           r.returncode == 0 and 'FORMAT: OK' in r.stdout, r.stdout + r.stderr)
        r = run('javadoc-fmt.py', [bad])
        hits = [l for l in r.stdout.split('\n') if 'continuation-align' in l]
        ok('fmt flags a misaligned @param continuation',
           any('expected column 18, got 17' in l for l in hits), r.stdout)
        ok('fmt flags a misaligned @return continuation',
           any('expected column 15, got 14' in l for l in hits), r.stdout)
        r = run('javadoc-fmt.py', [drift])
        hits = [l for l in r.stdout.split('\n') if 'continuation-align' in l]
        ok('fmt checks every continuation of a doubly wrapped description',
           any('one hop' in l for l in hits), r.stdout)

# ------------------------------------------- // comment above a javadoc block

# A // line above a javadoc is the same statement twice and belongs in the
# description. A region banner is not, but only when a blank line separates it
# from the javadoc - welded to the opener, a banner-shaped line still reads as
# the member's own description.
BOILER_ABOVE = '''package x;

/** Fixture for the comment-above-doc check. */
public class Above {

    // Rebalances the levels
    /** Rebalance the skip list levels. */
    public void oneLineDup() {}

    // Optional iterator methods - all unsupported
    /** Not supported. */
    public void add() {}

    // A note that duplicates the description
    /**
     * Counts the allocated bytes.
     *
     * @return the bytes allocated, or 0 when nothing is held
     */
    public int blockDup() {return 0;}

    /////// begin accessor methods

    /** The name. */
    public String name() {return null;}

    // ===== getters and setters =====
    /** The value. */
    public int value() {return 0;}

    // TODO: fold this note into the description
    /** Reads the flag. */
    public boolean flag() {return false;}

    // begin BandwidthListener interface overrides
    // Because super doesn't have a PeerState

    /** Delegates to the coordinator. */
    public boolean request() {return false;}

    // Accessors
    /** The size. */
    public int size() {return 0;}
}
'''


def test_boilerplate_above_doc():
    with tempfile.TemporaryDirectory() as d:
        p = os.path.join(d, 'Above.java')
        open(p, 'w').write(BOILER_ABOVE)
        r = run('javadoc-boilerplate.py', ['--verbose', p])
        hits = [l for l in r.stdout.split('\n') if 'comment-above-doc:' in l]
        got = '\n'.join(hits)
        ok('above-doc: flags a // line over a one-line javadoc',
           'Optional iterator methods' in got, r.stdout)
        ok('above-doc: flags a // line over a multi-line javadoc',
           'duplicates the description' in got, r.stdout)
        ok('above-doc: flags a banner-shaped line welded to the javadoc',
           'getters and setters' in got, r.stdout)
        ok('above-doc: flags an attached one-word label',
           '// Accessors' in got, r.stdout)
        ok('above-doc: exempts a divider banner with a blank line under it',
           'begin accessor methods' not in got, got)
        ok('above-doc: exempts a begin/end marker block and its trailing note',
           'BandwidthListener' not in got and "doesn't have a PeerState" not in got, got)
        ok('above-doc: exempts a TODO directive',
           'fold this note' not in got, got)
        ok('above-doc: reports exactly the duplicating comments',
           len(hits) == 5, got)


def test_config_keys():
    """javadoc.config: what each key does to the build.xml-derived arguments.

    The contract the file's header states is what these pin: `group` replaces
    every build.xml group, `set` replaces one option WITH its value, `add`
    appends, `flag` turns a no-value option on - and a `flag` line that names an
    option taking a value is refused rather than run, because dropping the flag
    strands build.xml's value as a bare argument.
    """
    fork = load_module('javadoc-fork')
    import tempfile
    base = ['-group', 'Core', 'net.i2p:net.i2p.*', '-doctitle', 'From Ant',
            '-link', 'https://example/a', '-splitindex']

    def cfg(text):
        with tempfile.NamedTemporaryFile('w', suffix='.config', delete=False) as fh:
            fh.write(text)
            return fh.name

    def apply(text, args=base):
        path = cfg(text)
        try:
            return fork.apply_config(list(args), path)
        finally:
            os.unlink(path)

    def exits(text, args=base):
        try:
            apply(text, args)
            return None
        except SystemExit as e:
            return str(e)

    out = apply('group = Mine | org.x\n')
    ok('a group line drops every build.xml group',
       'Core' not in out and 'net.i2p:net.i2p.*' not in out
       and out[out.index('-group'):] == ['-group', 'Mine', 'org.x'], ' '.join(out))

    out = apply('set = -doctitle "From Config"\n')
    ok('set replaces build.xml value, not just its flag',
       out.count('-doctitle') == 1 and 'From Ant' not in out
       and out[-2:] == ['-doctitle', 'From Config'], ' '.join(out))

    out = apply('add = -link https://example/b\n')
    ok('add appends beside build.xml',
       out.count('-link') == 2 and 'https://example/b' in out, ' '.join(out))

    out = apply('flag = -noindex\n', base + ['-noindex'])
    ok('flag replaces an existing boolean instead of repeating it',
       out.count('-noindex') == 1, ' '.join(out))

    msg = exits('flag = -doctitle\n')
    ok('flag refuses an option that takes a value',
       msg is not None and 'takes a value' in msg, str(msg))
    msg = exits('flag = -splitindex extra\n')
    ok('flag refuses a value on the line',
       msg is not None and 'flag name only' in msg, str(msg))
    msg = exits('bananas = -splitindex\n')
    ok('an unknown key stops the run naming the key',
       msg is not None and 'bananas' in msg, str(msg))


def test_console_page():
    """What a --console build puts in a page, and what a standalone build does not.

    The palette and the font are asked at load, not baked: the console changes theme
    and display font at any moment and the documentation is not regenerated for it,
    so the page must carry the question and the four palettes and two font sets must
    all be deployed.
    """
    fork = load_module('javadoc-fork')
    page = ('<html><head><link rel=stylesheet href=assets/css/javadoc.css type=text/css>'
            '</head><body><main>x</main></body></html>')
    framed = fork._console_page(page, True)
    plain = fork._console_page(page, False)

    ok('a console page asks which palette this console is on',
       'parent.theme' in framed and '/themes/console/' in framed, framed[:400])
    ok('a console page asks which font this console is on',
       'parent.document.documentElement.className' in framed
       and '/themes/fonts/' in framed and 'FiraCode.woff2' in framed, framed[:600])
    ok('the font script names the families the stylesheets ask for',
       "'Fira Code'" in framed and 'Open Sans' in framed and 'Sora' in framed, framed[:600])
    ok('the palette link follows the documentation stylesheet',
       framed.index('assets/css/javadoc.css') < framed.index('/themes/console/'), '')
    ok('the resolver scripts run before the first paint',
       framed.index('<script>(function(){var t') < framed.index('</head>'), framed[:400])
    ok('a standalone page carries neither',
       'parent.theme' not in plain and '/themes/fonts/' not in plain, plain[:300])
    ok('the framed page still closes its body',
       framed.endswith('</body></html>') and 'data-iframe-height' in framed, framed[-300:])

    # The tab icon. The doclet declares a light/dark pair for the standalone build's
    # own theme switcher; a console build has no switcher and gets its icon from the
    # console theme the palette resolver picks, so the pair has to go - three icon
    # links in one head and the browser chooses.
    icons = ('<html><head>'
             '<link id="favicon-light" rel="icon" href="../../assets/img/favicon.ico"/>'
             '<link id="favicon-dark" rel="icon" media="(prefers-color-scheme: dark)"'
             ' href="../../assets/img/favicon-dark.png"/>'
             '<link rel=stylesheet href=assets/css/javadoc.css type=text/css>'
             '</head><body><main>x</main></body></html>')
    framed_icons = fork._console_page(icons, True)
    plain_icons = fork._console_page(icons, False)
    ok('a console page declares one favicon, the console theme\'s',
       'favicon-light' not in framed_icons and 'favicon-dark' not in framed_icons
       and 'images/favicon.svg' in framed_icons, framed_icons[:400])
    ok('a standalone page keeps the pair its theme script re-points',
       'favicon-light' in plain_icons and 'favicon-dark' in plain_icons, plain_icons[:400])

    # Every inline script a console page carries has to parse. These are built by
    # string concatenation, and an unbalanced paren in one is a page with no palette
    # and no font - nothing else about the build says so.
    node = shutil.which("node")
    if node is None:
        print('     node not on PATH - inline scripts not syntax-checked')
    else:
        inline = re.findall(r'<script(?![^>]*\bsrc=)[^>]*>(.*?)</script>', framed, re.S)
        ok('a console page carries inline scripts to check', len(inline) >= 2, str(len(inline)))
        bad = []
        for i, body in enumerate(inline):
            with tempfile.NamedTemporaryFile('w', suffix='.js', delete=False) as fh:
                fh.write(body)
                path = fh.name
            try:
                r = subprocess.run([node, '--check', path], capture_output=True, text=True)
            finally:
                os.unlink(path)
            if r.returncode:
                bad.append('#%d %s' % (i, (r.stderr.strip().splitlines() or [''])[-1]))
        ok('every inline script a console page carries parses', not bad, '\n'.join(bad))


def test_stock_fallback():
    """The host JDK's javadoc as the fallback: the arguments it is given, and the
    console theming over the tree it writes.

    The fork's doclet declares options the host generator rejects outright, so a
    fallback that passed them would produce no documentation at all. And the host
    generator writes its stylesheet somewhere else, so the console build has to
    find it there - a console fallback that keeps the standalone sheet is a tree
    that cannot be retoned, which is the one thing --console is for.
    """
    fork = load_module('javadoc-fork')

    args = ['-private', '--title-suffix', '| Javadocs [I2P+]',
            '--app-package', 'org.klomp.snark',
            '--bundled-package', 'net.i2p.jetty:org.klomp.snark.bencode',
            '--main-stylesheet', 'tools/javadoc/assets/css/javadoc.css',
            '--add-stylesheet', 'tools/javadoc/assets/css/source.css:basic',
            '-linksource', '-Xmaxwarns', '100000']
    stock = fork.stock_args(args)
    for flag in fork.FORK_ONLY_FLAGS:
        ok('the fallback drops the fork-only option %s' % flag, flag not in stock,
           ' '.join(stock))
    ok('the fallback drops their values with them',
       '| Javadocs [I2P+]' not in stock and 'org.klomp.snark' not in stock
       and 'net.i2p.jetty:org.klomp.snark.bencode' not in stock, ' '.join(stock))
    ok('the fallback keeps the options stock javadoc has taken since JDK 21',
       '--main-stylesheet' in stock and '--add-stylesheet' in stock
       and '-linksource' in stock, ' '.join(stock))
    ok('the fallback turns off only the html doclint group',
       stock[-1] == '-Xdoclint:-html' and '-Xdoclint:none' not in stock,
       ' '.join(stock[-3:]))
    ok('the fork-only set is what the fork declares, not what looks like ours',
       set(fork.FORK_ONLY_FLAGS) == {'--app-package', '--bundled-package',
                                     '--title-suffix'}, ' '.join(fork.FORK_ONLY_FLAGS))

    # The host generator's page: stylesheet under resource-files, not assets/css.
    host_page = ('<html><head><link rel=stylesheet type=text/css '
                 'href=../../../resource-files/javadoc.css><script src=x.js></script>'
                 '</head><body><main>x</main></body></html>')
    framed = fork._console_page(host_page, True)
    ok('a fallback page still asks which palette this console is on',
       'parent.theme' in framed and '/themes/console/' in framed, framed[:400])
    ok('the palette still follows the stylesheet the fallback page loads',
       framed.index('resource-files/javadoc.css') < framed.index('/themes/console/'),
       framed[:400])
    ok('the fallback page still carries the frame marker and height marker',
       'className+=" framed"' in framed and 'data-iframe-height' in framed,
       framed[:200] + ' ... ' + framed[-200:])

    # The console stylesheet replaces the generator's own file in place, wherever
    # this run wrote it.
    for directory in ('assets/css', 'resource-files', 'stylesheetfiles'):
        root = tempfile.mkdtemp()
        try:
            os.makedirs(os.path.join(root, directory))
            fork.use_console_theme(root)
            shipped = os.path.join(root, directory, 'javadoc.css')
            ok('a console build themes the sheet in %s' % directory,
               os.path.isfile(shipped)
               and open(shipped, 'rb').read() == open(fork.CONSOLE_STYLESHEET, 'rb').read(),
               os.listdir(root))
        finally:
            shutil.rmtree(root, ignore_errors=True)


def test_font_faces():
    """The console font resolver, run for real, and the CSS it writes.

    The script is built by string concatenation and writes one style element, so a
    missing brace is not a syntax error - the browser just folds the rules after it
    into the unterminated @font-face and drops them silently. These run the script in
    node against a stub document and read the text it produces.
    """
    fork = load_module('javadoc-fork')
    page = ('<html><head><link rel=stylesheet href=assets/css/javadoc.css type=text/css>'
            '</head><body>x</body></html>')
    framed = fork._console_page(page, True)
    start = framed.find('<script>(function(){var f;')
    end = framed.find('</script>', start)
    match = framed[start + len('<script>'):end] if start >= 0 and end > start else None
    if not match:
        ok('the console page carries a font resolver', False, framed[:400])
        return
    node = shutil.which('node')
    if node is None:
        print('     node not on PATH - font resolver not run')
        return

    def run(host_class):
        """The CSS the resolver writes for a console whose html carries host_class."""
        harness = ('var made=null;'
                   'global.parent={document:{documentElement:{className:%s}}};'
                   'global.document={createElement:function(){made={textContent:""};'
                   'return made},head:{appendChild:function(){}}};'
                   'eval(require("fs").readFileSync(process.argv[1],"utf8"));'
                   'process.stdout.write(made.textContent);' % repr(host_class))
        with tempfile.NamedTemporaryFile('w', suffix='.js', delete=False) as fh:
            fh.write(match)
            body = fh.name
        try:
            r = subprocess.run([node, '-e', harness, body], capture_output=True, text=True)
        finally:
            os.unlink(body)
        return r.stdout

    sora = run('advmode unified sora noauth')
    ok('a sora console gets three faces and every block is closed',
       sora.count('@font-face') == 3 and sora.count('{') == sora.count('}')
       and "format('woff2')}" in sora, sora[:200])
    ok('a sora console moves the body stack to Sora',
       '--font-body:Sora' in sora and '--font-block:var(--font-body)' in sora, sora[-200:])
    ok('the faces point at the woff2 files the router ships',
       '/themes/fonts/Sora/Sora.woff2' in sora
       and '/themes/fonts/Sora/Sora-Italic.woff2' in sora
       and '/themes/fonts/FiraCode.woff2' in sora, sora[:300])
    opensans = run('advmode unified opensans noauth')
    ok('an opensans console declares Open Sans and changes no stack',
       opensans.count('@font-face') == 3 and "font-family:'Open Sans'" in opensans
       and '--font-body' not in opensans, opensans[:300])
    unframed = run('')
    ok('a page with no font class on its host takes the console default',
       "font-family:'Open Sans'" in unframed and '--font-body' not in unframed,
       unframed[:200])


def test_console_title():
    """A console build carries no version in the overview's heading."""
    fork = load_module('javadoc-fork')
    out = fork.console_title(['-doctitle', 'I2P+ Javadocs [0.9.71-14+]', '-noindex'])
    ok('the bracketed version is dropped',
       out == ['-doctitle', 'I2P+ Javadocs', '-noindex'], ' '.join(out))
    out = fork.console_title(['-doctitle', 'I2P+ Javadocs [2.14.1-14+]'])
    ok('a build number of any shape goes too',
       out[1] == 'I2P+ Javadocs', ' '.join(out))
    out = fork.console_title(['-doctitle', 'I2P+ Javadocs', '-doctitle', 'Other [7]'])
    ok('a title with no version is left alone',
       out == ['-doctitle', 'I2P+ Javadocs', '-doctitle', 'Other'], ' '.join(out))
    out = fork.console_title(['-doctitle', 'I2P+ [Core] Javadocs [0.9.71-14+]'])
    ok('only a trailing bracket holding a digit goes',
       out[1] == 'I2P+ [Core] Javadocs', ' '.join(out))
    out = fork.console_title(['-doctitle', 'I2P+ Javadocs (draft)'])
    ok('a bracket in the middle of the wording survives',
       out[1] == 'I2P+ Javadocs (draft)', ' '.join(out))


def test_gate():
    """javadoc-gate.py: the batch gate - code identity, damage, and per-category
    format/padding/prose regressions against HEAD."""
    CLEAN = '''package x;
public class Foo {

    /**
     * Do the thing with a.
     *
     * @param a the thing to do
     * @return the thing, done
     */
    public int doIt(int a) {
        return a;
    }
}
'''

    # HEAD already carries one padding defect: the gate must report it and pass.
    PREEXISTING = CLEAN.replace('     * Do the thing', '     *  Do the thing')

    def repo_with(src):
        d = tempfile.mkdtemp()
        git(d, 'init', '-q')
        open(os.path.join(d, 'Foo.java'), 'w').write(src)
        git(d, 'add', 'Foo.java')
        assert git(d, 'commit', '-q', '-m', 'base').returncode == 0
        return d

    def gate(d, *args):
        return subprocess.run([sys.executable, os.path.join(HERE, 'javadoc-gate.py')]
                              + list(args), cwd=d, capture_output=True, text=True)

    # `@param a ` opens its description at column 16, so a continuation of that
    # description belongs there.
    d = repo_with(CLEAN)
    open(os.path.join(d, 'Foo.java'), 'w').write(CLEAN.replace(
        '* @param a the thing to do',
        '* @param a the thing to do, wrapped\n     *          under its own column'))
    r = gate(d, 'Foo.java')
    ok('gate passes a comment-only edit', r.returncode == 0 and 'PASS Foo.java' in r.stdout,
       r.stdout + r.stderr)

    d = repo_with(CLEAN)
    open(os.path.join(d, 'Foo.java'), 'w').write(CLEAN.replace('     * Do the thing',
                                                              '     *  Do the thing'))
    r = gate(d, 'Foo.java')
    ok('gate flags new asterisk padding',
       r.returncode == 1 and 'FAIL padding prose' in r.stdout, r.stdout)

    d = repo_with(CLEAN)
    open(os.path.join(d, 'Foo.java'), 'w').write(CLEAN.replace(
        '* @param a the thing to do', '* @param a the thing (to do\n     * under it)'))
    r = gate(d, 'Foo.java')
    ok('gate flags a parenthesised element split across lines',
       r.returncode == 1 and 'FAIL format paren-broken' in r.stdout, r.stdout)

    d = repo_with(CLEAN)
    open(os.path.join(d, 'Foo.java'), 'w').write(CLEAN.replace(
        '* @param a the thing to do',
        '* @param a the thing to do, wrapped\n     *    off its own column'))
    r = gate(d, 'Foo.java')
    ok('gate flags a misaligned tag continuation',
       r.returncode == 1 and 'FAIL format continuation-align' in r.stdout, r.stdout)

    d = repo_with(CLEAN)
    open(os.path.join(d, 'Foo.java'), 'w').write(CLEAN.replace(
        '     * @return the thing, done', '      * @return the thing, done'))
    r = gate(d, 'Foo.java')
    ok('gate flags asterisk-column drift',
       r.returncode == 1 and 'FAIL format asterisk-column' in r.stdout, r.stdout)

    d = repo_with(CLEAN)
    open(os.path.join(d, 'Foo.java'), 'w').write(CLEAN.replace('return a;', 'return a + 1;'))
    r = gate(d, 'Foo.java')
    ok('gate flags a code change',
       r.returncode == 1 and 'FAIL code identity' in r.stdout, r.stdout)

    d = repo_with(PREEXISTING)
    open(os.path.join(d, 'Foo.java'), 'w').write(PREEXISTING.replace(
        '@return the thing, done',
        '@return the thing, done, wrapped onto a second line\n     *         under its column'))
    r = gate(d, 'Foo.java')
    ok('gate passes a file whose pre-existing finding is unchanged',
       r.returncode == 0 and 'padding prose: 1 (unchanged from HEAD)' in r.stdout,
       r.stdout + r.stderr)

    d = repo_with(CLEAN)
    open(os.path.join(d, 'Foo.java'), 'w').write(CLEAN.replace('     * @return the thing, done',
                                                               '     * @return the thing, done\n * /'))
    r = gate(d, 'Foo.java')
    ok('gate flags a damaged closer',
       r.returncode == 1 and 'FAIL damage' in r.stdout, r.stdout)


# ------------------------------------------- what gets documented: --all / --private

def load_module(name):
    """Import one of the scripts in this directory as a module."""
    spec = importlib.util.spec_from_file_location(name.replace('-', '_'),
                                                  os.path.join(HERE, name + '.py'))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def test_documented_set():
    """--all keeps the packages build.xml excludes; --private replaces its level."""
    modern = load_module('javadoc-modern')
    fork = load_module('javadoc-fork')
    task = modern.find_javadoc_task(xml.dom.minidom.parse(modern.BUILD_XML))
    props = modern.load_properties()
    # ant takes this list comma- or colon-separated, and this build file uses
    # commas, so splitting on one separator alone silently yields a name that
    # can never appear in the package list.
    dropped = re.split(r'[:,]', task.getAttribute('excludepackagenames'))[0]
    level = '-' + (task.getAttribute('access') or 'protected')

    base = modern.build_args(task, props, '/tmp/o', 'modern')
    priv = modern.build_args(task, props, '/tmp/o', 'modern', access='private')
    full = modern.build_args(task, props, '/tmp/o', 'modern', all_packages=True)

    # build_args appends the package list last, so the documented set is the
    # trailing run of tokens that are not flags. Matching the name anywhere in
    # the arguments would also match -exclude's own value.
    def documented(args):
        out = []
        for token in reversed(args):
            if token.startswith('-'):
                break
            out.append(token)
        return set(out)

    def levels(args):
        return [a for a in args
                if a in ('-public', '-protected', '-package', '-private')]

    ok('build.xml names an excluded package the tool can resolve',
       bool(dropped), 'excludepackagenames is empty')
    ok('default run passes -exclude and drops that package',
       '-exclude' in base and dropped not in documented(base), ' '.join(base[-8:]))
    ok('--all drops -exclude and documents that package',
       '-exclude' not in full and dropped in documented(full), ' '.join(full[-8:]))
    ok('default run keeps build.xml access level',
       levels(base) == [level], ' '.join(base[:6]))
    ok('--private replaces the access level instead of adding one',
       levels(priv) == ['-private'], ' '.join(priv[:6]))
    ok('--private changes nothing but the access level',
       [a for a in base if a != level] == [a for a in priv if a != '-private'],
       ' '.join(priv[:6]))

    # The guard against javadoc.config undoing an explicit command-line request.
    cfg = base + [level, '-exclude', 'vendored.pkg']
    forced = fork.enforce_cli_flags(cfg, True, True, False)
    ok('a command-line --private outranks javadoc.config',
       levels(forced) == ['-private'], str(levels(cfg)))
    ok('a command-line --all drops -exclude together with its value',
       '-exclude' not in forced and 'vendored.pkg' not in forced
       and dropped not in forced, ' '.join(forced[:6]))
    ok('neither flag leaves the arguments untouched',
       fork.enforce_cli_flags(list(base), False, False, False) == base)

    # -linksource: the flag is the only way to ask for it here, so a config line
    # that sets it must not add a second copy, and one that omits it must not
    # leave a stale one behind.
    sourced = fork.enforce_cli_flags(list(base), False, False, True)
    ok('--include-source adds -linksource exactly once',
       sourced.count('-linksource') == 1 and sourced[:-1] == base, ' '.join(sourced[-4:]))
    stale = fork.enforce_cli_flags(base + ['-linksource'], False, False, False)
    ok('a run without --include-source drops a -linksource the config left in',
       '-linksource' not in stale and stale == base, ' '.join(stale[-4:]))

    r = run('javadoc-fork.py', ['--help'])
    ok('fork --help advertises --all and --private',
       '--all' in r.stdout and '--private' in r.stdout, r.stdout[:300])
    ok('fork --help advertises --zip-level with its default',
       '--zip-level' in r.stdout and 'default: %d' % fork.ZIP_LEVEL in r.stdout,
       r.stdout[:400])


# ---------------------------------------------------------------- sweep tools

INSERT_SRC = '''package x;

public class T {
    private int good;
    /** Already has a comment. */
    private int documented;
        private int deepIndent;
    // a note that belongs in the block
    private int noted;
    private int wrongExpect;
    private int splitMe;
}
'''


def test_insert():
    """The inserter places authored text and refuses to touch what it cannot identify."""
    d = tempfile.mkdtemp(prefix='jw-insert-')
    os.makedirs(os.path.join(d, 'x'))
    with open(os.path.join(d, 'x', 'T.java'), 'w') as f:
        f.write(INSERT_SRC)
    wl = os.path.join(d, 'wl.tsv')
    with open(wl, 'w') as f:
        f.write('x/T.java\t4\tprivate int good\tThe count of things seen.\n')
        f.write('x/T.java\t6\tprivate int documented\tShould be skipped.\n')
        f.write('x/T.java\t7\tprivate int deepIndent\tIndent must be 8 spaces.\n')
        f.write('x/T.java\t9\tprivate int noted\tCarries the note.||~||@return the note\n')
        f.write('x/T.java\t10\tprivate int absent\tShould be skipped.\n')
        f.write('x/T.java\t11\tprivate int splitMe||Repaired text.\n')
    r = run('javadoc-insert.py', [wl, '--repo', d])
    src = open(os.path.join(d, 'x', 'T.java')).read()
    ok('insert writes above the declaration',
       '    /** The count of things seen. */\n    private int good;' in src,
       r.stdout[:400])
    ok('insert indents at the declaration, not column 0',
       '        /** Indent must be 8 spaces. */' in src)
    ok('insert skips an already-documented declaration',
       'Should be skipped.' not in src.split('wrongExpect')[1], r.stdout[:400])
    ok('insert skips a line number that has drifted',
       'private int absent' not in src and 'private int wrongExpect;' in src)
    ok('insert reports a // that must be folded into the block',
       'FOLD x/T.java:9' in r.stdout, r.stdout[:400])
    ok('insert repairs a text field written without its tab',
       'SPLIT line 6' in r.stdout, r.stdout[:400])
    ok('insert counts what it applied and skipped',
       'applied 4  skipped 2' in r.stdout, r.stdout[:400])
    ok('every declaration line survives the insert',
       all(s in src for s in ('private int good;', 'private int documented;',
                              'private int deepIndent;', 'private int noted;',
                              'private int wrongExpect;', 'private int splitMe;')))
    ok('a ~ part renders the blank line before the tags',
       '     * Carries the note.\n     *\n     * @return the note\n     */' in src,
       src[src.index('noted') - 120:src.index('noted')] if 'noted' in src else '')
    ok('a multi-line block gets its own opener line',
       '    /**\n     * Carries the note.' in src)
    ok('the repaired field lands above its declaration',
       '    /** Repaired text. */\n    private int splitMe;' in src)
    r = run('javadoc-insert.py', [wl, '--repo', d, '--dry'])
    ok('--dry reports without writing',
       'dry run' in r.stdout and r.returncode == 0, r.stdout[:200])
    # A merged field once buried a declaration inside a javadoc body, and the
    # fork run's malformed-HTML error was the only thing that showed it.
    with open(os.path.join(d, 'bad1.tsv'), 'w') as f:
        f.write('x/T.java\t4\t\tThe count of things seen.\n')
    r = run('javadoc-insert.py', [os.path.join(d, 'bad1.tsv'), '--repo', d])
    ok('an empty expect field is refused',
       'EMPTY EXPECT' in r.stdout and r.returncode == 1, r.stdout[:200])
    with open(os.path.join(d, 'x', 'U.java'), 'w') as f:
        f.write('package x;\npublic class U {\n    private int field;\n}\n')
    with open(os.path.join(d, 'bad2.tsv'), 'w') as f:
        f.write('x/U.java\t3\tprivate int field;\tprivate int field;||The count.\n')
    r = run('javadoc-insert.py', [os.path.join(d, 'bad2.tsv'), '--repo', d])
    ok('text repeating the declaration is refused',
       'text repeats the declaration' in r.stdout, r.stdout[:200])
    r = run('javadoc-insert.py', ['--selftest'])
    ok('the inserter self-test passes', r.returncode == 0, r.stdout[:400])


LOG_TEMPLATE = '''{repo}/core/java/src/net/i2p/data/ByteArray.java:1: warning: no comment
{repo}/core/java/src/net/i2p/data/ByteArray.java:30: warning: no @return
{repo}/core/java/src/net/i2p/util/ByteArray.java:12: error: reference not resolved
'''


def test_worklist_and_sites():
    """The log parser builds a walkable worklist; the site printer shows the code."""
    repo = os.path.dirname(os.path.dirname(os.path.dirname(HERE)))
    d = tempfile.mkdtemp(prefix='jw-worklist-')
    log = os.path.join(d, 'run.log')
    with open(log, 'w') as f:
        f.write(LOG_TEMPLATE.format(repo=repo))
    r = run('javadoc-worklist.py', ['--log', log, '--dir', d])
    wl = open(os.path.join(d, 'worklist.tsv')).read().splitlines()
    files = open(os.path.join(d, 'files.tsv')).read().splitlines()
    state = open(os.path.join(d, 'state.txt')).read()
    ok('worklist keeps file, line, kind and message',
       wl[0] == 'core/java/src/net/i2p/data/ByteArray.java\t1\twarning\tno comment',
       str(wl[:2]))
    ok('files.tsv is ordered by ascending finding count',
       files[0].endswith('util/ByteArray.java') and files[1].endswith('data/ByteArray.java'),
       str(files))
    ok('state.txt counts findings, errors and files',
       'findings 3  errors 1  files 2' in state, state[:200])
    ok('open.txt lists the files still open',
       os.path.exists(os.path.join(d, 'open.txt')))

    # sites.py reads declarations out of the real tree, so point it at a file
    # whose first line is known.
    r = run('javadoc-sites.py', ['--dir', d, '-n', '1'])
    ok('sites prints the finding with its declaration',
       'no comment' in r.stdout and 'dec: package net.i2p.data;' in r.stdout,
       r.stdout[:400])
    r = run('javadoc-sites.py', ['--dir', d, '--msg', 'no @return'])
    ok('sites --msg filters by message',
       'no @return' in r.stdout and 'no comment' not in r.stdout, r.stdout[:400])
    r = run('javadoc-sites.py', ['--dir', d, '--compact', '-n', '2'])
    ok('compact prints one line per finding with its declaration',
       r.stdout.count('\n') == 2 and 'no comment' in r.stdout
       and 'package net.i2p.data;' in r.stdout, r.stdout[:400])
    r = run('javadoc-sites.py', ['--dir', d, '--compact', '--limit', '1'])
    ok('compact --limit caps the findings printed',
       r.stdout.count('\n') == 1, r.stdout[:400])
    r = run('javadoc-sites.py', ['--dir', d, '--compact', '--full', '-n', '2'])
    ok('compact --full prints the joined declaration',
       'package net.i2p.data;' in r.stdout, r.stdout[:400])
    d2 = tempfile.mkdtemp(prefix='jw-sites-')
    src = 'package x;\npublic class T {\n' \
          '    private static final String A = "a"; // why it is a\n' \
          '    private static final String B = "b";\n}\n'
    with open(os.path.join(d2, 'T.java'), 'w') as f:
        f.write(src)
    with open(os.path.join(d2, 'worklist.tsv'), 'w') as f:
        f.write('T.java\t3\twarning\tno comment\n')
    r = run('javadoc-sites.py', ['--dir', d2, '--repo', d2, '--compact', '--full'])
    ok('--full stops at a trailing // comment, not the next declaration',
       'String A = "a"; // why it is a' in r.stdout
       and 'String B' not in r.stdout, r.stdout[:400])
    with open(os.path.join(d, 'done.txt'), 'w') as f:
        f.write('core/java/src/net/i2p/util/ByteArray.java\n')
    r = run('javadoc-sites.py', ['--dir', d, '--done', os.path.join(d, 'done.txt')])
    ok('sites skips completed files',
       'util/ByteArray.java' not in r.stdout and 'data/ByteArray.java' in r.stdout,
       r.stdout[:400])


def test_ctor():
    """The constructor pass declares the no-arg constructor doclint asks for."""
    d = tempfile.mkdtemp(prefix='jw-ctor-')
    os.makedirs(os.path.join(d, 'x'))
    src = 'package x;\npublic class T {\n    private static class Cmp implements Runnable {\n' \
          '        public void run() {}\n    }\n}\n'
    with open(os.path.join(d, 'x', 'T.java'), 'w') as f:
        f.write(src)
    wl = os.path.join(d, 'wl.tsv')
    with open(wl, 'w') as f:
        f.write('x/T.java\t3\tprivate static class Cmp implements Runnable\t'
                'Orders the entries so the written file is stable.\n')
    r = run('javadoc-ctor.py', [wl, '--repo', d])
    out = open(os.path.join(d, 'x', 'T.java')).read()
    ok('the constructor is declared with its own javadoc',
       '        /** Orders the entries so the written file is stable. */\n'
       '        private Cmp() {}\n' in out, out)
    ok('the existing members survive', '        public void run() {}' in out, out)
    r = run('javadoc-ctor.py', [wl, '--repo', d])
    ok('a declared constructor is not duplicated',
       'already declares a constructor' in r.stdout, r.stdout[:200])
    ok("the tool's own self-test passes",
       run('javadoc-ctor.py', ['--selftest']).returncode == 0)


def test_pkgs():
    """javadoc-pkgs.py: every package the javadoc build documents carries a
    package doc, vendored trees included. This is the check doclint cannot
    make, because it reads the comments that exist, not the ones missing."""
    DOC = '<!DOCTYPE html>\n<html lang="en">\n<head>\n    <title>Thing handling</title>\n</head>\n' \
          '<body>\n<p>\n    What this package holds, in a sentence long enough to read.\n</p>\n' \
          '</body>\n</html>\n'
    EMPTY = DOC.replace('What this package holds, in a sentence long enough to read.', '')
    NOTITLE = DOC.replace('    <title>Thing handling</title>\n', '')
    JAVA = 'package %s;\n\n/**\n * Thing.\n */\npublic class T {}\n'

    d = tempfile.mkdtemp(prefix='jw-pkgs-')
    with open(os.path.join(d, 'build.xml'), 'w') as f:
        f.write('<project>\n'
                '<target name="javadoc"><javadoc><sourcepath>\n'
                '<pathelement location="core/java/src"/>\n'
                '<pathelement location="apps/vendor/src"/>\n'
                '</sourcepath></javadoc></target>\n'
                '<target name="javadoc-test"><javadoc><sourcepath>\n'
                '<pathelement location="core/java/test/junit"/>\n'
                '<pathelement location="core/java/test/scalatest"/>\n'
                '</sourcepath></javadoc></target>\n'
                '</project>\n')

    def pkg(root, name, files):
        p = os.path.join(d, root, name)
        os.makedirs(p)
        open(os.path.join(p, 'T.java'), 'w').write(JAVA % name)
        for fn, body in files.items():
            open(os.path.join(p, fn), 'w').write(body)

    pkg('core/java/src', 'good', {'package.html': DOC})
    pkg('core/java/src', 'bare', {})
    pkg('core/java/src', 'empty', {'package.html': EMPTY})
    pkg('core/java/src', 'notitle', {'package.html': NOTITLE})
    pkg('core/java/src', 'both', {'package.html': DOC,
                                  'package-info.java': '/**\n * What this holds.\n */\npackage good;\n'})
    pkg('core/java/src', 'infodoc', {'package-info.java':
                                     '/**\n * What this package holds, in a sentence.\n */\npackage infodoc;\n'})
    pkg('core/java/src', 'infobare', {'package-info.java': 'package infobare;\n'})
    # vendored code is in the javadoc build, so it belongs in this check too
    pkg('apps/vendor/src', 'vendored', {})
    # one package held by two source roots: javadoc warns "Multiple sources of
    # package comments found" and reads only one, so the second doc is dead text
    pkg('core/java/src', 'shared', {'package.html': DOC})
    pkg('apps/vendor/src', 'shared', {'package.html': DOC})
    # the same package documented once between its two directories is fine
    pkg('core/java/src', 'split', {'package.html': DOC})
    pkg('apps/vendor/src', 'split', {})
    # documented once per published surface: `ant javadoc` reads the API root and
    # `ant javadoc-test` the unit-test root, and neither run ever sees the other's
    # comment, so these are two live pages, not the duplicate javadoc warns about
    pkg('core/java/src', 'tworun', {'package.html': DOC})
    pkg('core/java/test/junit', 'tworun', {'package.html': DOC})
    # a unit-test package: published by `ant javadoc-test`, a separate surface
    pkg('core/java/test/junit', 'testpkg', {})
    # a scala-only test tree under a name the Java half documents: javadoc reads no
    # class list and no package comment for a directory with no Java classes in it,
    # so it is not a documentation gap - not for --all, and not when the Java half of
    # the same package is the directory named on the command line
    scala = os.path.join(d, 'core/java/test/scalatest/named')
    os.makedirs(scala)
    open(os.path.join(scala, 'ThingSpec.scala'), 'w').write('package named\n')
    pkg('core/java/src', 'named', {'package.html': DOC})

    r = run('javadoc-pkgs.py', ['--all', '--build-xml', os.path.join(d, 'build.xml')])
    out = r.stdout
    for kind, name in [('missing', 'bare'), ('missing', 'vendored'), ('empty', 'empty'),
                       ('no-title', 'notitle'), ('both', 'both'), ('pkginfo-empty', 'infobare')]:
        ok('%s is reported for the %s package' % (kind, name),
           '/src/%s: %s:' % (name, kind) in out, out)
    ok('a documented package is not reported', 'good:' not in out, out)
    ok('a package-info.java with a description is not reported', 'infodoc:' not in out, out)
    ok('a package comment in two source roots is a duplicate',
       '/src/shared: duplicate:' in out, out)
    ok('one package comment between the two roots of a package is enough',
       '/src/split:' not in out, out)
    ok('one comment per published surface is not a duplicate',
       'tworun:' not in out, out)
    ok('the unit-test sourcepath is a separate scope, not the API one',
       'testpkg:' not in out, out)
    ok('the summary counts the packages and the findings',
       'packages: 12  documented: 5  findings: 7' in out, out)
    ok('findings fail the gate', r.returncode == 1)

    tests = run('javadoc-pkgs.py', ['--all', '--tests', '--build-xml', os.path.join(d, 'build.xml')])
    ok('--tests reports the unit-test packages',
       '/test/junit/testpkg: missing:' in tests.stdout and tests.returncode == 1, tests.stdout)
    ok('--tests reads only the javadoc-test sourcepath',
       'packages: 2  documented: 1  findings: 1' in tests.stdout, tests.stdout)
    ok('--tests does not call the API comment a duplicate of the test one',
       'tworun:' not in tests.stdout, tests.stdout)

    strict = run('javadoc-pkgs.py', ['--all', '--build-xml', os.path.join(d, 'build.xml'),
                                     '--min-chars', '200'])
    ok('--min-chars raises the bar to the short descriptions too',
       'core/java/src/good: empty:' in strict.stdout, strict.stdout)

    # A named directory is judged as the package it declares, so the same package
    # in another source root counts as its documentation - and a second package
    # comment there is still the duplicate javadoc warns about.
    named_ok = run('javadoc-pkgs.py', [os.path.join(d, 'apps/vendor/src/split'),
                                       '--build-xml', os.path.join(d, 'build.xml')])
    ok('a package documented in another source root is not a gap',
       named_ok.returncode == 0 and 'split: missing:' not in named_ok.stdout,
       named_ok.stdout)
    named_dup = run('javadoc-pkgs.py', [os.path.join(d, 'core/java/src/shared'),
                                        '--build-xml', os.path.join(d, 'build.xml')])
    ok('naming one root of a doubly-documented package still reports the duplicate',
       named_dup.returncode == 1 and 'shared: duplicate:' in named_dup.stdout,
       named_dup.stdout)
    # The per-package lookup pulls in the sibling roots of both published surfaces,
    # so without the run tag a package documented once for `ant javadoc` and once
    # for `ant javadoc-test` reads as a duplicate - and 52 packages in this tree do
    # exactly that, which is every package with a documented test counterpart.
    named_runs = run('javadoc-pkgs.py', [os.path.join(d, 'core/java/src/tworun'),
                                         '--build-xml', os.path.join(d, 'build.xml')])
    ok('a package documented once per published surface is not a duplicate',
       named_runs.returncode == 0 and 'tworun:' not in named_runs.stdout,
       named_runs.stdout)
    ok('a package directory with no Java classes is not a gap',
       'scalatest/named:' not in tests.stdout, tests.stdout)
    named_scala = run('javadoc-pkgs.py', [os.path.join(d, 'core/java/src/named'),
                                         '--build-xml', os.path.join(d, 'build.xml')])
    ok('naming the Java half of a package does not make its scala half a gap',
       named_scala.returncode == 0 and 'named: missing:' not in named_scala.stdout,
       named_scala.stdout)

    tree = run('javadoc-pkgs.py', ['--all'])
    ok('the tree has no package-doc gaps',
       tree.returncode == 0 and '### PACKAGES: OK' in tree.stdout,
       tree.stdout[-600:] + tree.stderr[:300])
    tree = run('javadoc-pkgs.py', ['--all', '--tests'])
    ok('the unit-test surface has no package-doc gaps either',
       tree.returncode == 0 and '### PACKAGES: OK' in tree.stdout,
       tree.stdout[-600:] + tree.stderr[:300])


def test_pkgs_split_target():
    """javadoc-pkgs.py reads the source roots out of the target that holds the
    <javadoc> task. In build.xml that is javadoc-stock: `javadoc` is the wrapper
    that runs the forked generator and falls back to the stock one, so it has no
    task of its own. Reading only the old name reports 'no <sourcepath>' and the
    gate silently checks nothing."""
    d = tempfile.mkdtemp(prefix='jw-split-')
    with open(os.path.join(d, 'build.xml'), 'w') as f:
        f.write('<project>\n'
                '<target name="javadoc"><echo message="wrapper"/></target>\n'
                '<target name="javadoc-stock"><javadoc><sourcepath>\n'
                '<pathelement location="core/java/src"/>\n'
                '</sourcepath></javadoc></target>\n'
                '</project>\n')
    os.makedirs(os.path.join(d, 'core/java/src/bare'))
    open(os.path.join(d, 'core/java/src/bare/T.java'), 'w').write(
        'package bare;\npublic class T {}\n')
    r = run('javadoc-pkgs.py', ['--all', '--build-xml', os.path.join(d, 'build.xml')])
    ok('the split build file still yields its source roots',
       'no <sourcepath>' not in r.stdout and 'bare: missing' in r.stdout,
       r.stdout + r.stderr)


def test_align_anchor():
    """format_audit.py: a wrapped tag body anchors under the description's first
    word, not under a copy of that word inside an earlier token. The anchor is
    the whole reason the align check exists, and str.index finds substrings, so
    a one-letter description word ("a", "if") used to anchor the continuation
    at the 'a' inside a parameter name like `announce`."""
    SKILL = os.path.join(HERE, '..', '..', '..', '.opencode',
                         'skills', 'javadoc-audit', 'format_audit.py')
    spec = importlib.util.spec_from_file_location('format_audit', SKILL)
    fa = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(fa)

    def aligns(src):
        d = tempfile.mkdtemp(prefix='jw-align-')
        p = os.path.join(d, 'S.java')
        with open(p, 'w') as f:
            f.write(src)
        return fa.audit(None, p)['align']

    # `@param announce` puts its description at column 23 (4-space class
    # indent, star at 5); the anchor is that column, not a letter inside the
    # parameter name.
    GOOD = '''package x;
public class S {
    /**
     * Do the thing.
     *
     * @param announce the tracker announce URL, run through
     *                 prettyAnnounce
     * @param openTag a whole opening tag, e.g. from the
     *                link builder, or null
     * @return the fragment, never null, with balanced
     *         tags
     */
    static String f(String announce, String openTag) { return announce + openTag; }
}
'''
    ok('a continuation under the description column is not a finding',
       aligns(GOOD) == [], str(aligns(GOOD)))

    # 21 columns: the 'a' inside "announce", two columns short of the
    # description, which is exactly what a substring anchor accepts.
    BAD = GOOD.replace('     *                 prettyAnnounce',
                       '     *                   prettyAnnounce')
    got = aligns(BAD)
    ok('a continuation under a letter inside the parameter name is a finding',
       len(got) == 1 and got[0][1] == 23, str(got))

    d = tempfile.mkdtemp(prefix='jw-align2-')
    p = os.path.join(d, 'S.java')
    with open(p, 'w') as f:
        f.write(GOOD)
    ok('javadoc-fmt agrees: the same block has no continuation finding',
       'continuation-align' not in run('javadoc-fmt.py', [p]).stdout,
       run('javadoc-fmt.py', [p]).stdout)


QUALIFY_DOC = '''<!DOCTYPE html>
<html lang="en">
<head>
    <title>T</title>
</head>
<body>
<p>
    Prose that must survive the rewrite, mentioning {@link Foo} and
    {@link src.a.b.Foo} and {@link a.b.Foo} and {@link java.util.List}.
</p>

<p>
    More prose: {@link a.b.sub}, {@link a.b.Foo#run}, {@link Nowhere},
    {@link Bar}.
</p>
</body>
</html>
'''

QUALIFY_JAVA = 'package a.b;\n\npublic class Foo {\n}\n'


def test_qualify_links():
    """Package-doc links are qualified, and the prose around them survives.

    The truncation case is the one that cost real work: a first version of the
    fixer wrote back only the links it had matched, so each file it touched
    became a single line of {@link} tags and the prose was gone.
    """
    mod = load_module('qualify-links')
    index = {'Foo': {'a.b.Foo'}, 'Bar': {'x.y.Bar', 'p.q.Bar'}}
    packages = {'a.b', 'a.b.sub', 'java.util'}
    with tempfile.TemporaryDirectory() as tmp:
        with open(os.path.join(tmp, 'Foo.java'), 'w', encoding='utf-8') as h:
            h.write(QUALIFY_JAVA)
        doc = os.path.join(tmp, 'package.html')
        with open(doc, 'w', encoding='utf-8') as h:
            h.write(QUALIFY_DOC)
        changed = mod.rewrite(doc, index, packages, False)
        out = open(doc, encoding='utf-8').read()
        ok('qualify reports the change', changed is True)
        ok('qualify keeps the prose',
           'Prose that must survive the rewrite' in out and
           'More prose:' in out and out.count('<p>') == 2, repr(out))
        ok('qualify fills in the package', '{@link a.b.Foo}' in out, out)
        ok('qualify repairs a bad prefix', 'src.a.b.Foo' not in out, out)
        ok('qualify leaves a good link alone', out.count('{@link a.b.Foo}') == 3, out)
        ok('qualify leaves a JDK link alone', '{@link java.util.List}' in out, out)
        ok('qualify leaves a package link alone', '{@link a.b.sub}' in out, out)
        ok('qualify keeps the member part', '{@link a.b.Foo#run}' in out, out)
        ok('qualify refuses to guess an ambiguous name', '{@link Bar}' in out, out)
        ok('qualify leaves an unknown name alone', '{@link Nowhere}' in out, out)
        ok('qualify is idempotent',
           mod.rewrite(doc, index, packages, False) is False)
    ok('qualify accepts a nested class by its outer class',
       mod.known(index, packages, 'a.b.Foo.Inner') and
       mod.known(index, packages, 'java.util.Map.Entry'))


# ------------------------------------- every description opens with <p>

FIRSTP_JAVA = '''package x;
/**
 * Class description that wraps
 * over two lines.
 */
public class FirstP {
    /** One line field doc. */
    private int a;
    /** Inline opener with more text
     * continued here.
     */
    void b() {}
    /**
     * <p>Already opens a paragraph.
     */
    void c() {}
    /**
     * @param x the x
     */
    void d(int x) {}
    /**
     * <pre>
     * a diagram
     * </pre>
     */
    void e() {}
    /**
     * <h2>Heading first</h2>
     * body
     */
    void f() {}
    /**
     * {@inheritDoc}
     */
    void g() {}
    /** */
    void h() {}
    private String s = "a /** not a javadoc opener */";
    /**
     * A body line already at the ceiling this tool keeps, so the tag has to take a line of its own instead of stretching this text further out.
     */
    void i() {}
    // the overview file and doc-files/**/*.html files carry their own headings
    /**
     * A real block that follows a comment mentioning a glob.
     */
    void j() {}
    /**
     *  A block padded with two spaces after the star, which the tag has to
     *  keep: the <p> goes on the first word, not after a space of its own.
     */
    void k() {}
}
'''


def test_first_paragraph():
    """firstp opens every main description with <p>, so the first paragraph is
    a <p> element and gets the same .block p margins as every later one."""
    with tempfile.TemporaryDirectory() as d:
        p = os.path.join(d, 'FirstP.java')
        open(p, 'w').write(FIRSTP_JAVA)
        r = run('javadoc-paragraph.py', ['check', p])
        hits = [l for l in r.stdout.split('\n') if 'opens without <p>' in l]
        ok('check flags every bare description and nothing else',
           r.returncode == 1 and len(hits) == 7, r.stdout)

        r = run('javadoc-paragraph.py', ['firstp', p])
        ok('firstp rewrites the seven bare descriptions',
           r.stdout.strip().endswith(': 7'), r.stdout + r.stderr)
        fixed = open(p).read()
        ok('firstp opens a multi-line description inline',
           ' * <p>Class description that wraps' in fixed, fixed[:400])
        ok('firstp opens a single-line block inline',
           '/** <p>One line field doc. */' in fixed, fixed)
        ok('firstp opens an inline-opener block after the opener',
           '/** <p>Inline opener with more text' in fixed, fixed)
        ok('firstp opens an {@inheritDoc} block',
           ' * <p>{@inheritDoc}' in fixed, fixed)
        ok('firstp keeps the star column of an outdented block',
           ' * <p>Class description' in fixed, fixed)
        ok('firstp takes its own line past the ceiling',
           '     * <p>\n     * A body line already at the ceiling' in fixed,
           fixed)
        ok('firstp leaves a string literal alone',
           'private String s = "a /** not a javadoc opener */";' in fixed, fixed)
        ok('firstp ignores a /** inside a line comment',
           '    // the overview file and doc-files/**/*.html files carry'
           in fixed, fixed)
        ok('firstp still fixes the block after such a comment',
           ' * <p>A real block that follows a comment mentioning a glob.'
           in fixed, fixed)
        ok('firstp leaves a tag-only block alone',
           ' * @param x the x' in fixed and ' * <p>@param' not in fixed, fixed)
        ok('firstp leaves a <pre>-opened block alone',
           ' * <pre>' in fixed and ' * <p><pre>' not in fixed, fixed)
        ok('firstp leaves a heading-opened block alone',
           ' * <h2>Heading first</h2>' in fixed
           and ' * <p><h2>' not in fixed, fixed)
        ok('firstp does not double an existing <p>',
           ' * <p>Already opens a paragraph.' in fixed
           and '<p><p>' not in fixed, fixed)
        ok('firstp leaves an empty block alone',
           '    /** */' in fixed and '/** <p>*/' not in fixed, fixed)
        ok('firstp leaves code identical',
           _code_of(fixed) == _code_of(FIRSTP_JAVA))
        r = run('javadoc-paragraph.py', ['firstp', p])
        ok('firstp is idempotent', r.stdout.strip() == '', r.stdout)
        r = run('javadoc-paragraph.py', ['check', p])
        ok('check is clean after firstp',
           r.returncode == 0 and 'opens without <p>' not in r.stdout, r.stdout)

        # the sweep covers the vendored trees too, so --all has to reach them
        v = os.path.join(d, 'org', 'example')
        os.makedirs(v)
        vp = os.path.join(v, 'FirstP.java')
        open(vp, 'w').write(FIRSTP_JAVA)
        run('javadoc-paragraph.py', ['firstp', vp])
        ok('firstp skips the vendored trees without --all',
           ' * Class description that wraps' in open(vp).read(), '')
        run('javadoc-paragraph.py', ['firstp', '--all', vp])
        ok('firstp --all reaches the vendored trees',
           ' * <p>Class description that wraps' in open(vp).read(), '')

        # a CRLF file must stay CRLF - a comment pass is not a whitespace pass
        cp = os.path.join(d, 'Crlf.java')
        open(cp, 'wb').write(FIRSTP_JAVA.replace('\n', '\r\n').encode('utf-8'))
        run('javadoc-paragraph.py', ['firstp', cp])
        raw = open(cp, 'rb').read()
        ok('firstp keeps CRLF line endings',
           b' * <p>Class description that wraps\r\n' in raw
           and raw.count(b'\n') == raw.count(b'\r\n'), raw[:200])


# ------------------------------------- which files `ant javadoc` publishes

SCOPE_XML = '''<project>
  <!-- the &lt;javadoc&gt; task in the stock target supplies the groups -->
  <target name="javadoc"><javadoc-fork-run variant="standalone"/></target>
  <target name="javadoc-stock">
    <javadoc access="package" excludepackagenames="com.excluded">
      <group title="Core" packages="net.i2p:net.i2p.*"/>
      <sourcepath><pathelement location="src"/></sourcepath>
    </javadoc>
  </target>
</project>
'''


def test_detached_blocks():
    """javadoc-detached.py: a javadoc block followed by another javadoc block
    documents nothing - the second one is what the compiler attaches, so the
    first is detached text, usually stale. Blank lines between them do not
    make it attached, and anything else between them does."""
    SRC = '''package x;

public class Detached {

    /**
     * Detached: another block follows it.
     */
    /**
     * Attached: this one documents the field.
     */
    private int a;

    /** Detached single-line block. */
    /** Attached one-line block. */
    private int b;

    /**
     * Detached with blank lines above the next block.
     */

    /**
     * Attached after the blanks.
     */
    private int c;

    /**
     * Attached to a declaration.
     */
    private int d;

    /**
     * Attached to an annotation.
     */
    @Deprecated
    private int e;

    /**
     * Attached to a // comment that documents the declaration.
     */
    // the count of things
    private int f;

    /* A block comment, not javadoc, above a javadoc block. */
    /**
     * Attached: the block comment above is not javadoc.
     */
    private int g;
}
'''
    with tempfile.TemporaryDirectory() as d:
        p = os.path.join(d, 'Detached.java')
        open(p, 'w').write(SRC)
        r = run('javadoc-detached.py', [p])
        hits = [l for l in r.stdout.split('\n') if 'detached javadoc block' in l]
        ok('a block above another block is detached', len(hits) == 3, r.stdout)
        ok('the finding names both blocks',
           all('above the block at' in h for h in hits), r.stdout)
        ok('the summary counts files and findings',
           'files with detached javadoc: 1   findings: 3' in r.stdout, r.stdout)
        ok('findings fail the gate', r.returncode == 1)
        lines = SRC.split('\n')
        starts = [int(h.split(':')[1]) for h in hits]
        ok('exactly the three detached blocks are reported',
           [lines[s - 1].strip() for s in starts]
           == ['/**', '/** Detached single-line block. */', '/**'], r.stdout)

    # --all has to reach the vendored trees: they are published by the same
    # javadoc build, so a detached block there is as broken as one of ours.
    mod = load_module('javadoc-detached')
    pad = load_module('padmodel')
    full = mod.all_paths(include_vendored=True)
    ours = mod.all_paths(include_vendored=False)
    vend = [p for p in full if pad.is_vendored(p)]
    ok('--all walks the vendored trees too',
       len(full) > len(ours) and any('cybergarage' in p for p in vend),
       '%d total, %d ours' % (len(full), len(ours)))
    ok('--all --no-vendored leaves them out',
       not any(pad.is_vendored(p) for p in ours), str(len(ours)))


def test_doclint_groups():
    """javadoc-doclint.py: the measurement runs the groups the build lints.

    The build writes `-Xdoclint:-html`, which JDK 8 reads as "no groups at all" -
    a run that lints nothing reports a clean tree. The flag has to come back in
    the absolute form so both generators mean the same thing by it.
    """
    def build(param):
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, 'build.xml')
            open(p, 'w').write(
                '<project><target name="javadoc-stock"><javadoc access="package"'
                ' additionalparam="%s"/></target></project>' % param)
            return load_module('javadoc-doclint').flag(
                load_module('javadoc-doclint').specs(p))
    ok('the build\'s -html carve-out comes back as an absolute group set',
       build('-notimestamp -Xdoclint:-html') == '-Xdoclint:all,-html',
       build('-notimestamp -Xdoclint:-html'))
    ok('no doclint flag in the build means the javadoc default, all',
       build('-notimestamp -quiet') == '-Xdoclint:all', build('-notimestamp -quiet'))
    ok('an explicit all stays all',
       build('-Xdoclint:all') == '-Xdoclint:all', build('-Xdoclint:all'))
    ok('a later all re-enables a group an earlier flag turned off',
       build('-Xdoclint:-html -Xdoclint:all') == '-Xdoclint:all',
       build('-Xdoclint:-html -Xdoclint:all'))
    ok('two carve-outs both survive',
       build('-Xdoclint:-html,-missing') == '-Xdoclint:all,-html,-missing',
       build('-Xdoclint:-html,-missing'))
    # the real build.xml: html off is deliberate there (inline SVG package docs),
    # so a checker that lints html reports ~100 errors nobody has to fix.
    real = load_module('javadoc-doclint')
    flag = real.flag(real.specs(os.path.join(HERE, '..', '..', '..', 'build.xml')))
    ok('the real build.xml yields the same groups the javadoc task runs',
       flag == '-Xdoclint:all,-html', flag)


def test_scope_reader():
    """The published scope comes from the <javadoc> task, not the target named
    javadoc. That target runs the fork; the ant task with the <group> selectors
    lives in javadoc-stock, so reading the old name selects nothing and the
    warnings script exits 2 instead of reporting a clean tree."""
    with tempfile.TemporaryDirectory() as d:
        xml = os.path.join(d, 'build.xml')
        open(xml, 'w').write(SCOPE_XML)
        srcs = {'src/net/i2p/Core.java': 'package net.i2p;\n',
                'src/net/i2p/sub/Deep.java': 'package net.i2p.sub;\n',
                'src/com/excluded/Gone.java': 'package com.excluded;\n',
                'src/other/Out.java': 'package other;\n'}
        for rel, body in srcs.items():
            p = os.path.join(d, rel)
            os.makedirs(os.path.dirname(p), exist_ok=True)
            open(p, 'w').write(body)
        cands = os.path.join(d, 'candidates')
        open(cands, 'w').write('\n'.join(os.path.join(d, r) for r in srcs) + '\n')
        r = run('javadoc-scope.py', [xml, cands])
        got = set(os.path.relpath(l, d) for l in r.stdout.split('\n') if l.strip())
        ok('the scope follows the groups on the task, not the target name',
           got == {'src/net/i2p/Core.java', 'src/net/i2p/sub/Deep.java'}, r.stdout)
        ok('excludepackagenames still carves out',
           'src/com/excluded/Gone.java' not in got, r.stdout)
        ok('a <javadoc> mention in a comment is not a task',
           run('javadoc-scope.py', [os.path.join(d, 'none.xml'), cands]).returncode != 0,
           '')
        open(os.path.join(d, 'none.xml'), 'w').write(
            '<project><!-- the <javadoc> task -->'
            '<target name="javadoc"><javadoc-fork-run/></target></project>')
        r = run('javadoc-scope.py', [os.path.join(d, 'none.xml'), cands])
        ok('no task at all is a tool failure, not an empty tree',
           r.returncode != 0 and 'no <javadoc> task' in (r.stderr + r.stdout),
           r.stderr)

    # and the real build.xml has to yield files, which is the regression this
    # reader exists for
    with tempfile.TemporaryDirectory() as d:
        cands = os.path.join(d, 'candidates')
        repo = os.path.abspath(os.path.join(HERE, '..', '..', '..'))
        out = subprocess.run(['git', 'ls-files', 'core/java/src/net/i2p/*.java'],
                             capture_output=True, text=True, cwd=repo)
        open(cands, 'w').write('\n'.join(os.path.join(repo, p)
                                         for p in out.stdout.split()) + '\n')
        r = run('javadoc-scope.py', [os.path.join(repo, 'build.xml'), cands])
        ok('the real build.xml yields a non-empty published scope',
           len(r.stdout.split('\n')) > 20, r.stdout[:300])


def main():
    test_prose()
    test_firstsent()
    test_reflink()
    test_verify_clean()
    test_verify_comment_only()
    test_verify_code_change()
    test_verify_dup_code()
    test_verify_block_comment_text()
    test_verify_eol_only()
    test_audit_flags_damage()
    test_audit_clean()
    test_pad_house_rule()
    test_pad_model()
    test_pad_vendored_excluded()
    test_fmt_continuation()
    test_boilerplate_above_doc()
    test_count_diagnostics()
    test_diagnostic_lines()
    test_minify()
    test_minify_svg()
    test_svgo_vendored()
    test_diagram_slug()
    test_diagram_geometry()
    test_missing_classpath_entry()
    test_stock_target_lookup()
    test_pool_limits()
    test_pool_worker_death()
    test_one_line_pre()
    test_jdk_floor()
    test_postprocess_and_zip_level()
    test_bundle_js()
    test_watermark_css()
    test_documented_set()
    test_config_keys()
    test_console_page()
    test_stock_fallback()
    test_font_faces()
    test_console_title()
    test_gate()
    test_insert()
    test_worklist_and_sites()
    test_ctor()
    test_pkgs()
    test_pkgs_split_target()
    test_qualify_links()
    test_align_anchor()
    test_first_paragraph()
    test_scope_reader()
    test_detached_blocks()
    test_doclint_groups()
    print('%d failure(s)' % len(FAILS))
    return 1 if FAILS else 0

if __name__ == '__main__':
    sys.exit(main())
