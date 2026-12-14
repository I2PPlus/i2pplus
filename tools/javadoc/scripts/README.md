# Javadoc tooling

Python tools for the javadoc pipeline: build the forked generator, audit javadoc
comments, and report on a pass without editing anything.

```
tools/javadoc/
  scripts/    these tools
  src/        forked jdk.javadoc sources (compiled by javadoc-fork.py)
  assets/     css + img + js copied into the generated docs
  jdk8/       the fixups the stock fallback applies on a JDK 8 host
```

Run any script from the repository root; paths resolve from `__file__`, so the
working directory does not matter.

---

## Build — generate the documentation

### `javadoc-fork.py` — build and run the forked generator

Compiles `../src` with `javac`, stages resources beside the classes, then runs the
patched generator over the I2P javadoc target. The fork is what gives us the
global sidebar, the collapsed outline and the I2P theme; the stock tool has
neither.

The generator runs under `--patch-module jdk.javadoc=<classes>`, so it needs a
host JDK 27+ — `src/` is OpenJDK's jdk.javadoc at 27+35 and calls jdk.compiler
methods added in 27, so an older host cannot compile it. The newest JDK found is
used, unless `--jdk` or `JAVADOC_FORK_JDK` names one.

```
python3 tools/javadoc/scripts/javadoc-fork.py                        # build if stale, generate
python3 tools/javadoc/scripts/javadoc-fork.py --build-only           # compile only
python3 tools/javadoc/scripts/javadoc-fork.py --rebuild              # force recompile
python3 tools/javadoc/scripts/javadoc-fork.py --private              # document private members too
python3 tools/javadoc/scripts/javadoc-fork.py --minify               # collapse the markup and the assets
python3 tools/javadoc/scripts/javadoc-fork.py --console              # the console's own variant
python3 tools/javadoc/scripts/javadoc-fork.py --include-source       # embed each class's source
python3 tools/javadoc/scripts/javadoc-fork.py --stock                # the host javadoc, not the fork
python3 tools/javadoc/scripts/javadoc-fork.py --no-fallback          # fail, do not retry unpatched
python3 tools/javadoc/scripts/javadoc-fork.py --out /tmp/x           # generate elsewhere
python3 tools/javadoc/scripts/javadoc-fork.py --publish dist/other   # publish somewhere else
python3 tools/javadoc/scripts/javadoc-fork.py --clean                # remove build output
python3 tools/javadoc/scripts/javadoc-fork.py --dry-run              # print commands
```

`--build-only` is the quick check after editing anything in `../src` or
`../assets`. Build output goes to `$TMPDIR/build-i2p/javadoc-fork/` — outside the
repository. That tree is one fixed path which every run empties and refills, so the
run takes an exclusive lock on it: two builds there at once delete each other's
half-written pages, and a later pass dies on a file the other run has already
removed. A second run says so and stops rather than racing.

**The fallback is the driver's own.** A run that cannot compile the fork, or whose
generator exits non-zero, re-runs the host JDK's javadoc on the same arguments and
prints which generator produced the tree; `--stock` asks for that directly and
`--no-fallback` keeps the failure fatal. The driver exits 3 when the fallback has
been spent, which is how `ant` and gradle know not to run the same failing command
again.

The host generator does not know the three options the fork declares
(`--app-package`, `--bundled-package`, `--title-suffix`), so they come out with
their values, and its doclint does not exempt the inline SVG diagrams the way the
fork's `Checker` does — 100 "unknown tag" errors over the tree, and a fallback that
ships nothing — so the html group goes off. The palette, stylesheets and minify
passes are the driver's work and still apply, including over the host generator's
`resource-files/` layout instead of the fork's `assets/css/`.

**What a run costs**, measured on this tree (`--private --minify --console`,
6,602 files, 157 MiB):

| Phase          | Time  | What it is                                                                   |
| -------------- | ----- | ---------------------------------------------------------------------------- |
| `Compile`      | 0.0s  | the fork's 163 sources, 1.4s when a source changed and 0 when it did not     |
| `Generate`     | 6-9s  | the patched javadoc itself, under `-Xms1g -Xmx4g -XX:+UseParallelGC`         |
| `Pages`        | 2.0s  | one pass over every page: diagrams, external links, console plumbing, minify |
| `Publish`      | 0.2s  | replacing `dist/javadoc/`, only after the generator succeeded                |
| `Post-process` | 0.3s  | the script bundle, the asset minify, the palette swap, the watermark         |

The page pass is deliberately one walk, not five: the diagram shrink, the
external-link rewrite, the mark that puts a class on a `pre` holding a single line
(so the stylesheet can pad it like code rather than like a block), the console
injection and the markup collapse all rewrite the same file, so they read and write
it once. The assets are made final *before* the pages are touched, because the pages
name them.

The asset pass runs `terser` when it is installed (compress, no mangling) and the
in-house comment stripper when it is not; `esbuild`, when installed, bundles the
page modules, otherwise the in-house rewriter does. A script with nothing to take
— no comment marker and no layout whitespace, which is the shape of the search
indexes and the tree data the generator writes for itself — is returned as it
came, before either tool starts: terser spent 1.2s parsing the 4.3 MB
`member-search-index.js` to hand back the same bytes. Asset URLs carry no version
query; a redeploy changes the file, not the name.

`--include-source` passes `-linksource`. Without it a build has no source at all:
no `assets/css/source.css`, no `assets/js/syntax.js`, and not one element in a
documented page for any of them to act on. With it:

- each class page carries its own file, once, in a collapsed **Source** section at
  the foot of the page (`#class-source`) — that block is the only copy of the source
  the build writes, and there is no `src-html/` tree of separate pages;
- every member with more than one line of source gets a **Source** button beside its
  signature, and the script cuts that member's lines out of the page's own block
  into a pane under the declaration — so a class of 16,000 lines ships its source
  once per page, not once per member;
- a braces badge on each type's breadcrumb crumb jumps to that type's source;
- `source.css` (the pane, the gutter, the token colours, the badge and the buttons,
  in light, explicit-dark and OS-dark palettes) and `syntax.js` (the highlighter —
  keywords, comments, strings, numbers, annotations, with block-comment and
  text-block state carried across lines — plus the snippet wiring) are copied and
  linked only in this mode.

Reading source needs script, and the build says so: with no JavaScript the block,
the buttons and the badge are hidden together, and the page reads like a build that
embedded nothing. That is what keeps the documentation from carrying a second copy
of every source file just so a browser with no script has something to click.

The gutter is sized per page from that page's largest line number, so numbers are
never zero-padded and a 16,000-line class does not push its code sideways.

The cost, measured on the full `--private` build of this tree: the embedded blocks
add 511 MiB across 2,953 pages, so the documented pages go from 147 MiB to 659 MiB
and the whole site to about 660 MiB — half what it was while the source was also
written out a second time under `src-html/`. Gzipped a page is about eight times
smaller, which is what matters if the docs are ever served rather than browsed off
disk.

The run ends with `Status: N errors, N warnings`; the gate is **0/0**. The
counter matches both doclint diagnostics (`error:` / `warning:`) and legacy
javadoc ones (`error - ` / `warning - `, e.g. `Tag @link: reference not
found`), so a link to a private or unresolvable class cannot slip through.

**`javadoc-modern.py`** is the driver it loads: it reads the `javadoc` task out of
the root `build.xml` and translates the flags, so the two cannot drift apart.

```
python3 tools/javadoc/scripts/javadoc-modern.py              # modern output
python3 tools/javadoc/scripts/javadoc-modern.py --legacy     # reproduce build.xml as-is
python3 tools/javadoc/scripts/javadoc-modern.py --dry-run    # print the command only
python3 tools/javadoc/scripts/javadoc-modern.py --mode {modern,legacy} --out DIR
```

### `javadoc-warnings.sh` — collect and summarise doclint warnings

Drives javadoc over the tree, splits raw warnings from noise, and prints a
summary. Pass `--html` to render a report.

```
bash tools/javadoc/scripts/javadoc-warnings.sh                   # summary + headline kinds
bash tools/javadoc/scripts/javadoc-warnings.sh --verbose         # every warning kind
bash tools/javadoc/scripts/javadoc-warnings.sh --all             # every package
bash tools/javadoc/scripts/javadoc-warnings.sh --by-file         # per-file breakdown
bash tools/javadoc/scripts/javadoc-warnings.sh --tests           # include test sources
bash tools/javadoc/scripts/javadoc-warnings.sh --html            # dist/javadoc-warnings.html
bash tools/javadoc/scripts/javadoc-warnings.sh --dir /path --log FILE
```

### `javadoc-warnings-html.py` — render the warning report as HTML

Called by the `--html` flag above; can also be run directly with explicit inputs.

```
python3 tools/javadoc/scripts/javadoc-warnings-html.py ROWS CLEAN_LOG OUTPUT [TOOL_INFO]
```

### `javadoc-dlint.sh` — doclint over the files you touched

The per-file form of the measurement above, which is what a change needs before it
is committed. Two things make it trustworthy: `-c DIR` puts freshly compiled classes
first on the classpath, so a member that exists only in the worktree is resolvable
(a javadoc that cannot compile its input emits **no** doclint findings at all, so
the same run would otherwise read as `warnings: 0` over every real defect), and the
run self-probes a fixture with a known missing `@param` — a javadoc that does not
report it exits 3 (`TOOL FAILURE`) rather than certifying the files clean.

```
bash tools/javadoc/scripts/javadoc-dlint.sh <file>...
bash tools/javadoc/scripts/javadoc-dlint.sh -c /tmp/out <file>...   # fresh classes first
```

### `javadoc-deploy.sh` — mirror the generated tree onto a served location

`rsync`s `dist/javadoc/` to a web root. The destination is a flag, never baked, so
the same script serves the live site, a staging directory, or a throwaway check.

```
tools/javadoc/scripts/javadoc-deploy.sh --output /path/to/webroot
tools/javadoc/scripts/javadoc-deploy.sh -o /path/to/webroot --dry-run
tools/javadoc/scripts/javadoc-deploy.sh -s dist/other -o /path/to/webroot
```

---

## Layout and formatting

All of these parse javadoc blocks and report findings; the ones marked **fix**
also rewrite files. Code is never changed — see `AGENTS.md` for the per-file
validation gate.

> **Flag spellings differ between the fixers, by design of each script's age:**
>
> | script | previews by default | applies with |
> | --- | --- | --- |
> | `javadoc-align-continuation.py` | no — **writes unless told otherwise** | *(default)* |
> | `javadoc-align-continuation.py` | `--dry-run` | — |
> | `javadoc-tagorder.py` | yes (`--check`) | `--fix` |
> | `javadoc-layout-fix.py` | yes | `--fix` |
> | `javadoc-split-opener.py` | yes | `--apply` |
> | `javadoc-firstsent-fix.py`, `javadoc-reflink-fix.py` | yes | `--apply` |
> | `javadoc-pad-fix.py` | yes | `--fix` |
> | `javadoc-ctor.py` | no — **writes unless told otherwise** | *(default)*, `--dry` to preview |

| script                          | purpose                                                                                                                                                     | mode                                                |
| ------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------- |
| `javadoc-scan.py`               | main sweep; the AGENTS.md rule set, doclint output, `--damage` / `--code-check`                                                                             | report                                              |
| `javadoc-fmt.py`                | block format: asterisk-column drift, inline openers, `/****`, tag-continuation alignment. Prints `### FORMAT: OK` when clean                                | report                                              |
| `javadoc-continuation.py`       | tag-continuation indentation — find misaligned wrapped tags                                                                                                 | report                                              |
| `javadoc-align-continuation.py` | re-indent wrapped tag descriptions to their anchor column                                                                                                   | **fix — writes by default**, `--dry-run` to preview |
| `javadoc-pad.py`                | asterisk padding: exactly one space after `*` on body lines, none extra before tags                                                                         | report                                              |
| `javadoc-pad-fix.py`            | the fixer for that finding — collapses a two-spaced block to one space, leaving `<pre>` interiors, aligned tag continuations and bullet continuations alone | **fix** (`--fix`)                                   |
| `javadoc-tagorder.py`           | tags in signature order, then `@return` / `@throws` / `@since`; prints `TOTAL N block(s)`                                                                   | **fix** (`--fix`)                                   |
| `javadoc-split-opener.py`       | split a multi-line `/** Text` opener onto its own line                                                                                                      | **fix** (`--apply`)                                 |
| `javadoc-paragraph.py`          | `<p>` paragraph tags: `check` (empty `<p>`, `<p>` inside `<pre>`), `tag` (bare separator → `<p>`), `empty`, `unpre`                                         | **fix** (`check` is report-only)                    |
| `javadoc-layout-fix.py`         | opener / closer / star-column drift repair                                                                                                                  | **fix**                                             |

```
python3 tools/javadoc/scripts/javadoc-fmt.py <file>              # must print "### FORMAT: OK"
python3 tools/javadoc/scripts/javadoc-tagorder.py <file>         # must print "TOTAL 0 block(s)"
python3 tools/javadoc/scripts/javadoc-layout-fix.py <file>       # dry run
python3 tools/javadoc/scripts/javadoc-layout-fix.py --fix <file>
python3 tools/javadoc/scripts/javadoc-split-opener.py <file>       # preview; --apply writes
python3 tools/javadoc/scripts/javadoc-align-continuation.py --dry-run <file>
python3 tools/javadoc/scripts/javadoc-scan.py --damage --code-check <file>
python3 tools/javadoc/scripts/javadoc-pad.py <file>                # must print "findings: 0"
python3 tools/javadoc/scripts/javadoc-pad-fix.py --fix <file>
```

`padmodel.py` is not a command. It is the padding model `javadoc-pad.py` and
`javadoc-pad-fix.py` both import, and the only place that decides what the pad
*is*. That cannot be decided line by line, because the spaces after a body `*`
carry two different things — the pad, and content indentation (a nested `<li>`, a
hanging paragraph, a wrapped tag description). The model decides it per block: a
block's pad is the minimum space run across its non-blank body lines, so a
minimum of 2 or more means the block is two-spaced *throughout* and the fix
removes exactly one space from each line rather than reflowing it.
`test-javadoc-tools.py` pins that a `--fix` run leaves a clean `javadoc-pad.py`
run behind.

`pad`, `boilerplate`, `copypaste`, `spell`, `deadcode` and `param-audit` also
accept `--all` to sweep the whole tree.

The tag-continuation anchor is **the column the tag's description starts at** —
after `@param` and the parameter name, after `@throws` and the exception type.
`javadoc-fmt.py` computes it arithmetically; the skill's `format_audit.py`
locates the description's first word from the end of the previous token. They
agree, and `test_align_anchor` pins it: locating the column by searching for the
word from the tag's start accepts a one-letter word (`a`, `if`) inside an
earlier token, which reads as a correct wrap being two columns short.

---

## Change auditing — is this edit safe?

The gate after any bulk javadoc edit. Each answers one question about the diff.

| script                   | question                                                                                                                                                                                      |
| ------------------------ | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `verify-comment-only.py` | is the WHOLE working-tree diff comment-only? the bulk-edit regression gate                                                                                                                    |
| `audit-diff.py`          | do the lines the diff **adds** look damaged? 23 checks: star alignment, tabs, long lines, empty/nested/unbalanced inline tags, punctuation artifacts, bare `@param`, stranded blank-line runs |
| `javadoc-deadlinks.py`   | dead links in generated javadoc: relative targets on disk, external URLs via curl; 403/429 reported as blocked, not dead                                                                      |
| `javadoc-codecmp.py`     | did the edit touch any non-comment code? Prints `OK code identical` when clean                                                                                                                |
| `javadoc-codeid.py`      | code identity against a git ref                                                                                                                                                               |
| `javadoc-codestrip.py`   | strip comments / strings / char literals so two revisions can be compared                                                                                                                     |
| `javadoc-loss.py`        | did the pass **drop** words rather than reword them?                                                                                                                                          |
| `javadoc-param-audit.py` | `@param` loss, renames and stale names across a change set                                                                                                                                    |
| `javadoc-gate.py`        | all of the above at once, per category, against a HEAD mirror of the same files                                                                                                               |

```
python3 tools/javadoc/scripts/verify-comment-only.py               # tree vs HEAD: exit 1 on code lines
python3 tools/javadoc/scripts/verify-comment-only.py -v            # show every offending line
python3 tools/javadoc/scripts/verify-comment-only.py --ref main    # diff against another ref
python3 tools/javadoc/scripts/audit-diff.py                        # flag counts + TOTAL over added lines
python3 tools/javadoc/scripts/audit-diff.py -v                     # show flagged lines
python3 tools/javadoc/scripts/audit-diff.py --repo DIR --ref HEAD~1
python3 tools/javadoc/scripts/javadoc-deadlinks.py                 # dist/javadoc: exit 1 on dead links
python3 tools/javadoc/scripts/javadoc-deadlinks.py --offline       # relative links only, no network
python3 tools/javadoc/scripts/javadoc-codecmp.py <file>
python3 tools/javadoc/scripts/javadoc-loss.py <file>...            # vs BASELINE
python3 tools/javadoc/scripts/javadoc-loss.py --git               # baseline = git show HEAD:<file>
python3 tools/javadoc/scripts/javadoc-loss.py --git HEAD~1 -N 6 <file>...
python3 tools/javadoc/scripts/javadoc-loss.py --all               # every published source
python3 tools/javadoc/scripts/javadoc-param-audit.py <file>...
python3 tools/javadoc/scripts/javadoc-gate.py --changed            # the whole gate, one command
python3 tools/javadoc/scripts/javadoc-gate.py <file>... --ref HEAD~1
```

`codecmp` compares two revisions ignoring comments but **not** indentation — a
re-indented line is a real change.

`audit-diff.py` always exits 0 — its counts are for review, and each kind must
be triaged by hand; the recurring legit categories are `<pre>` padding,
file-native tab style, atomic long `{@link}`/URL tokens, ellipses and ranges,
and abbreviations that read as lowercase sentence starts.

### `javadoc-gate.py` — the batch gate, compared by category

Running the per-file checkers by hand over 80 files is how a category gets
skipped, so this runs all of them over the working tree **and** over a HEAD mirror
of the same files, and compares them per category: code identity, damage, block
format, asterisk padding, description prose. Format, padding and prose are judged
as *no new findings*, not as absolute zero — a file that arrives with three
`paren-broken` findings may leave with three, and demanding absolute zero would
fail every file that already had debt and teach everyone to ignore the gate. Code
identity and damage stay absolute, because those are the two ways a comment-only
pass silently destroys the tree.

Doclint is deliberately **not** run here: it is a whole-tree measurement
(`javadoc-warnings.sh`), and a per-file run under-reports, because doclint checks
private members' comments only once the whole tree is parsed. The shell gate
`tools/test/check-changes.sh` is the other half — it adds doclint, the whitespace
and line-length checks, a clean-room `javac` and the module suite.

---

## Description quality

| script                     | flags                                                                                                                                                                                             |
| -------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `javadoc-prose.py`         | prose audit per the AGENTS.md rules: first-sentence quality, vacuity, TODO-in-doc, authorship, plus `dup-consec` corruption signatures; `--check` exits 1 on our findings                         |
| `javadoc-firstsent-fix.py` | **fix**: terminal periods and sentence capitalization in first paragraphs; also splits over-long first sentences at `; ` / em dash. Dry-run by default, `--apply` writes, `--all` sweeps our code |
| `javadoc-reflink-fix.py`   | **fix**: wrap bare `Foo.bar()` refs and config property keys (`udp.sendConfirmTime`) in `{@link}` / `{@code}`. Dry-run by default, `--apply` writes, `--all` sweeps our code                      |
| `javadoc-boilerplate.py`   | `param-echo`, `return-placeholder`, `short-tag`, `short-main-desc`, `vague-*`, `comment-above-doc`                                                                                                |
| `javadoc-copypaste.py`     | descriptions copied across mismatched members                                                                                                                                                     |
| `javadoc-spell.py`         | spelling in javadoc prose only — identifiers are left alone                                                                                                                                       |
| `javadoc-deadcode.py`      | commented-out **code**, classified as test vs dead                                                                                                                                                |
| `javadoc-verify.py`        | broader validation across the checks above                                                                                                                                                        |

```
python3 tools/javadoc/scripts/javadoc-prose.py                     # summary counts + samples
python3 tools/javadoc/scripts/javadoc-prose.py --kind empty-desc   # one category, all hits
python3 tools/javadoc/scripts/javadoc-prose.py --check             # exit 1 if our code has findings
python3 tools/javadoc/scripts/javadoc-firstsent-fix.py <files>     # preview; --apply writes
python3 tools/javadoc/scripts/javadoc-reflink-fix.py <files>       # preview; --apply writes
python3 tools/javadoc/scripts/javadoc-boilerplate.py --verbose <files>
python3 tools/javadoc/scripts/javadoc-copypaste.py <files...>
python3 tools/javadoc/scripts/javadoc-spell.py <file>...
python3 tools/javadoc/scripts/javadoc-deadcode.py --all --csv
```

A `0/0` from any of these says nothing about whether the prose is worth reading —
the *rules* in `AGENTS.md` are the standard, and these scripts only flag
candidates.

After `--apply` from either fixer, re-run `verify-comment-only.py`, the
`javadoc-fork.py` gate and `audit-diff.py` before moving on.

---

## Package documentation — the check doclint cannot make

### `javadoc-pkgs.py` — every package the javadoc build publishes has a package doc

A package with no `package.html` and no documented `package-info.java` publishes
as a bare class list with no explanation, and doclint never says so: it checks
the comments that exist, not the ones that do not. The scope is the javadoc
task's own `<sourcepath>` read out of build.xml, so the vendored trees that
build documents (zxing, cybergarage, bouncycastle, mp3agic and the rest) are
covered exactly as our own code is, and a directory the build never reads — a
benchmark, a test source root, a patch staging dir — is not counted as a gap.

| kind            | meaning                                                                                        |
| --------------- | ---------------------------------------------------------------------------------------------- |
| `missing`       | no `package.html` and no `package-info.java`                                                   |
| `empty`         | a `package.html` with no prose, under `--min-chars` (default 10)                               |
| `no-title`      | a `package.html` without the `<title>` the house format carries                                |
| `both`          | both files present: javadoc reads the `package-info` and ignores the html, so one is stale     |
| `pkginfo-empty` | a `package-info.java` with no description above the declaration                                |

```
python3 tools/javadoc/scripts/javadoc-pkgs.py --all                   # the javadoc sourcepath
python3 tools/javadoc/scripts/javadoc-pkgs.py --all --tests           # the ant javadoc-test roots
python3 tools/javadoc/scripts/javadoc-pkgs.py --all --min-chars 40    # the terse ones too
python3 tools/javadoc/scripts/javadoc-pkgs.py <package-dir>...        # one package
```

Exit 0 when there are no findings. The floor is "there is a sentence at all": a
description that is a bare restatement of the package name belongs to
`javadoc-boilerplate.py`, not here, so a real if terse "Message digest classes."
passes. `validate.sh` runs this on the packages of the files it is given, so a
javadoc pass cannot land a file in an undocumented package.

Both published surfaces are green, and every package in the tree is documented,
test roots included. In a test package doc use `{@code}`, not `{@link}`: the
`javadoc-test` classpath does not resolve every main-source class, and an
unresolvable reference in a `package.html` is an error on that surface. Name the
fixtures that are not suites and the command that runs the group (`ant test` in
the module for the app modules, not the top level).

### `qualify-links.py` — make every `{@link}` in a package doc resolvable (**fix**)

A class comment resolves `{@link Foo}` against that class's imports. A package
doc has no imports, and JDK 8's javadoc resolves the name against nothing,
reporting `Tag @link: reference not found`. JDK 9 and later resolve it against
the package being documented, so the forked generator reads clean where the
stock fallback on a JDK 8 host does not — the one class of defect a green fork
run cannot see. A qualified-but-wrong target (a name that matches no class in
the tree) is a dead link in every generator, and only a JDK 8 run says so; this
tool repairs that form too, resolving it by its last segment.

Targets are resolved from each source file's own `package` declaration, never
from its path — this tree keeps sources under `java/src`, `java/test/junit`,
`src/src` and `apps/<mod>/java/src`, and a path-derived package comes out as
`src.net.i2p...` often enough to be a bug. A simple name used by more than one
package resolves to the one in the package being documented; a name that matches
no package there is reported on stderr and left alone, because guessing there
would create the dead link the tool exists to remove. JDK classes (`java.*`,
`javax.*`) and package links (`{@link net.i2p.router.tunnel.pool}`) are accepted
as they stand, and a reference to a nested class is accepted when its outer
class exists.

```
python3 tools/javadoc/scripts/qualify-links.py <package.html>...   # rewrite in place
python3 tools/javadoc/scripts/qualify-links.py --check <package.html>...   # report only, exit 1
python3 tools/javadoc/scripts/qualify-links.py --all               # every tracked package.html
python3 tools/javadoc/scripts/qualify-links.py --check --all       # the gate
```

Idempotent: a link that already names a real class, nested class or package is
left untouched, so `--check --all` is a gate over the whole published surface,
not only over the files one pass touched. `--check --all` currently reports
`0 of 263`.

A `{@link}` to a **private** member fails in JDK 8 for a different reason — the
member is not in the documented set at any visibility — and no amount of
qualification fixes it. Use `{@code}` there, which keeps the name greppable
without claiming a hyperlink.

---

## Palettes — the console theme contract

The documentation's colours are custom properties, and the split between *what a
colour is* and *what uses it* is what keeps a new theme cheap.

### `javadoc-palette.py` — keep colours out of the wiring layer

A theme block (`:root`, `:root[data-theme="dark"]`, a console palette) sets only
`--p-*` primitives. Every other custom property in the stylesheet is defined once,
in the `:root` wiring block, as a `var()` reference — so adding a theme means
writing one palette block and never touching the wiring again. This tool enforces
that shape:

| command    | what it does                                                                                                                                                                                                                                     |
| ---------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `contract` | rewrites the built-in theme blocks into that form, allocating a primitive for each colour the wiring layer used to hold as a literal. A pure refactor: the resolved value of every property is unchanged, which the caller verifies by rendering |
| `sync`     | regenerates the `:root:not([data-theme])` block — the palette a browser with scripting off gets — from the dark block, so the two cannot drift                                                                                                   |

```
python3 tools/javadoc/scripts/javadoc-palette.py contract          # dry run
python3 tools/javadoc/scripts/javadoc-palette.py contract --apply
python3 tools/javadoc/scripts/javadoc-palette.py sync --apply
python3 tools/javadoc/scripts/javadoc-palette.py --css FILE sync
```

### `javadoc-palette-gen.py` — write the four console palettes from one table

Each console theme's `javadoc.css` (`installer/resources/console/themes/console/
<theme>/javadoc.css`, served at `/themes/console/<theme>/javadoc.css`) sets exactly
the primitives the documentation stylesheet defines — no layout, no typography — so
the docs take that theme's colours and nothing else. The values come from each
theme's own `global.css`. The generator is also the gate: it reads the primitive
list out of the stylesheet and exits if a theme's palette is missing one or carries
one the stylesheet never uses, so a primitive added to the stylesheet cannot ship
unset in a theme.

```
python3 tools/javadoc/scripts/javadoc-palette-gen.py
```

Run it after any change to the primitive set, then rebuild nothing — the docs pick
the palette at page load, so the four files are the whole change.

---

## Diagrams — the figures authored inside package docs

A diagram is inline SVG inside a `<figure class="diagram">` in a `package.html`,
styled only by the `--diagram-*` tokens and the `.dgm-*` role classes in
`../assets/css/javadoc.css`, so it follows the reader's theme with no second
asset, no script and no `@media` query. The contract — one element per line, ids
slug-prefixed, `<title>`/`<desc>` first, `role="img"` with `aria-labelledby`, a
940-unit `viewBox` with inline `min-width` equal to it, no `<style>` inside the
SVG, and every connector label centred on its connector — is what lets the three
tools below work without guessing.

### `svg-minify.py` — minimize the generated diagrams

Runs svgo over the **generated** tree, never the source, so an authored diagram
stays one element per line and reviewable in `git diff` while the published page
carries the compact form. It runs regardless of `--minify`, and it preserves
everything the contract depends on: ids, classes, `aria-labelledby`, `role`,
`<title>`, `<desc>`, `viewBox` and `xmlns`. svgo is found at `$SVGO_BIN`, then at
the vendored copy `../../svgo/bin/svgo.js` (run through `node`), then on `PATH`,
then under `$SVGO_HOME` if that variable is set; when none of those exist the
diagrams are left exactly as authored, so a machine without node still builds.

The vendored copy is svgo 4.1.0 plus its runtime dependency closure — `bin`,
`lib` without the `*.test.js`, `plugins`, `dist`, `LICENSE`, a trimmed
`package.json` and `node_modules` with the 16 packages svgo requires. The
upstream checkout is 170 MB because of its dev dependencies; this is 10 MB. The
trimmed `package.json` must keep `engines`: `lib/svgo/coa.js` reads
`PKG.engines.node` and fails with a `TypeError` when the key is gone. Refresh by
copying those paths out of a svgo checkout, re-copying the closure of its
`dependencies` from its `node_modules`, and running `test-javadoc-tools.py`,
which runs the vendored CLI over a fixture diagram.

`javadoc-fork.py` resolves the svgo path once (`find_svgo()`) and calls
`minify_text()` on each page's markup inside the single page pass, so a diagram is
shrunk in the same read and write that collapses the page around it; it prints
`Diagrams: N in N page(s), X -> Y bytes`. `minify_tree()` remains for a standalone
walk over a finished tree.

```
python3 tools/javadoc/scripts/svg-minify.py --check FILE...   # report, exit 1 if not minimal
python3 tools/javadoc/scripts/svg-minify.py --in-place FILE...
```

### `diagram-render.py` — see the figure in both themes

A diagram is authored blind: coordinates, no preview. This pulls every
`<figure class="diagram">` out of the file it is given, puts each on a page that
loads the generator's real stylesheet, and screenshots it once with
`data-theme="light"` and once with `data-theme="dark"`, so a colour that only
works in one theme shows up rather than being argued about. Chromium is
required; with no browser it says so and exits 0, because a missing browser is
not a defect in the diagram.

```
python3 tools/javadoc/scripts/diagram-render.py router/java/src/net/i2p/router/package.html
python3 tools/javadoc/scripts/diagram-render.py --out DIR FILE...   # -> $PWD/diagrams by default
```

Read the PNGs before calling a diagram done. Two defects are invisible in the
markup and obvious in the render: a label wider than the gap it sits in, which
eats the connector beside it, and a token that resolves in one theme and not the
other.

### `diagram-check.py` — measure the geometry without a browser

The page lays a figure out at its own content width, so a figure with a 660-unit
viewBox is scaled up by half again next to its 940-unit neighbours and every
label in it lands on top of the arrowhead it was meant to sit between. That is a
scale problem, not a text problem, and it is why **every diagram uses a 940-unit
viewBox** — at that width the page renders each figure at the same scale, so one
10px label means the same thing on every page.

The checker measures the rest: text width is estimated from the CSS metrics (mono
10px ≈ 6.0 px per character, plus letter-spacing for a label; body 13px semibold
≈ 7.5; body 11px semibold ≈ 7.3) and tested against the boxes, the connectors and
the arrow heads.

| Finding                                   | What it catches                                                             |
| ----------------------------------------- | --------------------------------------------------------------------------- |
| `viewbox-width`                           | a figure at a different scale from its neighbours                           |
| `min-width`                               | a figure whose inline `min-width` is not its viewBox width                  |
| `label-off-connector`                     | a label shoved aside instead of centred on its connector                    |
| `label-hits-arrowhead`                    | a label printed over a head — the connector is shorter than the label needs |
| `label-hits-box` / `text-hits-box`        | text drawn over a box it does not belong to                                 |
| `text-outside-box` / `text-overflows-box` | a name or sub wider than the box it sits in                                 |
| `text-hits-text` / `box-hits-box`         | two elements on top of each other                                           |
| `connector-crosses-box`                   | a line drawn across a component it does not join                            |
| `text-overflow`                           | ink at the edge of the drawing                                              |
| `accent-count`                            | more than two shaded boxes, so the shading stops meaning anything           |

An arrow head is 9 user units long on the house stroke (markerWidth 6 × stroke
1.5, `refX` 8 of 10), 4.5 wide at its base, so a label may sit between two heads
but not where a head is. A clean report is not a review: the estimate is accurate
enough to catch a collision and not enough to certify a fit, so `diagram-render.py`
is still what shows the figure.

```
python3 tools/javadoc/scripts/diagram-check.py --all      # every package.html
python3 tools/javadoc/scripts/diagram-check.py FILE...
python3 tools/javadoc/scripts/diagram-check.py --all --width 940
```

### `javadoc-art.py` — regenerate the kind glyphs

The sidebar and title bar mark each kind — class, interface, enum, annotation,
record, object — with isometric artwork drawn in the package icon's projection and
palette: the same three faces and three shades, and a silhouette that says what the
kind is (a cube inside a cube for a class, a two-pin plug for an interface, a
triangle of cubes for an enum). One footprint for every glyph — the primary cube
fills the same 52×55 box the package icon fills — because a glyph drawn smaller
than its neighbours reads there as a *different shape*, not as a smaller one. The
cube's height follows from the projection, so it is computed, not chosen.

It writes `assets/img/art-*.svg`, which `images.css` then references; the artwork is
painted, not masked, so the title bar shows it as drawn. Re-run it after changing
the projection constants or the face colours, and check the result at both sizes it
ships at (22px in the title bar, 16px in the sidebar).

```
python3 tools/javadoc/scripts/javadoc-art.py
```

---

## Sweeping — closing the `no comment` debt

A `--all --private` run leaves thousands of undocumented members. These tools
split the job so the prose stays human and the placement stays mechanical.

### `javadoc-worklist.py` — a doclint log into a walkable worklist

Parses the fork's `run.log` (or any log in the same
`<file>:<line>: warning|error: <message>` shape) into `worklist.tsv`
(file, line, kind, message), `files.tsv` (finding count, file — ascending, so a
grind banks whole small files early and the tree stays correct as it goes),
`open.txt` and `state.txt` for comparing runs.

```
python3 tools/javadoc/scripts/javadoc-worklist.py [--log run.log] [--dir DIR]
```

### `javadoc-sites.py` — the next sites, with the code they sit on

Walks `files.tsv` in the sweep's order, skips anything in the done file, and
prints each finding with its declaration and the line above it — which is where
a `//` waiting to be folded into the new block shows up. `--msg "use of default
constructor"` isolates one category.

```
python3 tools/javadoc/scripts/javadoc-sites.py -n 40 --dir DIR --done done.txt
```

### `javadoc-insert.py` — put authored text in place (**fix**)

Takes a worklist of text a human wrote and inserts it as a javadoc block at the
declaration's own indentation. It never invents prose: a generated rewriter in
this tree once rebuilt block bodies without their `/**` and `*/` and still
reported `warnings: 0`. It refuses a declaration whose `expect` guard does not
match, skips one that already has a comment above it, and prints `FOLD` where a
`//` sits directly above the declaration — house rule is that such a comment is
duplication and belongs inside the block.

```
python3 tools/javadoc/scripts/javadoc-insert.py <worklist.tsv> [--dry] [--repo DIR]
python3 tools/javadoc/scripts/javadoc-insert.py --selftest
```

Worklist line, tab-separated: `file`, declaration line, `expect` (a substring
that must appear on that line — the guard against a line number that drifted
since the log was written), then the text. One part renders as `/** text */`;
parts joined with `||` render as a block with the opener and closer on their own
lines; a part of exactly `~` is the blank ` *` line that separates a main
description from its tags.

Always follow an insert with `javadoc-codecmp.py` (or `verify-comment-only.py`)
and a fresh fork run — the inserter's own guarantee is only that it touched the
lines it identified.

### `javadoc-ctor.py` — declare the constructor doclint is asking about (**fix**)

`use of default constructor, which does not provide a comment` cannot be cleared by
a comment: doclint wants a *declared*, documented no-arg constructor. This is the
one non-comment change a javadoc pass may make, so it gets its own tool and its own
gate rather than being mixed into the block inserter. The constructor is written at
the class's own access modifier, immediately after the line that opens its body,
with a single-line javadoc above it, and no explicit `super()` — the compiler
inserts that.

The list line is the same shape as the inserter's — `file`, class-declaration line,
`expect`, description — and it refuses a class that already declares a constructor,
and one whose first body line is an instance initializer or a blank, because both
mean the insertion point is not the head of the member list.

```
python3 tools/javadoc/scripts/javadoc-ctor.py <list.tsv>            # writes
python3 tools/javadoc/scripts/javadoc-ctor.py <list.tsv> --dry      # preview
python3 tools/javadoc/scripts/javadoc-ctor.py --selftest
```

---

## Testing the tools themselves

`test-javadoc-tools.py` runs fixture-based checks against every tool that makes
or vets a change: the prose scanner, the firstsent and reflink fixers, the
comment-only verifier, the diff auditor, and the gate's log counter. Each
fixture builds a temp file or temp git repo, runs the script, and asserts the
findings (or their absence). Run it after changing anything in `scripts/`.

```
python3 tools/javadoc/scripts/test-javadoc-tools.py    # PASS/FAIL lines, exit 1 on failure
```

---

## Notes

- Every script is `REPORT-ONLY` unless marked **fix** above. Check the flag table
  before running a fixer — `align-continuation` writes by default, and
  `split-opener` needs `--apply` while the other two need `--fix`.
- Run each validation **per file, immediately**. A pass that defers to the end
  can ship damaged files that a warning count alone reads as an improvement.
- After any bulk edit, read `git diff` — partial javadoc corruption is invisible
  to both the warning count and the quality audit.
- The `javadoc-audit` skill (`.opencode/skills/javadoc-audit/`) wraps a subset of
  these behind `validate.sh`.
