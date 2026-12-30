# tools/scripts/tests/

Validation and testing scripts for I2P+ builds. Every test script in this tree
lives here — a checker's own fixtures are `<subject>-test.<ext>` beside the checker
they test, so a script and its self-test are never more than one directory apart.
Scripts under `tools/scripts/` are named the same way when they are tests of
something that lives there.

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

## Self-tests of the tooling

Each one proves the checker still detects what it claims to, so a checker whose
comparison broke reads as a clean tree no more.

- **`align-md-tables-test.py`** — Fixtures for `../align-md-tables.py`: CJK double-width columns, code spans, escaped pipes, the marker comments that must survive a re-alignment, and `--check` mode.

- **`csrf-audit-test.py`**, **`path-audit-test.py`**, **`ssrf-audit-test.py`**, **`xss-audit-test.py`** — Fixtures for the four security auditors in `../`: a bad/good pair per rule, the baseline file's own parsing, and the report's by-rule table. Each also runs the subject's built-in `--selftest` and fails if that passes while the outer fixtures do not.

- **`javadoc-tools-test.py`** — The gate for the javadoc tooling in `tools/javadoc/scripts/`: the prose scanner's findings including the corruption signatures a broken bulk edit leaves behind, the comment-only diff guard, the forked generator's log counter, the stylesheet and asset copies, and the javadoc scope read out of `build.xml`. `0 failure(s)` is required after any change to a script under that directory.

- **`checktestdeps.sh`** — Self-test for `../ensure-testdeps.sh`, run offline against a local HTTP fixture so the fetch path is exercised without touching Maven Central. The coordinates come from `ensure-testdeps.sh --list`, so a version bump cannot leave it asserting the old ones.

## Certificate checks

- **`checkcerts.sh`** — Validate all bundled `.crt` certificate files. Checks expiration, key size, and signature type. Requires `openssl` or `certtool`.

- **`checkremotecerts.sh`** — Connect to I2P reseed hosts over HTTPS and validate their SSL certificates against bundled certs and fingerprints. Requires `gnutls-cli` or `openssl`. Detects Tor and uses `torsocks` if available.

## Source checks

- **`checkpackagelists.sh`** — Keep the offline javadoc link inventories under `installer/resources/package-lists/` in step with the doc URLs in `build.properties` and the `<link offline>` elements in the build files. Every link names a property and a list that exist, every list is named by some link, no list carries a blank, duplicate or malformed line, every package our sources import from a linked doc family is covered by some list, and the `junitdocs.url` pin matches the junit jar in `tools/test/junit/`. `--online` also fetches every entry at its href, asking three times with a browser's user agent before it believes a refusal: a 404 or 410 is a finding, since that is a list naming a package its site dropped, while any other answer is reported as the site refusing the check unless the site's own root is unreachable too. `--skip-online <list>` leaves one list's entries unfetched — CI uses it for the wrapper javadoc host, which answers the runner 403 for every page.
- **`checkappimagetool.sh`** — Pin how `tools/appimage/download-appimagetool.sh` resolves the newest appimagetool release. The API body, the releases web page and the tag pinned in `tools/appimage/appimagetool-version.txt` are driven against fixtures with no network, so a spent API quota, a dead API and a full outage each still name a tag and install it, the rolling `continuous` build is never chosen, and a pinned tag below the floor stops the build. `--online` also asks the real API and the real page.
- **`checkjdk.sh`** — Pin how `tools/jdk/install-jdk.sh` resolves and installs a Temurin JDK when `api.adoptium.net` will not answer — the failure CI hit when Adoptium pulled that API offline. Driven against fixtures with no network: a spent API quota, a dead API and a full outage each still name a JDK and install it, and a version the mirror lacks is reported rather than silently skipped. `--online` also asks the real API.

- **`checkpo.sh`** — Run `msgfmt --check-format` on all `.po` translation files.

- **`checkscripts.sh`** — Run `sh -n` syntax check on all project shell scripts. Optionally checks for bashisms with `checkbashisms`.

- **`checkutf8.sh`** — Validate UTF-8 encoding across locale files, Java, and Scala sources. Also checks that getopt properties files use ISO-8859-1.

- **`checkxml.sh`** — Validate XML and HTML files using `xmllint`. Note: HTML mode does not return error codes; review output for errors.

## Workspace checks

- **`check-runtime-artifacts.sh`** — Fail when router runtime state (`logs/`, `run/`, `PrivateKeys/`, `netDb/`, `peerProfiles/`, `sessionbans/`) is sitting in the source tree: something built an `I2PAppContext` without `i2p.dir.*` set, and the base directory it defaulted to is the one the JVM started in. `--save FILE` before a run and `--baseline FILE` after reports only what that run created, so a leak from a build step is not blamed on a test; `--clean` also removes what the run created, and still exits 1, because cleaning the mess is not a pass. A path git tracks is never a finding — the deb build's `installer/resources/platform-specific/debian` carries a watched name and belongs to the tree.

- **`check-runtime-artifacts-test.sh`** — Its fixtures: a clean tree, each watched name, the prunes, the baseline semantics, `--clean`, and the tracked-path case in a real git tree. 42 cases.

## Package checks

- **`checkservicepackage.sh <artifact>`** — Hold one built `.deb`, `.rpm` or `.pkg.tar.zst` to the layout the service package promises: the payload files with their modes and owners, the unit naming only files that exist, the scriptlets and the helpers spliced into them, the wrapper paths with no `$INSTALL_PATH` left in them, the config file each package manager is told to protect, and the archive shape each package manager reads. 102 checks for the deb and the rpm, 107 for the arch package. Static: it unpacks the artifact and runs the hooks against a fake root, so it needs no package manager and installs nothing.

- **`pkginstall-test.sh [deb|rpm|arch] [--keep] [--image fmt=img]`** — Install the built artifacts for real, one container per format: `debian:trixie-slim` for the deb, `fedora:42` for the rpm, `archlinux:latest` for the arch package. What only a package manager can prove: that dpkg, rpm and pacman each accept the package and run their scriptlets with their own arguments, that the dependency names resolve on that distribution, that the wrapper finds `libwrapper.so` and the JVM survives bootstrap, and the acid test — the router comes up as the service account the package created and the console answers on `127.0.0.1:7657` inside the container. Then that a removal leaves nothing of the package and keeps the state, that a fresh install over a foreign I2P tree is refused, and that an earlier version in `dist/` updates in place: the router run on the old package, its `router.config`, its identity and a hand-edited `wrapper.config` carried across the update intact. Needs a docker daemon; everything it writes goes under `/tmp/opencode/pkgtest`. 40 checks per format, and the update checks are skipped when `dist/` holds only one build of a format.

## Container checks

- **`checkdockerconfig.sh`** — Exercise the config-override helpers in `docker/rootfs/startapp.sh` against a fake install in a temp directory. Pins that `EXTERNAL_PORT` and `IP_ADDR` reach the config directory the router reads, not only the base-directory template the router copies on the first start of an empty volume, that a key the file lacks is appended, that a missing file is reported and not created, and that the script stays Bourne-compatible for busybox ash.

## Start-script checks

- **`i2prouter-test.sh [PATH] [--shellcheck]`** — 92 checks on `installer/resources/platform-specific/unix/i2prouter`, the daemon control script. Hermetic: no router is started, no network is touched, and every artefact is written under a temporary directory. Individual functions are sourced and driven with stub `ps`, `runuser` and pid/status files, and the file is then run as a program — `status` through the real entry point — because both real defects lived in the entry point, where a misordered `runuser` re-exec and a dispatch after an early exit are invisible to the function-level checks. With no argument it checks the source copy; `PATH` checks an installed, already-substituted copy before it is put in place.

## Performance

- **`benchmark.sh`** — Run JMH benchmarks on I2P+. Optionally loads the jbigi native library. Pass `-h` to see JMH options.

- **`testjbigi.sh`** — Test each `libjbigi-linux-*.so` native library by symlinking and running CPUID/NativeBigInteger checks. Requires a built `i2p.jar`.

- **`ant testJbigi`** — Benchmark `NativeBigInteger` (JNI/GMP) vs `BigInteger` (pure Java) at 256-bit (X25519) and 2048-bit (ElGamal) sizes. Tests modPow, modPowCT, and modInverse.

## Live-router harnesses

These need a running router and a console; none of them is part of `ant test`.

- **`asn-smoke-test.py [--host H] [--port P] [--threshold N] [--verbose] [--dump]`** — Fetch the console `/profiles` page and inspect its Host/Domain column for mangled values — single-character fragments, bare TLDs, and other signs of truncation in the reverse-lookup pipeline. Exits non-zero when the mangled share passes `--threshold`.

- **`streaming-test.sh -d URL [-n retries] [-t timeout] [-v]`** — Drive I2PTunnel HTTP-proxy connectivity to one or more eepsites and report the streaming-layer indicators around each fetch: window growth, RTT, retransmits, and the pool state that explains a stall.

- **`pool-stability-test.py --configdir DIR [-i N] [--interval S] [--auto-tune]`** — Watch tunnel-pool health over many samples and, when asked, move the router's own Tuner PROPs to find the most stable configuration for current network conditions. Reads `router.config` and the console stats; writes only under its own monitor directory.

- **`remote-access-test.sh [-p host:port] [-n retries] [-t timeout] [-v] [-l logdir]`** — eepget connectivity probe with tunnel and network-health log analysis. Local tool, not tracked.
