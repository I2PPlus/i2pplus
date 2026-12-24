# JDK install fallback

`install-jdk.sh` installs a Temurin JDK from the Adoptium **GitHub release
assets**, so the CI build does not depend on `api.adoptium.net`.

`actions/setup-java` resolves every Temurin version through that API before it
downloads anything. On 2026-12-24 Adoptium took the API offline as a precaution
during a security incident, both setup steps in `.github/workflows/ant.yml`
answered the outage HTML page where a version was expected, and the build failed
before compiling a line - although the binaries themselves were reachable the
whole time, as release assets on `github.com`.

The workflow now keeps `setup-java` as the primary path (it is cached, it is
maintained, and it handles the platform matrix) with `continue-on-error: true`,
and runs this script when that step's outcome is `failure`.

## Where the tag comes from

In order, first answer wins:

1. `--pin <tag>` - no lookup at all
2. `api.github.com` releases for `adoptium/temurin<major>-binaries`
   (authenticated when `GITHUB_TOKEN` is in the environment)
3. the releases **web page** for the same repository, which GitHub does not rate
   limit the same way
4. the tag pinned in `temurin<major>-version.txt` beside this script - no
   request at all, so an outage of both network sources still builds

Interim and beta tags on those repositories (`jdk27u-2026-11-16-10-25-beta`)
match neither tag form, so they are never installed as a release.

## What is checked before the JDK is trusted

- the tarball's sha256 against the release's own `<asset>.sha256.txt` - a
  mismatch is fatal, a missing checksum is reported and the install continues
- the installed `java -version` against the major that was asked for. The build
  is Java 8 bytecode and the doclet fork under `tools/javadoc` needs 27 or
  newer, so a JDK that reports another major is an error, not a warning

## Pins

| File | Tag | Why this line |
| --- | --- | --- |
| `temurin8-version.txt` | `jdk8u514-b01` | the build JDK: the updater, the installer and every jar are compiled on Temurin 8 |
| `temurin27-version.txt` | `jdk-27.0.1.1+4` | the JDK the doclet fork compiles on; the vendored `jdk.javadoc` source needs 27 or newer |

Stale by design. Bump a file when a newer build is wanted, or when upstream drops
the pinned tag - `bash tools/scripts/tests/checkjdk.sh --online` HEADs both
pinned assets on GitHub and says when one has moved.

## Tests

```bash
bash tools/scripts/tests/checkjdk.sh            # fixtures, no network
bash tools/scripts/tests/checkjdk.sh --online   # also checks the pinned assets exist
```
