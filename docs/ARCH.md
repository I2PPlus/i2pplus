# The Arch Package

`ant buildArch` builds one `any`-architecture package,
`dist/i2p-<pkgver>-1-any.pkg.tar.zst`, that installs the router as a **system
service**: supervised by the Java Service Wrapper, started at install time, and
enabled so it comes back after a reboot. The layout, the launcher, the systemd
unit, the service account and the wrapper pick are the same as the Debian
package's - read [DEBIAN.md](DEBIAN.md) for those, and this page for what differs.
[RPM.md](RPM.md) is the same service package for Fedora, RHEL and openSUSE.

The package carries the Linux wrapper natives for amd64 and arm64 and nothing for
any other platform. It depends on `java-runtime-headless`, `shadow` and `systemd`.

## Build and check

```bash
ant buildArch            # stage the linux payload, rewire, build, and check
```

An Arch package is a tar with two metadata members, so the build needs `tar` and a
compressor (`zstd`, or `gzip` if it is missing) and nothing else. `makepkg` is not
used: its `PKGBUILD` would download and rebuild a payload this build has already
staged. The same 93 checks `buildDeb` and `buildRpm` run are run against the
archive:

```bash
tools/scripts/tests/checkservicepackage.sh dist/i2p-<pkgver>-1-any.pkg.tar.zst
```

The archive is written with `--owner=root --group=root`, and with `--mtime` and
`--sort=name` so two builds of one tree produce one file.

## What differs from the .deb

|                           | Debian                            | Arch                                      |
| ------------------------- | --------------------------------- | ----------------------------------------- |
| unit path                 | `/lib/systemd/system/i2p.service` | `/usr/lib/systemd/system/i2p.service`     |
| install hooks             | four files in `DEBIAN/`           | one `.INSTALL` file holding six functions |
| metadata                  | `DEBIAN/control`                  | `.PKGINFO`                                |
| "already installed" probe | `/var/lib/dpkg/info/i2p.list`     | `/var/lib/pacman/local/i2p-*`             |
| removing the state        | `dpkg --purge` removes it         | `pacman -R` keeps it; there is no purge   |
| version                   | `2.14.1-17+`                      | `2.14.1_17+-1`                            |

pacman has one hook file, so `installer/resources/platform-specific/arch/INSTALL.in`
defines `pre_install`, `post_install`, `pre_upgrade`, `post_upgrade`, `pre_remove`
and `post_remove` in it. An upgrade runs the `_upgrade` pair, which is why it is
defined: with only the `_install` hooks, an upgrade would neither stop the running
router nor re-place the wrapper's natives. The shared service helpers are spliced
into the same file above the hooks, because pacman runs a hook before the payload
is on disk.

Arch's `pkgver` may hold alphanumerics and `. @ _ + -`, and `pkgver` and `pkgrel`
are joined with a `-`, so the `-` that separates the tree's build number becomes
`_`: `2.14.1-17+` becomes `2.14.1_17+-1`.

pacman has no purge. Removing the package keeps `/var/lib/i2p` and `/var/log/i2p` -
the keys and the router identity belong to the operator. To take the state with the
package:

```bash
pacman -Rns i2p && rm -rf /var/lib/i2p /var/log/i2p
```

## No .MTREE

`makepkg` writes a third member, `.MTREE`, that `pacman -Qkk` uses to verify every
installed file's mode, size and digest. This build does not write one, so
`pacman -Qkk i2p` reports `no mtree provided` and falls back to the file list. The
package checks run at build time instead, over the archive itself.

## Installing

```bash
pacman -U dist/i2p-<pkgver>-1-any.pkg.tar.zst
systemctl status i2p.service
journalctl -u i2p.service
i2prouter status
```

The router console is at `http://127.0.0.1:7657/`. To install over a foreign I2P
install deliberately:

```bash
I2P_ALLOW_EXISTING=1 pacman -U dist/i2p-<pkgver>-1-any.pkg.tar.zst
```
