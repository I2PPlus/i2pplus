# I2P+ Headless (Console Mode) Installation

If you have already run `java -jar i2pinstall.exe -console`, the installer
has completed in text mode and executed the `postinstall.sh` script.
Start the router with:

```sh
sh i2prouter start
```

If no X server is running, the browser launch will fail. Use
`lynx http://localhost:7657/` to configure the router via a terminal.

For support, see https://i2pplus.github.io/i2pplus or
https://i2p-irc.stormycloud.org/

## Data directories

I2P+ stores configuration data in the user directory `~/.i2p/` on Linux
and `%LOCALAPPDATA%\I2P\` on Windows. This directory is created on first run.
When run as a Windows service, the config directory is moved to
`%PROGRAMDATA%\i2p` instead (see `service.ps1` in `docs/WINDOWS.md`).
Scratch files are written to the JVM temporary directory.

Inside the data directory, each class of file has a directory of its own:
`PrivateKeys/` (destination keys, their backups and the keystores),
`routerId/` (the router's own identity - its key file and the router
info built from it), `logs/` (the router's rotating logs, the event log,
the ban log and `wrapper.log`), `addressbook/` (the address books and the
naming-service database), `cache/` (regenerable caches, none of it worth
backing up), `feed/` (what the news fetcher downloads), `httpblock/` (the
HTTP server tunnels' blocklists, with a `readme.txt` explaining them) and
`run/` (the pid, status and ping files). The `i2p.dir.*` properties move
any of them; a file named by an absolute path elsewhere stays where its
owner put it.

`routerId/` is the unit to handle: copy it, whole, to another installation
before that installation's first start and it is the same router, same
address; remove it and the router builds itself a new identity on the next
start. Back up `routerId/router.keys.dat`, `PrivateKeys/` and the
`*.config` files - everything else can be rebuilt.

The wrapper's pid, status and log files are named by the `i2prouter` script,
not by the router, so they follow whatever that script says. On the first
start after an upgrade the router rewrites the two directory lines the
shipped script carries and fills in `RUN_AS_USER` with the account it runs
under, leaving everything else in the script - the install and data
directory paths, the JVM options, an account or directory you set yourself -
as you left it. It takes effect on the start after that one.

To relocate these directories (or configure a portable installation), edit
`i2prouter` (Linux) and `wrapper.config.commented` (Linux/Windows) and look
for comments labelled `PORTABLE`; the shipped `wrapper.config` itself is a
minimal copy that refers to the commented version. Do this before running
I2P+ for the first time.

## Running I2P+

| Platform            | Command                      |
| ------------------- | ---------------------------- |
| Linux, BSD, Mac     | `sh i2prouter start`         |
| Windows             | `i2p.exe` or `i2prouter.bat` |
| Without wrapper     | `sh runplain.sh`             |

## Stopping I2P+

| Method      | Command                                                                       |
| ----------- | ----------------------------------------------------------------------------- |
| Graceful    | `sh i2prouter graceful` or the Router Console service page (`/configservice`) |
| Immediate   | `sh i2prouter stop`                                                           |

## Uninstalling

```sh
rm -rf $I2PInstallDir ~/.i2p
```

## Supported JVMs

Java 1.8 or higher is required. Java 17 will become the minimum after the
Jetty 12 migration.

| Platform        | JVM                                      |
| --------------- | ---------------------------------------- |
| Windows         | OpenJDK, Oracle, or Microsoft JDK        |
| Linux           | OpenJDK or Oracle                        |
| FreeBSD         | OpenJDK or Oracle                        |
| Raspberry Pi    | OpenJDK or Oracle                        |

For details, see https://i2pplus.github.io/i2pplus
