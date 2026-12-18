[![Java CI](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml/badge.svg)](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml)
[![I2P+ Installer](../tools/badges/installer-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pinstall.exe)
[![I2P+ Update zip](../tools/badges/update-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pupdate.zip)
[![I2P+ I2PSnark standalone](../tools/badges/i2psnark-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2psnark-standalone.zip)
[![I2P+ Javadocs](../tools/badges/javadocs-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/javadoc.zip)
[![Docker](../tools/badges/docker-badge.svg)](../docker/README.md)
[![AppImage](../tools/badges/appimage-badge.svg)](../tools/appimage/README.md)

# I2P+

[<img src="../apps/routerconsole/resources/icons/flags_svg/ar.svg" width="24" height="18" title="العربية">](README-ar.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/bn.svg" width="24" height="18" title="বাংলা">](README-bn.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/xt.svg" width="24" height="18" title="བོད་ཡིག">](README-bo.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/cz.svg" width="24" height="18" title="Čeština">](README-cs.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/de.svg" width="24" height="18" title="Deutsch">](README-de.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/gr.svg" width="24" height="18" title="Ελληνικά">](README-el.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/es.svg" width="24" height="18" title="Español">](README-es.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ir.svg" width="24" height="18" title="فارسی">](README-fa.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/fr.svg" width="24" height="18" title="Français">](README-fr.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/il.svg" width="24" height="18" title="עברית">](README-he.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/in.svg" width="24" height="18" title="हिन्दी">](README-hi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/hu.svg" width="24" height="18" title="Magyar">](README-hu.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/id.svg" width="24" height="18" title="Bahasa Indonesia">](README-id.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/it.svg" width="24" height="18" title="Italiano">](README-it.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/jp.svg" width="24" height="18" title="日本語">](README-ja.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/kr.svg" width="24" height="18" title="한국어">](README-ko.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/nl.svg" width="24" height="18" title="Nederlands">](README-nl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pl.svg" width="24" height="18" title="Polski">](README-pl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pt.svg" width="24" height="18" title="Português">](README-pt.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ro.svg" width="24" height="18" title="Română">](README-ro.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ru.svg" width="24" height="18" title="Русский">](README-ru.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/th.svg" width="24" height="18" title="ภาษาไทย">](README-th.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tr.svg" width="24" height="18" title="Türkçe">](README-tr.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ua.svg" width="24" height="18" title="Українська">](README-uk.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pk.svg" width="24" height="18" title="اردو">](README-ur.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/vn.svg" width="24" height="18" title="Tiếng Việt">](README-vi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/cn.svg" width="24" height="18" title="中文">](README-zh.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tw.svg" width="24" height="18" title="繁體中文">](README-zh_TW.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/az.svg" width="24" height="18" title="Azerbaijani">](README-az.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/lang_ca.svg" width="24" height="18" title="Català">](README-ca.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/dk.svg" width="24" height="18" title="Dansk">](README-da.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ee.svg" width="24" height="18" title="Eesti">](README-et.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ph.svg" width="24" height="18" title="Filipino">](README-tl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/fi.svg" width="24" height="18" title="Suomi">](README-fi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/no.svg" width="24" height="18" title="Norsk (bokmål)">](README-nb.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/af.svg" width="24" height="18" title="پښتو">](README-ps.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/sk.svg" width="24" height="18" title="Slovenčina">](README-sl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/se.svg" width="24" height="18" title="Svenska">](README-sv.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tz.svg" width="24" height="18" title="Kiswahili">](README-sw.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/gb.svg" width="24" height="18" title="English">](../README.md)

Bu, I2P-nin Java tətbiqinin soft-fork-unun mənbə kodudur.

Son buraxılış: https://i2pplus.github.io/

## Quraşdırma

Quraşdırma təlimatları üçün [INSTALL.md](INSTALL.md) faylına və ya https://i2pplus.github.io/ səhifəsinə baxın.

### Windows quraşdırıcısı haqqında qeyd

Java > 1.8 və ya alternativ distributivlərdə (AdoptOpenJDK və s.) quraşdırıcı exe "Java not found" və ya "invalid/corrupt" xətaları ilə uğursuz ola bilər. Həll yolu: exe faylından install.jar arxivini çıxarın və əmr sətrində `java -jar install.jar` əmrini işə salın.

## Sənədləşmə

https://geti2p.net/how

FAQ: https://geti2p.net/faq

API: https://i2pplus.github.io/javadoc/
və ya 'ant javadoc' əmrini işə salın, sonra build/javadoc/index.html faylından başlayın

## Necə töhfə vermək olar / I2P+ üzərində işləmək

Zəhmət olmasa [HACKING.md](HACKING.md) sənədinə və docs qovluğundakı digər sənədlərə baxın.

## Mənbə kodundan paketlərin qurulması

Tərtibat filialını mənbə idarəetməsindən əldə etmək üçün: https://github.com/I2PPlus/i2pplus

### İlkin tələblər

- Java SDK 1.8.0 və ya yuxarı versiya
- Apache Ant 1.9.8 və ya yuxarı versiya
- GNU gettext paketindən gələn xgettext, msgfmt və msgmerge vasitələrinin paket meneceriniz
  vasitəsilə və ya http://www.gnu.org/software/gettext/ ünvanından quraşdırılması
- Qurulma mühiti UTF-8 lokalından istifadə etməlidir.
- Debian paketlərinin qurulması üçün: `dpkg-deb` və `fakeroot` paketləri (paket meneceriniz vasitəsilə)
- IzPack 5 Windows exe faylı üçün (`ant installer5`, `ant installer5-windows`): Python 3.
  IzPack-in `izpack2exe.py` faylı Python 3-dür, lakin onun shebang sətri `python`
  deyir, ona görə qurulma interpretatoru açıq şəkildə ötürür; bunu `izpack5.python`
  ilə dəyişmək olar.

### Ant ilə qurulma prosesi

x86 sistemlərində aşağıdakını işə salın (bu, IzPack4 ilə qurulacaq):

    ant pkg

x86 olmayan sistemlərdə bunun əvəzinə aşağıdakılardan birini istifadə edin:

    ant installer-linux
    ant installer-freebsd
    ant installer-osx
    ant installer-windows

IzPack5 ilə qurmaq istəyirsinizsə, aşağıdakı əmri(-əmrləri) işə salın. Onlar ilk dəfə
istifadə olunanda IzPack 5 paylanmasını `installer/lib/izpack/5/` qovluğuna endirirlər —
bu, şəbəkə çıxışı və ~95MB boş yer tələb edir — və onu avtomatik yeniləmiş saxlayırlar:

    ant installer5-linux
    ant installer5-freebsd
    ant installer5-osx
    ant installer5-windows

Quraşdırıcı qurmadan onu endirmək və ya yeniləmək üçün:

    ant download-izpack5

Mövcud quraşdırma üçün imzalanmamış yeniləmə qurmaq üçün aşağıdakını işə salın:

    ant updater

və ya Gradle ilə:

    ./gradlew updater

Tam quraşdırıcı qurarkən problemləriniz varsa (Java14 və sonrakı versiyalar izpack üçün pack200
ilə əlaqəli qurulma xətaları yarada bilər), arxivini çıxararaq birbaşa işə sala biləcəyiniz
tam quraşdırma zip faylı qura bilərsiniz:

     ant zip-linux
     ant zip-freebsd
     ant zip-macos
     ant zip-windows

Digər qurulma seçimlərini görmək üçün 'ant' əmrini heç bir arqumentsiz işə salın.

Linux üçün AppImage qurmaq üçün:
```bash
ant buildAppImage
```

Təfərrüatlar üçün [tools/appimage/README.md](../tools/appimage/README.md) faylına baxın.

Xarici Jetty/Tomcat asılılıqları olmadan Debian/Ubuntu, Fedora, RHEL, openSUSE, Arch üçün müstəqil paketi qurmaq üçün:
```bash
ant buildDeb     # Debian, Ubuntu
ant buildRpm     # Fedora, RHEL, openSUSE
ant buildArch    # Arch Linux
```

Bu, daxili Jetty və Tomcat kitabxanalarını ehtiva edən müstəqil `.deb` paketi yaradır. Yalnız OpenJDK icra mühiti tələb olunur (paket menecerinin köməyi ilə avtomatik quraşdırılır).

- [DEBIAN.md](DEBIAN.md) - Debian, Ubuntu: `.deb`
- [RPM.md](RPM.md) - Fedora, RHEL, openSUSE: `.rpm`
- [ARCH.md](ARCH.md) - Arch Linux: `.pkg.tar.zst`

Docker-da işə salmaq üçün [docker/README.md](../docker/README.md) faylına baxın

## Əlaqə məlumatları

Köməyə ehtiyacınız var? I2P IRC şəbəkəsində #saltR IRC kanalına baş çəkin

Xəta hesabatları: https://github.com/I2PPlus/i2pplus/issues

## Lisenziyalar

I2P+ AGPL v.3 lisenziyası altında paylanır.

Müxtəlif alt-komponent lisenziyaları üçün: [LICENSES.md](LICENSES.md) faylına baxın

## Həmçinin baxın

### Sənədləşmə

- [docs/README.md](README.md) - Tam sənədləşmə indeksi
- [docs/INSTALL.md](INSTALL.md) - Quraşdırma təlimatı
- [docs/INSTALL-headless.md](INSTALL-headless.md) - Headless (konsol rejimi) quraşdırma
- [docs/HACKING.md](HACKING.md) - Tərtibatçı təlimatı və qurulma sistemləri
- [docs/DIRECTORIES.md](DIRECTORIES.md) - Mənbə ağacının düzuluşu və faylların harada olması
- [router/java/src/net/i2p/README.md](../router/java/src/net/i2p/README.md) - Router mənbə ağacına ümumi baxış
- [core/java/src/net/i2p/README.md](../core/java/src/net/i2p/README.md) - Core kitabxanasının mənbə ağacına ümumi baxış
- [docs/DEBUGGING.md](DEBUGGING.md) - JDWP və digər vasitələrlə icra zamanı xəta aradan qaldırma
- [docs/THEMING.md](THEMING.md) - Konsol və veb-tətbiq tema sistemi
- [docs/LICENSES.md](LICENSES.md) - Üçüncü tərəf lisenziyaları
- [docs/history.txt](history.txt) - Tam dəyişiklik jurnalı

### Alt layihələr

- [apps/README.md](../apps/README.md) - Tətbiqlərə ümumi baxış
- [apps/addressbook/README.md](../apps/addressbook/README.md) - Ünvan kitabçası tətbiqi
- [apps/desktopgui/README.md](../apps/desktopgui/README.md) - Masaüstü GUI tətbiqi
- [apps/i2pcontrol/README.md](../apps/i2pcontrol/README.md) - I2P Control API
- [apps/i2psnark/README.md](../apps/i2psnark/README.md) - I2PSnark BitTorrent müştərisi
- [apps/i2ptunnel/README.md](../apps/i2ptunnel/README.md) - I2P Tunel tətbiqi
- [apps/imagegen/README.md](../apps/imagegen/README.md) - Şəkil yaratma vasitələri
- [apps/jetty/README.md](../apps/jetty/README.md) - Jetty HTTP serveri
- [apps/jrobin/README.md](../apps/jrobin/README.md) - JRobin monitorinq kitabxanası
- [apps/ministreaming/README.md](../apps/ministreaming/README.md) - Minimal streaming kitabxanası
- [apps/pack200/README.md](../apps/pack200/README.md) - Pack200 sıxışdırması
- [apps/proxyscript/README.md](../apps/proxyscript/README.md) - Proxy skriptləri
- [apps/routerconsole/README.md](../apps/routerconsole/README.md) - Router konsolu
- [apps/sam/README.md](../apps/sam/README.md) - Simple Anonymous Messaging
- [apps/streaming/README.md](../apps/streaming/README.md) - Streaming kitabxanası
- [apps/susidns/README.md](../apps/susidns/README.md) - DNS serveri
- [apps/susimail/README.md](../apps/susimail/README.md) - I2P e-poçt müştərisi
- [apps/systray/README.md](../apps/systray/README.md) - Sistem tepsisi tətbiqi
- [core/README.md](../core/README.md) - Core kitabxanası sənədləşməsi
- [installer/lib/jbigi/README.md](../installer/lib/jbigi/README.md) - Kriptoqrafiya üçün yerli JNI kitabxanası (GMP)

### Müxtəlif

- [docs/i2p-sessionban-nftables.md](i2p-sessionban-nftables.md) - nftables ilə I2P sessiya qadağalarının idarə olunması
- [installer/resources/README.md](../installer/resources/README.md) - Daxili quraşdırıcı resursları
- [tools/scripts/README.md](../tools/scripts/README.md) - Tərtibat və idarəetmə üçün yardımçı skriptlər
- [tools/scripts/tests/README.md](../tools/scripts/tests/README.md) - Yoxlama və test skriptləri
