#!/bin/bash
# Shared steps of the three Linux system-package builds - build-deb.sh,
# build-rpm.sh and build-arch.sh. All three start from the same staged payload
# (ant preppkg-linux / gradle preppkg-linux) and all three have to do the same
# eight things to it before their own packer runs, so those eight live here:
# a package that is right in one format and wrong in another is the bug this
# file exists to prevent.
#
# Sourced, not run. The caller sets VERSION first.

pkg_init() {
    # pkg_init <version> <payload dir> - resolve the project root, the version
    # and the staged payload, and change into the project root. Called by all
    # three build scripts, which ant runs from the project root with ANT_BASEDIR
    # set and which are also run by hand.
    if [ -n "${ANT_BASEDIR:-}" ]; then
        BASEDIR="$ANT_BASEDIR"
    elif [ -n "${1:-}" ]; then
        # called with a version argument, so ant or gradle started us and the
        # working directory is already the project root
        BASEDIR="$(pwd)"
    else
        # run by hand: these scripts live in tools/scripts/, two levels below the
        # project root, which is where build.xml and the rest of the paths are
        SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[1]}")" && pwd)"
        BASEDIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
    fi
    cd "$BASEDIR" || return 1

    VERSION="${1:-}"
    PKG_TEMP_DIR="${2:-}"

    # The payload is staged under the build root, which both builds keep out of
    # the tree and both can be told to move (ant -Dbuild.root=, gradle
    # ext.pkgTempDir). The packers pass the path as an argument; run by hand, ask
    # either build what it is instead of guessing a location. Both answer with a
    # pkgTempDir=<path> line, which is what the sed picks out of the log.
    if [ -z "$PKG_TEMP_DIR" ] && command -v ant >/dev/null 2>&1; then
        PKG_TEMP_DIR=$(ant -q pkgTempDir 2>/dev/null | sed -n 's/.*pkgTempDir=\([^[:space:]]*\).*/\1/p' | tail -n 1)
    fi
    if [ -z "$PKG_TEMP_DIR" ] && [ -x "${BASEDIR}/gradlew" ]; then
        PKG_TEMP_DIR=$("${BASEDIR}/gradlew" -q pkgTempDir 2>/dev/null | sed -n 's/.*pkgTempDir=\([^[:space:]]*\).*/\1/p' | tail -n 1)
    fi

    if [ -z "$VERSION" ]; then
        if [ -f "${BASEDIR}/core/java/src/net/i2p/CoreVersion.java" ]; then
            VERSION=$(grep 'public static final String VERSION = "' "${BASEDIR}/core/java/src/net/i2p/CoreVersion.java" | sed -n 's/.*VERSION = "\(.*\)".*/\1/p')
        else
            VERSION=$(date +%Y%m%d)
        fi
    fi

    if [ ! -f build.xml ]; then
        echo "Error: Must be run from the project root directory (no build.xml here)." >&2
        return 1
    fi
    if [ ! -d "$PKG_TEMP_DIR" ]; then
        echo "Error: No payload at $PKG_TEMP_DIR/" >&2
        echo "  Run 'ant preppkg-linux-only' first, or pass the payload directory as the second argument." >&2
        return 1
    fi

    # The payload directory is always the build root's pkg-temp, in ant's layout
    # (${build.root}pkg-temp) and gradle's alike, so its parent is the build root.
    # Resolved through cd + pwd so a trailing slash or a relative path cannot
    # change that. Everything a packer stages goes under it, so a build -
    # successful or not - leaves nothing in the workspace but dist/*.
    PKG_BUILD_ROOT="$(cd "$PKG_TEMP_DIR" && pwd)"
    PKG_BUILD_ROOT="$(dirname "$PKG_BUILD_ROOT")"
}

# The package's fixed layout. The launcher, the systemd unit and the install
# scriptlets all resolve their paths from these four values, so they are stated
# once here and every generated file gets them from substitute_pkg_paths. The
# config dir is the data directory itself, not a .i2p inside it: the service
# user's home is /var/lib/i2p, so the default would put the keys and
# router.config one level below the directory the package owns and chowns.
I2P_PREFIX=/usr/share/i2p
I2P_DATA=/var/lib/i2p
I2P_LOGS=/var/log/i2p
I2P_USER=i2psvc

# Who the package says built it. Every package manager shows it, and none of
# them has a default that is not "(none)".
PKG_PACKAGER="${PKG_PACKAGER:-I2P+ <https://i2pplus.github.io/>}"

# The install resources. debian/, rpm/ and arch/ hold each format's own
# scriptlets and metadata; common/ holds what all three share - the service
# control script and the helper functions spliced into every scriptlet - and
# unix/ holds the systemd unit template. The four directories are exported
# because the build scripts read them out of here, and that is what makes them
# unused in this file.
PKG_RES_DIR="${PKG_RES_DIR:-installer/resources/platform-specific}"
SERVICE_HELPERS="$PKG_RES_DIR/common/service-helpers.sh"
COMMON_RES="$PKG_RES_DIR/common"
export DEBIAN_RES="$PKG_RES_DIR/debian"
export RPM_RES="$PKG_RES_DIR/rpm"
export ARCH_RES="$PKG_RES_DIR/arch"
export UNIX_RES="$PKG_RES_DIR/unix"

print_pkg_sha256() {
    # print_pkg_sha256 <file> - the "SHA256: <hash>" line both build systems
    # print for every shipped artifact. The packager knows the name it just
    # wrote, so it prints the line itself instead of leaving ant or gradle to
    # guess the name back from the version.
    local f=$1
    if command -v sha256sum >/dev/null 2>&1; then
        printf 'SHA256: %s\n' "$(sha256sum "$f" | cut -d' ' -f1)"
    fi
}

# What the packager calls its format in the header line and in the step lines:
# "Debian package", "RPM", "Arch package". Set by each build script before the
# first pkg_ output call, and the only per-format text in the whole output.
PKG_NAME=""

pkg_start() {
    # pkg_start - the one header line, naming the format and the version being
    # packaged. Both build systems run these scripts and pass their output
    # through, so this is the header a person sees under ant and under gradle.
    echo "Building I2P+ ${PKG_NAME} v${VERSION}..."
}

pkg_step() {
    # pkg_step <number> <text> - one numbered step of the build. All three
    # packagers run the same five, in this order: checking build tools, staging
    # the payload, creating the format's own files, building the package, and
    # checking the artifact. Same numbers and same wording for the deb, the rpm
    # and the arch package, so a CI log for one format reads against another's
    # line for line.
    echo "Step $1: $2..."
}

pkg_summary() {
    # pkg_summary <artifact> <glob> - the digest line, then what is sitting in
    # dist/ for this format. The glob is unquoted so it expands against dist/.
    print_pkg_sha256 "$1"
    echo "Packages in $DISTDIR:"
    ls -la "$BASEDIR/$DISTDIR"/$2 2>/dev/null || echo "No $2 files found"
}

pkg_cleanup() {
    # pkg_cleanup - the line printed before the staging directories go away. The
    # build script's own cleanup function runs after it, and the same function is
    # the EXIT trap, so a build that dies half way through cleans up without the
    # line claiming it did.
    echo "Clearing the staging directories..."
}

pkg_done() {
    # pkg_done <artifact> - the last line names the file that was written, which
    # is the one thing a person copies out of the log.
    echo "Done! $(basename "$1") in $DISTDIR/"
}

substitute_pkg_paths() {
    # substitute_pkg_paths <file>... - fill in the @I2P_*@ and @VERSION@
    # placeholders, in place.
    local f
    for f in "$@"; do
        sed -i -e "s|@I2P_PREFIX@|$I2P_PREFIX|g" \
               -e "s|@I2P_DATA@|$I2P_DATA|g" \
               -e "s|@I2P_LOGS@|$I2P_LOGS|g" \
               -e "s|@I2P_USER@|$I2P_USER|g" \
               -e "s|@VERSION@|$VERSION|g" \
               -e "s|@PACKAGER@|$PKG_PACKAGER|g" \
               "$f"
    done
}

splice_service_helpers() {
    local f
    # splice_service_helpers <file> - replace the "@INCLUDE service-helpers@"
    # line with the shared helper functions. A package manager runs a scriptlet
    # before the payload is on disk, so the scriptlet cannot source a file out of
    # the install tree and the text has to be in it at build time.
    for f in "$@"; do
        if ! grep -q '@INCLUDE service-helpers@' "$f"; then
            echo "Error: $f has no @INCLUDE service-helpers@ line." >&2
            return 1
        fi
        awk -v helpers="$SERVICE_HELPERS" '
            /@INCLUDE service-helpers@/ { while ((getline l < helpers) > 0) print l; close(helpers); next }
            { print }
        ' "$f" >"$f.spliced" || return 1
        mv "$f.spliced" "$f"
    done
}

prune_payload() {
    # prune_payload <payload-dir> - take out what only another platform, the
    # IzPack unpacker, or a hand-run tarball install would use. The staged
    # payload is the cross-platform tree every package format starts from; these
    # packages are Linux-only and install a service.
    #
    #   i2p.exe, *.bat, *.ps1, README-Windows.md   the Windows install
    #   *.command, net.i2p.router.plist.template,
    #   Start I2P Router.app                        the macOS install and its launchd daemon
    #   lib/wrapper/{win64,macosx*,freebsd64,solaris}
    #                                               the wrapper natives for hosts these packages are not for
    #   postinstall.sh, uninstall-i2p.sh, osid      the tarball and IzPack install steps, which
    #                                               the install scriptlets do instead, differently
    #   runplain.sh                                 the no-wrapper launcher: these packages run the
    #                                               router under the wrapper, and i2prouter-nowrapper
    #                                               is not a command they install
    #
    # What stays is what the router, the wrapper and the console read at run time,
    # plus the Linux wrapper natives for amd64 and arm64.
    #
    # The generic i2prouter goes with them: it is the same 2,100 lines for every
    # unix host, and its Linux-package-relevant half is decided at build time
    # here. The Debian-specific script from the resources directory is put in its
    # place by install_deb_launcher below.
    local dir=$1 p d
    for p in i2p.exe '*.bat' '*.ps1' README-Windows.md '*.command' \
             net.i2p.router.plist.template 'Start I2P Router.app' \
             postinstall.sh uninstall-i2p.sh osid runplain.sh i2prouter; do
        find "$dir" -maxdepth 1 -name "$p" -exec rm -rf {} +
    done
    for d in freebsd64 macosx macosx-arm64 solaris win64; do
        rm -rf "$dir/lib/wrapper/$d"
    done
}

move_man_out() {
    # move_man_out <payload-dir> <staging-dir> - the man pages go where man
    # looks, not in the install tree, so the payload's copy comes out of the
    # staged tree here. install_man_pages puts the pages in place from the
    # resources directory, so this only keeps a stray /usr/share/i2p/man out of
    # the package; it is not where the installed pages come from.
    local dir=$1 stage=$2
    if [ -d "$dir/man" ]; then
        mv "$dir/man" "$stage/man"
        find "$stage/man" -name 'i2prouter-nowrapper*' -delete
    fi
}

install_man_pages() {
    # install_man_pages <staging-dir> <package-root> - Debian layout for every
    # packer: <cmd>.1 in man1 and <cmd>.<lang>.1 in <lang>/man1. The stem is
    # split at the last dot only when what follows it looks like a locale tag, so
    # i2prouter.1 stays the English page and i2prouter.pt_BR.1 keeps its region.
    #
    # The pages come from the tracked resources directory, not the payload's copy
    # of it. The payload can lose that copy mid-invocation: ant runs each target
    # once per invocation, the updater chains delete the staged payload
    # (deletepkg-temp, which prepupdateRouter and prepupdateRouterConsole depend
    # on), and preppkg-unix, the target that stages the pages, does not restage
    # them once it has run. GitHub CI packed a .deb that way, and it shipped no
    # man pages. The resources directory is in the checkout and is what
    # preppkg-unix copies from, so reading it directly is the same content
    # whatever else ran first in the same invocation.
    local stage=$1 root=$2 f base stem last rest lang dest src
    src="$UNIX_RES/man"
    if [ ! -d "$src" ]; then
        src="$stage/man"
    fi
    if [ ! -d "$src" ]; then
        echo "Error: no man page directory at $src - none would be installed." >&2
        return 1
    fi
    # Count the installable pages before the loop. An empty directory leaves the
    # glob unexpanded, and cp then dies on a file literally named "*.1" - a
    # message that says nothing about the real defect, which is that the package
    # would ship no man pages at all. The nowrapper pages are not installable
    # here, so a directory holding only those counts as empty.
    if [ "$(find "$src" -maxdepth 1 -name '*.1' ! -name 'i2prouter-nowrapper*' | wc -l)" -eq 0 ]; then
        echo "Error: no man pages to install in $src - the package would ship none." >&2
        return 1
    fi
    for f in "$src"/*.1; do
        base=$(basename "$f")
        # The nowrapper pages describe a launcher these packages do not install.
        case $base in i2prouter-nowrapper*) continue ;; esac
        stem=${base%.1}
        last=${stem##*.}
        rest=${stem%.*}
        if [ "$last" != "$stem" ] && printf '%s\n' "$last" | grep -qE '^[a-z]{2}(_[A-Z]{2})?$'; then
            cmd=$rest
            lang=$last
        else
            cmd=$stem
            lang=
        fi
        if [ -n "$lang" ]; then
            dest="$root/usr/share/man/$lang/man1"
        else
            dest="$root/usr/share/man/man1"
        fi
        mkdir -p "$dest"
        cp "$f" "$dest/$cmd.1"
        chmod 644 "$dest/$cmd.1"
    done
}

normalize_payload_modes() {
    # normalize_payload_modes <package-root> - the packagers record the modes
    # they find, and the umask of whoever ran the build is not the umask of the
    # target: this payload has arrived 0640 files and 0770 directories, so a
    # router running as i2psvc - neither root nor in group root - could not read
    # its own lib/*.jar. Normalize the whole staged tree, then name what has to
    # be executable. The paths are the layout constants, so one call is right
    # for a deb, an rpm and an arch package alike.
    local root=$1 f
    chmod -R a+rX "$root"
    find "$root" -type d -exec chmod 755 {} +
    find "$root" -type f -exec chmod 644 {} +
    # The install tree is the one part of the payload the router has to be able
    # to rewrite for itself: an update from the console extracts i2pupdate.zip
    # over its own jars. The write access itself is an access entry the install
    # hook puts there (own_install_tree in service-helpers), and the entry's
    # mask is stored in the group bits of the mode - so the group bits here are
    # already rwx, and adding that entry cannot move the recorded mode. A 644
    # file would become 664 the moment the entry went on, and rpm -V and
    # pacman -Qkk both compare the mode, so the whole tree would verify as
    # modified for as long as the router is installed.
    if [ -d "$root$I2P_PREFIX" ]; then
        find "$root$I2P_PREFIX" -type d -exec chmod 2775 {} +
        find "$root$I2P_PREFIX" -type f -exec chmod 664 {} +
    fi
    for f in eepget eephead graceful_update hostping i2ping i2prouter; do
        if [ -f "$root$I2P_PREFIX/$f" ]; then
            chmod 775 "$root$I2P_PREFIX/$f"
        fi
    done
    if [ -d "$root$I2P_PREFIX/lib/wrapper" ]; then
        find "$root$I2P_PREFIX/lib/wrapper" -type f -name 'i2psvc*' -exec chmod 775 {} +
        find "$root$I2P_PREFIX/lib/wrapper" -type f -name 'libwrapper*' -exec chmod 664 {} +
    fi
    if [ -f "$root/usr/bin/i2prouter" ]; then
        chmod 755 "$root/usr/bin/i2prouter"
    fi
}

add_package_marker() {
    # add_package_marker <package-root> - leave a file in the install tree saying
    # a package manager owns it. The router reads it (InstallUpdate
    # .isPackageManagerInstall) and leaves updating to the package manager: a
    # package upgrade replaces the same jars a console update writes and cannot
    # tell afterwards that an update got there first. An operator who wants the
    # console to update anyway sets router.updateFromConsole in the config
    # directory, which is the router's own file and survives every upgrade.
    #
    # A file, not a setting: the config directory is created on first run, so a
    # package cannot pre-set anything in it, and a system property on the wrapper
    # command line would outrank whatever the operator later writes in
    # router.config. Call before normalize_payload_modes so the marker carries
    # the same mode as every other file in the tree.
    if [ -d "$1$I2P_PREFIX" ]; then
        : > "$1$I2P_PREFIX/package-install"
    fi
}

normalize_state_parent_dirs() {
    # normalize_state_parent_dirs <package-root> - keep every directory above the
    # two state directories world-traversable.
    #
    # The state directories are created after the mode pass, and mkdir -p builds
    # their parents under the build umask: on a 007 umask that leaves /var,
    # /var/lib and /var/log recorded 0770 in the archive. pacman applies recorded
    # modes to the host, so an Arch install set the machine's /var to 0770
    # root:root - and the service user, not in group root, could no longer walk
    # to its own data directory. i2prouter then failed with "Cannot create
    # /var/lib/i2p/run" on a package that had installed cleanly.
    #
    # Only the two state directories themselves are private (0700 and 0750);
    # everything above them is a system directory the package does not own.
    local root=$1 dir
    for dir in "$I2P_DATA" "$I2P_LOGS"; do
        while [ "$dir" != "/" ]; do
            dir=$(dirname "$dir")
            if [ -d "$root$dir" ]; then
                chmod 755 "$root$dir"
            fi
        done
    done
}

add_wrapper_config_dirs() {
    # add_wrapper_config_dirs <wrapper.config> - the router resolves i2p.dir.base
    # to the JVM's working directory and i2p.dir.config to the base when neither
    # property is set, so a router started by the wrapper from /usr/share/i2p
    # would try to write router.config, its keys and its logs into the read-only
    # install tree. Name both. The wrapper reads wrapper.java.additional as a
    # contiguous numbered sequence, so the new keys are numbered from the highest
    # one already in the file.
    local file=$1 last
    if [ ! -f "$file" ] ||
       grep -q '^wrapper\.java\.additional\.[0-9]*=-Di2p\.dir\.' "$file"; then
        return 0
    fi
    last=$(grep -oE '^wrapper\.java\.additional\.[0-9]+' "$file" |
           sed 's/.*\.//' | sort -n | tail -1)
    last=${last:-0}
    printf 'wrapper.java.additional.%d=-Di2p.dir.base=%s\n' "$((last + 1))" "$I2P_PREFIX" >>"$file"
    printf 'wrapper.java.additional.%d=-Di2p.dir.config=%s\n' "$((last + 2))" "$I2P_DATA" >>"$file"
}

rewrite_wrapper_config() {
    # rewrite_wrapper_config <wrapper.config> - name the install directory in the
    # wrapper's own configuration, not only in the JVM properties.
    #
    # The wrapper.config in the payload is the IzPack template: it spells the
    # install directory as $INSTALL_PATH, and the IzPack installer substitutes
    # that as it lays the files down. The wrapper does not expand it - it reads
    # the value as a path relative to itself - so a package that ships the
    # template as-is resolves wrapper.java.library.path to
    # /usr/share/i2p/$INSTALL_PATH/lib, never finds libwrapper.so, kills the JVM
    # at bootstrap and leaves the router unable to answer on the console port.
    # A Devuan container install of the .deb failed exactly that way: dpkg
    # reported success, the unit was enabled, and 127.0.0.1:7657 never answered.
    #
    # The log file goes to the log directory rather than to $INSTALL_PATH/logs:
    # the install tree is root-owned and the router runs as i2psvc, so it cannot
    # write there.
    local file=$1
    if [ ! -f "$file" ]; then
        echo "Error: $file is missing - the wrapper configuration is gone." >&2
        return 1
    fi
    sed -e 's|^\(wrapper\.logfile=\)[$]INSTALL_PATH/logs/|\1'"$I2P_LOGS"'/|' \
        -e 's|[$]INSTALL_PATH|'"$I2P_PREFIX"'|g' "$file" >"$file.pkg" &&
        mv "$file.pkg" "$file"
    if grep -q '[$]INSTALL_PATH' "$file"; then
        echo "Error: $file still holds an unsubstituted \$INSTALL_PATH." >&2
        return 1
    fi
    # prune_payload takes the wrapper natives for the hosts these packages are
    # not for, and the template still names them: a library.path entry the
    # payload does not carry is a directory the wrapper searches and never finds.
    # Drop those and renumber what is left in the same pass - the wrapper reads
    # the numbered keys as a contiguous sequence and stops at the first gap.
    payload=$(dirname "$file")
    awk -v payload="$payload" -v prefix="$I2P_PREFIX" '
        /^wrapper\.java\.library\.path\./ {
            val = substr($0, index($0, "=") + 1)
            rel = val
            sub("^" prefix, "", rel)
            if (system("test -d \"" payload rel "\"") != 0) next
            n++
            print "wrapper.java.library.path." n "=" val
            next
        }
        { print }
    ' "$file" >"$file.pkg" && mv "$file.pkg" "$file"
}

make_service_unit() {
    # make_service_unit <template> <out> - the systemd unit the tree already
    # ships, with its placeholders filled in for this layout: forking, the
    # wrapper's own start/stop/restart, and the pid file the wrapper writes in
    # the data directory. The hand-written unit this replaced exec'd a script
    # that did not exist, as a user that did not exist, with no ExecStop and no
    # PIDFile, and nothing ever enabled or started it.
    local template=$1 out=$2
    sed -e "s|@INSTALL_PATH@|$I2P_PREFIX|g" \
        -e "s|@I2P_CONFIG_DIR@|$I2P_DATA|g" \
        -e "s|^#USER_LINE@|User=$I2P_USER\nGroup=$I2P_USER|" \
        "$template" >"$out"
}

make_bin_shim() {
    # make_bin_shim <out> - the PATH entry. It is an exec of the payload's own
    # control script, not a second launcher: the build used to overwrite that
    # script with a six-line shim that exec'd i2prouter-nowrapper, a launcher
    # this tree never ships.
    local out=$1
    cat >"$out" <<EOF
#!/bin/sh
# Installed by the i2p package as /usr/bin/i2prouter.
exec $I2P_PREFIX/i2prouter "\$@"
EOF
    chmod 755 "$out"
}

install_service_launcher() {
    # install_service_launcher <payload-dir> - put the service control script
    # where the generic one was. The generic script resolves its directories
    # from the %INSTALL_PATH, %USER_HOME and %SYSTEM_java_io_tmpdir placeholders
    # the IzPack unpacker fills in, and no package manager substitutes any of
    # them - which is how a shipped i2prouter ended up with I2P="%INSTALL_PATH"
    # in it, a directory that does not exist. All three packagers use the same
    # layout, so they all use this one script.
    local dir=$1
    if [ ! -f "$COMMON_RES/i2prouter" ]; then
        echo "Error: $COMMON_RES/i2prouter is missing." >&2
        return 1
    fi
    cp "$COMMON_RES/i2prouter" "$dir/i2prouter"
    chmod 755 "$dir/i2prouter"
    substitute_pkg_paths "$dir/i2prouter"
}
