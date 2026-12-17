# The Debian Package

`ant buildDeb` builds one `Architecture: all` package, `dist/i2p_<version>_all.deb`,
that installs the router as a **system service**: supervised by the Java Service
Wrapper, started at install time, and enabled so it comes back after a reboot.
Installing the package is the whole install - no launcher has to be run afterwards,
and `i2prouter-nowrapper` is not part of it.

The package carries the Linux wrapper natives for amd64 and arm64 and nothing for
any other platform. It depends on `default-jre-headless (>= 1.8)` and `adduser`.

## Build and check

```bash
ant buildDeb             # stage the linux payload, rewire, build, and check
```

`buildDeb` stages the payload through `preppkg-linux-only` - the tree with
`lib/wrapper.jar` and `lib/jbigi.jar` in it, which a package payload has to have -
then runs `tools/scripts/tests/checkservicepackage.sh` on the artifact it just
built and exits non-zero if any check fails, so a broken package is never shipped.
Run the checker directly against an existing `.deb` to see the full list:

```bash
tools/scripts/tests/checkservicepackage.sh dist/i2p_<version>_all.deb
```

It unpacks the package, checks the control file, the unit, the modes, the
ownership, and the payload contents, and it extracts the helper functions the
maintainer scripts keep between marker comments so the wrapper pick and the
existing-install check are exercised against a fake root. The same 93 checks run
against the `.rpm` and the Arch package, read out of each format's own metadata.

## The same service in three formats

`ant buildRpm` and `ant buildArch` build the same install for Fedora/RHEL/openSUSE
and for Arch - see [RPM.md](RPM.md) and [ARCH.md](ARCH.md). All three start from
one staged payload and all three do the same eight things to it, so the eight live
in `tools/scripts/pkg-common.sh` and the layout, the launcher, the systemd unit and
the mode rules are stated once. The install-time work - the existing-install check,
the service account, the state directories, the wrapper pick, the enable and start -
is one file of shell functions,
`installer/resources/platform-specific/common/service-helpers.sh`, spliced into
every scriptlet and hook at build time, because a package manager runs a scriptlet
before the payload is on disk and the scriptlet cannot source a file out of it.

## Where the pieces come from

| Source                                                              | Installed as                                       |
| ------------------------------------------------------------------- | -------------------------------------------------- |
| `installer/resources/platform-specific/common/i2prouter`            | `/usr/share/i2p/i2prouter`                         |
| `installer/resources/platform-specific/common/service-helpers.sh`   | spliced into the maintainer scripts, not installed |
| `installer/resources/platform-specific/debian/control.in`           | `DEBIAN/control`                                   |
| `installer/resources/platform-specific/debian/{pre,post,pr,po}strm` | `DEBIAN/` maintainer scripts                       |
| `installer/resources/platform-specific/unix/i2prouter.service`      | `/lib/systemd/system/i2p.service`                  |
| `installer/resources/platform-specific/unix/man/`                   | `/usr/share/man/[<lang>/]man1/`                    |
| the staged payload (`pkg-temp`)                                     | `/usr/share/i2p/`                                  |

`tools/scripts/build-deb.sh` fills in the `@I2P_PREFIX@`, `@I2P_DATA@`,
`@I2P_LOGS@`, `@I2P_USER@`, `@VERSION@` and `@PACKAGER@` placeholders in each of
those files, with `substitute_pkg_paths` in `tools/scripts/pkg-common.sh`. The four
paths are stated once in that file, and every generated file resolves its own from
them, so changing the layout is a one-line change.

## File layout

| Path                               | What it is                                                        |
| ---------------------------------- | ----------------------------------------------------------------- |
| `/usr/share/i2p`                   | the install tree: jars, webapps, `wrapper.config`, geoip, eepsite |
| `/usr/share/i2p/config`            | symlink to `/var/lib/i2p`                                         |
| `/usr/share/i2p/logs`              | symlink to `/var/log/i2p`                                         |
| `/usr/share/i2p/i2psvc`            | the wrapper launcher, copied here at install time                 |
| `/usr/share/i2p/lib/libwrapper.so` | the wrapper's native library, copied here at install time         |
| `/usr/bin/i2prouter`               | `exec /usr/share/i2p/i2prouter "$@"`                              |
| `/lib/systemd/system/i2p.service`  | `Type=forking`, `User=i2psvc`, `PIDFile=/var/lib/i2p/run/i2p.pid` |
| `/var/lib/i2p`                     | the config dir: keys, `router.config`, tunnels, `run/`            |
| `/var/log/i2p`                     | the router's `log-router-*.txt` and `wrapper.log`                 |

The install tree is read-only in practice: `wrapper.config` passes
`-Di2p.dir.base=/usr/share/i2p` and `-Di2p.dir.config=/var/lib/i2p`, because
`I2PAppContext` otherwise resolves the base to the JVM's working directory and the
config to the base, and a router started from `/usr/share/i2p` would try to write
its keys and logs into the install tree.

## Service account and permissions

The service runs as `i2psvc:i2psvc`, a system account with no login shell, created
by `preinst`. `preinst` also creates `/var/lib/i2p` (mode `700`, it holds the
router's keys), `/var/log/i2p` (`750`, so an operator can read the logs without
being root) and `/var/lib/i2p/run` (`700`), and owns only those three directories -
an upgrade never rewrites the ownership of a router's whole home.

Everything in the install tree is normalized to `755` directories and `644` files,
world-readable, because the service user is not in group `root`. The launchers
`eepget`, `eephead`, `graceful_update`, `hostping`, `i2ping` and `i2prouter` stay
`755`.

## The launcher

`/usr/share/i2p/i2prouter` is a service control script, not the generic 2,100-line
`i2prouter` the tarball and the IzPack installer ship. That script carries the
macOS, FreeBSD, OpenBSD, Solaris and HP-UX branches, the launchd and upstart
paths, the portable-install options, and the `%INSTALL_PATH`, `%USER_HOME` and
`%SYSTEM_java_io_tmpdir` placeholders the IzPack unpacker replaces - none of which
can run in a package, and which no package manager substitutes. The service script
names the three directories directly and implements `start`, `stop`, `restart`,
`status`, `console` and `graceful`. The deb, the rpm and the Arch package all
install this one script.

It treats a stale pid file as stale: the pid only counts as the router when
`/proc/<pid>/cmdline` names this `wrapper.config`, so a recycled pid is not
reported as running and the pid file is removed.

## Wrapper placement

The package is `Architecture: all`, so the architecture is only known at install
time. `postinst` picks the `lib/wrapper` subdirectory for the host (`linux64` for
amd64, `linux64-armv8` for arm64) and copies `i2psvc*` to the install root and
`libwrapper*` to `lib/`, the two places the wrapper looks. This is the same pick
`postinstall.sh` makes for the tarball and the IzPack installer. A host with no
matching build gets a warning and an unsupervised start rather than a failed
install.

## What the payload leaves out

The staged payload is the cross-platform tree every package format starts from, so
`buildDeb` removes what only another platform or another install method would use:
`i2p.exe`, `*.bat`, `*.ps1` and `README-Windows.md`; `*.command`,
`net.i2p.router.plist.template` and `Start I2P Router.app`; the
`win64`, `macosx`, `macosx-arm64`, `freebsd64` and `solaris` wrapper natives; and
`postinstall.sh`, `uninstall-i2p.sh`, `osid` and `runplain.sh`, whose work
`preinst` and `postinst` do differently. The `man/` directory moves out of the
install tree into Debian layout, and the `i2prouter-nowrapper` pages go with it.

## Installing over an existing I2P

One host runs one router: it holds the console port and the peer ports, so a second
router cannot bind them. On a fresh install, `preinst` looks for an I2P systemd
unit, an `/etc/init.d/i2p` script, an install tree in `/usr/share/i2p` that dpkg
has no record of, and a running router, and aborts with the list and a pointer to
the existing install's own uninstaller. An upgrade or a reinstall of this package
is not checked - the unit and the tree it finds are this package's own. To install
over a foreign install deliberately:

```bash
I2P_ALLOW_EXISTING=1 dpkg -i dist/i2p_<version>_all.deb
```

## After installing

```bash
systemctl status i2p.service
journalctl -u i2p.service
tail -f /var/log/i2p/wrapper.log
i2prouter status
```

The router console is at `http://127.0.0.1:7657/`. `prerm` stops and disables the
service before the files go away; `postrm` reloads systemd, and on `purge` removes
`/var/lib/i2p`, `/var/log/i2p` and the account. A plain `remove` keeps them - the
keys and the router identity belong to the operator, not to the package.
