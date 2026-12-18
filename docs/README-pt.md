[![Java CI](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml/badge.svg)](https://github.com/I2PPlus/i2pplus/actions/workflows/ant.yml)
[![I2P+ Installer](../tools/badges/installer-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pinstall.exe)
[![I2P+ Update zip](../tools/badges/update-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2pupdate.zip)
[![I2P+ I2PSnark standalone](../tools/badges/i2psnark-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/i2psnark-standalone.zip)
[![I2P+ Javadocs](../tools/badges/javadocs-badge.svg)](https://github.com/I2PPlus/i2pplus/releases/download/continuous/javadoc.zip)
[![Docker](../tools/badges/docker-badge.svg)](../docker/README.md)
[![AppImage](../tools/badges/appimage-badge.svg)](../tools/appimage/README.md)

# I2P+

[<img src="../apps/routerconsole/resources/icons/flags_svg/ar.svg" width="24" height="18" title="العربية">](README-ar.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/bn.svg" width="24" height="18" title="বাংলা">](README-bn.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/xt.svg" width="24" height="18" title="བོད་ཡིག">](README-bo.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/cz.svg" width="24" height="18" title="Čeština">](README-cs.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/de.svg" width="24" height="18" title="Deutsch">](README-de.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/gr.svg" width="24" height="18" title="Ελληνικά">](README-el.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/es.svg" width="24" height="18" title="Español">](README-es.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ir.svg" width="24" height="18" title="فارسی">](README-fa.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/fr.svg" width="24" height="18" title="Français">](README-fr.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/il.svg" width="24" height="18" title="עברית">](README-he.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/in.svg" width="24" height="18" title="हिन्दी">](README-hi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/hu.svg" width="24" height="18" title="Magyar">](README-hu.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/id.svg" width="24" height="18" title="Bahasa Indonesia">](README-id.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/it.svg" width="24" height="18" title="Italiano">](README-it.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/jp.svg" width="24" height="18" title="日本語">](README-ja.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/kr.svg" width="24" height="18" title="한국어">](README-ko.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/nl.svg" width="24" height="18" title="Nederlands">](README-nl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pl.svg" width="24" height="18" title="Polski">](README-pl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pt.svg" width="24" height="18" title="Português">](README-pt.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ro.svg" width="24" height="18" title="Română">](README-ro.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ru.svg" width="24" height="18" title="Русский">](README-ru.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/th.svg" width="24" height="18" title="ภาษาไทย">](README-th.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tr.svg" width="24" height="18" title="Türkçe">](README-tr.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ua.svg" width="24" height="18" title="Українська">](README-uk.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/pk.svg" width="24" height="18" title="اردو">](README-ur.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/vn.svg" width="24" height="18" title="Tiếng Việt">](README-vi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/cn.svg" width="24" height="18" title="中文">](README-zh.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tw.svg" width="24" height="18" title="繁體中文">](README-zh_TW.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/az.svg" width="24" height="18" title="Azerbaijani">](README-az.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/lang_ca.svg" width="24" height="18" title="Català">](README-ca.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/dk.svg" width="24" height="18" title="Dansk">](README-da.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ee.svg" width="24" height="18" title="Eesti">](README-et.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/ph.svg" width="24" height="18" title="Filipino">](README-tl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/fi.svg" width="24" height="18" title="Suomi">](README-fi.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/no.svg" width="24" height="18" title="Norsk (bokmål)">](README-nb.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/af.svg" width="24" height="18" title="پښتو">](README-ps.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/sk.svg" width="24" height="18" title="Slovenčina">](README-sl.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/se.svg" width="24" height="18" title="Svenska">](README-sv.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/tz.svg" width="24" height="18" title="Kiswahili">](README-sw.md) [<img src="../apps/routerconsole/resources/icons/flags_svg/gb.svg" width="24" height="18" title="English">](../README.md)

Este é o código fonte do fork suave (soft-fork) da implementação Java do I2P.

Último lançamento: https://i2pplus.github.io/

## Instalação

Consulte [INSTALL.md](INSTALL.md) ou https://i2pplus.github.io/ para instruções de instalação.

### Nota do instalador do Windows

Com Java > 1.8 ou distribuições alternativas (AdoptOpenJDK, etc.), o exe do instalador pode falhar com erros "Java not found" ou "invalid/corrupt". Solução alternativa: extraia install.jar do exe e execute `java -jar install.jar` a partir da linha de comando.

## Documentação

https://geti2p.net/how

FAQ: https://geti2p.net/faq

API: https://i2pplus.github.io/javadoc/
ou execute 'ant javadoc' e depois inicie em build/javadoc/index.html

## Como contribuir / Programar no I2P

Por favor, verifique [HACKING.md](HACKING.md) e outros documentos no diretório docs.

## Compilando pacotes a partir do código fonte

Para obter o branch de desenvolvimento do controle de código fonte: https://github.com/I2PPlus/i2pplus/

### Pré-requisitos

- Java SDK (preferencialmente Oracle/Sun ou OpenJDK) 1.8.0 ou superior
  - Sistemas operacionais não-linux e JVMs: Veja
  - Certos subsistemas para embarcado (core, router, mstreaming, streaming, i2ptunnel)
- Apache Ant 1.9.8 ou superior
- As ferramentas xgettext, msgfmt e msgmerge instaladas do pacote GNU gettext
  http://www.gnu.org/software/gettext/
- O ambiente de compilação deve usar uma localização UTF-8.
- Para compilação de pacotes Debian: pacotes `dpkg-deb` e `fakeroot` (através do seu gerenciador de pacotes)
- Para o exe do IzPack 5 no Windows (`ant installer5`, `ant installer5-windows`): Python 3.
  `izpack2exe.py` do IzPack é Python 3, mas seu shebang diz `python`, então a compilação
  passa o interpretador explicitamente; sobrescreva com `izpack5.python`.

### Processo de compilação com Ant

Em sistemas x86 execute o seguinte (isso irá compilar usando IzPack4):

    ant pkg

Em sistemas não-x86, use uma das seguintes alternativas:

    ant installer-linux
    ant installer-freebsd
    ant installer-osx
    ant installer-windows

Se você quiser compilar com IzPack5, execute o(s) seguinte(s) comando(s). Eles baixam a
distribuição do IzPack 5 para `installer/lib/izpack/5/` no primeiro uso — o que exige
acesso à rede e ~95MB de espaço livre — e a mantêm atualizada automaticamente:

    ant installer5-linux
    ant installer5-freebsd
    ant installer5-osx
    ant installer5-windows

Para obtê-la ou atualizá-la sem compilar um instalador:

    ant download-izpack5

Para compilar uma atualização não assinada para uma instalação existente, execute:

    ant updater

Se você tiver problemas ao compilar um instalador completo (Java14 e versões posteriores podem gerar erros de compilação para izpack relacionados a pack200),
você pode compilar um zip de instalação completo que pode ser extraído e executado no local:

     ant zip-linux
     ant zip-freebsd
     ant zip-macos
     ant zip-windows

Execute 'ant' sem argumentos para ver outras opções de compilação.

Para criar um pacote autônomo para Debian/Ubuntu, Fedora, RHEL, openSUSE, Arch sem dependências externas de Jetty/Tomcat:
```bash
ant buildDeb     # Debian, Ubuntu
ant buildRpm     # Fedora, RHEL, openSUSE
ant buildArch    # Arch Linux
```

Isso cria um pacote `.deb` autônomo que inclui as bibliotecas Jetty e Tomcat agrupadas, sem dependências externas.

- [DEBIAN.md](DEBIAN.md) - Debian, Ubuntu: `.deb`
- [RPM.md](RPM.md) - Fedora, RHEL, openSUSE: `.rpm`
- [ARCH.md](ARCH.md) - Arch Linux: `.pkg.tar.zst`


Para criar um AppImage para Linux:
```bash
ant buildAppImage
```

Veja [tools/appimage/README.md](../tools/appimage/README.md) para detalhes.


Para mais informações sobre como executar o I2P no Docker, veja [docker/README.md](../docker/README.md)


## Informações de contato

Precisa de ajuda? Visite o canal IRC #saltR na rede IRC do I2P

Relatórios de bugs: https://i2pgit.org/i2p-hackers/i2p.i2p/-/issues ou https://github.com/I2PPlus/i2pplus/issues

## Licenças

I2P+ é licenciado sob a AGPL v.3.

Para as licenças dos vários subcomponentes, veja: [LICENSES.md](LICENSES.md)

## Veja também

### Documentação

- [docs/README.md](README.md) - Índice completo de documentação
- [docs/INSTALL.md](INSTALL.md) - Guia de instalação
- [docs/INSTALL-headless.md](INSTALL-headless.md) - Instalação headless (modo console)
- [docs/HACKING.md](HACKING.md) - Guia do desenvolvedor e sistemas de build
- [docs/DIRECTORIES.md](DIRECTORIES.md) - Layout da árvore de código fonte
- [docs/DEBUGGING.md](DEBUGGING.md) - Depuração em tempo de execução com JDWP e outras ferramentas
- [docs/i2p-sessionban-nftables.md](i2p-sessionban-nftables.md) - Gerenciamento de proibições de sessão I2P com nftables
- [docs/THEMING.md](THEMING.md) - Console and webapp theming system
- [docs/LICENSES.md](LICENSES.md) - Licenças de terceiros
- [docs/history.txt](history.txt) - Registro completo de alterações

### Sub-projects

- [apps/README.md](../apps/README.md) - Visão geral dos aplicativos
- [apps/addressbook/README.md](../apps/addressbook/README.md) - Aplicativo de catálogo de endereços
- [apps/desktopgui/README.md](../apps/desktopgui/README.md) - Aplicativo GUI de desktop
- [apps/i2pcontrol/README.md](../apps/i2pcontrol/README.md) - API de controle I2P
- [apps/i2psnark/README.md](../apps/i2psnark/README.md) - Cliente BitTorrent I2PSnark
- [apps/i2ptunnel/README.md](../apps/i2ptunnel/README.md) - Aplicativo de túnel I2P
- [apps/imagegen/README.md](../apps/imagegen/README.md) - Ferramentas de geração de imagem
- [apps/jetty/README.md](../apps/jetty/README.md) - Servidor HTTP Jetty
- [apps/jrobin/README.md](../apps/jrobin/README.md) - Biblioteca de monitoramento JRobin
- [apps/ministreaming/README.md](../apps/ministreaming/README.md) - Biblioteca de streaming mínima
- [apps/pack200/README.md](../apps/pack200/README.md) - Compressão Pack200
- [apps/proxyscript/README.md](../apps/proxyscript/README.md) - Scripts proxy
- [apps/routerconsole/README.md](../apps/routerconsole/README.md) - Console do router
- [apps/sam/README.md](../apps/sam/README.md) - Simple Anonymous Messaging
- [apps/streaming/README.md](../apps/streaming/README.md) - Biblioteca de streaming
- [apps/susidns/README.md](../apps/susidns/README.md) - Servidor DNS
- [apps/susimail/README.md](../apps/susimail/README.md) - Cliente de email I2P
- [apps/systray/README.md](../apps/systray/README.md) - Aplicativo de bandeja do sistema
- [core/README.md](../core/README.md) - Documentação da biblioteca core
- [installer/lib/jbigi/README.md](../installer/lib/jbigi/README.md) - Biblioteca JNI nativa para criptografia (GMP)

### Misc

- [docs/i2p-sessionban-nftables.md](i2p-sessionban-nftables.md) - Gerenciamento de proibições de sessão I2P com nftables
- [installer/resources/README.md](../installer/resources/README.md) - Recursos do instalador agrupados
- [tools/scripts/README.md](../tools/scripts/README.md) - Scripts utilitários para desenvolvimento e administração
- [tools/scripts/tests/README.md](../tools/scripts/tests/README.md) - Scripts de validação e teste



- [docker/README.md](../docker/README.md) - Executar I2P+ no Docker

