[![Java CI](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml/badge.svg)](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml)
[![I2P+ Installer](../tools/badges/installer-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pinstall.exe)
[![I2P+ Update zip](../tools/badges/update-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pupdate.zip)
[![I2P+ I2PSnark standalone](../tools/badges/i2psnark-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2psnark-standalone.zip)
[![I2P+ Javadocs](../tools/badges/javadocs-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/javadoc.zip)
[![Docker](../tools/badges/docker-badge.svg)](../docker/README.md)
[![AppImage](../tools/badges/appimage-badge.svg)](../tools/appimage/README.md)

# I2P+

[<img src="../apps/routerconsole/resources/icons/flags_svg/ar.svg" width="24" height="18" title="العربية">](README-ar.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/bn.svg" width="24" height="18" title="বাংলা">](README-bn.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/xt.svg" width="24" height="18" title="བོད་ཡིག">](README-bo.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/cz.svg" width="24" height="18" title="Čeština">](README-cs.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/de.svg" width="24" height="18" title="Deutsch">](README-de.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/gr.svg" width="24" height="18" title="Ελληνικά">](README-el.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/es.svg" width="24" height="18" title="Español">](README-es.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ir.svg" width="24" height="18" title="فارسی">](README-fa.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/fr.svg" width="24" height="18" title="Français">](README-fr.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/il.svg" width="24" height="18" title="עברית">](README-he.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/in.svg" width="24" height="18" title="हिन्दी">](README-hi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/hu.svg" width="24" height="18" title="Magyar">](README-hu.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/id.svg" width="24" height="18" title="Bahasa Indonesia">](README-id.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/it.svg" width="24" height="18" title="Italiano">](README-it.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/jp.svg" width="24" height="18" title="日本語">](README-ja.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/kr.svg" width="24" height="18" title="한국어">](README-ko.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/nl.svg" width="24" height="18" title="Nederlands">](README-nl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pl.svg" width="24" height="18" title="Polski">](README-pl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pt.svg" width="24" height="18" title="Português">](README-pt.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ro.svg" width="24" height="18" title="Română">](README-ro.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ru.svg" width="24" height="18" title="Русский">](README-ru.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/th.svg" width="24" height="18" title="ภาษาไทย">](README-th.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tr.svg" width="24" height="18" title="Türkçe">](README-tr.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ua.svg" width="24" height="18" title="Українська">](README-uk.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pk.svg" width="24" height="18" title="اردو">](README-ur.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/vn.svg" width="24" height="18" title="Tiếng Việt">](README-vi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/cn.svg" width="24" height="18" title="中文">](README-zh.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tw.svg" width="24" height="18" title="繁體中文">](README-zh_TW.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/az.svg" width="24" height="18" title="Azerbaijani">](README-az.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/lang_ca.svg" width="24" height="18" title="Català">](README-ca.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/dk.svg" width="24" height="18" title="Dansk">](README-da.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ee.svg" width="24" height="18" title="Eesti">](README-et.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ph.svg" width="24" height="18" title="Filipino">](README-tl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/fi.svg" width="24" height="18" title="Suomi">](README-fi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/no.svg" width="24" height="18" title="Norsk (bokmål)">](README-nb.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/af.svg" width="24" height="18" title="پښتو">](README-ps.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/sk.svg" width="24" height="18" title="Slovenčina">](README-sl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/se.svg" width="24" height="18" title="Svenska">](README-sv.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tz.svg" width="24" height="18" title="Kiswahili">](README-sw.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/gb.svg" width="24" height="18" title="English">](../README.md)

Aquest és el codi font del soft-fork de la implementació de Java d'I2P.

Última versió: https://i2pplus.github.io/

## Instal·lació

Consulta [INSTALL.md](INSTALL.md) o https://i2pplus.github.io/ per a les instruccions d'instal·lació.

### Nota sobre l'instal·lador de Windows

Amb Java > 1.8 o distribucions alternatives (AdoptOpenJDK, etc.), l'exe de l'instal·lador pot fallar amb els errors "Java not found" o "invalid/corrupt". Solució alternativa: extreu install.jar de l'exe i executa `java -jar install.jar` des de la línia de comandes.

## Documentació

https://geti2p.net/how

FAQ: https://geti2p.net/faq

API: https://i2pplus.github.io/javadoc/
o executa 'ant javadoc' i després comença a build/javadoc/index.html

## Com contribuir / Desenvolupar I2P+

Consulta [HACKING.md](HACKING.md) i altres documents del directori docs.

## Compilació de paquets des del codi font

Per obtenir la branca de desenvolupament des del control de versions: https://github.com/I2PPlus/i2pplus

### Requisits previs

- Java SDK 1.8.0 o superior
- Apache Ant 1.9.8 o superior
- Les eines xgettext, msgfmt i msgmerge instal·lades des del paquet GNU gettext
  mitjançant el vostre gestor de paquets o http://www.gnu.org/software/gettext/
- L'entorn de compilació ha d'utilitzar una configuració regional UTF-8.
- Per a la compilació de paquets Debian: els paquets `dpkg-deb` i `fakeroot` (mitjançant el vostre gestor de paquets)
- Per a l'exe d'IzPack 5 per a Windows (`ant installer5`, `ant installer5-windows`): Python 3.
  El `izpack2exe.py` d'IzPack és Python 3 però la seva línia shebang diu `python`, de manera que
  la compilació passa l'intèrpret explícitament; es pot canviar amb `izpack5.python`.

### Procés de compilació amb Ant

Als sistemes x86 executa el següent (això compilarà amb IzPack4):

    ant pkg

En sistemes que no siguin x86, utilitza un dels següents en canvi:

    ant installer-linux
    ant installer-freebsd
    ant installer-osx
    ant installer-windows

Si vols compilar amb IzPack5, executa la/les comanda/es següent/s. Aquestes baixen la
distribució d'IzPack 5 a `installer/lib/izpack/5/` el primer cop que s'utilitzen — la qual cosa
requereix accés a la xarxa i ~95MB d'espai lliure — i la mantenen actualitzada automàticament:

    ant installer5-linux
    ant installer5-freebsd
    ant installer5-osx
    ant installer5-windows

Per obtenir-la o actualitzar-la sense compilar cap instal·lador:

    ant download-izpack5

Per compilar una actualització sense signar per a una instal·lació existent, executa:

    ant updater

o amb Gradle:

    ./gradlew updater

Si tens problemes en compilar un instal·lador complet (Java14 i versions posteriors poden generar errors de compilació d'izpack relacionats amb pack200),
pots compilar un zip d'instal·lació complet que es pot descomprimir i executar in situ:

     ant zip-linux
     ant zip-freebsd
     ant zip-macos
     ant zip-windows

Executa 'ant' sense arguments per veure altres opcions de compilació.

Per compilar un AppImage per a Linux:
```bash
ant buildAppImage
```

Consulta [tools/appimage/README.md](../tools/appimage/README.md) per als detalls.

Per compilar un paquet autònom per a Debian/Ubuntu, Fedora, RHEL, openSUSE, Arch sense dependències externes de Jetty/Tomcat:
```bash
ant buildDeb     # Debian, Ubuntu
ant buildRpm     # Fedora, RHEL, openSUSE
ant buildArch    # Arch Linux
```

Això crea un paquet `.deb` autònom que inclou les biblioteques de Jetty i Tomcat incloses. Només requereix l'entorn d'execució d'OpenJDK (instal·lat automàticament mitjançant el gestor de paquets).

- [DEBIAN.md](DEBIAN.md) - Debian, Ubuntu: `.deb`
- [RPM.md](RPM.md) - Fedora, RHEL, openSUSE: `.rpm`
- [ARCH.md](ARCH.md) - Arch Linux: `.pkg.tar.zst`

Per executar-ho a Docker, consulta [docker/README.md](../docker/README.md)

## Informació de contacte

Necessites ajuda? Visita el canal d'IRC #saltR a la xarxa d'IRC d'I2P

Informes d'errors: https://github.com/I2PPlus/i2pplus/issues

## Llicències

I2P+ està llicenciat sota l'AGPL v.3.

Per a les diverses llicències dels subcomponents, consulta: [LICENSES.md](LICENSES.md)

## Vegeu també

### Documentació

- [docs/README.md](README.md) - Índex complet de documentació
- [docs/INSTALL.md](INSTALL.md) - Guia d'instal·lació
- [docs/INSTALL-headless.md](INSTALL-headless.md) - Instal·lació headless (mode consola)
- [docs/HACKING.md](HACKING.md) - Guia per a desenvolupadors i sistemes de compilació
- [docs/DIRECTORIES.md](DIRECTORIES.md) - Estructura de l'arbre de codi font i on trobar-hi les coses
- [router/java/src/net/i2p/README.md](../router/java/src/net/i2p/README.md) - Vista general de l'arbre de codi font del router
- [core/java/src/net/i2p/README.md](../core/java/src/net/i2p/README.md) - Vista general de l'arbre de codi font de la biblioteca principal
- [docs/DEBUGGING.md](DEBUGGING.md) - Depuració en temps d'execució amb JDWP i altres eines
- [docs/THEMING.md](THEMING.md) - Sistema de temes de la consola i de les aplicacions web
- [docs/LICENSES.md](LICENSES.md) - Llicències de tercers
- [docs/history.txt](history.txt) - Registre complet de canvis

### Subprojectes

- [apps/README.md](../apps/README.md) - Visió general de les aplicacions
- [apps/addressbook/README.md](../apps/addressbook/README.md) - Aplicació de llibreta d'adreces
- [apps/desktopgui/README.md](../apps/desktopgui/README.md) - Aplicació d'interfície gràfica d'escriptori
- [apps/i2pcontrol/README.md](../apps/i2pcontrol/README.md) - I2P Control API
- [apps/i2psnark/README.md](../apps/i2psnark/README.md) - Client BitTorrent I2PSnark
- [apps/i2ptunnel/README.md](../apps/i2ptunnel/README.md) - Aplicació de túnels d'I2P
- [apps/imagegen/README.md](../apps/imagegen/README.md) - Eines de generació d'imatges
- [apps/jetty/README.md](../apps/jetty/README.md) - Servidor HTTP Jetty
- [apps/jrobin/README.md](../apps/jrobin/README.md) - Biblioteca de monitoratge JRobin
- [apps/ministreaming/README.md](../apps/ministreaming/README.md) - Biblioteca de streaming mínima
- [apps/pack200/README.md](../apps/pack200/README.md) - Compressió Pack200
- [apps/proxyscript/README.md](../apps/proxyscript/README.md) - Scripts de proxy
- [apps/routerconsole/README.md](../apps/routerconsole/README.md) - Consola del router
- [apps/sam/README.md](../apps/sam/README.md) - Simple Anonymous Messaging
- [apps/streaming/README.md](../apps/streaming/README.md) - Biblioteca de streaming
- [apps/susidns/README.md](../apps/susidns/README.md) - Servidor DNS
- [apps/susimail/README.md](../apps/susimail/README.md) - Client de correu d'I2P
- [apps/systray/README.md](../apps/systray/README.md) - Aplicació de safata del sistema
- [core/README.md](../core/README.md) - Documentació de la biblioteca principal
- [installer/lib/jbigi/README.md](../installer/lib/jbigi/README.md) - Biblioteca JNI nativa per a criptografia (GMP)

### Miscel·lània

- [docs/i2p-sessionban-nftables.md](i2p-sessionban-nftables.md) - Gestió de les restriccions de sessió d'I2P amb nftables
- [installer/resources/README.md](../installer/resources/README.md) - Recursos de l'instal·lador inclosos
- [tools/scripts/README.md](../tools/scripts/README.md) - Scripts utilitaris per al desenvolupament i l'administració
- [tools/scripts/tests/README.md](../tools/scripts/tests/README.md) - Scripts de validació i proves
