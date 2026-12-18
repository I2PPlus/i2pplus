[![Java CI](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml/badge.svg)](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml)
[![I2P+ Installer](../tools/badges/installer-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pinstall.exe)
[![I2P+ Update zip](../tools/badges/update-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pupdate.zip)
[![I2P+ I2PSnark standalone](../tools/badges/i2psnark-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2psnark-standalone.zip)
[![I2P+ Javadocs](../tools/badges/javadocs-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/javadoc.zip)
[![Docker](../tools/badges/docker-badge.svg)](../docker/README.md)
[![AppImage](../tools/badges/appimage-badge.svg)](../tools/appimage/README.md)

# I2P+

[<img src="../apps/routerconsole/resources/icons/flags_svg/ar.svg" width="24" height="18" title="العربية">](README-ar.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/bn.svg" width="24" height="18" title="বাংলা">](README-bn.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/xt.svg" width="24" height="18" title="བོད་ཡིག">](README-bo.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/cz.svg" width="24" height="18" title="Čeština">](README-cs.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/de.svg" width="24" height="18" title="Deutsch">](README-de.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/gr.svg" width="24" height="18" title="Ελληνικά">](README-el.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/es.svg" width="24" height="18" title="Español">](README-es.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ir.svg" width="24" height="18" title="فارسی">](README-fa.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/fr.svg" width="24" height="18" title="Français">](README-fr.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/il.svg" width="24" height="18" title="עברית">](README-he.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/in.svg" width="24" height="18" title="हिन्दी">](README-hi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/hu.svg" width="24" height="18" title="Magyar">](README-hu.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/id.svg" width="24" height="18" title="Bahasa Indonesia">](README-id.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/it.svg" width="24" height="18" title="Italiano">](README-it.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/jp.svg" width="24" height="18" title="日本語">](README-ja.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/kr.svg" width="24" height="18" title="한국어">](README-ko.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/nl.svg" width="24" height="18" title="Nederlands">](README-nl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pl.svg" width="24" height="18" title="Polski">](README-pl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pt.svg" width="24" height="18" title="Português">](README-pt.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ro.svg" width="24" height="18" title="Română">](README-ro.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ru.svg" width="24" height="18" title="Русский">](README-ru.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/th.svg" width="24" height="18" title="ภาษาไทย">](README-th.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tr.svg" width="24" height="18" title="Türkçe">](README-tr.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ua.svg" width="24" height="18" title="Українська">](README-uk.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pk.svg" width="24" height="18" title="اردو">](README-ur.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/vn.svg" width="24" height="18" title="Tiếng Việt">](README-vi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/cn.svg" width="24" height="18" title="中文">](README-zh.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tw.svg" width="24" height="18" title="繁體中文">](README-zh_TW.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/az.svg" width="24" height="18" title="Azerbaijani">](README-az.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/lang_ca.svg" width="24" height="18" title="Català">](README-ca.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/dk.svg" width="24" height="18" title="Dansk">](README-da.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ee.svg" width="24" height="18" title="Eesti">](README-et.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ph.svg" width="24" height="18" title="Filipino">](README-tl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/fi.svg" width="24" height="18" title="Suomi">](README-fi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/no.svg" width="24" height="18" title="Norsk (bokmål)">](README-nb.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/af.svg" width="24" height="18" title="پښتو">](README-ps.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/sk.svg" width="24" height="18" title="Slovenčina">](README-sl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/se.svg" width="24" height="18" title="Svenska">](README-sv.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tz.svg" width="24" height="18" title="Kiswahili">](README-sw.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/gb.svg" width="24" height="18" title="English">](../README.md)

འདི་ནི་Javaགྱི་I2Pལག་བསྟར་གྱི་soft-forkགྱི་འབྱུང་ཁུངས་ཀོད་ལས་རེད།

ཐོན་རིམ་གསར་ཤོས། https://i2pplus.github.io/

## གཞི་བཙུགས་བྱེད་པ།

[INSTALL.md](INSTALL.md)ཡང་ན་https://i2pplus.github.io/ ནང་གཞི་བཙུགས་བྱེད་ཐབས་ལ་གཟིགས་རོགས།

### Windows མཐུད་སྒ໲ག་པའི་འགན་བཤད།

Java > 1.8 ཡང་ན་གཞན་པའི་སྤྱི་ནོར་ (AdoptOpenJDK དང་སྣ་མང་) སྤྱད་དུས་ མཐུད་སྒ໲ག་པའི་ exe ཡི་ནང་བཅུད་འགོག་པའམ་ "Java not found" སྙམ་པའི་འཛོལ་བ་ཐོན་སྲིད། ཐབས་ལམ།  exe ནང་གི་ install.jar ཕྱི་ལ་བྱུང་ནས་བརྡ་ཐོ་འཛིན་ནང་ནས `java -jar install.jar` གྱི་བརྒ໱ད་ཀྱི་ནང་བསྟར་བྱོས།

## ཡིག་ཆ་

https://geti2p.net/how

དོགས་གནས་དྲི་བའི་དྲ་ངོས། https://geti2p.net/faq

API: https://i2pplus.github.io/javadoc/
ཡང་ན་'ant javadoc'ལག་བསྟར་བྱས་རྗེས་build/javadoc/index.htmlནས་འགོ་བརྩམ་རོགས།

## ཇུས་འགོད་འམ་I2Pལ་བཟོ་བཅོས་བྱེད་ཐབས།

ཁྱེད་ཀྱིས་[HACKING.md](HACKING.md)དང་docsཐོག་གི་ཡིག་ཆ་གཞན་དག་ལ་གཟིགས་རོགས།


- [docs/DEBUGGING.md](DEBUGGING.md) - JDWP དང་ལག་ཆ་གཞན་དག་སྤྱད་དེ་ལས་རིམ་ནོར་འདོམས།
- [docs/THEMING.md](THEMING.md) - Console and webapp theming system
## འབྱུང་ཁུངས་ནས་ཐུམ་སྒྲིལ་བཟོ་བ།

འཕེལ་རྒྱས་ཡན་ལག་འབྱུང་ཁུངས་ཚོད་འཛིན་ནས་ལེན་ཐབས། https://github.com/I2PPlus/i2pplus/

### མདུན་ལྗིད་ཆ་རྐྱེན།

- Java SDK (སྟེར་ཐོན་Oracle/Sunཡང་ན་OpenJDK) 1.8.0ཡང་ན་དེ་ལས་མཐོ་བ།
- Apache Ant 1.9.8ཡང་ན་དེ་ལས་མཐོ་བ།
- GNU gettextཐུམ་སྒྲིལ་ནས་གཞི་བཙུགས་བྱས་པའི་xgettext, msgfmt, དང་msgmergeལག་ཆ།
  http://www.gnu.org/software/gettext/
- བཟོ་སྐྲུན་ཁོར་ཡུག་གིས་UTF-8སྐད་རིགས་བེད་སྤྱོད་བྱེད་དགོས།
- Debianཐུམ་སྒྲིལ་བཟོ་སྐྲུན་གྱི་དོན་དུ་: `dpkg-deb`དང་`fakeroot`ཐུམ་སྒྲིལ་ཚུལ་སྒྲིག་པ་ནས་
- Windowsཀྱི་IzPack 5 exeཕབ་ལེན་བྱེད་པའི་ཕྱིར་ (`ant installer5`, `ant installer5-windows`): Python 3.
  IzPackཀྱི་`izpack2exe.py`ནི་Python 3ཡིན་མོས་ཀྱང་ཁོངས་ཀྱི་shebangལ་`python`ཅེས་བརྗོད་ཡོད།
  དེས་ན་བཟོ་སྐྲུན་ཀྱིས་བསྟེན་པའི་སྐད་སྦྱར་བཀོད་མངོན་དུ་འདོད། `izpack5.python`ནས་བསྒྱུར་ཐུབ།

### Antབཟོ་སྐྲུན་བརྒྱུད་རིམ།

x86མ་ལག་ཐོག་གཤམ་གསལ་ལག་བསྟར་བྱོས། (འདིས་IzPack4བེད་སྤྱད་ནས་བཟོ་རྒྱག་རྒྱུ།)

    ant pkg

x86མ་ཡིན་ན། དེའི་ཚབ་གཤམ་གསལ་གང་རུང་ཞིག་བེད་སྤྱོད་བྱོས།

    ant installer-linux
    ant installer-freebsd
    ant installer-osx
    ant installer-windows

གལ་ཏེ་ཁྱེད་ཀྱིས་IzPack5བེད་སྤྱད་ནས་བཟོ་འདོད་ན། གཤམ་གསལ་བརྡ་བཀོད་ལག་བསྟར་བྱོས། དེ་དག་གིས་སྤྱོད་ཐབས་བྱེད་པའི་སྐབས་སུ་
IzPack 5གྱི་འབྲེལ་བསྟེན་ཕབ་ལེན་བྱས་`installer/lib/izpack/5/`སུ་ཕབ་ལེན་བྱེད་དུ་མི་འགྱར་ — འདིར་དེ་རིམ་གྱི་སྒོ་འབྱེད་དང་
~95MBའབོད་སྟོང་ས་དགོས — དེ་མིན་ཡང་ཁྱེད་ཀྱིས་རང་ཉིད་ལས་གསར་པར་བཟོ་ཐུབ་པར་འཇུས་བྱེད།

    ant installer5-linux
    ant installer5-freebsd
    ant installer5-osx
    ant installer5-windows

གཞི་བཙུགས་ཆས་བཟོ་མ་བྱས་པར་ཕབ་ལེན་དང་གསར་བསྒྱུར་ལག་བསྟར་བྱེད་པའི་ཕྱིར།

    ant download-izpack5

གཞི་བཙུགས་བྱས་ཟིན་པའི་གྱི་དུས་མཐུན་བརྙན་བཀོད་མི་བྱས་པའི་དུས་མཐུན་བཟོ་དུས། གཤམ་གསལ་ལག་བསྟར་བྱོས།

    ant updater

གལ་ཏེ་ཁྱེད་ལ་ཆ་ཚང་བའི་གཞི་བཙུགས་འཕྲུལ་ཆས་བཟོ་སྐྲུན་བྱེད་པར་དཀའ་ངལ་ཡོད་ན། (Java14དང་དེ་ཕན་izpackདང་pack200འབྲེལ་བའི་བཟོ་སྐྲུན་ནོར་འཁྲུལ་འབྱུང་སྲིད།)
ཁྱེད་ཀྱིས་ཆ་ཚང་བའི་གཞི་བཙུགས་zipབཟོ་ཆོག་པ་དེ་ནི་སྦྱོར་བརྗེ་བྱས་ནས་གནས་ཡུལ་དུ་ལག་བསྟར་བྱེད་ཐུབ།

     ant zip-linux
     ant zip-freebsd
     ant zip-macos
     ant zip-windows

'ant'ལ་སྒྲུབ་རྟགས་མེད་པར་ལག་བསྟར་བྱས་ན་བཟོ་སྐྲུན་གདམ་ག་གཞན་དག་མཐོང་ཐུབ།

Jetty/Tomcatལ་སྡུད་པ་མེད་པའི་ Debian/Ubuntu, Fedora, RHEL, openSUSE, Arch བྱེད་པའི་རང་བདག་གི་པར་ཁུལ་ཞིག་གཏོད་ཆེད།
```bash
ant buildDeb     # Debian, Ubuntu
ant buildRpm     # Fedora, RHEL, openSUSE
ant buildArch    # Arch Linux
```

དེས་ཕྲག་དང་པོའི་Jetty དང་ Tomcat ཚང་ཀག་ཏུ་འདྲེས་པའི་ཡིག་ཚོང་ཚང་མ་འདུས་པའི་`.deb` པར་ཁུལ་ཞིག་གཏོད།

- [DEBIAN.md](DEBIAN.md) - Debian, Ubuntu: `.deb`
- [RPM.md](RPM.md) - Fedora, RHEL, openSUSE: `.rpm`
- [ARCH.md](ARCH.md) - Arch Linux: `.pkg.tar.zst`


Linux གྱི་AppImage བཟོ་བྱེད་པའི་ཆེད་དུ།
```bash
ant buildAppImage
```

[tools/appimage/README.md](../tools/appimage/README.md) ལ་གཟིགས་རོགས།


Dockerནང་I2Pཇི་ལྟར་ལག་བསྟར་བྱ་ཐབས་ཀྱི་ཆེད་དུ། [README.md](../docker/README.md) ལ་གཟིགས་རོགས།


## འབྲེལ་གཏུག་ཆ་འཕྲིན།

རོགས་རམ་དགོས་སམ། I2P IRCདྲ་བའི་ཐོག་#saltRཁང་བརྡ་ལ་གཟིགས་རོགས།

ནོར་འཁྲུལ་སྙན་ཞུ། https://github.com/I2PPlus/i2pplus/issues

## ཆོག་འཕྲལ་ཁང་།

I2P+ནི་AGPL v.3འོག་ཆོག་འཕྲལ་བཞག་ཡོད།

ལྟེ་བའི་ཆ་ལག་སོ་སོའི་ཆོག་འཕྲལ་ཁང་གི་ཆེད་དུ། [LICENSES.md](LICENSES.md)ལ་གཟིགས་རོགས།
