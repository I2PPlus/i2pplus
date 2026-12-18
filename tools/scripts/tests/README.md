# tools/scripts/tests/

Validation and testing scripts for I2P+ builds.

## Unit tests

| Command                           | Description                                                    |
| --------------------------------- | -------------------------------------------------------------- |
| `ant test`                        | Run all unit tests (12 suites, see below)                      |
| `ant testJbigi`                   | Benchmark native vs pure Java BigInteger performance           |
| `tools/scripts/run-tests.sh`      | The test entry point — dep downloads, build order, HTML report |
| `tools/scripts/run-tests.sh core` | One suite only (`router`, `js`, … — see `--help`)              |

`run-tests.sh` with no suite argument runs everything: the 12 JUnit suites — Core,
MiniStreaming, Streaming, Router, I2PTunnel, Addressbook, RouterConsole, I2PSnark,
Susimail, SAM, Pack200 and JRobin — then the node JS harness. Each name above is also
a suite argument; an unknown name is an error, not a full run.

`ant test` auto-downloads test dependencies (JUnit, Hamcrest, Mockito, Scala) to `tools/test/` on first run via `tools/scripts/ensure-testdeps.sh`. The build compiles to Java 8 bytecode, so any newer JDK can run Ant; the extra prerequisite for the wrapper is `python3` with `markdown-it-py`, used to render the HTML report. The test JVM ant forks is Java 8, so a test may not use APIs or providers newer than that.

An HTML report is generated at `dist/test-report.html` after each run. Report includes per-module pass/fail counts, timing, and failure traces, plus a filter box and sortable columns from the `tools/test/test-report.js` the generator inlines. The JS harness itself is documented in `tools/test/README.md`.

## Certificate checks

- **`checkcerts.sh`** — Validate all bundled `.crt` certificate files. Checks expiration, key size, and signature type. Requires `openssl` or `certtool`.

- **`checkremotecerts.sh`** — Connect to I2P reseed hosts over HTTPS and validate their SSL certificates against bundled certs and fingerprints. Requires `gnutls-cli` or `openssl`. Detects Tor and uses `torsocks` if available.

## Source checks

- **`checkpackagelists.sh`** — Keep the offline javadoc link inventories under `installer/resources/package-lists/` in step with the doc URLs in `build.properties` and the `<link offline>` elements in the build files. Every link names a property and a list that exist, every list is named by some link, no list carries a blank, duplicate or malformed line, every package our sources import from a linked doc family is covered by some list, and the `junitdocs.url` pin matches the junit jar in `tools/test/junit/`. `--online` also fetches every entry at its href, asking three times with a browser's user agent before it believes a refusal: a 404 or 410 is a finding, since that is a list naming a package its site dropped, while any other answer is reported as the site refusing the check unless the site's own root is unreachable too. `--skip-online <list>` leaves one list's entries unfetched — CI uses it for the wrapper javadoc host, which answers the runner 403 for every page.
- **`checkappimagetool.sh`** — Pin how `tools/appimage/download-appimagetool.sh` resolves the newest appimagetool release. The API body, the releases web page and the tag pinned in `tools/appimage/appimagetool-version.txt` are driven against fixtures with no network, so a spent API quota, a dead API and a full outage each still name a tag and install it, the rolling `continuous` build is never chosen, and a pinned tag below the floor stops the build. `--online` also asks the real API and the real page.
- **`checkpo.sh`** — Run `msgfmt --check-format` on all `.po` translation files.

- **`checkscripts.sh`** — Run `sh -n` syntax check on all project shell scripts. Optionally checks for bashisms with `checkbashisms`.

- **`checkutf8.sh`** — Validate UTF-8 encoding across locale files, Java, and Scala sources. Also checks that getopt properties files use ISO-8859-1.

- **`checkxml.sh`** — Validate XML and HTML files using `xmllint`. Note: HTML mode does not return error codes; review output for errors.

## Package checks

- **`checkservicepackage.sh <artifact>`** — Hold one built `.deb`, `.rpm` or `.pkg.tar.zst` to the layout the service package promises: the payload files with their modes and owners, the unit naming only files that exist, the scriptlets and the helpers spliced into them, the wrapper paths with no `$INSTALL_PATH` left in them, the config file each package manager is told to protect, and the archive shape each package manager reads. 102 checks for the deb and the rpm, 107 for the arch package. Static: it unpacks the artifact and runs the hooks against a fake root, so it needs no package manager and installs nothing.

- **`pkginstall-test.sh [deb|rpm|arch] [--keep] [--image fmt=img]`** — Install the built artifacts for real, one container per format: `debian:trixie-slim` for the deb, `fedora:42` for the rpm, `archlinux:latest` for the arch package. What only a package manager can prove: that dpkg, rpm and pacman each accept the package and run their scriptlets with their own arguments, that the dependency names resolve on that distribution, that the wrapper finds `libwrapper.so` and the JVM survives bootstrap, and the acid test — the router comes up as the service account the package created and the console answers on `127.0.0.1:7657` inside the container. Then that a removal leaves nothing of the package and keeps the state, that a fresh install over a foreign I2P tree is refused, and that an earlier version in `dist/` updates in place: the router run on the old package, its `router.config`, its identity and a hand-edited `wrapper.config` carried across the update intact. Needs a docker daemon; everything it writes goes under `/tmp/opencode/pkgtest`. 40 checks per format, and the update checks are skipped when `dist/` holds only one build of a format.

## Container checks

- **`checkdockerconfig.sh`** — Exercise the config-override helpers in `docker/rootfs/startapp.sh` against a fake install in a temp directory. Pins that `EXTERNAL_PORT` and `IP_ADDR` reach the config directory the router reads, not only the base-directory template the router copies on the first start of an empty volume, that a key the file lacks is appended, that a missing file is reported and not created, and that the script stays Bourne-compatible for busybox ash.

## Performance

- **`benchmark.sh`** — Run JMH benchmarks on I2P+. Optionally loads the jbigi native library. Pass `-h` to see JMH options.

- **`testjbigi.sh`** — Test each `libjbigi-linux-*.so` native library by symlinking and running CPUID/NativeBigInteger checks. Requires a built `i2p.jar`.

- **`ant testJbigi`** — Benchmark `NativeBigInteger` (JNI/GMP) vs `BigInteger` (pure Java) at 256-bit (X25519) and 2048-bit (ElGamal) sizes. Tests modPow, modPowCT, and modInverse.
