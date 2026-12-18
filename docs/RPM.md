# The RPM

`ant buildRpm` builds one `noarch` package, `dist/i2p-<version>-<release>.noarch.rpm`,
that installs the router as a **system service**: supervised by the Java Service
Wrapper, started at install time, and enabled so it comes back after a reboot. The
layout, the launcher, the systemd unit, the service account and the wrapper pick are
the same as the Debian package's - read [DEBIAN.md](DEBIAN.md) for those, and this
page for what differs. [ARCH.md](ARCH.md) is the same service package for Arch Linux.

The package carries the Linux wrapper natives for amd64 and arm64 and nothing for
any other platform. It requires `java-headless`, `shadow-utils` and `systemd`.

## Build and check

```bash
ant buildRpm             # stage the linux payload, rewire, build, and check
```

`buildRpm` stages the payload through `preppkg-linux-only`, runs `rpmbuild -bb`
against `installer/resources/platform-specific/rpm/i2p.spec.in`, and then runs the
same checks `buildDeb` runs, reading them out of the rpm header instead of a
deb archive:

```bash
tools/scripts/tests/checkservicepackage.sh dist/i2p-<version>.noarch.rpm
```

The scriptlets are not files in an rpm, so the checker reads them back out of the
header (`%{PREIN}`, `%{POSTIN}`, `%{PREUN}`, `%{POSTUN}`) before it parses and
exercises them. The runtime half - installing the rpm in a Fedora container, running
the router there, removing it and updating an earlier version in place - is
`tools/scripts/tests/pkginstall-test.sh rpm`, described in
[DEBIAN.md](DEBIAN.md#build-and-check).

## What differs from the .deb

|                           | Debian                               | RPM                                         |
| ------------------------- | ------------------------------------ | ------------------------------------------- |
| unit path                 | `/lib/systemd/system/i2p.service`    | `/usr/lib/systemd/system/i2p.service`       |
| scriptlets                | four files in `DEBIAN/`              | one spec section each, stored in the header |
| "already installed" probe | `/var/lib/dpkg/info/i2p.list`        | `rpm -q i2p`                                |
| removing the state        | `dpkg --purge` removes it            | `rpm -e` keeps it; there is no purge        |
| config file               | one conffile, dpkg prompts           | one `%config(noreplace)`, rpm never asks    |
| wrapper the hook placed   | `postrm` removes it, remove or purge | `%postun` removes it on erase               |
| version                   | `2.14.1-17+`                         | `Version: 2.14.1`, `Release: 17_`           |

rpm's `Version` and `Release` are separate fields and neither may hold a `-`, so
the tree's `full.version` splits at its first `-` and anything rpm will not accept
in either field becomes `_`.

`%pre` runs for an install and an upgrade alike, so it asks rpm which one this is
before refusing a host that already has an I2P service or install tree. `%preun`
gets `0` on an erase and a higher number on an upgrade, so only an erase takes the
unit away. `rpm -Uvh` of a newer version updates in place and leaves `/var/lib/i2p`
alone; `rpm -ivh` would keep both versions owning one tree, which is not what the
pages tell anyone to type.

`wrapper.config` is the one packaged file the operator edits, so the spec marks it
`%config(noreplace)`. rpm does not prompt: an upgrade that ships a different
default keeps the edited file where it is and writes the new default beside it as
`wrapper.config.rpmnew`, and erasing a package whose copy was edited saves it as
`wrapper.config.rpmsave` rather than deleting it. Everything else in the install
tree is replaced outright, which is the right treatment - the router's config, keys
and identity are in `/var/lib/i2p`, not in the tree.

The first upgrade to this release goes through without a word, whatever the local
copy holds: the release before it declared no config file, so rpm has no recorded
digest to compare against, keeps the file on disk, and writes the incoming copy
beside it as `wrapper.config.rpmnew` only when that copy differs from the one it
already shipped. The .deb asks a question at exactly this point - see
[DEBIAN.md](DEBIAN.md#upgrading).

rpm has no purge. Erasing keeps `/var/lib/i2p` and `/var/log/i2p` - the keys and
the router identity belong to the operator - and the state directories are
`%ghost`, recorded in the header so `rpm -V` can verify them but never shipped and
never removed by rpm itself. To take the state with the package:

```bash
rpm -e i2p && rm -rf /var/lib/i2p /var/log/i2p
```

## Building an rpm on a Debian host

The build needs `rpmbuild` and `rpm` - the `rpm` package on Debian/Ubuntu,
`rpm-build` on Fedora, RHEL and openSUSE. rpm 6.1's macros file sources the build
directory's env file at the top of every build section and never writes it, so
every section dies on that line before its own body runs; the spec gives the
section a body that creates the file when it is missing, which is a no-op on an rpm
that writes it correctly.

The package is `noarch` because the router is Java, and it carries the wrapper's
`i2psvc` launcher and JNI library, which are ELF for each architecture the wrapper
ships one for. rpm reads an ELF file in a noarch package as a mistake and stops the
build, so the spec turns that one check off; the install scriptlet picks the right
native for the host.

## Installing

```bash
rpm -Uvh dist/i2p-<version>.noarch.rpm
systemctl status i2p.service
journalctl -u i2p.service
i2prouter status
```

The router console is at `http://127.0.0.1:7657/`. To install over a foreign I2P
install deliberately:

```bash
I2P_ALLOW_EXISTING=1 rpm -Uvh dist/i2p-<version>.noarch.rpm
```
