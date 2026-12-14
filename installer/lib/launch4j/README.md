# Launch4j (`lib/launch4j/`)

Wraps a JAR in a Windows native EXE. Used here for `dist/i2pinstall.exe` (the IzPack 4
installer jar) and `build/i2p.exe` (the no-wrapper Windows launcher). It is **not** used
for the shipped IzPack 5 exe — see [Not used for the release exe](#not-used-for-the-release-exe).

**Version 3.50** — `launch4j.properties` inside the jar reads `version=3.50` and the jar's
entries are dated 2022-11-15. That is still the newest upstream release: the SourceForge
file list and Maven Central both stop at 3.50 (2022-11-15), and nothing has been published
since. Homebrew deprecated its formula on 2025-09-25 as unsupported.

Upstream: https://launch4j.sourceforge.io/

## What is vendored

| Path                    | What it is                                                         |
| ----------------------- | ------------------------------------------------------------------ |
| `launch4j.jar`          | The compiler and the Ant task (`net.sf.launch4j.ant.Launch4jTask`) |
| `lib/xstream.jar`       | XStream 1.4.21 — reads the config XML. The only dependency carried |
| `bin/ld`, `bin/windres` | GNU binutils 2.26 (Linux x86-64 ELF, stripped) that link the EXE   |
| `head/`                 | PE stubs: `head.o`, `consolehead.o`, `guihead.o`                   |
| `w32api/`               | `crt2.o` and nine static libs (`libkernel32.a`, `libmingw32.a`, …) |

The Swing GUI's dependency closure is deliberately absent (commit `5066e97bb8`, "Remove
unused launch4j dependencies and cruft"), although the jar's `Class-Path` still names it:
commons-beanutils, commons-logging, flatlaf, formsrt, jgoodies-common, jgoodies-forms.
So `java -jar launch4j.jar` with no arguments cannot open the form. The headless paths —
the CLI with a config file, and the Ant task — are unaffected.

There is no `launch4j` shell script, no `manifest/`, no `web/changelog.html` and no
`LICENSE.txt` in this directory; an older revision of this README listed all four.

## How the build calls it

| Build  | Target / task                                  | Config                               |
| ------ | ---------------------------------------------- | ------------------------------------ |
| ant    | `launch4j` — `<taskdef>`, defines the task     | —                                    |
| ant    | `buildexe`                                     | generated: `build/launchi2p.xml`     |
| ant    | `installerexe`                                 | `installer/i2pinstaller.xml`         |
| gradle | `buildexe` / `installerexe` / `installerW4Exe` | generated in `${buildDir}/launch4j/` |

ant drives the `<taskdef>` class in its own JVM; gradle runs the CLI, where the jar's
manifest `Class-Path` resolves `lib/xstream.jar` relative to the jar, so the config reader
is found with no `-cp`. That manifest also lists the six GUI jars this copy does not carry,
and the JVM ignores missing `Class-Path` entries — which is why the CLI still starts.

`installer/i2pinstaller.xml` is the only launch4j config checked in; both builds generate the
launcher config at build time, because the paths inside it have to match the build root. The
launcher's manifest `Class-Path` — the payload jars `i2p.exe` starts — lives in
`installer/launcher-classpath.properties`, which both builds read, so the two cannot drift
apart. Two other configs sat in the tree unread: `09ac61cd42` replaced
`installer/i2pstandalone.xml` with a generated one, and nothing ever read
`installer/lib/izpack/5/i2pinstaller.xml`. Both are deleted.

## Platform gate

`bin/` and `w32api/` are Linux x86-64, and launch4j ships no macOS binaries, so the exe
targets only work on Linux or Windows on an x86-family CPU. ant sets `noExe` from that test
and gradle sets `launcherSupported` from the same one; both skip the target quietly
elsewhere. A macOS build host therefore produces no `i2p.exe` and no IzPack 4 exe.

## Not used for the release exe

`installer5exe` wraps the IzPack 5 jar with IzPack's own `izpack2exe.py`, because a
launch4j-produced EXE cannot be Windows-signed without being corrupted. Both targets write
`dist/i2pinstall.exe`, so whichever runs last wins. See
[../izpack/README.md](../izpack/README.md).

## JDK note

The bundled XStream calls `sun.misc.Unsafe::objectFieldOffset`, which JDK 24+ reports as
terminally deprecated. Upstream has not removed it through 1.4.21, and the warning is
harmless: the wrapped EXE differs only in the PE `TimeDateStamp` launch4j embeds.

Swapping `lib/xstream.jar` is a drop-in. The 1.4.15 → 1.4.21 bump was checked by wrapping the
same config with each jar: the class-load log confirms the newer jar is the one in use, and
the two EXEs came out identical except for 2 bytes of timestamp. launch4j parses the config
through `ConfigPersister`, which already installs an explicit `NoTypePermission`, so the
stricter type defaults of newer XStream releases do not reject our configs.

## Icons

The `<icon>` file becomes the EXE's resource, so launch4j wants a multi-size `.ico`.
`installer/resources/platform-specific/windows/console.ico` and `start.ico` carry 48/32/16;
`uninstall.ico` carries 256/128/64/48/32/24/16 as PNG-compressed entries, and its vector
source is `uninstall.svg` beside it. To rebuild that ladder:

```bash
rsvg-convert -w $s -h $s -o un-$s.png uninstall.svg   # for each of 16 24 32 48 64 128 256
optipng -o2 un-*.png                                  # lossless
```

then pack the PNGs into the ICONDIR entries, keeping the 32-bit depth.

## License

BSD 3-Clause for launch4j itself, MIT for the wrapper stubs under `head/` — Homebrew records
the pair as `BSD-3-Clause AND MIT`. The vendored `LICENSE.txt` files were dropped in
`6a5d040238` and `9935a89b56`; `docs/LICENSES.md` carries the launch4j section, including
XStream, the binutils and the MinGW objects that are linked into the generated EXE.
