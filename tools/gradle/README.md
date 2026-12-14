# Gradle Build

The Gradle build provides an alternative to Ant for compiling Java modules and building update packages. Build output is redirected to `/tmp/` to keep the workspace clean.

## Prerequisites

- JDK 17+ to run Gradle 9.x (JDK 21 recommended). The output is Java 8 bytecode:
  `tools/gradle/javac.gradle` uses a JDK 8's javac when one is installed (byte-identical
  to Ant, synthetic switch-map classes included) and otherwise falls back to a later
  javac with `--release 8`, so a machine that has never seen Java 8 still builds. It
  prints one line when it falls back, because those jars are not byte-identical to Ant's
  - `-Pjavac.version=1.7|1.8|11` sets the level — the same knob as Ant's `javac.version`
  - `-PjdkHome=<path>` picks one compiler; `-PjdkRoots=<path>:<path>` replaces the install
    roots that get scanned (`/usr/lib/jvm`, the macOS and Windows locations, sdkman, jabba)
- The Gradle wrapper at `gradlew` bootstraps itself — no pre-installed Gradle required

## Build output

All build artifacts go under `${java.io.tmpdir}/build-i2p/gradle/<project>/`, the same root the ant build calls `${build.root}`. No `.class` files or jars are written to the workspace; the only output that lands there is the final HTML reports, under `dist/`.

## Available tasks

`./gradlew tasks` groups its report into the same nine sections `ant` prints with
no target — Build Components, Installers, Updaters, I2PSnark, Utilities,
Distribution & Packaging, Documentation, Analysis, Testing — in that order. The
group names carry the ant ordinal because gradle sorts section headings
alphabetically; `tools/gradle/groups.gradle` defines them and every task script
reads it. The subsections below are the same tasks grouped the way the build
scripts are laid out, so a task is documented next to the file that declares it.

### Update packages

| Task                                  | Description                                                                                                          | Output                                     |
| ------------------------------------- | -------------------------------------------------------------------------------------------------------------------- | ------------------------------------------ |
| `./gradlew updater`                   | Build full update zip                                                                                                | `dist/i2pupdate.zip`                       |
| `./gradlew updaterSmall`              | Build minimal update (router + essential apps)                                                                       | `dist/i2pupdate.zip`                       |
| `./gradlew updaterRouter`             | Build router-only update                                                                                             | `dist/i2pupdate.zip`                       |
| `./gradlew updaterCompact`            | Compact update zip, no translations (Ant `updaterCompact`)                                                           | `dist/i2pupdate.zip`                       |
| `./gradlew updater200`                | Full update zip, lib jars pack200-compressed (Ant `updater200`)                                                      | `dist/i2pupdate200.zip`                    |
| `./gradlew updater200Compact`         | Compact + pack200 (Ant `updater200Compact`)                                                                          | `dist/i2pupdate200.zip`                    |
| `./gradlew updaterWithJavadoc`        | Full update zip carrying the javadocs under `docs/javadoc/` (Ant `updaterWithJavadoc`)                               | `dist/i2pupdate.zip`                       |
| `./gradlew updater200WithJavadoc`     | The same, pack200-compressed (Ant `updater200WithJavadoc`)                                                           | `dist/i2pupdate200.zip`                    |
| `./gradlew updaterFull`               | Full payload + every optional component: GeoIP and ASN databases, `jbigi.jar`, a wrapper release (Ant `updaterFull`) | `dist/i2pupdate.zip`                       |
| `./gradlew updaterFullWithJavadoc`    | The same, plus the console-themed javadocs under `docs/javadoc/` (Ant `updaterFullWithJavadoc`)                      | `dist/i2pupdate.zip`                       |
| `./gradlew updater200Full`            | The full-component payload, pack200-compressed (Ant `updater200Full`)                                                | `dist/i2pupdate200.zip`                    |
| `./gradlew updater200FullWithJavadoc` | The full-component javadoc payload, pack200-compressed (Ant `updater200FullWithJavadoc`)                             | `dist/i2pupdate200.zip`                    |
| `./gradlew pkg200`                    | pack200 distribution set: `updater200` + `installer` (Ant `pkg200`)                                                  | `dist/`                                    |

Update zips land in `dist/` (repo root), like the Ant build. Every one of them
prints `SHA256: <hash>  <name>` when it finishes, as the Ant `sha256sum` target
does. The javadoc pair stages the **console** variant, generated by
`./gradlew javadocConsole` as part of the task - the same tree Ant's `copyJavadoc`
stages, because the router console frames it at `/javadoc/` and supplies its
palette.

### Prep tasks (used by updater targets)

| Task                        | Description                                                                                                             |
| --------------------------- | ----------------------------------------------------------------------------------------------------------------------- |
| `prepUpdate`                | Build all Java jars/wars and stage them into the package temp dir                                                       |
| `prepUpdateSmall`           | Build and stage router + essential apps only                                                                            |
| `prepUpdateRouter`          | Build and stage router jars only                                                                                        |
| `prepUpdateCompact`         | Stage the compact payload (own staging dir, so the compact and full chains never share files)                           |
| `prepUpdateCompact200`      | Copy the compact payload aside for pack200 (pack200 rewrites jars in place)                                             |
| `prepUpdate200`             | Copy the full payload aside for pack200                                                                                 |
| `pack200Updater`            | Pack200-compress the compact payload jars and webapps (Ant `pack200`)                                                   |
| `pack200FullUpdater`        | Pack200-compress the full payload (Ant `pack200` for `updater200`)                                                      |
| `prepWrapperUpdate`         | Stage a wrapper release and its install scripts on top of the full payload (Ant `prepwrapperupdate`)                    |
| `prepFullGeoIPUpdate`       | Stage the GeoIP and ASN databases, expanded, on top of the wrapper payload (Ant `prepgeoupdate`)                        |
| `prepFullJbigiUpdate`       | Build `jbigi.jar` from every bundled native into the full-component payload (Ant `prepjbigiupdate`)                     |
| `prepFullUpdate200`         | Copy the full-component payload aside for pack200                                                                       |
| `pack200FullPayloadUpdater` | Pack200-compress the full-component payload (Ant `pack200` for `updater200Full`)                                        |
| `prepFullJavadocUpdate`     | Stage the console-themed javadocs on top of the full-component payload (Ant `copyJavadoc` for `updaterFullWithJavadoc`) |
| `prepFullJavadocUpdate200`  | Copy the full-component javadoc payload aside for pack200                                                               |
| `pack200FullJavadocUpdater` | Pack200-compress the full-component javadoc payload (Ant `pack200` for `updater200FullWithJavadoc`)                     |

### IzPack installers

Mirrors of the Ant `installer*` targets in `build.xml`. Each installer is
built from a per-platform staging directory under `/tmp/build-i2p/pkg-installer/`;
the payload is seeded from `prepUpdate` and then refined per platform (wrapper
dirs, jbigi natives, scripts, Windows CRLF). All output goes to `dist/`.

| Task                            | Description                                                                                           | Output                                   |
| ------------------------------- | ----------------------------------------------------------------------------------------------------- | ---------------------------------------- |
| `./gradlew installer`           | Full all-platform installer (Ant `installer`)                                                         | `dist/install.jar`                       |
| `./gradlew installerexe`        | Wrap the full installer in a Windows exe (launch4j)                                                   | `dist/i2pinstall.exe`                    |
| `./gradlew installer-nowindows` | No-windows installer                                                                                  | `dist/i2pinstall_<ver>.jar`              |
| `./gradlew installer-linux`     | Linux-only installer                                                                                  | `dist/i2pinstall_<ver>_linux-only.jar`   |
| `./gradlew installer-freebsd`   | FreeBSD-only installer                                                                                | `dist/i2pinstall_<ver>_freebsd-only.jar` |
| `./gradlew installer-osx`       | OSX-only installer                                                                                    | `dist/i2pinstall_<ver>_osx-only.jar`     |
| `./gradlew installer2app`       | Wrap the OSX installer as a `.app` bundle                                                             | `dist/i2pinstall_<ver>_osx.tar.bz2`      |
| `./gradlew installer-windows`   | Windows-only installer exe (skips the broken Ant move)                                                | `dist/i2pinstall_<ver>_windows.exe`      |
| `./gradlew installer5*`         | Same family using IzPack 5 (compiler auto-downloaded)                                                 | (same names)                             |
| `./gradlew installer5exe`       | Windows exe from the IzPack 5 jar (izpack2exe.py, not launch4j)                                       | `dist/i2pinstall.exe`                    |
| `./gradlew installer-all`       | Build every platform installer                                                                        |                                          |
| `./gradlew downloadIzpack5`     | Download or update the IzPack 5 distribution                                                          |                                          |
| `./gradlew izpackPanelJar`      | Build the panel jar the IzPack 5 compiler loads `<panel classname=...>` from (Ant `izpack-panel-jar`) | `build/izpack-panel/izpack-i2p.jar`      |

#### Panel and langpack checks

| Task                              | Description                                                                           |
| --------------------------------- | ------------------------------------------------------------------------------------- |
| `./gradlew izpackPanelTest`       | Run `LocalizedResourcesTest` against the panel jar. Needs no built installer          |
| `./gradlew izpackBrandingCheck`   | Run `BrandingSuppressedTest` against `dist/install.jar` (Ant `izpack-branding-check`) |

Neither is wired into `installer5`, because `izpackPanelTest` guards the panel
classes and so should run *before* the installer is built, while
`izpackBrandingCheck` reads the built jar and so has to run after it.

The `preppkg*` staging tasks (`preppkg`, `preppkg-nowindows`,
`preppkg-linux-only`, `preppkg-freebsd-only`, `preppkg-osx-only`,
`preppkg-windows-only`) can be run standalone to inspect a payload. The
`buildexe` task stages the Windows launcher (`launchi2p.jar`, `i2p.exe`).

Prerequisites:

- IzPack 4.3.5 standalone compiler jars ship in `installer/lib/izpack/4/`
  (vendored, so the Ant parity builds work out of the box)
- IzPack 5 is downloaded on demand into `installer/lib/izpack/5/izpack` by
  `installer/lib/izpack/5/download-izpack5.sh` (the `downloadIzpack5` task, which
  every `installer5*` task depends on). It needs network access and ~95MB of
  free space on the first run; the cache is gitignored and self-updating.
- Per-host IzPack settings live in `installer/lib/izpack/5/izpack5.properties`
  (gitignored, written by the download script) and are read ahead of
  `-Dizpack5.home`. It can set `izpack5.home` (use an existing distribution) and
  `izpack5.python` (interpreter for the wrapper scripts).
- Python 3 is required by `installer5exe` and `installer2app`. The scripts'
  `#!/usr/bin/env python` shebangs do not resolve where only `python3` is on
  `PATH`, so the interpreter is passed explicitly and defaults to `python3`.
- `installer2app` needs `utils/wrappers/izpack2app/` from that distribution and
  skips silently if absent
- `installerexe`/`installer-windows` run launch4j from the vendored jars in
  `installer/lib/launch4j/`; `installer5exe` does **not** use launch4j, because
  launch4j output cannot be Windows-signed. Both are x86-family Linux/Windows
  hosts only.

### Individual module builds

Each module can be built independently:

| Command                             | Builds                     |
| ----------------------------------- | -------------------------- |
| `./gradlew :core:jar`               | Core library (`i2p.jar`)   |
| `./gradlew :router:jar`             | Router (`router.jar`)      |
| `./gradlew :apps:jetty:jar`         | Jetty servlet support      |
| `./gradlew :apps:routerconsole:jar` | Router console             |
| `./gradlew :apps:i2ptunnel:jar`     | I2P tunnel manager         |
| `./gradlew :apps:sam:jar`           | SAM application            |
| `./gradlew :apps:streaming:jar`     | Streaming library          |
| `./gradlew :apps:ministreaming:jar` | Minimal streaming library  |
| `./gradlew :apps:addressbook:jar`   | Addressbook susidns        |
| `./gradlew :apps:i2psnark:jar`      | I2PSnark bitTorrent client |
| `./gradlew :apps:systray:jar`       | System tray support        |
| `./gradlew :apps:desktopgui:jar`    | Desktop GUI                |
| `./gradlew :apps:susimail:war`      | SUSI mail webapp           |
| `./gradlew :apps:susidns:war`       | SUSI DNS webapp            |
| `./gradlew :apps:i2pcontrol:war`    | JSON-RPC control API       |
| `./gradlew :apps:imagegen:war`      | Image generation webapp    |
| `./gradlew :apps:jrobin:jar`        | JRobin monitoring          |

### Standalone I2PSnark

Mirrors of the Ant `i2psnark` family in `build.xml`. Each builds the fat
standalone jar (with the patched jetty-util and the jbigi natives) and the
themed standalone war, then packages the install dir.

| Task                       | Description                                | Output                              |
| -------------------------- | ------------------------------------------ | ----------------------------------- |
| `./gradlew i2psnark`       | Standalone zip + sha256 (Ant `i2psnark`)   | `dist/i2psnark-standalone.zip`      |
| `./gradlew i2psnark7zip`   | Standalone 7z, needs `7z` on PATH          | `dist/i2psnark-standalone.7z`       |
| `./gradlew i2psnark_nozip` | Standalone dir (Ant `i2psnark_nozip`)      | `dist/i2psnark_standalone/`         |

Prerequisite: `jbigi` (jars the vendored natives from `installer/lib/jbigi`).

### Platform packages, AppImage and reseed

Mirrors of the Ant `zip-*`, `7zip-*`, `buildAppImage` and `i2pseeds` targets.
The payload for a platform is staged once, under an `i2p/` directory in
`/tmp/build-i2p/pkg-installer/pkg-<platform>/`, by `preppkg-<platform>`: Ant's
`zip-<platform>` packs that tree at the archive root and `7zip-<platform>` packs
the `i2p/` directory itself, so one tree serves both with no second copy. Both
archives are written by the same external tools Ant calls (`zip`, `7z`), and the
stale artifact is deleted first, because both update an existing archive in place.

| Task                           | Description                                            | Output                     |
| ------------------------------ | ------------------------------------------------------ | -------------------------- |
| `./gradlew zip-linux`          | Linux package (Ant `zip-linux`)                        | `dist/i2p-linux.zip`       |
| `./gradlew zip-windows`        | Windows package (Ant `zip-windows`)                    | `dist/i2p-windows.zip`     |
| `./gradlew zip-macos`          | macOS package (Ant `zip-macos`)                        | `dist/i2p-macos.zip`       |
| `./gradlew zip-freebsd`        | FreeBSD package (Ant `zip-freebsd`)                    | `dist/i2p-freebsd.zip`     |
| `./gradlew 7zip-linux`         | Linux package, 7z (Ant `7zip-linux`)                   | `dist/i2p-linux.7z`        |
| `./gradlew 7zip-windows`       | Windows package, 7z                                    | `dist/i2p-windows.7z`      |
| `./gradlew 7zip-macos`         | macOS package, 7z                                      | `dist/i2p-macos.7z`        |
| `./gradlew 7zip-freebsd`       | FreeBSD package, 7z                                    | `dist/i2p-freebsd.7z`      |
| `./gradlew 7zip-multiplatform` | All four 7z packages (Ant `7zip-multiplatform`)        | (all of the above)         |
| `./gradlew buildAppImage`      | Self-contained Linux AppImage (Ant `buildAppImage`)    | `dist/I2P+_<ver>.appimage` |
| `./gradlew appimageSetup`      | Fetch or refresh `appimagetool` (Ant `appimage-setup`) |                            |

`buildAppImage` takes Ant's properties as Gradle properties:
`-Pappimage.jdk=/path/to/jdk17` (the runtime bundled into the image, default
`/usr/lib/jvm/java-17-openjdk-amd64`) and `-Pappimagetool.update=<arg>` (passed
to `tools/appimage/download-appimagetool.sh`).

The reseed bundle runs the same `BundleRouterInfos` and `SU3File` Ant runs:

| Task                 | Description                                                      | Output              |
| -------------------- | ---------------------------------------------------------------- | ------------------- |
| `./gradlew i2pseeds` | Bundle, zip, sign and verify the reseed bundle (Ant `i2pseeds`)  | `dist/i2pseeds.su3` |
| `prepRouterInfos`    | Bundle router infos from a running router's netDb                |                     |
| `seedsZip`           | Pack the bundled router infos                                    | `dist/i2pseeds.zip` |
| `signSeeds`          | `SU3File sign -c RESEED -t RSA_SHA512_4096`                      | `dist/i2pseeds.su3` |
| `verifySeeds`        | `SU3File verifysig` against the pubkey certificate               |                     |
| `showSeedsVersion`   | `SU3File showversion`                                            |                     |

Ant prompts for the signing key store, the key name and the key password; Gradle
takes them as `-Pprivkey=/path/to/keystore.ks`, `-Psigner=name@i2pmail.org` and
`-Ppassword=<key password>` so the task can run without a terminal. The keystore
must be a JKS one whose store password is `SU3File`'s default (`changeit`): the
tool takes only the *key* password from stdin, exactly as the Ant macro does.
The router infos come from `-Pbundle.routerInfos.i2pConfigDir=/path/to/.i2p` and
`-Pbundle.routerInfos.count=200`, the same switches `build.properties` documents.

### API documentation

The java plugin's own `javadoc` task is disabled in every project: it would
document one module against a different package list, unthemed, and nothing
consumes it. `./gradlew javadoc` is still the name to type — the root project's
disabled task depends on `javadocStandalone`, so it runs the whole-tree build.
Left plain, `./gradlew distclean javadoc` wiped `dist/`, printed 21 `SKIPPED`
lines, and left `dist/javadoc/` as 401 directories holding no files at all. A
module's own task (`:core:javadoc`) stays a no-op, and its description says where
the documentation comes from instead.

The tasks below run the forked generator over the whole tree — the
same driver `ant javadoc` runs — and each mirrors the ant target of the same
shape, with the same flags. The fallback lives in the driver, so both build
systems have it: when the fork cannot be compiled or the generator exits
non-zero, it re-runs the host JDK's own javadoc on the same arguments and says
which generator produced the tree. The palette, stylesheets and minify passes are
the driver's work and still apply; the fork's markup does not.

| Task                                    | Description                                                                                      | Output                                                  |
| --------------------------------------- | ------------------------------------------------------------------------------------------------ | ------------------------------------------------------- |
| `./gradlew javadoc`                     | the whole-tree build, by way of the plugin task (Ant `javadoc`)                                  | `dist/javadoc/`                                         |
| `./gradlew javadocStandalone`           | API docs that stand on their own (Ant `javadoc`)                                                 | `dist/javadoc/`                                         |
| `./gradlew javadocConsole`              | API docs for the console to frame, palette contract included (Ant `javadoc-console`)             | `dist/javadoc/`                                         |
| `./gradlew javadocWithSource`           | API docs with each class's own source embedded (Ant `javadocWithSource`)                         | `dist/javadoc/`                                         |
| `./gradlew javadocWithSourceConsole`    | the same, for the console to frame (Ant `javadocWithSource-console`)                             | `dist/javadoc/`                                         |
| `./gradlew javadocWithSourceZip`        | that tree archived (Ant `javadocWithSource-zip`)                                                 | `dist/javadoc/`, `dist/javadoc-with-source.zip`         |
| `./gradlew javadocWithSourceConsoleZip` | the console with-source tree archived (Ant `javadocWithSource-console-zip`)                      | `dist/javadoc/`, `dist/javadoc-console-with-source.zip` |
| `./gradlew javadocStock`                | the fallback asked for: the host JDK's javadoc, package access, unminified (Ant `javadoc-stock`) | `dist/javadoc/`                                         |
| `./gradlew javadocZip`                  | API docs plus the archive (Ant `javadoc-zip`)                                                    | `dist/javadoc/`, `dist/javadoc.zip`                     |

The gradle zip tasks let the driver write the archive at its default deflate level; the ant
`-zip` targets use ant's own zip task at level 9, so the two archives differ in size and not in
content. `-PjavadocPython=<cmd>` picks the interpreter the driver runs under, the
`ant -Djavadoc.python=<cmd>` equivalent.

What is left to the build systems is the case the driver cannot answer for itself:
no `python3` on PATH, or no host JDK 24+, so there is no driver to run. Ant warns
and builds the vanilla tree with javadoc's own themes; gradle prints the same
warning and fails rather than leaving a stale `dist/javadoc/` to pass for a fresh
one. The driver exits 3 when its own fallback has been spent, and both report
that as the fork and the host javadoc having failed, rather than running the same
failing command a second time.

The driver reads the source path and classpath out of build.xml's `<javadoc>`
task, which names the built jars in the ant layout (`${core.java.build.dir}`,
`apps/jetty/build/jetty-util.jar`). A cleaned build root therefore fails the
documentation build in both systems — `./gradlew distclean javadocZip` and
`ant distclean javadoc` both die with "package org.eclipse.jetty.util does not
exist" — and the driver says so: the failure summary names the missing path
entries and points at `ant jar`. Gradle's own jars live elsewhere
(`build/gradle/…`), so no gradle task satisfies that classpath; build with ant
first, or run `ant javadoc`.

The gradle `Zip` tasks normalize entry timestamps to the epoch, where ant's
`<zip>` stamps the file mtimes. Measured on `devdocs.zip`: the two archives hold
the same 1,457 entries at the same sizes, and differ only in the date field.

### Developer documentation

`ant jsdoc` and `ant devdocs` have gradle tasks of their own, and the `-zip`
targets keep ant's split: the plain task generates the tree under `dist/`, the
`Zip` task archives it.

| Task                   | Description                                                      | Output                              |
| ---------------------- | ---------------------------------------------------------------- | ----------------------------------- |
| `./gradlew jsdoc`      | JavaScript API docs with the docdash template (Ant `jsdoc`)      | `dist/jsdoc/`                       |
| `./gradlew jsdocZip`   | that tree archived (Ant `jsdoc-zip`)                             | `dist/jsdoc/`, `dist/jsdoc.zip`     |
| `./gradlew devdocs`    | README.md and every `package.html`, consolidated (Ant `devdocs`) | `dist/devdocs/`                     |
| `./gradlew devdocsZip` | that tree archived (Ant `devdocs-zip`)                           | `dist/devdocs/`, `dist/devdocs.zip` |

`jsdoc` needs the docdash template, which the build does not vendor; CI
installs it with `tools/jsdoc/install-jsdoc-deps.sh`, and the task says so
rather than letting `npx` report a missing template as a jsdoc error. The
passes ant chains onto each generator with `failonerror="false"` — the
`jsdoc-patch.js` repair, the `jsdoc-api-table.js` table, the optional `minify`
size pass — run inside the same task, in ant's order, and a pass that fails
prints what was not applied rather than failing the build. `minify` runs only
when `/usr/bin/minify` exists, which is ant's `<available>` check.

### Other

| Task                              | Description                                                                                                                                   |
| --------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------- |
| `./gradlew test`                  | Run unit tests                                                                                                                                |
| `./gradlew clean`                 | Delete build output                                                                                                                           |
| `./gradlew jar`                   | Build all jars                                                                                                                                |
| `./gradlew war`                   | Build all wars                                                                                                                                |
| `./gradlew pkg`                   | Full distribution: update zip, deb, tarball, installer (Ant `pkg`)                                                                            |
| `./gradlew pkg200`                | Same set with the pack200 update zip (Ant `pkg200`)                                                                                           |
| `./gradlew buildDeb`              | Debian package                                                                                                                                |
| `./gradlew tarball`               | Source-less tarball                                                                                                                           |
| `./gradlew distclean`             | Wipe all build state                                                                                                                          |
| `./gradlew checkJsps`             | Statically check the webapp JSPs, all three at once (Ant `checkjsps`)                                                                         |
| `./gradlew sonarqube-report-full` | Full analysis with local rule docs (mirrors `ant sonarqube-report-full`)                                                                      |
| `./gradlew sonarqube-report-zip`  | Zip the report + rules into `dist/sonarqube-report.zip` (mirrors `ant sonarqube-report-zip`)                                                  |
| `./gradlew selftest`              | Verify the documented task inventory, then run `updaterCompact` (compiles and packages every module); all other targets are name-checked only |

## Running

```sh
# Build everything and create update zip
./gradlew updater

# Build the full distribution (Ant pkg parity)
./gradlew pkg

# Build just the installer
./gradlew installer

# Build a single module
./gradlew :core:jar

# Run tests
./gradlew test

# Clean
./gradlew clean
```

## Configuration cache

Configuration cache is enabled in `gradle.properties`. If you see "configuration cache discarded" warnings, the build still works — it just re-computes the cache on the next run.

## Deviations from Ant (deliberate)

- The Ant `installer-windows`/`installer5-windows` targets move files at
  repo-root paths (`basedir/install.jar`, `basedir/i2pinstall.exe`) that the
  Ant build never creates, so the `move` fails and the dist file is never
  renamed; the Gradle port uses `dist/`-relative intermediates
  (`install-windows.jar`, `i2pinstall-windows.exe`) and renames into
  `dist/i2pinstall_<ver>_windows.exe`
- Each platform installer stages into its own directory; Ant shares one
  `pkg-temp` for everything and deletes it per target (`installer-all` in Ant
  is order-dependent). Because Ant reuses that one directory, its filtered
  descriptors can all point at the same `dir="pkg-temp"`; Gradle needs one
  filtered descriptor per variant, or the install ships a payload that was
  never staged
- `lib/pack200.jar` is built by the `:apps:pack200` module and rides in the
  update payload (ant parity with `prepupdateSmall`); the launcher
  Class-Path references it too. `pack200Updater` compresses with that same
  jar, so no JDK-provided `pack200` tool is needed.
- The installer payload is seeded from `prepUpdate`, so its contents follow
  the fix-ups (no jars in `WEB-INF/lib`, clean locale trees)
- Jetty runtime jars (vendored in `apps/jetty/jettylib/`) are staged into the
  payload, matching Ant's `preppkg-base`; the updater/deb/tarball packages do not
  include them. The Tomcat NOTICE is not staged: `preppkg-base` has never shipped
  it, and the payload's license file is `docs/LICENSE.md` (`preplicenses`)
- `zip-<platform>` runs the `zip` command line, as `i2psnark` does (Gradle 9
  removed `Zip.compressionLevel`, and there is no 7z task at all). The external
  tool preserves the unix modes, so the Gradle-built `i2p-<platform>.zip` keeps
  `+x` on `eepget`, `i2prouter` and the rest where Ant's `<zip>` task stores them
  `-rw-r--r--` and leaves the mode to the installer's `chmod` entries. The 7z
  archives carry the modes in both builds
- `prepUpdate` wipes its staging dir before staging. Ant's `zip-<platform>`
  targets delete `pkg-temp` before `preppkg-<platform>`, and the platform
  packages here seed from that directory, so without the wipe an earlier
  installer run's `i2p.exe`, `lib/wrapper.jar` or `utility.jar` rides into a
  Linux package
- The windows payload drops what the seed carries but Ant's windows payload
  never had: the shell scripts and the `locale/` catalogs (`preppkg-windows`
  depends on `preppkg-base`, not `preppkg-unix` or `prep-script-translation`,
  and `installer-windows` runs `delete-nonwindows`), and it adds the two files
  Ant's `preppkg-windows` does add: `i2p.exe` from `buildexe` and
  `lib/wrapper.jar`. Ant's windows archive also stores 81 empty `locale/…`
  directories that its copy step creates while staging nothing; the Gradle
  archive simply has no `locale/` tree
- The gettext catalogs are staged by `prepUpdateRouter`, at the bottom of the payload
  chain, so `updaterSmall`, `updater` and `updater200` all inherit them and only
  `prepUpdateCompact` takes them back out - the compact updater is the small one, and
  shipping no catalogs is the point of it. `compileLocale` prints the same warning ant's
  `-warn-no-gettext` prints when `msgfmt` is not on the PATH
- Every staged payload has been diffed file-for-file against the Ant one: the
  six installer variants (`preppkg`, `-nowindows`, and the four `-only` dirs,
  each with its `jbigi-<variant>` jar) and the four package variants
  (`preppkg-{linux,freebsd,osx,windows}`) match exactly
- The `SHA256:` line is printed from the build JVM, not from a child process:
  the Gradle daemon forwards our stdout to the client, but a grandchild on
  `inheritIO` writes where nothing sees it, and the line silently disappears
- The standalone war is built as a separate `i2psnark-standalone.war`;
  Ant mutates the regular `build/i2psnark.war` in place (`zip update`)
- The standalone fat jar merges with `duplicates=EXCLUDE` (first entry
  wins); Ant's `jar` task defaults to keeping duplicates
- `Base-Revision` is `git` in the fat jar manifest (Ant uses the workspace
  revision; the Gradle `getWorkspaceVersion()` is a placeholder)

## Notes

- Tests are not wired into the task graph for update builds (they must be run explicitly with `./gradlew test`)
- The canonical test runner is `ant test` or `tools/scripts/run-tests.sh`
- Build output destination is set once, by the `gradle.beforeProject` hook in `settings.gradle`, to `${java.io.tmpdir}/build-i2p/gradle/<project>` — the ant build's `${build.root}`. Keep it there: a `buildDir` in a build script wins over the hook for that project, and the two path schemes drifting apart is how the root project used to land at `gradle/` while every module landed at `gradle/<module>`.
- Per-platform installer staging lives under `${java.io.tmpdir}/build-i2p/pkg-installer/`; IzPack work files under `${java.io.tmpdir}/build-i2p/gradle/izpack/`; launch4j work under `${java.io.tmpdir}/build-i2p/gradle/launch4j/`
- Gradle hardcodes its own reports to `<rootDir>/build/reports` no matter what the root project's `buildDir` is. The HTML problems report is switched off in `gradle.properties` (`org.gradle.problems.report=false`) — warnings are on the console with `--warning-mode all` — and the configuration-cache report, written only when a build fails, is removed by `./gradlew distclean`
