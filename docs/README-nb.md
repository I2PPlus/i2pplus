[![Java CI](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml/badge.svg)](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml)
[![I2P+ Installer](../tools/badges/installer-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pinstall.exe)
[![I2P+ Update zip](../tools/badges/update-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pupdate.zip)
[![I2P+ I2PSnark standalone](../tools/badges/i2psnark-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2psnark-standalone.zip)
[![I2P+ Javadocs](../tools/badges/javadocs-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/javadoc.zip)
[![Docker](../tools/badges/docker-badge.svg)](../docker/README.md)
[![AppImage](../tools/badges/appimage-badge.svg)](../tools/appimage/README.md)

# I2P+

[<img src="../apps/routerconsole/resources/icons/flags_svg/ar.svg" width="24" height="18" title="العربية">](README-ar.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/bn.svg" width="24" height="18" title="বাংলা">](README-bn.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/xt.svg" width="24" height="18" title="བོད་ཡིག">](README-bo.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/cz.svg" width="24" height="18" title="Čeština">](README-cs.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/de.svg" width="24" height="18" title="Deutsch">](README-de.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/gr.svg" width="24" height="18" title="Ελληνικά">](README-el.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/es.svg" width="24" height="18" title="Español">](README-es.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ir.svg" width="24" height="18" title="فارسی">](README-fa.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/fr.svg" width="24" height="18" title="Français">](README-fr.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/il.svg" width="24" height="18" title="עברית">](README-he.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/in.svg" width="24" height="18" title="हिन्दी">](README-hi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/hu.svg" width="24" height="18" title="Magyar">](README-hu.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/id.svg" width="24" height="18" title="Bahasa Indonesia">](README-id.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/it.svg" width="24" height="18" title="Italiano">](README-it.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/jp.svg" width="24" height="18" title="日本語">](README-ja.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/kr.svg" width="24" height="18" title="한국어">](README-ko.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/nl.svg" width="24" height="18" title="Nederlands">](README-nl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pl.svg" width="24" height="18" title="Polski">](README-pl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pt.svg" width="24" height="18" title="Português">](README-pt.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ro.svg" width="24" height="18" title="Română">](README-ro.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ru.svg" width="24" height="18" title="Русский">](README-ru.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/th.svg" width="24" height="18" title="ภาษาไทย">](README-th.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tr.svg" width="24" height="18" title="Türkçe">](README-tr.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ua.svg" width="24" height="18" title="Українська">](README-uk.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pk.svg" width="24" height="18" title="اردو">](README-ur.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/vn.svg" width="24" height="18" title="Tiếng Việt">](README-vi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/cn.svg" width="24" height="18" title="中文">](README-zh.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tw.svg" width="24" height="18" title="繁體中文">](README-zh_TW.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/az.svg" width="24" height="18" title="Azerbaijani">](README-az.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/lang_ca.svg" width="24" height="18" title="Català">](README-ca.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/dk.svg" width="24" height="18" title="Dansk">](README-da.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ee.svg" width="24" height="18" title="Eesti">](README-et.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ph.svg" width="24" height="18" title="Filipino">](README-tl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/fi.svg" width="24" height="18" title="Suomi">](README-fi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/no.svg" width="24" height="18" title="Norsk (bokmål)">](README-nb.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/af.svg" width="24" height="18" title="پښتو">](README-ps.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/sk.svg" width="24" height="18" title="Slovenčina">](README-sl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/se.svg" width="24" height="18" title="Svenska">](README-sv.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tz.svg" width="24" height="18" title="Kiswahili">](README-sw.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/gb.svg" width="24" height="18" title="English">](../README.md)

Dette er kildekoden for soft-forken av Java-implementasjonen av I2P.

Siste versjon: https://i2pplus.github.io/

## Installasjon

Se [INSTALL.md](INSTALL.md) eller https://i2pplus.github.io/ for installasjonsinstruksjoner.

### Merknad om Windows-installeren

Med Java > 1.8 eller alternative distribusjoner (AdoptOpenJDK osv.) kan installasjonsprogrammet (.exe) feile med feilmeldingene "Java not found" eller "invalid/corrupt". Alternativ løsning: pakk ut install.jar fra exe-filen og kjør `java -jar install.jar` fra kommandolinjen.

## Dokumentasjon

https://geti2p.net/how

FAQ: https://geti2p.net/faq

API: https://i2pplus.github.io/javadoc/
eller kjør 'ant javadoc' og start deretter ved build/javadoc/index.html

## Hvordan bidra / utvikle på I2P+

Sjekk ut [HACKING.md](HACKING.md) og andre dokumenter i docs-mappen.

## Bygge pakker fra kildekode

For å hente utviklingsgrenen fra kildekontrollen: https://github.com/I2PPlus/i2pplus

### Forutsetninger

- Java SDK 1.8.0 eller nyere
- Apache Ant 1.9.8 eller nyere
- Verktøyene xgettext, msgfmt og msgmerge installert fra GNU gettext-pakken
  via pakkehåndtereren din eller http://www.gnu.org/software/gettext/
- Byggemiljøet må bruke en UTF-8-locale.
- For bygg av Debian-pakker: `dpkg-deb`- og `fakeroot`-pakker (via pakkehåndtereren din)
- For IzPack 5 Windows exe (`ant installer5`, `ant installer5-windows`): Python 3.
  IzPacks `izpack2exe.py` er Python 3, men shebang-linjen sier `python`, så byggingen
  sender inn tolkeren eksplisitt; overstyr med `izpack5.python`.

### Ant-byggeprosess

På x86-systemer kjør følgende (dette bygger med IzPack4):

    ant pkg

På ikke-x86, bruk i stedet ett av følgende:

    ant installer-linux
    ant installer-freebsd
    ant installer-osx
    ant installer-windows

Hvis du vil bygge med IzPack5, kjør følgende kommando(er). De laster ned
IzPack 5-distribusjonen til `installer/lib/izpack/5/` ved første bruk — noe som
krever nettverkstilgang og ~95MB ledig disk — og holder den oppdatert automatisk:

    ant installer5-linux
    ant installer5-freebsd
    ant installer5-osx
    ant installer5-windows

For å hente eller oppdatere den uten å bygge et installasjonsprogram:

    ant download-izpack5

For å bygge en usignert oppdatering for en eksisterende installasjon, kjør:

    ant updater

eller med Gradle:

    ./gradlew updater

Hvis du har problemer med å bygge en komplett installer (Java 14 og nyere kan generere byggfeil for izpack knyttet til pack200),
kan du bygge en komplett installasjonszip som kan pakkes ut og kjøres på stedet:

     ant zip-linux
     ant zip-freebsd
     ant zip-macos
     ant zip-windows

Kjør 'ant' uten argumenter for å se andre byggealternativer.

For å bygge et AppImage for Linux:
```bash
ant buildAppImage
```

Se [tools/appimage/README.md](../tools/appimage/README.md) for detaljer.

For å bygge en selvstendig pakke for Debian/Ubuntu, Fedora, RHEL, openSUSE, Arch uten eksterne Jetty/Tomcat-avhengigheter:
```bash
ant buildDeb     # Debian, Ubuntu
ant buildRpm     # Fedora, RHEL, openSUSE
ant buildArch    # Arch Linux
```

Dette oppretter en selvstendig `.deb`-pakke som inneholder inkluderte Jetty- og Tomcat-biblioteker. Krever bare en OpenJDK-runtime (installeres automatisk via pakkehåndtereren).

- [DEBIAN.md](DEBIAN.md) - Debian, Ubuntu: `.deb`
- [RPM.md](RPM.md) - Fedora, RHEL, openSUSE: `.rpm`
- [ARCH.md](ARCH.md) - Arch Linux: `.pkg.tar.zst`

For å kjøre i Docker, se [docker/README.md](../docker/README.md)

## Kontaktinformasjon

Trenger du hjelp? Besøk IRC-kanalen #saltR på I2P IRC-nettverket

Feilrapporter: https://github.com/I2PPlus/i2pplus/issues

## Lisenser

I2P+ er lisensiert under AGPL v.3.

For de ulike lisensene for underkomponenter, se: [LICENSES.md](LICENSES.md)

## Se også

### Dokumentasjon

- [docs/README.md](README.md) - Fullstendig dokumentasjonsindeks
- [docs/INSTALL.md](INSTALL.md) - Installasjonsguide
- [docs/INSTALL-headless.md](INSTALL-headless.md) - Headless-installasjon (konsollmodus)
- [docs/HACKING.md](HACKING.md) - Uviklerveiledning og byggesystemer
- [docs/DIRECTORIES.md](DIRECTORIES.md) - Oppsett av kildetreet og hvor du finner ting
- [router/java/src/net/i2p/README.md](../router/java/src/net/i2p/README.md) - Oversikt over ruterens kildetre
- [core/java/src/net/i2p/README.md](../core/java/src/net/i2p/README.md) - Oversikt over kjernebibliotekets kildetre
- [docs/DEBUGGING.md](DEBUGGING.md) - Feilsøking under kjøring med JDWP og andre verktøy
- [docs/THEMING.md](THEMING.md) - Temasystem for konsoll og webapp
- [docs/LICENSES.md](LICENSES.md) - Lisenser fra tredjeparter
- [docs/history.txt](history.txt) - Fullstendig endringslogg

### Underprosjekter

- [apps/README.md](../apps/README.md) - Oversikt over applikasjonene
- [apps/addressbook/README.md](../apps/addressbook/README.md) - Adressebok-applikasjonen
- [apps/desktopgui/README.md](../apps/desktopgui/README.md) - Skrivebords-GUI-applikasjon
- [apps/i2pcontrol/README.md](../apps/i2pcontrol/README.md) - I2P Control API
- [apps/i2psnark/README.md](../apps/i2psnark/README.md) - I2PSnark BitTorrent-klient
- [apps/i2ptunnel/README.md](../apps/i2ptunnel/README.md) - I2P Tunnel-applikasjon
- [apps/imagegen/README.md](../apps/imagegen/README.md) - Verktøy for bildegenerering
- [apps/jetty/README.md](../apps/jetty/README.md) - Jetty HTTP-server
- [apps/jrobin/README.md](../apps/jrobin/README.md) - JRobin-overvåkningsbibliotek
- [apps/ministreaming/README.md](../apps/ministreaming/README.md) - Minimalt strømmebibliotek
- [apps/pack200/README.md](../apps/pack200/README.md) - Pack200-komprimering
- [apps/proxyscript/README.md](../apps/proxyscript/README.md) - Proxy-skript
- [apps/routerconsole/README.md](../apps/routerconsole/README.md) - Ruterkonsollen
- [apps/sam/README.md](../apps/sam/README.md) - Simple Anonymous Messaging
- [apps/streaming/README.md](../apps/streaming/README.md) - Strømmebibliotek
- [apps/susidns/README.md](../apps/susidns/README.md) - DNS-server
- [apps/susimail/README.md](../apps/susimail/README.md) - I2P e-postklient
- [apps/systray/README.md](../apps/systray/README.md) - Systemkurv-applikasjon
- [core/README.md](../core/README.md) - Dokumentasjon for kjernebiblioteket
- [installer/lib/jbigi/README.md](../installer/lib/jbigi/README.md) - Nativt JNI-bibliotek for kryptografi (GMP)

### Diverse

- [docs/i2p-sessionban-nftables.md](i2p-sessionban-nftables.md) - Håndtering av I2P-øktforbud med nftables
- [installer/resources/README.md](../installer/resources/README.md) - Inkluderte installasjonsressurser
- [tools/scripts/README.md](../tools/scripts/README.md) - Hjelpeskript for utvikling og administrasjon
- [tools/scripts/tests/README.md](../tools/scripts/tests/README.md) - Validerings- og testskript
