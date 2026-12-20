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
ownership, the payload contents and the paths the wrapper resolves for itself, and
it extracts the helper functions the maintainer scripts keep between marker
comments so the wrapper pick and the existing-install check are exercised against a
fake root. The same checks run against the `.rpm` and the Arch package, read
out of each format's own metadata.

What only a package manager can prove is not in that checker.
`tools/scripts/tests/pkginstall-test.sh` installs each built artifact in a
container of its own distribution - Debian for the deb, Fedora for the rpm, Arch for
the Arch package - and runs the router there: the console answering on
`127.0.0.1:7657`, the removal leaving no launcher and no empty directory, the state
surviving, and an earlier version updating in place with the operator's
`wrapper.config` edit intact.

## The same service in three formats

`ant buildRpm` and `ant buildArch` build the same install for Fedora/RHEL/openSUSE
and for Arch - see [RPM.md](RPM.md) and [ARCH.md](ARCH.md). All three start from
one staged payload and all three shape it the same way, so that shaping lives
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
them, so changing the layout is a one-line change. It also writes
`DEBIAN/conffiles`, the one-line list of packaged files dpkg is to treat as
configuration - see [Upgrading](#upgrading).

## File layout

| Path                               | What it is                                                        |
| ---------------------------------- | ----------------------------------------------------------------- |
| `/usr/share/i2p`                   | the install tree: jars, webapps, `wrapper.config`, geoip, eepsite |
| `/usr/share/i2p/i2psvc`            | the wrapper launcher, copied here at install time                 |
| `/usr/share/i2p/lib/libwrapper.so` | the wrapper's native library, copied here at install time         |
| `/usr/bin/i2prouter`               | `exec /usr/share/i2p/i2prouter "$@"`                              |
| `/lib/systemd/system/i2p.service`  | `Type=forking`, `User=i2psvc`, `Restart=always`, `PIDFile=/var/lib/i2p/run/i2p.pid` |
| `/var/lib/i2p`                     | the config dir: keys, `router.config`, tunnels, `run/`            |
| `/var/lib/i2p/logs`                | symlink to `/var/log/i2p`, made by the install hook               |
| `/var/log/i2p`                     | the router's `log-router-*.txt` and `wrapper.log`                 |

The install tree belongs to root and holds no pointer into the two writable
directories. `i2psvc` has write access to it, through an access entry the install
hook puts there, so a console update *can* extract over the router's own jars -
whether it does is a separate switch, see [Service account and
permissions](#service-account-and-permissions).
`wrapper.config` passes `-Di2p.dir.base=/usr/share/i2p` and
`-Di2p.dir.config=/var/lib/i2p`, because `I2PAppContext` otherwise resolves the
base to the JVM's working directory and the config to the base. A `logs` entry in
the install tree answers that question for the router itself as well:
`WorkingDir` reads one as the mark of a pre-0.9 install that keeps its data
beside the program, and on that path the router writes `router.config`, its keys,
its identity and its cache into `/usr/share/i2p`, where the service user cannot
write them. It comes up, answers on the console port, and builds a fresh router
identity on every start.

The wrapper reads paths of its own out of that file, so the packager rewrites them
as well. The `wrapper.config` in the payload is the IzPack template: it spells the
install directory as `$INSTALL_PATH`, which the IzPack installer substitutes and
the wrapper never does - it reads the value as a path relative to itself, so the
library path resolves to `/usr/share/i2p/$INSTALL_PATH/lib`, `libwrapper.so` is
never found, and the JVM dies at bootstrap on a package that installed cleanly and
answers on no port.

All three packagers substitute `/usr/share/i2p` into `wrapper.java.classpath`,
`wrapper.java.library.path` and `wrapper.logfile`, and send the log to
`/var/log/i2p`, where the service user can write it. The library paths naming the
wrapper natives the payload does not carry are dropped, and what is left is
renumbered: the wrapper reads its numbered keys as one sequence and stops at a gap.

## Service account and permissions

The service runs as `i2psvc:i2psvc`, a system account with no login shell, created
by `preinst`. `preinst` also creates `/var/lib/i2p` (mode `700`, it holds the
router's keys), `/var/log/i2p` (`750`, so an operator can read the logs without
being root) and `/var/lib/i2p/run` (`700`), and owns only those three directories -
an upgrade never rewrites the ownership of a router's whole home.

Everything in the payload is normalized before it is recorded, because the umask
of whoever ran the build is not the target's. Outside the install tree that means
`755` directories and `644` files, world-readable. Inside `/usr/share/i2p` the
group bits are open one step further - `2775` directories, `664` files, and `775`
for the launchers `eepget`, `eephead`, `graceful_update`, `hostping`, `i2ping` and
`i2prouter` - because an access entry's mask is stored in the mode's group bits,
so opening them here is what keeps a recorded mode from moving later.

On top of those modes, `postinst` gives `i2psvc` an access entry on the whole tree,
and a default entry on every directory in it, so the router *can* write its own
install directory. An entry, not a `chgrp`: all three package managers record and
verify the owner, group and mode of every path (`dpkg -V`, `rpm -V`, `pacman -Qkk`),
and none of them can record a group whose id is only chosen when the account is
created, so a group change would have every verify report the whole tree as
modified for as long as the router is installed. An entry is not part of that
record, and with the group bits already `rwx` it cannot change the mode either. The
default entry is what covers a jar an update replaces - a new file in a directory
holding one inherits it. `acl` is a package dependency in all three formats for
that reason. The entry is re-applied on every install and upgrade, since an upgrade
replaces the directories' entries along with the files.

rpm goes one step further than the other two: it reports a mode difference for any
packaged path that merely *carries* an ACL, even when the mode bits are exactly what
the header records. Measured with rpm 6.1 on Fedora 42, adding `u:i2psvc:rw-` to a
`0664` jar, mask and mode unchanged, verifies as `.M.......`. So the spec marks the
install tree `%verify(not mode)`: rpm still compares size, digest, link target, owner
and group there, and still compares modes everywhere else. `dpkg -V` and
`pacman -Qkk` need nothing of the kind.

One thing is written into that tree in the normal course of running: `libjbigi.so`
and `libjcpuid.so`. The router extracts them from `jbigi.jar` to a temporary file,
loads them from there, and then copies them beside the program, so the next start
finds them on `wrapper.java.library.path.1` and never extracts again. Neither name is
in the archive, so the removal hook takes them back along with the launcher and the
wrapper library the install hook placed, and the install tree is gone when the
package is.

Being able to write the tree is not the same as being told to. The payload also
leaves `/usr/share/i2p/package-install` there, and the router reads that marker and
leaves updating to the package manager: a package upgrade replaces the same jars a
console update writes and has no way to know an update got there first. So the
console on a package install shows "Updates will be dispatched via your package
manager" and fetches nothing, exactly as before. An operator who wants the console
to update the router itself sets, in `/var/lib/i2p/router.config`:

```
router.updateFromConsole=true
```

That is the router's own file, so it survives every upgrade (the line is `key=value`
with no spaces, as every other line in that file is written), and the console then
offers the update policy selector and the update check again - download, verify,
restart, extract - the same sequence a tarball install runs, with no root involved.
The marker is a file rather than a setting because the config directory is created
on first run, so a package cannot pre-set anything in it, and a system property on
the wrapper command line would outrank whatever the operator later writes in
`router.config`.

The two state directories are created after that pass, so every directory above
them is set `755` as well: the archive records the modes it carries and pacman
applies them to the host, so a `007` build umask would record the machine's `/var`
as `0770 root:root` and leave the service user no walk to its own data directory.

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
install. The two copies the hook makes are not in the payload, so the removal hook
takes them with it: `postrm` on `remove` and on `purge`, `%postun` when the rpm is
erased, and `post_remove` for pacman. Without that, a removal leaves a root-owned
580 KB launcher and a shared library in an install tree the package manager has
just emptied. All three take the payload off before the removal hook runs, so the
pick is also the last thing holding `lib/` and the install root up: dpkg removes
those directories after the hook, rpm and pacman have tried and left them, so the
hook takes them once they are empty - and a tree the operator has left a file in
stays. For the .deb that is the ordinary case rather than the exception, because
`dpkg -r` leaves the `wrapper.config` conffile behind and `dpkg --purge` is what
empties the tree.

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

## Upgrading

`dpkg -i` of a newer version updates in place: `prerm` runs with `upgrade`, the new
files go in over the old, and `postinst` re-places the wrapper pick and brings the
service back up. Nothing in `/var/lib/i2p` is touched - `router.config`, the keys,
the router identity, the address book and the tunnel definitions all live there,
and only `--purge` takes them.

`wrapper.config` is the one packaged file the operator edits, so the package
declares it a conffile and dpkg treats it the way it treats any conffile. An
upgrade that ships the same bytes leaves a local edit where it is and says
nothing. An upgrade that ships a different default replaces an untouched copy
silently, printing `Installing new version of config file`, and asks when the
copy on disk was edited as well:

```
Configuration file '/usr/share/i2p/wrapper.config'
 ==> File on system created by you or by a script.
 ==> File also in package provided by package maintainer.
   What would you like to do about it ?  Your options are:
    Y or I  : install the package maintainer's version
    N or O  : keep your currently-installed version
      D     : show the differences between the versions
      Z     : start a shell to examine the situation
 The default action is to keep your current version.
*** wrapper.config (Y/I/N/O/D/Z) [default=N] ?
```

`N`, the default, keeps the edited file and leaves the packaged copy beside it;
`Y` installs the packaged copy and saves the edited one as
`wrapper.config.dpkg-old`. `DEBIAN_FRONTEND=noninteractive` does not silence the
question: with no terminal to ask on, dpkg stops at it with `end of file on stdin
at conffile prompt` and leaves the package unpacked but unconfigured - `dpkg -l
i2p` reads `iU`, and the router is not running until the configure finishes. A
scripted upgrade says what to answer instead:

```bash
dpkg -i --force-confdef dist/i2p_<version>_all.deb   # the default: keep the local file
dpkg -i --force-confold dist/i2p_<version>_all.deb   # keep the local file
dpkg -i --force-confnew dist/i2p_<version>_all.deb   # take the packaged one
```

The first upgrade to this release asks that question only of a host that has
edited the file. The release before it declared no conffile, so dpkg has no
older digest to compare against and decides from the file on disk alone: an
untouched copy configures cleanly, an edited one is "created by you or by a
script" and is asked about. The rpm and the Arch package ask nothing at that
point - see [RPM.md](RPM.md) and [ARCH.md](ARCH.md).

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
keys and the router identity belong to the operator, not to the package. The same
rule covers `wrapper.config`: `dpkg -r` leaves it in `/usr/share/i2p` because it is
a conffile, and `dpkg --purge` is what takes it.
