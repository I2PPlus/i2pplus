[![Java CI](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml/badge.svg)](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml)
[![I2P+ Installer](../tools/badges/installer-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pinstall.exe)
[![I2P+ Update zip](../tools/badges/update-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pupdate.zip)
[![I2P+ I2PSnark standalone](../tools/badges/i2psnark-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2psnark-standalone.zip)
[![I2P+ Javadocs](../tools/badges/javadocs-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/javadoc.zip)
[![Docker](../tools/badges/docker-badge.svg)](../docker/README.md)
[![AppImage](../tools/badges/appimage-badge.svg)](../tools/appimage/README.md)

# I2P+

[<img src="../apps/routerconsole/resources/icons/flags_svg/ar.svg" width="24" height="18" title="العربية">](README-ar.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/bn.svg" width="24" height="18" title="বাংলা">](README-bn.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/xt.svg" width="24" height="18" title="བོད་ཡིག">](README-bo.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/cz.svg" width="24" height="18" title="Čeština">](README-cs.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/de.svg" width="24" height="18" title="Deutsch">](README-de.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/gr.svg" width="24" height="18" title="Ελληνικά">](README-el.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/es.svg" width="24" height="18" title="Español">](README-es.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ir.svg" width="24" height="18" title="فارسی">](README-fa.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/fr.svg" width="24" height="18" title="Français">](README-fr.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/il.svg" width="24" height="18" title="עברית">](README-he.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/in.svg" width="24" height="18" title="हिन्दी">](README-hi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/hu.svg" width="24" height="18" title="Magyar">](README-hu.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/id.svg" width="24" height="18" title="Bahasa Indonesia">](README-id.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/it.svg" width="24" height="18" title="Italiano">](README-it.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/jp.svg" width="24" height="18" title="日本語">](README-ja.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/kr.svg" width="24" height="18" title="한국어">](README-ko.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/nl.svg" width="24" height="18" title="Nederlands">](README-nl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pl.svg" width="24" height="18" title="Polski">](README-pl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pt.svg" width="24" height="18" title="Português">](README-pt.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ro.svg" width="24" height="18" title="Română">](README-ro.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ru.svg" width="24" height="18" title="Русский">](README-ru.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/th.svg" width="24" height="18" title="ภาษาไทย">](README-th.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tr.svg" width="24" height="18" title="Türkçe">](README-tr.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ua.svg" width="24" height="18" title="Українська">](README-uk.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pk.svg" width="24" height="18" title="اردو">](README-ur.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/vn.svg" width="24" height="18" title="Tiếng Việt">](README-vi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/cn.svg" width="24" height="18" title="中文">](README-zh.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tw.svg" width="24" height="18" title="繁體中文">](README-zh_TW.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/az.svg" width="24" height="18" title="Azerbaijani">](README-az.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/lang_ca.svg" width="24" height="18" title="Català">](README-ca.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/dk.svg" width="24" height="18" title="Dansk">](README-da.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ee.svg" width="24" height="18" title="Eesti">](README-et.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ph.svg" width="24" height="18" title="Filipino">](README-tl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/fi.svg" width="24" height="18" title="Suomi">](README-fi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/no.svg" width="24" height="18" title="Norsk (bokmål)">](README-nb.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/af.svg" width="24" height="18" title="پښتو">](README-ps.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/sk.svg" width="24" height="18" title="Slovenčina">](README-sl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/se.svg" width="24" height="18" title="Svenska">](README-sv.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tz.svg" width="24" height="18" title="Kiswahili">](README-sw.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/gb.svg" width="24" height="18" title="English">](../README.md)

這是I2P之Java實作軟分岔（soft-fork）的原始碼。

最新版本：https://i2pplus.github.io/

## 安裝

安裝說明請參閱[INSTALL.md](INSTALL.md)或https://i2pplus.github.io/。

### Windows安裝程式注意事項

使用Java > 1.8或其他發行版（例如AdoptOpenJDK等）時，安裝程式exe可能會出現「Java not found」或「invalid/corrupt」錯誤。解決方法：從exe中解壓出install.jar，並在命令列執行`java -jar install.jar`。

## 文件

https://geti2p.net/how

常見問題：https://geti2p.net/faq

API：https://i2pplus.github.io/javadoc/
或執行「ant javadoc」後從build/javadoc/index.html開始瀏覽

## 如何為I2P+貢獻／進行開發

請參閱[HACKING.md](HACKING.md)以及docs目錄中的其他文件。

## 從原始碼建置套件

若要取得開發分支原始碼：https://github.com/I2PPlus/i2pplus

### 先決條件

- Java SDK 1.8.0或更新版本
- Apache Ant 1.9.8或更新版本
- 透過套件管理員或http://www.gnu.org/software/gettext/安裝GNU gettext套件中的xgettext、msgfmt與msgmerge工具
- 建置環境必須使用UTF-8語系。
- 若要建置Debian套件：需要`dpkg-deb`與`fakeroot`套件（透過套件管理員安裝）
- 若要建置IzPack 5的Windows exe（`ant installer5`、`ant installer5-windows`）：需要Python 3。
  IzPack的`izpack2exe.py`是Python 3程式，但其shebang指定的是`python`，
  因此建置時會明確指定該直譯器；可用`izpack5.python`覆寫。

### Ant建置流程

在x86系統上執行以下指令（將使用IzPack4建置）：

    ant pkg

在非x86系統上，請改用以下其中一項：

    ant installer-linux
    ant installer-freebsd
    ant installer-osx
    ant installer-windows

若要以IzPack5建置，請執行以下其中一項指令。這些指令會在第一次使用時將IzPack 5發行套件
下載至`installer/lib/izpack/5/`（需要網路連線與~95MB可用空間），並自動保持最新：

    ant installer5-linux
    ant installer5-freebsd
    ant installer5-osx
    ant installer5-windows

若要在不建置安裝程式的情況下取得或更新：

    ant download-izpack5

若要為現有安裝建立未簽章的更新檔，請執行：

    ant updater

或使用Gradle：

    ./gradlew updater

若在建立完整安裝程式時遇到問題（Java14與更新版本可能產生與izpack的pack200相關的建置錯誤），可以改為建立完整的安裝zip檔，解壓縮後即可就地執行：

     ant zip-linux
     ant zip-freebsd
     ant zip-macos
     ant zip-windows

不帶參數執行「ant」可查看其他建置選項。

若要為Linux建立AppImage：
```bash
ant buildAppImage
```

詳情請參閱[tools/appimage/README.md](../tools/appimage/README.md)。

若要為Debian/Ubuntu, Fedora, RHEL, openSUSE, Arch建立不依賴外部Jetty/Tomcat的自含式套件：
```bash
ant buildDeb     # Debian, Ubuntu
ant buildRpm     # Fedora, RHEL, openSUSE
ant buildArch    # Arch Linux
```

這會產生自含式的`.deb`套件，其中包含內建的Jetty與Tomcat函式庫。僅需要OpenJDK執行環境（會透過套件管理員自動安裝）。

- [DEBIAN.md](DEBIAN.md) - Debian, Ubuntu: `.deb`
- [RPM.md](RPM.md) - Fedora, RHEL, openSUSE: `.rpm`
- [ARCH.md](ARCH.md) - Arch Linux: `.pkg.tar.zst`

若要在Docker中執行，請參閱[docker/README.md](../docker/README.md)

## 聯絡資訊

需要協助嗎？請造訪I2P IRC網路上的IRC頻道#saltR

錯誤回報：https://github.com/I2PPlus/i2pplus/issues

## 授權條款

I2P+採用AGPL v.3授權。

各子元件的授權條款請參閱：[LICENSES.md](LICENSES.md)

## 相關資訊

### 文件

- [docs/README.md](README.md) - 完整文件索引
- [docs/INSTALL.md](INSTALL.md) - 安裝指南
- [docs/INSTALL-headless.md](INSTALL-headless.md) - 無介面（主控台模式）安裝
- [docs/HACKING.md](HACKING.md) - 開發者指南與建置系統
- [docs/DIRECTORIES.md](DIRECTORIES.md) - 原始碼樹狀結構與各項內容的位置
- [router/java/src/net/i2p/README.md](../router/java/src/net/i2p/README.md) - 路由器原始碼樹狀結構概觀
- [core/java/src/net/i2p/README.md](../core/java/src/net/i2p/README.md) - 核心函式庫原始碼樹狀結構概觀
- [docs/DEBUGGING.md](DEBUGGING.md) - 使用JDWP及其他工具進行執行時期除錯
- [docs/THEMING.md](THEMING.md) - 主控台與webapp主題系統
- [docs/LICENSES.md](LICENSES.md) - 第三方授權條款
- [docs/history.txt](history.txt) - 完整變更紀錄

### 子專案

- [apps/README.md](../apps/README.md) - 應用程式概觀
- [apps/addressbook/README.md](../apps/addressbook/README.md) - 位址簿應用程式
- [apps/desktopgui/README.md](../apps/desktopgui/README.md) - 桌面GUI應用程式
- [apps/i2pcontrol/README.md](../apps/i2pcontrol/README.md) - I2P控制API
- [apps/i2psnark/README.md](../apps/i2psnark/README.md) - I2PSnark位元傳輸（BT）客戶端
- [apps/i2ptunnel/README.md](../apps/i2ptunnel/README.md) - I2PTunnel應用程式
- [apps/imagegen/README.md](../apps/imagegen/README.md) - 影像產生工具
- [apps/jetty/README.md](../apps/jetty/README.md) - Jetty HTTP伺服器
- [apps/jrobin/README.md](../apps/jrobin/README.md) - JRobin監控函式庫
- [apps/ministreaming/README.md](../apps/ministreaming/README.md) - 最小化串流函式庫
- [apps/pack200/README.md](../apps/pack200/README.md) - pack200壓縮
- [apps/proxyscript/README.md](../apps/proxyscript/README.md) - 代理程式腳本
- [apps/routerconsole/README.md](../apps/routerconsole/README.md) - 路由器主控台
- [apps/sam/README.md](../apps/sam/README.md) - 簡易匿名訊息（SAM）
- [apps/streaming/README.md](../apps/streaming/README.md) - 串流函式庫
- [apps/susidns/README.md](../apps/susidns/README.md) - DNS伺服器
- [apps/susimail/README.md](../apps/susimail/README.md) - I2P電子郵件客戶端
- [apps/systray/README.md](../apps/systray/README.md) - 系統匣應用程式
- [core/README.md](../core/README.md) - 核心函式庫文件
- [installer/lib/jbigi/README.md](../installer/lib/jbigi/README.md) - 加密用原生JNI函式庫（GMP）

### 其他

- [docs/i2p-sessionban-nftables.md](i2p-sessionban-nftables.md) - 使用nftables管理I2P工作階段封鎖
- [installer/resources/README.md](../installer/resources/README.md) - 隨附的安裝程式資源
- [tools/scripts/README.md](../tools/scripts/README.md) - 開發與管理用的工具指令碼
- [tools/scripts/tests/README.md](../tools/scripts/tests/README.md) - 驗證與測試指令碼
