[![Java CI](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml/badge.svg)](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml)
[![I2P+ Installer](../tools/badges/installer-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pinstall.exe)
[![I2P+ Update zip](../tools/badges/update-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pupdate.zip)
[![I2P+ I2PSnark standalone](../tools/badges/i2psnark-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2psnark-standalone.zip)
[![I2P+ Javadocs](../tools/badges/javadocs-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/javadoc.zip)
[![Docker](../tools/badges/docker-badge.svg)](../docker/README.md)
[![AppImage](../tools/badges/appimage-badge.svg)](../tools/appimage/README.md)

# I2P+

[<img src="../apps/routerconsole/resources/icons/flags_svg/ar.svg" width="24" height="18" title="العربية">](README-ar.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/bn.svg" width="24" height="18" title="বাংলা">](README-bn.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/xt.svg" width="24" height="18" title="བོད་ཡིག">](README-bo.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/cz.svg" width="24" height="18" title="Čeština">](README-cs.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/de.svg" width="24" height="18" title="Deutsch">](README-de.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/gr.svg" width="24" height="18" title="Ελληνικά">](README-el.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/es.svg" width="24" height="18" title="Español">](README-es.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ir.svg" width="24" height="18" title="فارسی">](README-fa.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/fr.svg" width="24" height="18" title="Français">](README-fr.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/il.svg" width="24" height="18" title="עברית">](README-he.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/in.svg" width="24" height="18" title="हिन्दी">](README-hi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/hu.svg" width="24" height="18" title="Magyar">](README-hu.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/id.svg" width="24" height="18" title="Bahasa Indonesia">](README-id.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/it.svg" width="24" height="18" title="Italiano">](README-it.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/jp.svg" width="24" height="18" title="日本語">](README-ja.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/kr.svg" width="24" height="18" title="한국어">](README-ko.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/nl.svg" width="24" height="18" title="Nederlands">](README-nl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pl.svg" width="24" height="18" title="Polski">](README-pl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pt.svg" width="24" height="18" title="Português">](README-pt.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ro.svg" width="24" height="18" title="Română">](README-ro.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ru.svg" width="24" height="18" title="Русский">](README-ru.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/th.svg" width="24" height="18" title="ภาษาไทย">](README-th.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tr.svg" width="24" height="18" title="Türkçe">](README-tr.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ua.svg" width="24" height="18" title="Українська">](README-uk.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pk.svg" width="24" height="18" title="اردو">](README-ur.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/vn.svg" width="24" height="18" title="Tiếng Việt">](README-vi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/cn.svg" width="24" height="18" title="中文">](README-zh.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tw.svg" width="24" height="18" title="繁體中文">](README-zh_TW.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/az.svg" width="24" height="18" title="Azerbaijani">](README-az.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/lang_ca.svg" width="24" height="18" title="Català">](README-ca.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/dk.svg" width="24" height="18" title="Dansk">](README-da.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ee.svg" width="24" height="18" title="Eesti">](README-et.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ph.svg" width="24" height="18" title="Filipino">](README-tl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/fi.svg" width="24" height="18" title="Suomi">](README-fi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/no.svg" width="24" height="18" title="Norsk (bokmål)">](README-nb.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/af.svg" width="24" height="18" title="پښتو">](README-ps.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/sk.svg" width="24" height="18" title="Slovenčina">](README-sl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/se.svg" width="24" height="18" title="Svenska">](README-sv.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tz.svg" width="24" height="18" title="Kiswahili">](README-sw.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/gb.svg" width="24" height="18" title="English">](../README.md)

Dies ist der Quellcode des Soft-Forks der Java-Implementierung von I2P.

Neueste Version: https://i2pplus.github.io/

## Installation

Siehe [INSTALL.md](INSTALL.md) oder https://i2pplus.github.io/ für Installationsanweisungen.

### Hinweis zum Windows-Installer

Bei Java > 1.8 oder alternativen Distributionen (AdoptOpenJDK usw.) kann der Installer-Exe mit "Java not found" oder "invalid/corrupt" Fehlern fehlschlagen. Workaround: Extrahieren Sie install.jar aus der Exe und führen Sie `java -jar install.jar` über die Kommandozeile aus.

## Dokumentation

https://geti2p.net/how

FAQ: https://geti2p.net/faq

API: https://i2pplus.github.io/javadoc/
oder führen Sie 'ant javadoc' aus und starten Sie dann bei build/javadoc/index.html

## Wie man beiträgt / Bei I2P entwickeln

Bitte überprüfen Sie [HACKING.md](HACKING.md) und andere Dokumente im docs-Verzeichnis.

## Pakete aus dem Quellcode erstellen

Um den Entwicklungszweig aus der Quellcodeverwaltung zu erhalten: https://github.com/I2PPlus/i2pplus/

### Voraussetzungen

- Java SDK (vorzugsweise Oracle/Sun oder OpenJDK) 1.8.0 oder höher
  - Bestimmte Subsysteme für eingebettete Systeme (core, router, mstreaming, streaming, i2ptunnel)
- Apache Ant 1.9.8 oder höher
- Die xgettext-, msgfmt- und msgmerge-Tools aus dem GNU gettext-Paket installiert
  http://www.gnu.org/software/gettext/
- Die Build-Umgebung muss ein UTF-8-Gebiet verwenden.
- Für Debian-Paket-Builds: `dpkg-deb`- und `fakeroot`-Pakete (über Ihren Paketmanager)
- Für die IzPack 5-Windows-exe (`ant installer5`, `ant installer5-windows`): Python 3.
  Das `izpack2exe.py` von IzPack ist Python 3, doch seine Shebang-Zeile nennt `python`,
  daher übergibt der Build den Interpreter ausdrücklich; Sie können ihn mit
  `izpack5.python` überschreiben.

### Ant-Build-Prozess

Führen Sie auf x86-Systemen Folgendes aus (dies wird mit IzPack4 erstellt):

    ant pkg

Auf Nicht-x86-Systemen verwenden Sie stattdessen eine der folgenden Optionen:

    ant installer-linux
    ant installer-freebsd
    ant installer-osx
    ant installer-windows

Wenn Sie mit IzPack5 erstellen möchten, führen Sie den/die folgenden Befehl(e) aus. Sie
laden beim ersten Gebrauch die IzPack 5-Distribution in `installer/lib/izpack/5/`
(Netzwerkzugriff und ~95MB freier Speicherplatz nötig) und halten sie automatisch aktuell:

    ant installer5-linux
    ant installer5-freebsd
    ant installer5-osx
    ant installer5-windows

Um sie ohne Erstellung eines Installers abzurufen oder zu aktualisieren:

    ant download-izpack5

Um ein unsigniertes Update für eine bestehende Installation zu erstellen, führen Sie aus:

    ant updater

Wenn Sie Probleme beim Erstellen eines vollständigen Installers haben (Java14 und später können Build-Fehler für izpack bezüglich pack200 erzeugen),
können Sie ein vollständiges Installations-zip erstellen, das extrahiert und an Ort und Stelle ausgeführt werden kann:

     ant zip-linux
     ant zip-freebsd
     ant zip-macos
     ant zip-windows

Führen Sie 'ant' ohne Argumente aus, um andere Build-Optionen zu sehen.

Um ein eigenständiges Paket für Debian/Ubuntu, Fedora, RHEL, openSUSE, Arch ohne externe Jetty/Tomcat-Abhängigkeiten zu erstellen:
```bash
ant buildDeb     # Debian, Ubuntu
ant buildRpm     # Fedora, RHEL, openSUSE
ant buildArch    # Arch Linux
```

Dies erstellt ein eigenständiges `.deb`-Paket, das die gebündelten Jetty- und Tomcat-Bibliotheken ohne externe Abhängigkeiten enthält.

- [DEBIAN.md](DEBIAN.md) - Debian, Ubuntu: `.deb`
- [RPM.md](RPM.md) - Fedora, RHEL, openSUSE: `.rpm`
- [ARCH.md](ARCH.md) - Arch Linux: `.pkg.tar.zst`


Um ein AppImage für Linux zu erstellen:
```bash
ant buildAppImage
```

Siehe [tools/appimage/README.md](../tools/appimage/README.md) für Details.


Weitere Informationen zum Ausführen von I2P in Docker finden Sie unter [docker/README.md](../docker/README.md)


## Kontaktinformationen

Brauchen Sie Hilfe? Besuchen Sie den IRC-Kanal #saltR im I2P-IRC-Netzwerk

Fehlerberichte: https://i2pgit.org/i2p-hackers/i2p.i2p/-/issues oder https://github.com/I2PPlus/i2pplus/issues

## Lizenzen

I2P+ ist unter AGPL v.3 lizenziert.

Für die verschiedenen Unterkomponentenlizenzen siehe: [LICENSES.md](LICENSES.md)

## Siehe auch

### Dokumentation

- [docs/README.md](README.md) - Vollständiger Dokumentationsindex
- [docs/INSTALL.md](INSTALL.md) - Installationsanleitung
- [docs/INSTALL-headless.md](INSTALL-headless.md) - Headless-Installation (Konsolenmodus)
- [docs/HACKING.md](HACKING.md) - Entwicklerhandbuch und Build-Systeme
- [docs/DIRECTORIES.md](DIRECTORIES.md) - Quellbaumlayout und wo etwas zu finden ist
- [docs/DEBUGGING.md](DEBUGGING.md) - Laufzeit-Debugging mit JDWP und anderen Tools
- [docs/i2p-sessionban-nftables.md](i2p-sessionban-nftables.md) - I2P-Sitzungsverbote mit nftables verwalten
- [docs/THEMING.md](THEMING.md) - Console and webapp theming system
- [docs/LICENSES.md](LICENSES.md) - Drittanbieterlizenzen
- [docs/history.txt](history.txt) - Vollständiges Änderungsprotokoll

### Sub-projects

- [apps/README.md](../apps/README.md) - Anwendungsübersicht
- [apps/addressbook/README.md](../apps/addressbook/README.md) - Adressbuch-Anwendung
- [apps/desktopgui/README.md](../apps/desktopgui/README.md) - Desktop-GUI-Anwendung
- [apps/i2pcontrol/README.md](../apps/i2pcontrol/README.md) - I2P Control API
- [apps/i2psnark/README.md](../apps/i2psnark/README.md) - I2PSnark BitTorrent-Client
- [apps/i2ptunnel/README.md](../apps/i2ptunnel/README.md) - I2P Tunnel-Anwendung
- [apps/imagegen/README.md](../apps/imagegen/README.md) - Bildgenerierungswerkzeuge
- [apps/jetty/README.md](../apps/jetty/README.md) - Jetty HTTP-Server
- [apps/jrobin/README.md](../apps/jrobin/README.md) - JRobin-Überwachungsbibliothek
- [apps/ministreaming/README.md](../apps/ministreaming/README.md) - Minimale Streaming-Bibliothek
- [apps/pack200/README.md](../apps/pack200/README.md) - Pack200-Komprimierung
- [apps/proxyscript/README.md](../apps/proxyscript/README.md) - Proxy-Skripte
- [apps/routerconsole/README.md](../apps/routerconsole/README.md) - Router-Konsole
- [apps/sam/README.md](../apps/sam/README.md) - Simple Anonymous Messaging
- [apps/streaming/README.md](../apps/streaming/README.md) - Streaming-Bibliothek
- [apps/susidns/README.md](../apps/susidns/README.md) - DNS-Server
- [apps/susimail/README.md](../apps/susimail/README.md) - I2P-E-Mail-Client
- [apps/systray/README.md](../apps/systray/README.md) - System-Tray-Anwendung
- [core/README.md](../core/README.md) - Core-Bibliotheksdokumentation
- [installer/lib/jbigi/README.md](../installer/lib/jbigi/README.md) - Native JNI-Bibliothek für Kryptographie (GMP)

### MISC

- [docs/i2p-sessionban-nftables.md](i2p-sessionban-nftables.md) - I2P-Sitzungsverbote mit nftables verwalten
- [installer/resources/README.md](../installer/resources/README.md) - Gebündelte Installer-Ressourcen
- [tools/scripts/README.md](../tools/scripts/README.md) - Hilfsskripte für Entwicklung und Verwaltung
- [tools/scripts/tests/README.md](../tools/scripts/tests/README.md) - Validierungs- und Testskripte



- [docker/README.md](../docker/README.md) - I2P+ in Docker ausführen

