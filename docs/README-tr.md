[![Java CI](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml/badge.svg)](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml)
[![I2P+ Installer](../tools/badges/installer-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pinstall.exe)
[![I2P+ Update zip](../tools/badges/update-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pupdate.zip)
[![I2P+ I2PSnark standalone](../tools/badges/i2psnark-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2psnark-standalone.zip)
[![I2P+ Javadocs](../tools/badges/javadocs-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/javadoc.zip)
[![Docker](../tools/badges/docker-badge.svg)](../docker/README.md)
[![AppImage](../tools/badges/appimage-badge.svg)](../tools/appimage/README.md)

# I2P+

[<img src="../apps/routerconsole/resources/icons/flags_svg/ar.svg" width="24" height="18" title="العربية">](README-ar.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/bn.svg" width="24" height="18" title="বাংলা">](README-bn.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/xt.svg" width="24" height="18" title="བོད་ཡིག">](README-bo.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/cz.svg" width="24" height="18" title="Čeština">](README-cs.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/de.svg" width="24" height="18" title="Deutsch">](README-de.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/gr.svg" width="24" height="18" title="Ελληνικά">](README-el.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/es.svg" width="24" height="18" title="Español">](README-es.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ir.svg" width="24" height="18" title="فارسی">](README-fa.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/fr.svg" width="24" height="18" title="Français">](README-fr.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/il.svg" width="24" height="18" title="עברית">](README-he.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/in.svg" width="24" height="18" title="हिन्दी">](README-hi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/hu.svg" width="24" height="18" title="Magyar">](README-hu.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/id.svg" width="24" height="18" title="Bahasa Indonesia">](README-id.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/it.svg" width="24" height="18" title="Italiano">](README-it.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/jp.svg" width="24" height="18" title="日本語">](README-ja.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/kr.svg" width="24" height="18" title="한국어">](README-ko.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/nl.svg" width="24" height="18" title="Nederlands">](README-nl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pl.svg" width="24" height="18" title="Polski">](README-pl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pt.svg" width="24" height="18" title="Português">](README-pt.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ro.svg" width="24" height="18" title="Română">](README-ro.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ru.svg" width="24" height="18" title="Русский">](README-ru.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/th.svg" width="24" height="18" title="ภาษาไทย">](README-th.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tr.svg" width="24" height="18" title="Türkçe">](README-tr.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ua.svg" width="24" height="18" title="Українська">](README-uk.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pk.svg" width="24" height="18" title="اردو">](README-ur.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/vn.svg" width="24" height="18" title="Tiếng Việt">](README-vi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/cn.svg" width="24" height="18" title="中文">](README-zh.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tw.svg" width="24" height="18" title="繁體中文">](README-zh_TW.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/az.svg" width="24" height="18" title="Azerbaijani">](README-az.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/lang_ca.svg" width="24" height="18" title="Català">](README-ca.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/dk.svg" width="24" height="18" title="Dansk">](README-da.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ee.svg" width="24" height="18" title="Eesti">](README-et.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ph.svg" width="24" height="18" title="Filipino">](README-tl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/fi.svg" width="24" height="18" title="Suomi">](README-fi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/no.svg" width="24" height="18" title="Norsk (bokmål)">](README-nb.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/af.svg" width="24" height="18" title="پښتو">](README-ps.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/sk.svg" width="24" height="18" title="Slovenčina">](README-sl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/se.svg" width="24" height="18" title="Svenska">](README-sv.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tz.svg" width="24" height="18" title="Kiswahili">](README-sw.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/gb.svg" width="24" height="18" title="English">](../README.md)

Bu, I2P'nin Java uygulamasının yazılım çatallamasının (soft-fork) kaynak kodudur.

En son sürüm: https://i2pplus.github.io/

## Kurulum

Kurulum talimatları için bkz. [INSTALL.md](INSTALL.md) veya https://i2pplus.github.io/.

### Windows yükleyici notu

Java > 1.8 veya alternatif dağıtımlar (AdoptOpenJDK vb.) ile yükleyici exe "Java not found" veya "invalid/corrupt" hatalarıyla başarısız olabilir. Geçici çözüm: exe'den install.jar'ı çıkarın ve komut satırından `java -jar install.jar` komutunu çalıştırın.

## Belgeler

https://geti2p.net/how

SSS: https://geti2p.net/faq

API: https://i2pplus.github.io/javadoc/
veya 'ant javadoc' komutunu çalıştırın ve ardından build/javadoc/index.html adresinden başlayın

## Nasıl Katkıda Bulunulur / I2P Üzerinde Çalışılır

Lütfen [HACKING.md](HACKING.md) dosyasını ve docs dizinindeki diğer belgeleri inceleyin.

## Kaynak Koddan Paket Oluşturma

Geliştirme dalını kaynak kontrolünden almak için: https://github.com/I2PPlus/i2pplus/

### Ön Koşullar

- Java SDK (tercihen Oracle/Sun veya OpenJDK) 1.8.0 veya üstü
- Apache Ant 1.9.8 veya üstü
- GNU gettext paketinden yüklenen xgettext, msgfmt ve msgmerge araçları
  http://www.gnu.org/software/gettext/
- Derleme ortamı UTF-8 yerel ayarını kullanmalıdır.
- Debian paketi derlemeleri için: `dpkg-deb` ve `fakeroot` paketleri (paket yöneticiniz aracılığıyla)
- IzPack 5 Windows exe için (`ant installer5`, `ant installer5-windows`): Python 3.
  IzPack'in `izpack2exe.py` dosyası Python 3 olmasına rağmen shebang satırı `python` diyor,
  bu yüzden derleme yorumlayıcıyı açıkça belirtiyor; `izpack5.python` ile geçersiz
  kılabilirsiniz.

### Ant Derleme Süreci

x86 sistemlerinde aşağıdakini çalıştırın (IzPack4 kullanılarak derlenecektir):

    ant pkg

x86 dışı sistemlerde, bunun yerine aşağıdakilerden birini kullanın:

    ant installer-linux
    ant installer-freebsd
    ant installer-osx
    ant installer-windows

IzPack5 ile derlemek istiyorsanız, aşağıdaki komut(lar)ı çalıştırın. Bunlar ilk kullanımda
IzPack 5 dağıtımını `installer/lib/izpack/5/` dizinine indirir — bunun için ağ erişimi ve
~95MB boş alan gerekir — ve otomatik olarak güncel tutar:

    ant installer5-linux
    ant installer5-freebsd
    ant installer5-osx
    ant installer5-windows

Bir yükleyici oluşturmadan indirmek veya yenilemek için:

    ant download-izpack5

Mevcut bir kurulum için imzasız bir güncelleme oluşturmak için şunu çalıştırın:

    ant updater

Tam bir yükleyici oluştururken sorun yaşıyorsanız (Java14 ve sonraki sürümler pack200 ile ilgili izpack için derleme hataları oluşturabilir),
çıkarılıp yerinde çalıştırılabilecek tam bir kurulum zip'i oluşturabilirsiniz:

     ant zip-linux
     ant zip-freebsd
     ant zip-macos
     ant zip-windows

Diğer derleme seçeneklerini görmek için 'ant'ı argümansız çalıştırın.

Jetty/Tomcat harici bağımlılıkları olmadan Debian/Ubuntu, Fedora, RHEL, openSUSE, Arch için bağımsız bir paket oluşturmak için:
```bash
ant buildDeb     # Debian, Ubuntu
ant buildRpm     # Fedora, RHEL, openSUSE
ant buildArch    # Arch Linux
```

Bu, harici bağımlılıkları olmayan, paketlenmiş Jetty ve Tomcat kitaplıklarını içeren bağımsız bir `.deb` paketi oluşturur.

- [DEBIAN.md](DEBIAN.md) - Debian, Ubuntu: `.deb`
- [RPM.md](RPM.md) - Fedora, RHEL, openSUSE: `.rpm`
- [ARCH.md](ARCH.md) - Arch Linux: `.pkg.tar.zst`


Linux için AppImage derlemek için:
```bash
ant buildAppImage
```

Ayrıntılar için [tools/appimage/README.md](../tools/appimage/README.md) bölümüne bakın.


I2P'yi Docker'da çalıştırma hakkında daha fazla bilgi için [docker/README.md](../docker/README.md) dosyasına bakın





## İletişim Bilgileri
Yardıma mı ihtiyacınız var? I2P IRC ağındaki #saltR IRC kanalını ziyaret edin

## İletişim Bilgileri

Hata raporları: https://i2pgit.org/i2p-hackers/i2p.i2p/-/issues veya https://github.com/I2PPlus/i2pplus/issues

## Lisanslar

I2P+, AGPL v.3 altında lisanslanmıştır.

Çeşitli alt bileşen lisansları için bkz: [LICENSES.md](LICENSES.md)

## Ayrıca Bkz

### Belgeler

- [docs/README.md](README.md) - Tam belge dizini
- [docs/INSTALL.md](INSTALL.md) - Kurulum kılavuzu
- [docs/INSTALL-headless.md](INSTALL-headless.md) - Headless (konsol modu) kurulum
- [docs/HACKING.md](HACKING.md) - Geliştirici kılavuzu ve derleme sistemleri
- [docs/DIRECTORIES.md](DIRECTORIES.md) - Kaynak ağacı düzeni
- [docs/DEBUGGING.md](DEBUGGING.md) - JDWP ve diğer araçlarla çalışma zamanı hata ayıklama
- [docs/i2p-sessionban-nftables.md](i2p-sessionban-nftables.md) - nftables ile I2P oturum yasaklarını yönetme
- [docs/THEMING.md](THEMING.md) - Console and webapp theming system
- [docs/LICENSES.md](LICENSES.md) - Üçüncü taraf lisansları
- [docs/history.txt](history.txt) - Tam değişiklik günlüğü

### Alt Projeler

- [apps/README.md](../apps/README.md) - Uygulama genel bakış
- [apps/addressbook/README.md](../apps/addressbook/README.md) - Adres defteri uygulaması
- [apps/desktopgui/README.md](../apps/desktopgui/README.md) - Masaüstü GUI uygulaması
- [apps/i2pcontrol/README.md](../apps/i2pcontrol/README.md) - I2P Kontrol API
- [apps/i2psnark/README.md](../apps/i2psnark/README.md) - I2PSnark BitTorrent istemcisi
- [apps/i2ptunnel/README.md](../apps/i2ptunnel/README.md) - I2P Tünel uygulaması
- [apps/imagegen/README.md](../apps/imagegen/README.md) - Görüntü oluşturma araçları
- [apps/jetty/README.md](../apps/jetty/README.md) - Jetty HTTP sunucusu
- [apps/jrobin/README.md](../apps/jrobin/README.md) - JRobin izleme kütüphanesi
- [apps/ministreaming/README.md](../apps/ministreaming/README.md) - Minimal akış kütüphanesi
- [apps/pack200/README.md](../apps/pack200/README.md) - Pack200 sıkıştırma
- [apps/proxyscript/README.md](../apps/proxyscript/README.md) - Proxy betikleri
- [apps/routerconsole/README.md](../apps/routerconsole/README.md) - Yönlendirici konsolu
- [apps/sam/README.md](../apps/sam/README.md) - Basit Anonim Mesajlaşma
- [apps/streaming/README.md](../apps/streaming/README.md) - Akış kütüphanesi
- [apps/susidns/README.md](../apps/susidns/README.md) - DNS sunucusu
- [apps/susimail/README.md](../apps/susimail/README.md) - I2P e-posta istemcisi
- [apps/systray/README.md](../apps/systray/README.md) - Sistem tepsisi uygulaması
- [core/README.md](../core/README.md) - Çekirdek kütüphane belgeleri
- [installer/lib/jbigi/README.md](../installer/lib/jbigi/README.md) - Şifreleme için yerel JNI kütüphanesi (GMP)

### Çeşitli

- [docs/i2p-sessionban-nftables.md](i2p-sessionban-nftables.md) - nftables ile I2P oturum yasaklarını yönetme
- [installer/resources/README.md](../installer/resources/README.md) - Paketlenmiş yükleyici kaynakları
- [tools/scripts/README.md](../tools/scripts/README.md) - Geliştirme ve yönetim için yardımcı betikler
- [tools/scripts/tests/README.md](../tools/scripts/tests/README.md) - Doğrulama ve test betikleri



## İletişim Bilgileri
- [docker/README.md](../docker/README.md) - Docker'da I2P+ çalıştırma

## İletişim Bilgileri
