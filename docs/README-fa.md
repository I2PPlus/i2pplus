[![Java CI](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml/badge.svg)](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml)
[![I2P+ Installer](../tools/badges/installer-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pinstall.exe)
[![I2P+ Update zip](../tools/badges/update-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pupdate.zip)
[![I2P+ I2PSnark standalone](../tools/badges/i2psnark-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2psnark-standalone.zip)
[![I2P+ Javadocs](../tools/badges/javadocs-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/javadoc.zip)
[![Docker](../tools/badges/docker-badge.svg)](../docker/README.md)
[![AppImage](../tools/badges/appimage-badge.svg)](../tools/appimage/README.md)

# I2P+

[<img src="../apps/routerconsole/resources/icons/flags_svg/ar.svg" width="24" height="18" title="العربية">](README-ar.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/bn.svg" width="24" height="18" title="বাংলা">](README-bn.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/xt.svg" width="24" height="18" title="བོད་ཡིག">](README-bo.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/cz.svg" width="24" height="18" title="Čeština">](README-cs.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/de.svg" width="24" height="18" title="Deutsch">](README-de.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/gr.svg" width="24" height="18" title="Ελληνικά">](README-el.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/es.svg" width="24" height="18" title="Español">](README-es.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ir.svg" width="24" height="18" title="فارسی">](README-fa.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/fr.svg" width="24" height="18" title="Français">](README-fr.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/il.svg" width="24" height="18" title="עברית">](README-he.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/in.svg" width="24" height="18" title="हिन्दी">](README-hi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/hu.svg" width="24" height="18" title="Magyar">](README-hu.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/id.svg" width="24" height="18" title="Bahasa Indonesia">](README-id.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/it.svg" width="24" height="18" title="Italiano">](README-it.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/jp.svg" width="24" height="18" title="日本語">](README-ja.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/kr.svg" width="24" height="18" title="한국어">](README-ko.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/nl.svg" width="24" height="18" title="Nederlands">](README-nl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pl.svg" width="24" height="18" title="Polski">](README-pl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pt.svg" width="24" height="18" title="Português">](README-pt.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ro.svg" width="24" height="18" title="Română">](README-ro.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ru.svg" width="24" height="18" title="Русский">](README-ru.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/th.svg" width="24" height="18" title="ภาษาไทย">](README-th.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tr.svg" width="24" height="18" title="Türkçe">](README-tr.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ua.svg" width="24" height="18" title="Українська">](README-uk.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pk.svg" width="24" height="18" title="اردو">](README-ur.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/vn.svg" width="24" height="18" title="Tiếng Việt">](README-vi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/cn.svg" width="24" height="18" title="中文">](README-zh.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tw.svg" width="24" height="18" title="繁體中文">](README-zh_TW.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/az.svg" width="24" height="18" title="Azerbaijani">](README-az.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/lang_ca.svg" width="24" height="18" title="Català">](README-ca.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/dk.svg" width="24" height="18" title="Dansk">](README-da.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ee.svg" width="24" height="18" title="Eesti">](README-et.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ph.svg" width="24" height="18" title="Filipino">](README-tl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/fi.svg" width="24" height="18" title="Suomi">](README-fi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/no.svg" width="24" height="18" title="Norsk (bokmål)">](README-nb.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/af.svg" width="24" height="18" title="پښتو">](README-ps.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/sk.svg" width="24" height="18" title="Slovenčina">](README-sl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/se.svg" width="24" height="18" title="Svenska">](README-sv.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tz.svg" width="24" height="18" title="Kiswahili">](README-sw.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/gb.svg" width="24" height="18" title="English">](../README.md)

این کد منبع نرم-فورک پیاده‌سازی جاوا I2P است.

آخرین نسخه: https://i2pplus.github.io/

## نصب

به [INSTALL.md](INSTALL.md) یا https://i2pplus.github.io/ برای دستورالعمل‌های نصب مراجعه کنید.

### نکته نصب‌کننده ویندوز

با Java > 1.8 یا توزیع‌های جایگزین (مانند AdoptOpenJDK و غیره)، فایل exe نصب‌کننده ممکن است با خطاهای "Java not found" یا "invalid/corrupt" مواجه شود. راه‌حل: install.jar را از exe استخراج کرده و `java -jar install.jar` را از خط فرمان اجرا کنید.

## مستندات

https://geti2p.net/how

سوالات متداول: https://geti2p.net/faq

API: https://i2pplus.github.io/javadoc/
یا دستور 'ant javadoc' را اجرا کنید سپس از build/javadoc/index.html شروع کنید

## چگونه مشارکت کنیم / کار کردن روی I2P

لطفاً [HACKING.md](HACKING.md) و سایر اسناد در پوشه docs را بررسی کنید.


- [docs/DEBUGGING.md](DEBUGGING.md) - اشکال‌زدایی در زمان اجرا با JDWP و سایر ابزارها
- [docs/THEMING.md](THEMING.md) - Console and webapp theming system
## ساخت بسته‌ها از منبع

برای گرفتن شاخه توسعه از کنترل منبع: https://github.com/I2PPlus/i2pplus/

### پیش‌نیازها

- Java SDK (ترجیحاً Oracle/Sun یا OpenJDK) 1.8.0 یا بالاتر
- Apache Ant 1.9.8 یا بالاتر
- ابزارهای xgettext, msgfmt, و msgmerge نصب شده از بسته GNU gettext
  http://www.gnu.org/software/gettext/
- محیط ساخت باید از یک محلی UTF-8 استفاده کند.
- برای ساخت بسته‌های Debian: بسته‌های `dpkg-deb` و `fakeroot` (از طریق مدیر بسته خود)
- برای exe ویندوز IzPack 5 (`ant installer5`, `ant installer5-windows`): Python 3.
  `izpack2exe.py` از IzPack با Python 3 است، اما shebang آن `python` را اعلام می‌کند،
  بنابراین build مفسر را صریحاً مشخص می‌کند؛ با `izpack5.python` آن را تغییر دهید.

### فرآیند ساخت Ant

روی سیستم‌های x86 دستورات زیر را اجرا کنید (این با استفاده از IzPack4 ساخته می‌شود):

    ant pkg

روی سیستم‌های غیر x86، به جای آن یکی از موارد زیر را استفاده کنید:

    ant installer-linux
    ant installer-freebsd
    ant installer-osx
    ant installer-windows

اگر می‌خواهید با IzPack5 بسازید، دستور(ات) زیر را اجرا کنید. این دستورها در نخستین
استفاده توزیع IzPack 5 را در `installer/lib/izpack/5/` دانلود می‌کنند (به دسترسی شبکه و
~95MB فضای آزاد نیاز دارد) و آن را به‌طور خودکار به‌روز نگه می‌دارند:

    ant installer5-linux
    ant installer5-freebsd
    ant installer5-osx
    ant installer5-windows

برای دریافت یا به‌روزرسانی آن بدون ساخت یک نصب‌کننده:

    ant download-izpack5

برای ساخت یک به‌روزرسانی امضا نشده برای نصب موجود، دستور زیر را اجرا کنید:

    ant updater

اگر در ساخت یک نصب‌کننده کامل مشکلی دارید (Java14 و بالاتر ممکن است خطاهای ساخت برای izpack مربوط به pack200 تولید کنند)،
می‌توانید یک فایل فشرده نصب کامل بسازید که قابل استخراج و اجرا در محل است:

     ant zip-linux
     ant zip-freebsd
     ant zip-macos
     ant zip-windows

'ant' را بدون آرگومان اجرا کنید تا گزینه‌های ساخت دیگر را ببینید.

برای ایجاد بسته مستقل برای Debian/Ubuntu, Fedora, RHEL, openSUSE, Arch بدون وابستگی‌های خارجی Jetty/Tomcat:
```bash
ant buildDeb     # Debian, Ubuntu
ant buildRpm     # Fedora, RHEL, openSUSE
ant buildArch    # Arch Linux
```

این یک بسته `.deb` مستقل ایجاد می‌کند که شامل کتابخانه‌های بسته‌بندی شده Jetty و Tomcat بدون وابستگی‌های خارجی است.

- [DEBIAN.md](DEBIAN.md) - Debian, Ubuntu: `.deb`
- [RPM.md](RPM.md) - Fedora, RHEL, openSUSE: `.rpm`
- [ARCH.md](ARCH.md) - Arch Linux: `.pkg.tar.zst`


برای ساخت AppImage برای لینوکس:
```bash
ant buildAppImage
```

برای جزئیات به [tools/appimage/README.md](../tools/appimage/README.md) مراجعه کنید.


برای اطلاعات بیشتر در مورد نحوه اجرای I2P در Docker، به [README.md](../docker/README.md) مراجعه کنید





## اطلاعات تماس
به کمک نیاز دارید؟ به کانال #saltR در شبکه IRC I2P مراجعه کنید

## اطلاعات تماس


## اطلاعات تماس
گزارش اشکال: https://github.com/I2PPlus/i2pplus/issues

## اطلاعات تماس


## اطلاعات تماس


## اطلاعات تماس
## مجوزها
I2P+ تحت AGPL v.3 مجوز دارد.

## اطلاعات تماس
## مجوزها


## اطلاعات تماس
## مجوزها
برای مجوزهای اجزای فرعی مختلف، به: [LICENSES.md](LICENSES.md) مراجعه کنید

## اطلاعات تماس
## مجوزها
