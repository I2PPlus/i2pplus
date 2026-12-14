# I2P+ API documentation

Everything needed to generate the API documentation the router console serves at `/javadoc/`:
a forked javadoc doclet, the driver that builds and runs it, the stylesheets and scripts the
generated pages ship, and the checkers that keep a documentation sweep from damaging code.

The output is `dist/javadoc/`. In an installed router that tree lives at `docs/javadoc/` and is
served by `viewtheme.jsp` under `/javadoc/`; the console page `/javadoc.jsp` frames it, and the sidebar's
API entry points there.

## Layout

| Path             | What it is                                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| ---------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `src/`           | The forked doclet: OpenJDK's `jdk.javadoc` module at JDK 27+35, heavily modified — page structure, palette contract, sidebar type tree, search, source views. Compiled and applied with `--patch-module`, so the host JDK is never touched.                                                                                                                                                                                                                                  |
| `scripts/`       | The build driver, the per-file gates, and the fixers. Each one is documented in [scripts/README.md](scripts/README.md).                                                                                                                                                                                                                                                                                                                                                      |
| `assets/`        | The CSS, JS and SVG the generated documentation ships: `javadoc.css` (standalone), `javadoc-console.css` (the palette contract a console build swaps in), `source.css`, `images.css`, the page modules, and the artwork.                                                                                                                                                                                                                                                     |
| `jdk8/`          | The fixups the stock generator needs when it runs on JDK 8: `navigation-jav8.js`, which replaces that generator's `javascript:show(N)` frame links, and `javadoc-postprocess.sh`, which strips the inline `tmpTargetPage` block from `index.html`. JDK 8 is only reached through the fallback, on a machine with no JDK 27+. Neither carries a stylesheet: theming is the fork's, and the fallback ships javadoc's own.                                                      |
| `svgo/`          | Vendored svgo 4.1.0 with only its runtime dependency closure (6.5 MB, pruned of bundles, maps, types, docs and fixtures), used to minimize the SVG diagrams authored in `package.html` files. Gitignored: a build-time dependency, never shipped and never in the source tarball, so it carries no licence notice. Optional: with no node and no svgo the build skips that step and costs bytes, nothing else — measured, the pass saves 1,326 bytes across all 19 diagrams. |
| `javadoc.config` | Manual overrides for the fork — package groups, javadoc options, extra flags — so the fork's documentation can be retuned without editing `build.xml`, which `ant javadoc-stock` shares. Anything set here wins over `build.xml`.                                                                                                                                                                                                                                            |

Working notes are not kept here. The mod-request tracker and the older sweep briefs are
in `wip/` (`wip/javadoc-mod-requests.md`, `wip/javadoc-pass1-rules.md`), which is
gitignored — this tree is what a build needs, and nothing else.

## Building

    python3 tools/javadoc/scripts/javadoc-fork.py --private --minify --console

That compiles the fork if it needs compiling, runs it against the same package groups, source
path and classpath `ant javadoc-stock` uses — read out of `build.xml`, never restated here — and
on success replaces `dist/javadoc/`. A run that fails leaves the existing documentation alone.
`--console` is what makes the tree the console's own: the palette-contract stylesheet, a palette
link resolved from the console's active theme at page load, that theme's own favicon (the doclet's
declared light/dark pair is dropped, so the tab carries one icon and it is the console's), and the
frame-sizing scripts and height marker the console host page measures. Without it the build is
standalone and carries none of that.

A full run of this tree — 6,602 files, 157 MiB — takes about 11s: 6-9s in the generator, 2s in
the one pass that rewrites every page, and the rest in publishing and the assets. The build root
is one fixed path that each run empties and refills, so a run holds an exclusive lock on it and a
second concurrent run stops with the reason instead of racing it. `terser` (scripts), `esbuild`
(page modules) and `node` plus svgo (diagrams) are used when installed and skipped when not; a
machine without them builds the same pages, a little larger.

One macro runs the driver, and every javadoc target calls it with its variant's flags: `javadoc`
(standalone), `javadoc-console` (the tree the console frames), `javadocWithSource` and
`javadocWithSource-console` (each class's own source embedded in its page). Each has a `-zip`
target that depends on its plain target and archives the tree under a name carrying the variant,
so asking for both generates the pages once.

`javadoc-zip`, `javadoc-test` and `dist` depend on the standalone tree; `copyJavadoc`, which every
`WithJavadoc` updater uses to stage the router's `docs/javadoc/`, depends on the console one.
Gradle mirrors the variants as `javadocStandalone`, `javadocConsole`, `javadocWithSource`,
`javadocWithSourceConsole`, `javadocWithSourceZip`, `javadocWithSourceConsoleZip`, `javadocStock`
and `javadocZip` in `tools/gradle/javadoc.gradle`, with the same flags.

The fallback is the driver's, not the build system's: `--stock` runs the host JDK's own javadoc on
the same arguments, and a run that cannot compile the fork, or whose generator exits non-zero,
re-runs with it and says so. `--no-fallback` keeps that failure fatal, which is what a fork
developer wants. The palette, stylesheets and minify passes are the driver's work and still apply;
the fork's markup does not — no sidebar, and source as a `src-html/` tree rather than embedded.

What is left to the build systems is the case the driver cannot answer for itself: no `python3`, or
no host JDK 27+, so there is no driver to run. Ant warns and runs `javadoc-stock`; gradle prints the
same warning and fails rather than leaving a stale `dist/javadoc/` behind. The driver exits 3 when
its own fallback has been spent, and both report that as both generators having failed rather than
running the same failing command again. `javadoc-stock` is the one target that does not prefer the
fork: it is the stock task itself, and on a JDK 8 host its output also gets the `jdk8/` fixups that
generator's frames need.

Read the `Status: N errors, N warnings` line, not the success line. The stock generator reports
nothing of the kind: `ant javadoc-stock` passes no `-Xdoclint` flag, and a javadoc that cannot
compile its input emits no findings at all.

## Themes

The documentation's colours are primitives (`--p-*`) in `assets/css/javadoc-console.css`; the
palettes that set them belong to the console themes and live at
`installer/resources/console/themes/console/<theme>/javadoc.css`, deployed beside the theme and
served from `/themes/console/<theme>/javadoc.css`. No palette is copied into the documentation,
and no theme name is baked into it: each page asks the console that framed it which palette to
load, so one build serves all four themes and changing console theme needs no rebuild.

## Licensing

The fork is OpenJDK-derived — GPLv2 with the Classpath Exception, plus the OpenJDK Assembly
Exception. Those, and the terms the documentation's own stylesheets and scripts are released
under, are recorded in [docs/LICENSES.md](../docs/LICENSES.md). The vendored svgo under `svgo/`
is MIT, but it is gitignored, never shipped and never in the source tarball, so it needs no
notice there.
