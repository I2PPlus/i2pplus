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

An Arch package is a tar with three metadata members, so the build needs `tar`,
`gzip` and one compressor (`zstd`, or `gzip` if it is missing) and nothing else.
`makepkg` is not used: its `PKGBUILD` would download and rebuild a payload this
build has already staged. The same checks `buildDeb` and `buildRpm` run are run
against the archive:

```bash
tools/scripts/tests/checkservicepackage.sh dist/i2p-<pkgver>-1-any.pkg.tar.zst
```

The archive is written with `--owner=root --group=root`, and with `--mtime` and a
sorted member list so two builds of one tree produce one file. pacman also applies
the recorded modes to the host, so every packaged directory outside the two state
directories is recorded `755`: the state directories are created after the mode
pass, and `mkdir -p` builds their parents under the build umask - on a `007` umask
that would record the machine's `/var` as `0770 root:root`, and the service user,
in no group but its own, could no longer walk to its own data directory.

### The shape pacman reads

Three properties of the archive are pacman's requirements rather than style.

- Member names are paths from the filesystem root, with no `./` prefix. An archive
  built from `.` carries the prefix, pacman finds no `.PKGINFO` under it, and calls
  the package corrupted.
- `.MTREE` is the gzip mtree spec pacman answers `pacman -Qkk` from, and the spec it
  builds its record of which files the package owns from. It opens with `#mtree` and
  a `/set` defaults line, and names no entry for the archive root: a root entry
  reads as an empty path, pacman then records no files at all, the removal leaves
  every file on disk, and the next install conflicts with all of them.
- `.PKGINFO`, `.INSTALL` and `.MTREE` are recorded `644`. A `660` carried in from
  the build umask makes pacman's record of the hook file disagree with the file it
  writes, and `pacman -Qkk` reports a permissions mismatch on an untouched install.

The runtime half - installing the package in an Arch container, running the router
there, removing it and updating an earlier version in place - is
`tools/scripts/tests/pkginstall-test.sh arch`, described in
[DEBIAN.md](DEBIAN.md#build-and-check).

## What differs from the .deb

|                           | Debian                               | Arch                                      |
| ------------------------- | ------------------------------------ | ----------------------------------------- |
| unit path                 | `/lib/systemd/system/i2p.service`    | `/usr/lib/systemd/system/i2p.service`     |
| install hooks             | four files in `DEBIAN/`              | one `.INSTALL` file holding six functions |
| metadata                  | `DEBIAN/control`                     | `.PKGINFO`                                |
| "already installed" probe | `/var/lib/dpkg/info/i2p.list`        | `/var/lib/pacman/local/i2p-*`             |
| removing the state        | `dpkg --purge` removes it            | `pacman -R` keeps it; there is no purge   |
| config file               | one conffile, dpkg prompts           | one `.PKGINFO` backup entry, no prompt    |
| wrapper the hook placed   | `postrm` removes it, remove or purge | `post_remove` removes it                  |
| version                   | `2.14.1-17+`                         | `2.14.1_17+-1`                            |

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

`wrapper.config` is the one packaged file the operator edits, so `.PKGINFO` lists it
as a `backup` entry. pacman never prompts about it: an upgrade that ships a
different default keeps the edited file where it is and writes the new default
beside it as `wrapper.config.pacnew`. On removal the choice is a flag rather than a
question - `pacman -R` saves an edited copy as `wrapper.config.pacsave`, while the
`-n` in `pacman -Rns` is `--nosave` and deletes it. Keep the edit with plain `-R`.

The key is `backup`, not `%config`: pacman 7 reports an unknown key in a package
description and ignores the line, so the edit is lost with no warning. Its value is
a path from the filesystem root with no leading slash, the way makepkg writes them,
and pacman matches it against the installed file by that exact spelling.

The first upgrade to this release is the same silent path: pacman takes the incoming
package's backup list as the authority, keeps the edited file where it is, and
writes the incoming copy beside it as `wrapper.config.pacnew`. The .deb asks a
question at exactly this point - see [DEBIAN.md](DEBIAN.md#upgrading).

## Installing

```bash
pacman -U dist/i2p-<pkgver>-1-any.pkg.tar.zst
systemctl status i2p.service
journalctl -u i2p.service
i2prouter status
```

The router console is at `http://127.0.0.1:7657/`. pacman checks file conflicts
before it runs any install hook, so a foreign I2P install under `/usr/share/i2p`
is refused by pacman itself - `i2p: /usr/share/i2p/i2prouter exists in filesystem`
- and the override is pacman's own:

```bash
pacman -U --overwrite '*' dist/i2p-<pkgver>-1-any.pkg.tar.zst
```

`I2P_ALLOW_EXISTING=1` overrides the hook's own check, which is the one that
fires for an install pacman has no files in common with.
