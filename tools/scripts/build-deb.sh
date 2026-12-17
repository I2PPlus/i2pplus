#!/bin/bash
# Build I2P+ Debian package without system dependencies
# Usage: ./build-deb.sh [version]

set -e

# Use ant's basedir if set, otherwise detect from script location
if [ -n "$ANT_BASEDIR" ]; then
    BASEDIR="$ANT_BASEDIR"
elif [ -n "$1" ]; then
    # If called with a version arg, we're likely being called from ant
    # Use current directory as basedir
    BASEDIR="$(pwd)"
else
    # Run by hand: the script lives in tools/scripts/, two levels below the
    # project root, which is where build.xml and the rest of the paths are.
    SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
    BASEDIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
fi
cd "$BASEDIR"

VERSION="${1:-}"
PKG_TEMP_DIR="${2:-}"

# The payload is staged under the build root, which both builds keep out of the
# tree and both can be told to move (ant -Dbuild.root=, gradle ext.pkgTempDir).
# ant and gradle pass the path as an argument when they run this script; run by
# hand, ask either build what it is instead of guessing a location. Both answer
# with a pkgTempDir=<path> line, which is what the sed picks out of the log.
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

# Where the deb build stages its payload and the .deb output. dist/ is the one
# directory this script is allowed to leave files in - the installer, the update
# zips and the reports are the workspace's build artifacts, and everything else the
# build touches belongs under the build root, which both builds wipe.
DISTDIR="dist"

echo "Building I2P+ Debian package v${VERSION}..."

mkdir -p "$DISTDIR"

echo "Step 1: Checking build artifacts..."
if [ ! -f "build.xml" ]; then
    echo "Error: Must be run from the project root directory (no build.xml here)."
    exit 1
fi
# dpkg-deb is the one tool this build cannot do without, and the archive has to
# record root:root for every path whatever uid ran the build. dpkg-deb 1.19 and
# newer do that on their own with --root-owner-group; an older one needs fakeroot
# wrapped around it. Checked here so the answer is a package name, not a
# "command not found" three quarters of the way through a 42 MB build.
if ! command -v dpkg-deb >/dev/null 2>&1; then
    echo "Error: dpkg-deb is missing - install it with 'apt install dpkg-dev'."
    exit 1
fi
if dpkg-deb --help 2>&1 | grep -q -- '--root-owner-group'; then
    DPKG_DEB="dpkg-deb --root-owner-group"
elif command -v fakeroot >/dev/null 2>&1; then
    DPKG_DEB="fakeroot dpkg-deb"
else
    echo "Error: this dpkg-deb has no --root-owner-group and fakeroot is not installed."
    echo "  Install fakeroot with 'apt install fakeroot', or a newer dpkg-dev."
    exit 1
fi
if [ ! -d "$PKG_TEMP_DIR" ]; then
    echo "Error: No payload at $PKG_TEMP_DIR/"
    echo "  Run 'ant preppkg-linux' first, or pass the payload directory as the second argument."
    exit 1
fi

# Stage the deb's own directories next to the payload, under the build root, so a
# build - successful or not - leaves nothing in the workspace but dist/*.deb. The
# older flow this replaced staged them in the repo root as ..debian-pkg/ and deb-tmp/
# and cleaned them only on the success path, so an aborted build left them behind.
# The payload directory is always the build root's pkg-temp, both in ant's layout
# (${build.root}pkg-temp) and gradle's, so its parent is the build root. Resolved
# through cd + pwd so a trailing slash or a relative path cannot change that.
_build_root="$(cd "$PKG_TEMP_DIR" && pwd)"; _build_root="$(dirname "$_build_root")"
BUILD_DIR="${_build_root}/debian-pkg"
TMP_DEB="${_build_root}/deb-tmp"
SRC_BACKUP="${_build_root}/deb-src-backup"

# The bundled-libs patch below edits two tracked sources. They are restored from a
# copy taken here, on every exit path, rather than from git: a git checkout would
# also throw away whatever the person running the build had in those files, and a
# build that dies half way through would leave the patched copies in the tree.
PATCHED_SOURCES=(
    apps/routerconsole/java/src/net/i2p/router/web/WebAppConfiguration.java
    apps/routerconsole/java/src/net/i2p/router/web/RouterConsoleRunner.java
)

cleanup_deb_build() {
    rm -rf "$BUILD_DIR" "$TMP_DEB"
    for f in "${PATCHED_SOURCES[@]}"; do
        if [ -f "${SRC_BACKUP}/${f}" ]; then
            cp -a "${SRC_BACKUP}/${f}" "$f" || true
        fi
    done
    rm -rf "$SRC_BACKUP"
    # Left from the dpkg-buildpackage flow this script replaced.
    rm -rf debian .pc history.txt
    rm -f core/c/jbigi/*.o core/c/jbigi/*.so core/c/jcpuid/*.o core/c/jcpuid/*.so
}
trap cleanup_deb_build EXIT

echo "Step 2: Setting up debian build directory..."
rm -rf "$BUILD_DIR" "$TMP_DEB"
mkdir -p "$BUILD_DIR/debian"
mkdir -p "$BUILD_DIR/I2P"
mkdir -p "$TMP_DEB"

# Copy pkg-temp contents
echo "Copying $PKG_TEMP_DIR to build directory..."
cp -a "$PKG_TEMP_DIR"/* "$BUILD_DIR/I2P/" 2>/dev/null

# Copy jbigi native libs for multi-arch Linux support
if [ -d "installer/lib/jbigi" ]; then
    mkdir -p "$BUILD_DIR/I2P/lib/jbigi"
    cp installer/lib/jbigi/libjbigi-linux-*.so "$BUILD_DIR/I2P/lib/jbigi/" 2>/dev/null || true
fi

# The payload is the cross-platform tree every package format starts from. This
# package is Linux-only and installs a service, so what only another platform,
# the IzPack unpacker, or a hand-run tarball install would use comes back out:
#
#   i2p.exe, *.bat, *.ps1, README-Windows.md   the Windows install
#   *.command, net.i2p.router.plist.template,
#   Start I2P Router.app                        the macOS install and its launchd daemon
#   lib/wrapper/{win64,macosx*,freebsd64,solaris}
#                                               the wrapper natives for hosts this package is not for
#   postinstall.sh, uninstall-i2p.sh, osid      the tarball and IzPack install steps, which
#                                               preinst and postinst do instead, differently
#   runplain.sh                                 the no-wrapper launcher: this package runs the
#                                               router under the wrapper, and i2prouter-nowrapper
#                                               is not a command it installs
#
# What stays is what the router, the wrapper and the console read at run time,
# plus the Linux wrapper natives for the two Debian architectures this package
# carries (amd64 and arm64).
#
# The generic i2prouter goes with them: it is the same 2,100 lines for every unix
# host, and its Debian-relevant half is decided at build time here. The
# Debian-specific script from installer/resources/platform-specific/debian is
# put in its place below, with the three directories named in it.
for p in i2p.exe '*.bat' '*.ps1' README-Windows.md '*.command' \
         net.i2p.router.plist.template 'Start I2P Router.app' \
         postinstall.sh uninstall-i2p.sh osid runplain.sh i2prouter; do
    find "$BUILD_DIR/I2P" -maxdepth 1 -name "$p" -exec rm -rf {} +
done
for d in freebsd64 macosx macosx-arm64 solaris win64; do
    rm -rf "$BUILD_DIR/I2P/lib/wrapper/$d"
done

# The man pages go where man looks, not in the install tree: <cmd>.1 belongs in
# /usr/share/man/man1 and <cmd>.<lang>.1 in /usr/share/man/<lang>/man1. Moved out
# of the payload here and installed in step 4. The i2prouter-nowrapper pages
# describe a launcher this package does not install, so they go.
if [ -d "$BUILD_DIR/I2P/man" ]; then
    mv "$BUILD_DIR/I2P/man" "$BUILD_DIR/man"
    find "$BUILD_DIR/man" -name 'i2prouter-nowrapper*' -delete
fi

# Copy history.txt
cp docs/history.txt "$BUILD_DIR/" 2>/dev/null || true

# The deb's own fixed layout. The launcher, the systemd unit and the maintainer
# scripts all resolve their paths from these four values, so they are stated
# once here rather than repeated in each generated file. The config dir is the
# data directory itself, not a .i2p inside it: the service user's home is
# /var/lib/i2p, so the default would put the keys and router.config one level
# below the directory the package owns and chowns.
I2P_PREFIX=/usr/share/i2p
I2P_DATA=/var/lib/i2p
I2P_LOGS=/var/log/i2p
I2P_USER=i2psvc

# The Debian-only install resources: the launcher, the control file and the four
# maintainer scripts. They are kept as files in the tree, not heredocs inside
# this script, so they can be read, shell-checked and diffed on their own. Each
# holds @I2P_*@ (and @VERSION@) placeholders, filled in by substitute_deb_paths
# below - the same placeholder style the tree's i2prouter.service template uses.
DEB_RES="installer/resources/platform-specific/debian"
if [ ! -d "$DEB_RES" ]; then
    echo "Error: $DEB_RES/ is missing - the Debian install resources are gone."
    exit 1
fi

substitute_deb_paths() {
    # substitute_deb_paths <file>... - fill in the placeholders, in place.
    for f in "$@"; do
        sed -i -e "s|@I2P_PREFIX@|$I2P_PREFIX|g" \
               -e "s|@I2P_DATA@|$I2P_DATA|g" \
               -e "s|@I2P_LOGS@|$I2P_LOGS|g" \
               -e "s|@I2P_USER@|$I2P_USER|g" \
               -e "s|@VERSION@|$VERSION|g" \
               "$f"
    done
}

echo "Step 3: Creating debian package files..."

# The Debian-specific launcher, in place of the generic one just removed. The
# generic script resolves its directories from the %INSTALL_PATH, %USER_HOME and
# %SYSTEM_java_io_tmpdir placeholders the IzPack unpacker fills in, and dpkg never
# substitutes any of them - which is how a shipped i2prouter ended up with
# I2P="%INSTALL_PATH" in it, a directory that does not exist. Here the three
# directories are named directly, from the same four values every other generated
# file uses.
if [ ! -f "$DEB_RES/i2prouter" ]; then
    echo "Error: $DEB_RES/i2prouter is missing."
    exit 1
fi
cp "$DEB_RES/i2prouter" "$BUILD_DIR/I2P/i2prouter"
chmod 755 "$BUILD_DIR/I2P/i2prouter"
substitute_deb_paths "$BUILD_DIR/I2P/i2prouter"

# The router resolves i2p.dir.base to the JVM's working directory and
# i2p.dir.config to the base when neither property is set, so a router started
# by the wrapper from /usr/share/i2p would try to write router.config, its keys
# and its logs into the read-only install tree. Name both. The wrapper reads
# wrapper.java.additional as a contiguous numbered sequence, so the new keys are
# numbered from the highest one already in the file.
if [ -f "$BUILD_DIR/I2P/wrapper.config" ] &&
   ! grep -q '^wrapper\.java\.additional\.[0-9]*=-Di2p\.dir\.' "$BUILD_DIR/I2P/wrapper.config"; then
    _last=$(grep -oE '^wrapper\.java\.additional\.[0-9]+' "$BUILD_DIR/I2P/wrapper.config" |
            sed 's/.*\.//' | sort -n | tail -1)
    _last=${_last:-0}
    printf 'wrapper.java.additional.%d=-Di2p.dir.base=%s\n' "$((_last + 1))" "$I2P_PREFIX" \
        >> "$BUILD_DIR/I2P/wrapper.config"
    printf 'wrapper.java.additional.%d=-Di2p.dir.config=%s\n' "$((_last + 2))" "$I2P_DATA" \
        >> "$BUILD_DIR/I2P/wrapper.config"
fi

# Patch code for bundled libs (remove system Tomcat dependencies).
# Note this edits the sources; the payload above was already copied from the built
# jars, so nothing in this .deb is compiled from them - the patch is kept because the
# source-build flow that consumed it may come back, and made safe either way.
echo "Patching code for bundled libs..."
mkdir -p "$(dirname "${SRC_BACKUP}")"
for f in "${PATCHED_SOURCES[@]}"; do
    if [ -f "$f" ]; then
        mkdir -p "${SRC_BACKUP}/$(dirname "$f")"
        cp -a "$f" "${SRC_BACKUP}/${f}"
    fi
done
if grep -q "SimpleInstanceManager" apps/routerconsole/java/src/net/i2p/router/web/WebAppConfiguration.java 2>/dev/null; then
    sed -i 's/import org.apache.tomcat.SimpleInstanceManager;//' apps/routerconsole/java/src/net/i2p/router/web/WebAppConfiguration.java
    sed -i 's/context.getServletContext().setAttribute("org.apache.tomcat.InstanceManager", new SimpleInstanceManager());/\/\/ Removed for bundled libs/' apps/routerconsole/java/src/net/i2p/router/web/WebAppConfiguration.java
fi
if grep -q "realm.update\|realm.putUser" apps/routerconsole/java/src/net/i2p/router/web/RouterConsoleRunner.java 2>/dev/null; then
    sed -i 's/realm\.putUser/realm.update/g' apps/routerconsole/java/src/net/i2p/router/web/RouterConsoleRunner.java
fi

# /usr/bin/i2prouter is the PATH entry for the payload's own control script -
# the Java Service Wrapper script that implements start, stop, restart, status
# and install. The build used to overwrite that script in the payload with a
# six-line shim that exec'd i2prouter-nowrapper, a launcher this tree never
# ships, which is where "./i2prouter-nowrapper: not found" came from and why the
# wrapper was never reached.
cat > "$BUILD_DIR/i2prouter-bin" << EOF
#!/bin/sh
# Installed by the i2p package as /usr/bin/i2prouter.
exec $I2P_PREFIX/i2prouter "\$@"
EOF
chmod 755 "$BUILD_DIR/i2prouter-bin"

# The systemd unit the tree already ships, with its placeholders filled in for
# this layout: forking, the wrapper's own start/stop/restart, and the pid file
# the wrapper writes in the data directory. The hand-written unit this replaces
# exec'd a script that did not exist, as a user that did not exist, with no
# ExecStop and no PIDFile, and nothing ever enabled or started it.
if [ ! -f installer/resources/platform-specific/unix/i2prouter.service ]; then
    echo "Error: installer/resources/platform-specific/unix/i2prouter.service is missing."
    exit 1
fi
sed -e "s|@INSTALL_PATH@|$I2P_PREFIX|g" \
    -e "s|@I2P_CONFIG_DIR@|$I2P_DATA|g" \
    -e "s|^#USER_LINE@|User=$I2P_USER\nGroup=$I2P_USER|" \
    installer/resources/platform-specific/unix/i2prouter.service > "$BUILD_DIR/i2p.service"

echo "Step 4: Building .deb packages..."

# Manual dpkg-deb build for i2p package
echo "Building i2p package..."
rm -rf "$TMP_DEB"
mkdir -m 755 -p "$TMP_DEB/DEBIAN"
mkdir -p "$TMP_DEB/usr/share/i2p"
mkdir -p "$TMP_DEB/usr/bin"
mkdir -p "$TMP_DEB/var/lib/i2p"
mkdir -p "$TMP_DEB/var/log/i2p"
mkdir -p "$TMP_DEB/lib/systemd/system"

# Copy I2P files
cp -a "$BUILD_DIR/I2P/"* "$TMP_DEB/usr/share/i2p/"

# The install tree's own pointers to the two writable directories, so a user
# browsing the install finds the data and the logs beside the program.
ln -sf "$I2P_DATA" "$TMP_DEB/usr/share/i2p/config"
ln -sf "$I2P_LOGS" "$TMP_DEB/usr/share/i2p/logs"

# dpkg-deb records the modes it finds, and the umask of whoever ran the build is
# not the umask of the target: this payload arrived 0640 files and 0770
# directories, so a router running as i2psvc - neither root nor in group root -
# could not read its own lib/*.jar. Normalize the tree, then name what has to be
# executable.
chmod -R a+rX "$TMP_DEB/usr/share/i2p"
find "$TMP_DEB/usr/share/i2p" -type d -exec chmod 755 {} +
find "$TMP_DEB/usr/share/i2p" -type f -exec chmod 644 {} +
for f in eepget eephead graceful_update hostping i2ping i2prouter; do
    if [ -f "$TMP_DEB/usr/share/i2p/$f" ]; then
        chmod 755 "$TMP_DEB/usr/share/i2p/$f"
    fi
done
if [ -d "$TMP_DEB/usr/share/i2p/lib/wrapper" ]; then
    find "$TMP_DEB/usr/share/i2p/lib/wrapper" -type f -name 'i2psvc*' -exec chmod 755 {} +
    find "$TMP_DEB/usr/share/i2p/lib/wrapper" -type f -name 'libwrapper*' -exec chmod 644 {} +
fi

# The PATH entry, and the unit.
cp "$BUILD_DIR/i2prouter-bin" "$TMP_DEB/usr/bin/i2prouter"
chmod 755 "$TMP_DEB/usr/bin/i2prouter"
cp "$BUILD_DIR/i2p.service" "$TMP_DEB/lib/systemd/system/i2p.service"
chmod 644 "$TMP_DEB/lib/systemd/system/i2p.service"

# The man pages, in Debian layout: <cmd>.1 in man1 and <cmd>.<lang>.1 in
# <lang>/man1. The stem is split at the last dot only when what follows it looks
# like a locale tag, so i2prouter.1 stays the English page and i2prouter.pt_BR.1
# keeps its region.
if [ -d "$BUILD_DIR/man" ]; then
    for f in "$BUILD_DIR"/man/*.1; do
        base=$(basename "$f")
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
            dest="$TMP_DEB/usr/share/man/$lang/man1"
        else
            dest="$TMP_DEB/usr/share/man/man1"
        fi
        mkdir -p "$dest"
        cp "$f" "$dest/$cmd.1"
        chmod 644 "$dest/$cmd.1"
    done
fi

# The two directories the service user owns. They ship empty; the maintainer
# scripts do the chown, since the user is created at install time.
chmod 700 "$TMP_DEB/var/lib/i2p"
chmod 750 "$TMP_DEB/var/log/i2p"

# ---------------------------------------------------------------------------
# The control file and the four maintainer scripts.
#
# These go straight into DEBIAN/, the only place dpkg reads them from. They used
# to be written beside a debian/control in the staging directory that nothing
# installed, so the built package carried a control file and no scripts at all:
# no user was created, no directory was owned, nothing was enabled, and nothing
# was started.
#
# The text of each is a file in installer/resources/platform-specific/debian/;
# only the placeholders are filled in here, so what ships is what is in the
# tree. dpkg needs control readable and the four scripts executable.
# ---------------------------------------------------------------------------
for f in control.in preinst postinst prerm postrm; do
    if [ ! -f "$DEB_RES/$f" ]; then
        echo "Error: $DEB_RES/$f is missing."
        exit 1
    fi
    dest="$TMP_DEB/DEBIAN/${f%.in}"
    cp "$DEB_RES/$f" "$dest"
    substitute_deb_paths "$dest"
    if [ "$f" = control.in ]; then
        chmod 644 "$dest"
    else
        chmod 755 "$dest"
    fi
done

# Build package
DEB_FILE="$BASEDIR/$DISTDIR/i2p_${VERSION}_all.deb"
$DPKG_DEB --build "$TMP_DEB" "$DEB_FILE"

# Step 5: the artifact checks its own shape. Everything above is a set of
# invariants - the scripts are installed, the launchers are the real ones, the
# unit names files that exist, the modes are readable by the service user - and
# each one has been broken by this build at least once. A package that fails
# them is not shipped.
echo "Step 5: Checking the package..."
if ! tools/scripts/tests/checkdebpackage.sh "$DEB_FILE"; then
    echo "Error: $DEB_FILE failed its package checks - not shipping it." >&2
    exit 1
fi

echo "Packages in $DISTDIR:"
ls -la "$BASEDIR/$DISTDIR/"*.deb 2>/dev/null || echo "No .deb files found"

# Cleanup - the same function the EXIT trap runs, called here so the message lands
# before the summary. The trap is what covers a build that dies half way through.
cd "$BASEDIR"
echo "Restoring the patched sources and clearing the staging directories..."
cleanup_deb_build

echo "Done! .deb files in dist/"
