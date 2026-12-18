[![Java CI](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml/badge.svg)](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml)
[![I2P+ Installer](tools/badges/installer-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pinstall.exe)
[![I2P+ Update zip](tools/badges/update-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pupdate.zip)
[![I2P+ I2PSnark standalone](tools/badges/i2psnark-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2psnark-standalone.zip)
[![I2P+ Javadocs](tools/badges/javadocs-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/javadoc.zip)
[![Docker](tools/badges/docker-badge.svg)](docker/README.md)
[![AppImage](tools/badges/appimage-badge.svg)](tools/appimage/README.md)

# I2P+

[<img src="apps/routerconsole/resources/icons/flags_svg/ru.svg" width="24" height="18" title="Русский">](docs/README-ru.md) [<img src="apps/routerconsole/resources/icons/flags_svg/jp.svg" width="24" height="18" title="日本語">](docs/README-ja.md) [<img src="apps/routerconsole/resources/icons/flags_svg/cn.svg" width="24" height="18" title="中文">](docs/README-zh.md) [<img src="apps/routerconsole/resources/icons/flags_svg/tw.svg" width="24" height="18" title="繁體中文">](docs/README-zh_TW.md) [<img src="apps/routerconsole/resources/icons/flags_svg/in.svg" width="24" height="18" title="हिन्दी">](docs/README-hi.md) [<img src="apps/routerconsole/resources/icons/flags_svg/xt.svg" width="24" height="18" title="བོད་ཡིག">](docs/README-bo.md) [<img src="apps/routerconsole/resources/icons/flags_svg/ir.svg" width="24" height="18" title="فارسی">](docs/README-fa.md) [<img src="apps/routerconsole/resources/icons/flags_svg/ar.svg" width="24" height="18" title="العربية">](docs/README-ar.md) [<img src="apps/routerconsole/resources/icons/flags_svg/bn.svg" width="24" height="18" title="বাংলা">](docs/README-bn.md) [<img src="apps/routerconsole/resources/icons/flags_svg/es.svg" width="24" height="18" title="Español">](docs/README-es.md) [<img src="apps/routerconsole/resources/icons/flags_svg/fr.svg" width="24" height="18" title="Français">](docs/README-fr.md) [<img src="apps/routerconsole/resources/icons/flags_svg/de.svg" width="24" height="18" title="Deutsch">](docs/README-de.md) [<img src="apps/routerconsole/resources/icons/flags_svg/tr.svg" width="24" height="18" title="Türkçe">](docs/README-tr.md) [<img src="apps/routerconsole/resources/icons/flags_svg/id.svg" width="24" height="18" title="Bahasa Indonesia">](docs/README-id.md) [<img src="apps/routerconsole/resources/icons/flags_svg/ua.svg" width="24" height="18" title="Українська">](docs/README-uk.md) [<img src="apps/routerconsole/resources/icons/flags_svg/pt.svg" width="24" height="18" title="Português">](docs/README-pt.md) [<img src="apps/routerconsole/resources/icons/flags_svg/pl.svg" width="24" height="18" title="Polski">](docs/README-pl.md) [<img src="apps/routerconsole/resources/icons/flags_svg/kr.svg" width="24" height="18" title="한국어">](docs/README-ko.md) [<img src="apps/routerconsole/resources/icons/flags_svg/vn.svg" width="24" height="18" title="Tiếng Việt">](docs/README-vi.md) [<img src="apps/routerconsole/resources/icons/flags_svg/th.svg" width="24" height="18" title="ภาษาไทย">](docs/README-th.md) [<img src="apps/routerconsole/resources/icons/flags_svg/pk.svg" width="24" height="18" title="اردو">](docs/README-ur.md) [<img src="apps/routerconsole/resources/icons/flags_svg/il.svg" width="24" height="18" title="עברית">](docs/README-he.md) [<img src="apps/routerconsole/resources/icons/flags_svg/it.svg" width="24" height="18" title="Italiano">](docs/README-it.md) [<img src="apps/routerconsole/resources/icons/flags_svg/nl.svg" width="24" height="18" title="Nederlands">](docs/README-nl.md) [<img src="apps/routerconsole/resources/icons/flags_svg/ro.svg" width="24" height="18" title="Română">](docs/README-ro.md) [<img src="apps/routerconsole/resources/icons/flags_svg/cz.svg" width="24" height="18" title="Čeština">](docs/README-cs.md) [<img src="apps/routerconsole/resources/icons/flags_svg/hu.svg" width="24" height="18" title="Magyar">](docs/README-hu.md) [<img src="apps/routerconsole/resources/icons/flags_svg/gr.svg" width="24" height="18" title="Ελληνικά">](docs/README-el.md) [<img src="apps/routerconsole/resources/icons/flags_svg/az.svg" width="24" height="18" title="Azerbaijani">](docs/README-az.md) [<img src="apps/routerconsole/resources/icons/flags_svg/lang_ca.svg" width="24" height="18" title="Català">](docs/README-ca.md) [<img src="apps/routerconsole/resources/icons/flags_svg/dk.svg" width="24" height="18" title="Dansk">](docs/README-da.md) [<img src="apps/routerconsole/resources/icons/flags_svg/ee.svg" width="24" height="18" title="Eesti">](docs/README-et.md) [<img src="apps/routerconsole/resources/icons/flags_svg/ph.svg" width="24" height="18" title="Filipino">](docs/README-tl.md) [<img src="apps/routerconsole/resources/icons/flags_svg/fi.svg" width="24" height="18" title="Suomi">](docs/README-fi.md) [<img src="apps/routerconsole/resources/icons/flags_svg/no.svg" width="24" height="18" title="Norsk (bokmål)">](docs/README-nb.md) [<img src="apps/routerconsole/resources/icons/flags_svg/af.svg" width="24" height="18" title="پښتو">](docs/README-ps.md) [<img src="apps/routerconsole/resources/icons/flags_svg/sk.svg" width="24" height="18" title="Slovenčina">](docs/README-sl.md) [<img src="apps/routerconsole/resources/icons/flags_svg/se.svg" width="24" height="18" title="Svenska">](docs/README-sv.md) [<img src="apps/routerconsole/resources/icons/flags_svg/tz.svg" width="24" height="18" title="Kiswahili">](docs/README-sw.md)

This is the source code for the soft-fork of the Java implementation of I2P.

Latest release: https://i2pplus.github.io/

## Installing

See [INSTALL.md](docs/INSTALL.md) or https://i2pplus.github.io/ for installation instructions.

### Windows installer note

With Java > 1.8 or alternative distributions (AdoptOpenJDK, etc.), the installer exe may fail with "Java not found" or "invalid/corrupt" errors. Workaround: extract install.jar from the exe and run `java -jar install.jar` from the command line.

## Documentation

https://geti2p.net/how

FAQ: https://geti2p.net/faq

API: https://i2pplus.github.io/javadoc/
or run 'ant javadoc' then start at dist/javadoc/index.html

## How to contribute / Hack on I2P+

Please check out [HACKING.md](docs/HACKING.md) and other documents in the docs directory.

## Building packages from source

To get development branch from source control: https://github.com/I2PPlus/i2pplus

### Prerequisites

- Java SDK 1.8.0 or higher
- Apache Ant 1.9.8 or higher
- The xgettext, msgfmt, and msgmerge tools installed from the GNU gettext package
  via your package manager or http://www.gnu.org/software/gettext/
- Build environment must use a UTF-8 locale.
- For Debian package builds: `dpkg-deb` and `fakeroot` packages (via your package manager)
- For the IzPack 5 Windows exe (`ant installer5`, `ant installer5-windows`): Python 3.
  IzPack's `izpack2exe.py` is Python 3 but its shebang says `python`, so the build
  passes the interpreter explicitly; override with `izpack5.python`.

### Ant build process

On x86 systems run the following (this will build using IzPack4):

    ant pkg

On non-x86, use one of the following instead:

    ant installer-linux
    ant installer-freebsd
    ant installer-osx
    ant installer-windows

If you want to build with IzPack5, run the following command(s). They download the
IzPack 5 distribution into `installer/lib/izpack/5/` on first use — which needs
network access and ~95MB of free space — and keep it up to date automatically:

    ant installer5-linux
    ant installer5-freebsd
    ant installer5-osx
    ant installer5-windows

To fetch or refresh it without building an installer:

    ant download-izpack5

To build an unsigned update for an existing installation, run:

    ant updater

or with Gradle:

    ./gradlew updater

If you have issues building a full installer (Java14 and later may generate build errors for izpack relating to pack200),
you can build a full installation zip which can be extracted and run in situ:

     ant zip-linux
     ant zip-freebsd
     ant zip-macos
     ant zip-windows

Run 'ant' with no arguments to see other build options.

To build an AppImage for Linux:
```bash
ant buildAppImage
```

See [tools/appimage/README.md](tools/appimage/README.md) for details.

To build a self-contained package for your distribution, with the Jetty and Tomcat
libraries bundled and no external Jetty/Tomcat dependencies:
```bash
ant buildDeb     # Debian, Ubuntu
ant buildRpm     # Fedora, RHEL, openSUSE
ant buildArch    # Arch Linux
```

Each one installs the router as a systemd service supervised by the Java Service
Wrapper, and needs only a Java runtime, which the package manager installs. The
pages below say what each package installs, how it upgrades, and what an upgrade
or a removal keeps.

- [docs/DEBIAN.md](docs/DEBIAN.md) - Debian, Ubuntu: `.deb`
- [docs/RPM.md](docs/RPM.md) - Fedora, RHEL, openSUSE: `.rpm`
- [docs/ARCH.md](docs/ARCH.md) - Arch Linux: `.pkg.tar.zst`

To run in Docker, see [docker/README.md](docker/README.md)

### Running the tests

```bash
ant test                     # all 12 JUnit suites, HTML report in dist/test-report.html
tools/scripts/run-tests.sh   # same, plus dependency downloads and per-suite build order
tools/scripts/run-tests.sh core
```

Test dependencies (JUnit, Hamcrest, Mockito, ScalaTest) are downloaded to
`tools/test/` on first run. See [tools/test/README.md](tools/test/README.md).

## Contact info

Need help? Visit the IRC channel #saltR on the I2P IRC network

Bug reports: https://github.com/I2PPlus/i2pplus/issues

## Licenses

I2P+ is licensed under the AGPL v.3.

For the various sub-component licenses, see: [docs/LICENSES.md](docs/LICENSES.md)

## See also

### Documentation

- [docs/README.md](docs/README.md) - Full documentation index
- [docs/INSTALL.md](docs/INSTALL.md) - Installation guide
- [docs/INSTALL-headless.md](docs/INSTALL-headless.md) - Headless (console mode) installation
- [docs/BUILD.md](docs/BUILD.md) - Building I2P+ for developers
- [docs/HACKING.md](docs/HACKING.md) - Developer guide and build systems
- [docs/CODING.md](docs/CODING.md) - Coding guide and style rules
- [docs/GIT.md](docs/GIT.md) - Git workflow, commit policy and the ignore list
- [docs/DIRECTORIES.md](docs/DIRECTORIES.md) - Source tree layout and where to find things
- [router/java/src/net/i2p/README.md](router/java/src/net/i2p/README.md) - Router source tree overview
- [core/java/src/net/i2p/README.md](core/java/src/net/i2p/README.md) - Core library source tree overview
- [docs/DEBUGGING.md](docs/DEBUGGING.md) - Runtime debugging with JDWP and other tools
- [docs/THEMING.md](docs/THEMING.md) - Console and webapp theming system
- [docs/TRANSLATING.md](docs/TRANSLATING.md) - Translating I2P+
- [docs/WINDOWS.md](docs/WINDOWS.md) - I2P+ on Windows
- [docs/CHECKLIST.md](docs/CHECKLIST.md) - Release checklist and process
- [docs/i2psnark-beps.md](docs/i2psnark-beps.md) - I2PSnark BitTorrent extension (BEP) support
- [docs/LICENSES.md](docs/LICENSES.md) - Third-party licenses
- [docs/history.txt](docs/history.txt) - Full changelog

### Sub-projects

- [apps/README.md](apps/README.md) - Application overview
- [apps/addressbook/README.md](apps/addressbook/README.md) - Addressbook application
- [apps/desktopgui/README.md](apps/desktopgui/README.md) - Desktop GUI application
- [apps/i2pcontrol/README.md](apps/i2pcontrol/README.md) - I2P Control API
- [apps/i2psnark/README.md](apps/i2psnark/README.md) - I2PSnark BitTorrent client
- [apps/i2ptunnel/README.md](apps/i2ptunnel/README.md) - I2P Tunnel application
- [apps/imagegen/README.md](apps/imagegen/README.md) - Image generation tools
- [apps/jetty/README.md](apps/jetty/README.md) - Jetty HTTP server
- [apps/jrobin/README.md](apps/jrobin/README.md) - JRobin monitoring library
- [apps/ministreaming/README.md](apps/ministreaming/README.md) - Minimal streaming library
- [apps/pack200/README.md](apps/pack200/README.md) - Pack200 compression
- [apps/proxyscript/README.md](apps/proxyscript/README.md) - Proxy scripts
- [apps/routerconsole/README.md](apps/routerconsole/README.md) - Router console
- [apps/sam/README.md](apps/sam/README.md) - Simple Anonymous Messaging
- [apps/streaming/README.md](apps/streaming/README.md) - Streaming library
- [apps/susidns/README.md](apps/susidns/README.md) - DNS server
- [apps/susimail/README.md](apps/susimail/README.md) - I2P email client
- [apps/systray/README.md](apps/systray/README.md) - System tray application
- [router/README.md](router/README.md) - Router module documentation
- [core/README.md](core/README.md) - Core library documentation
- [installer/README.md](installer/README.md) - Installer build and resources
- [installer/lib/jbigi/README.md](installer/lib/jbigi/README.md) - Native JNI library for cryptography (GMP)
- [tools/README.md](tools/README.md) - Development tools overview
- [tools/gradle/README.md](tools/gradle/README.md) - Gradle build system

### MISC

- [docs/i2p-sessionban-nftables.md](docs/i2p-sessionban-nftables.md) - Managing I2P session bans with nftables
- [installer/resources/README.md](installer/resources/README.md) - Bundled installer resources
- [tools/scripts/README.md](tools/scripts/README.md) - Utility scripts for development and administration
- [tools/scripts/tests/README.md](tools/scripts/tests/README.md) - Validation and testing scripts
