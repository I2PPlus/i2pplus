# Git in I2P+

This file explains how this repository uses git: what a build is allowed to
leave in the workspace, how the ignore list is organised and debugged, and the
commit rules that the review process depends on. It is the long form of the
comments in `.gitignore`, which carries only the rules and a one-line heading
per group.

## Table of Contents

- [Commit policy](#commit-policy)
- [What a build leaves in the workspace](#what-a-build-leaves-in-the-workspace)
- [Router runtime state](#router-runtime-state)
- [The three lists that must agree](#the-three-lists-that-must-agree)
- [Debugging an ignore rule](#debugging-an-ignore-rule)
- [Re-inclusions and rule order](#re-inclusions-and-rule-order)
- [Vendored jars and `git add -f`](#vendored-jars-and-git-add--f)
- [The tools/ tree](#the-tools-tree)
- [Adding a checker script](#adding-a-checker-script)
- [Working alongside another session](#working-alongside-another-session)
- [Quick reference](#quick-reference)

---

## Commit policy

A commit message is a one-line subject and, as a rule, nothing else: no
`Signed-off-by` or other footer. Where a change genuinely needs supporting
information, a short body is added, but the one-liner is the norm and the
explanation usually belongs in the reply to the reviewer instead. The subject
carries a lowercase `subsystem: ` prefix naming the part of the tree that
changed, and the subsystem is the name the tree already uses rather than an
invented one:

```sh
git log --format='%s' -300 | grep -oE '^[a-z]+:' | sort | uniq -c | sort -rn
```

That prints the prefixes in current use — `router:`, `streaming:`,
`i2ptunnel:`, `console:`, `core:`, `snark:`, `build:`, `docs:` and the rest.

Three files never go into a commit:

- **`docs/history.txt`** — the changelog is drafted in the worktree and
  curated locally at release time, so it stays unstaged.
- **`AGENTS.md`** — the agent rule file for this checkout. It is gitignored
  and stays untracked; it is never force-added and never part of a commit, even
  when a commit otherwise records the rule it documents.
- **anything under `wip/`** — working notes, gitignored for the same reason.

Nothing is pushed by a build, a script or an agent: no branch, tag or force
push. Publishing a branch, opening a pull request or filing an issue is done by
a person, and a workflow that needs GitHub writes its draft to a file for that
person to publish.

Before committing, check what is staged. The workspace holds generated files
that `git status` does not show, so a broad `git add -A` is how a stray
`netDb/` or a locally built `.so` ends up in a commit:

```sh
git status
git diff --cached --stat
```

---

## What a build leaves in the workspace

`dist/` is the one directory a build is expected to leave files in: the
installer, the update zips, the test and coverage reports, and the `.deb` and
AppImage output. Everything else a build produces belongs to the build root,
which both build systems keep out of the tree and can be told to move:

| Build  | Scratch root                                            | Set with              |
| ------ | ------------------------------------------------------- | --------------------- |
| ant    | `${build.root}`, default `${java.io.tmpdir}/build-i2p/` | `-Dbuild.root=`       |
| Gradle | each project's `build/`, plus the same `pkgTempDir`     | `-PbuildDir=` / `ext` |

`tools/scripts/build-paths.sh` is the single file naming the scratch roots the
test harness, the module builds and the per-file gate all have to agree on.
`ant distclean` and `./gradlew distclean` remove what a build left behind.

A target that writes into the workspace instead of the build root is a defect,
and so is one that writes runtime state into a *tracked* directory:
`installer/resources` is tracked, so a fork whose base directory is that path
has its writable directories pinned elsewhere with `-Di2p.dir.config` and
`-Di2p.dir.router`.

---

## Router runtime state

`I2PAppContext` creates its directories under its base directory, which
defaults to the JVM's working directory. A forked build tool that builds a
context without `i2p.dir.*` set therefore leaves a `logs/`, a `run/` and a
`PrivateKeys/` beside `build.xml`, and a router adds `netDb/`, `peerProfiles/`,
`autotune.config` and `sessionbans/`. That trio is the signature of a context
built in the wrong directory, and it is easy to mistake for a test's output:
the fork may belong to a packaging target that ran an hour before the suites.

`tools/scripts/tests/check-runtime-artifacts.sh` turns that into a build
failure:

```sh
check-runtime-artifacts.sh                 # scan, report, exit 1 on findings
check-runtime-artifacts.sh --list          # the watched names
check-runtime-artifacts.sh --save FILE     # record a baseline
check-runtime-artifacts.sh --baseline FILE # report only what appeared since FILE
```

`run-tests.sh` takes a baseline before the suites and compares after them, so a
failure names what the run created and says plainly when something predates it.
The fix is always at the producer: point the forked JVM at a scratch directory
with `-Di2p.dir.base=`, as the signing, bundling, translation and
certificate-check targets do.

The full set the checker watches, and what writes each:

| Name                    | Written by                                                                     |
| ----------------------- | ------------------------------------------------------------------------------ |
| `logs/`                 | the context's log directory, created by any context                            |
| `run/`                  | pid and lock files, created by any context                                     |
| `PrivateKeys/`          | the key ring, with `destinations/` inside it, created by any context           |
| `netDb/`                | a router context                                                               |
| `peerProfiles/`         | a router context                                                               |
| `sessionbans/`          | a router context                                                               |
| `autotune.config`       | a router context                                                               |
| `dht.dat`               | a router context                                                               |
| `*.config.d/`           | a config directory beside a config file, e.g. `test-i2psnark-lookup.config.d/` |
| `test-i2psnark-lookup/` | the I2PSnark destination-lookup test                                           |
| `debian/`               | the deb build's control tree, staged in the repo root by the older flow        |
| `history.txt`           | the deb build's copy of `docs/history.txt`, at the repo root                   |

`logger.config`, `router/router.config` and `router/wrapper.log*` are in
`.gitignore` but not in the checker: they come from a router started by hand
rather than from a build step that forgot a flag.

---

## The three lists that must agree

The same generated names appear in three places, and they drift out of step
only when one of them is edited alone:

1.  `.gitignore` — so the state never reaches a commit.
2.  `check-runtime-artifacts.sh` (`NAMES`) — so a build fails on it.
3.  ant's `cleanTestArtifacts` target, run by `distclean` — so a cleanup
   removes it.

`check-runtime-artifacts.sh --list` is the shortest statement of the set, and
its self-test `check-runtime-artifacts-test.sh` pins what the checker flags,
what it prunes, and that this document names the same entries. When you add a
generated name, change all three and the self-test in one pass.

---

## Debugging an ignore rule

`git check-ignore -v` answers "which rule is hiding this file, and on which
line":

```sh
git check-ignore -v dist/foo core/c/jbigi/libjbigi.so
```

Two facts explain most surprises:

- **A tracked file is never ignored.** If `git ls-files -- <path>` lists it,
  the ignore rules do not apply to it, and removing the rule changes nothing.
- **A file under an excluded directory cannot be re-included.** `!foo/bar`
  does nothing if an earlier rule excluded `foo/`; the directory has to be
  re-included first. This is why the vendored-jar and `tools/` blocks below are
  ordered the way they are, and why sorting those blocks alphabetically would
  break them.

To see everything the list currently hides, including directories collapsed to
themselves:

```sh
git ls-files --others --ignored --exclude-standard --directory
```

---

## Re-inclusions and rule order

`.gitignore` is read top to bottom and the last match wins, so a group of
re-inclusions has to sit after the rule it undoes. The three order-dependent
blocks are marked in the file:

- `**/bin/` excludes every `bin/` directory; the IzPack 4 patches tree and the
  checked-in Tomcat jars are re-included after it.
- `*.[rwjt]ar` excludes every jar; the same Tomcat jars are re-included after
  it.
- `tools/*` excludes every child of `tools/`; each tracked subtree and script
  under it is re-included by name.

When editing one of those blocks, keep the directory re-inclusion above the
file re-inclusions that depend on it.

---

## Vendored jars and `git add -f`

The build reads jars from `apps/jetty/apache-tomcat-<version>/` and
`installer/lib/`, and those jars are checked in. The blanket `*.[rwjt]ar` rule
hides them, so after `tools/scripts/update-tomcat.sh apply` a plain `git add`
stages the `NOTICE` and silently skips every jar in the tree. Force-add them,
and check the count:

```sh
git add -f apps/jetty/apache-tomcat-*/lib/*.jar
git status --short apps/jetty
```

The same applies to any vendored artifact the list hides. The header of
`.gitignore` says it plainly: the list prevents accidents, and `git add -f` is
how a deliberate addition overrides it.

---

## The tools/ tree

Most of `tools/` is downloaded at build time — pmd, checkstyle, spotbugs,
sonarqube, codeql, the jsdoc template, the javadoc assets — so `tools/*`
excludes the whole directory and every tracked piece under it is re-included by
name. Two consequences:

- A new script under `tools/scripts/` or `tools/scripts/tests/` is invisible
  to git until it has its own `!` line. Keep the re-inclusions per-file so
  scratch files in those directories stay out of the way.
- A downloaded distribution under `tools/` needs no licence entry, because it
  is never shipped and never in the source tarball. A vendored file that *is*
  shipped does, and `docs/LICENSES.md` is where it goes.

Two rules in that tree carry more than an ignore decision:

- **`tools/appimage/appimagetool-version.txt`** is the release tag
  `download-appimagetool.sh` falls back to when the GitHub API and the releases
  page both fail to answer - a rate-limited runner gets the first, a network
  outage gets the second, and this is the third, needing no request at all. It
  has to stay in step with the floor in the script, which is why it is tracked
  rather than downloaded.
- **`tools/javadoc/svgo/`** is the vendored npm install `svg-minify.py` finds
  by path: a build-time dependency, never shipped and never in the source
  tarball, so it stays out of the tracked set and needs no licence entry.

---

## Adding a checker script

A checker is a script under `tools/scripts/tests/` that gates something a build
cannot gate itself, and it lands with a self-test named `<checker>-test.sh`
that fails without the behaviour it pins. `ant testscripts` runs the checkers,
and CI runs the same target, so a new checker needs three things: the script,
its self-test, and the `!tools/scripts/tests/<name>` line in `.gitignore`.

---

## Working alongside another session

The `edit-lock` plugin serialises writes per file across concurrent sessions:
the first edit of a file locks it, and another session editing that file is
refused until the lock ages out. A blocked edit should wait or be coordinated,
not routed around with `sed -i` or a redirect — those bypass the lock and are
the one way to clobber another session's work.

Unrelated changes in the worktree are someone else's work: work with them.
Reverting or hiding unstaged changes (`git stash`, `git checkout -- <path>`,
`git reset --hard`, `git clean -fd`) needs an explicit decision, because those
commands discard work that may have nothing to do with the current task.

---

## Quick reference

| Task                                  | Command                                                          |
| ------------------------------------- | ---------------------------------------------------------------- |
| Which rule hides this path            | `git check-ignore -v <path>`                                     |
| Is this path tracked                  | `git ls-files -- <path>`                                         |
| Everything the list hides             | `git ls-files --others --ignored --exclude-standard --directory` |
| Runtime state in the tree             | `tools/scripts/tests/check-runtime-artifacts.sh`                 |
| The watched names                     | `tools/scripts/tests/check-runtime-artifacts.sh --list`          |
| Run the checkers                      | `ant testscripts`                                                |
| Remove build output                   | `ant distclean` / `./gradlew distclean`                          |
| Subsystems in use for commit prefixes | see [Commit policy](#commit-policy)                              |
