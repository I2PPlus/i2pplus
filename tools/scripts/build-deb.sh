#!/bin/bash
# Build the I2P+ Debian package: one .deb that installs the router as a started,
# enabled system service supervised by the Java Service Wrapper.
# Usage: build-deb.sh [version] [payload dir]

set -e

# The argument resolution and the eight steps every Linux system package needs -
# the layout, the payload pruning, the mode normalization, the systemd unit, the
# launcher, the man pages, the wrapper.config keys and the placeholder
# substitution - are shared with the rpm and arch builds.
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/pkg-common.sh"

pkg_init "$@" || exit 1

# Where the deb build stages its payload and the .deb output. dist/ is the one
# directory this script is allowed to leave files in - the installer, the update
# zips and the reports are the workspace's build artifacts, and everything else the
# build touches belongs under the build root, which both builds wipe.
DISTDIR="dist"
PKG_NAME="Debian package"

pkg_start

mkdir -p "$DISTDIR"

pkg_step 1 "Checking build tools"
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

# Stage the deb's own directories next to the payload, under the build root, so a
# build - successful or not - leaves nothing in the workspace but dist/*.deb. The
# older flow this replaced staged them in the repo root as ..debian-pkg/ and
# deb-tmp/ and cleaned them only on the success path, so an aborted build left
# them behind.
BUILD_DIR="${PKG_BUILD_ROOT}/debian-pkg"
TMP_DEB="${PKG_BUILD_ROOT}/deb-tmp"
SRC_BACKUP="${PKG_BUILD_ROOT}/deb-src-backup"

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

pkg_step 2 "Staging the payload"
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

# Take out what only another platform or another install method would use, and
# move the man pages out of the install tree - both are the same for the deb,
# the rpm and the arch package, so they live in tools/scripts/pkg-common.sh.
prune_payload "$BUILD_DIR/I2P"
move_man_out "$BUILD_DIR/I2P" "$BUILD_DIR"

# Copy history.txt
cp docs/history.txt "$BUILD_DIR/" 2>/dev/null || true

# The Debian-only install resources: the control file and the four maintainer
# scripts. They are kept as files in the tree, not heredocs inside this script,
# so they can be read, shell-checked and diffed on their own. Each holds
# @I2P_*@ placeholders and an @INCLUDE service-helpers@ line, filled in and
# spliced below - the same placeholder style the tree's i2prouter.service
# template uses.
DEB_RES="$DEBIAN_RES"
if [ ! -d "$DEB_RES" ]; then
    echo "Error: $DEB_RES/ is missing - the Debian install resources are gone."
    exit 1
fi

pkg_step 3 "Creating ${PKG_NAME} files"

# The Debian-specific launcher, in place of the generic one prune_payload removed.
install_service_launcher "$BUILD_DIR/I2P" || exit 1

rewrite_wrapper_config "$BUILD_DIR/I2P/wrapper.config" || exit 1
add_wrapper_config_dirs "$BUILD_DIR/I2P/wrapper.config"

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

make_bin_shim "$BUILD_DIR/i2prouter-bin"
if [ ! -f "$UNIX_RES/i2prouter.service" ]; then
    echo "Error: $UNIX_RES/i2prouter.service is missing."
    exit 1
fi
make_service_unit "$UNIX_RES/i2prouter.service" "$BUILD_DIR/i2p.service"

pkg_step 4 "Building the ${PKG_NAME}"

# Manual dpkg-deb build for i2p package
rm -rf "$TMP_DEB"
mkdir -p "$TMP_DEB/DEBIAN"
chmod 755 "$TMP_DEB/DEBIAN"
mkdir -p "$TMP_DEB/usr/share/i2p"
mkdir -p "$TMP_DEB/usr/bin"
mkdir -p "$TMP_DEB/var/lib/i2p"
mkdir -p "$TMP_DEB/var/log/i2p"
mkdir -p "$TMP_DEB/lib/systemd/system"

# Copy I2P files
cp -a "$BUILD_DIR/I2P/"* "$TMP_DEB/usr/share/i2p/"

# Nothing in the install tree points into the two writable directories. The
# install tree is the read-only tree Debian policy puts under /usr/share, and a
# logs/ entry in it is also the marker the router's own startup reads to decide
# the install is a pre-0.9 install that keeps its data beside the program: on
# that path it writes router.config, the keys, the cache and the logs into
# /usr/share/i2p, where the service user cannot write them. The two writable
# directories are named to the router by wrapper.config instead.

# The PATH entry, and the unit.
cp "$BUILD_DIR/i2prouter-bin" "$TMP_DEB/usr/bin/i2prouter"
cp "$BUILD_DIR/i2p.service" "$TMP_DEB/lib/systemd/system/i2p.service"

install_man_pages "$BUILD_DIR" "$TMP_DEB"

# Everything is in place, so the modes are set once, here, over the whole tree.
# The marker goes in first, so it carries the same mode as the rest of the tree.
add_package_marker "$TMP_DEB"
normalize_payload_modes "$TMP_DEB"

# The two directories the service user owns. They ship empty; the maintainer
# scripts do the chown, since the user is created at install time.
chmod 700 "$TMP_DEB/var/lib/i2p"
chmod 750 "$TMP_DEB/var/log/i2p"
normalize_state_parent_dirs "$TMP_DEB"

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
for res in control.in preinst postinst prerm postrm; do
    if [ ! -f "$DEB_RES/$res" ]; then
        echo "Error: $DEB_RES/$res is missing."
        exit 1
    fi
    dest="$TMP_DEB/DEBIAN/${res%.in}"
    cp "$DEB_RES/$res" "$dest"
    substitute_pkg_paths "$dest"
    if [ "$res" != control.in ]; then
        splice_service_helpers "$dest" || exit 1
    fi
    if [ "$res" = control.in ]; then
        chmod 644 "$dest"
    else
        chmod 755 "$dest"
    fi
done

# The one packaged file the operator edits: wrapper.config holds the memory limit
# and the wrapper options. Declaring it a conffile is what carries a hand edit
# through an upgrade - dpkg keeps the edited file on disk, writes the packaged one
# beside it, and takes the edited file away only on --purge. The path is built from
# the layout constants rather than a resource file, so it cannot drift from where
# the payload actually puts the file.
printf '%s\n' "$I2P_PREFIX/wrapper.config" >"$TMP_DEB/DEBIAN/conffiles"
chmod 644 "$TMP_DEB/DEBIAN/conffiles"

# Build package
DEB_FILE="$BASEDIR/$DISTDIR/i2p_${VERSION}_all.deb"
$DPKG_DEB --build "$TMP_DEB" "$DEB_FILE"

# Step 5: the artifact checks its own shape. Everything above is a set of
# invariants - the scripts are installed, the launchers are the real ones, the
# unit names files that exist, the modes are readable by the service user - and
# each one has been broken by this build at least once. A package that fails
# them is not shipped.
pkg_step 5 "Checking the package"
if ! tools/scripts/tests/checkservicepackage.sh "$DEB_FILE"; then
    echo "Error: $DEB_FILE failed its package checks - not shipping it." >&2
    exit 1
fi

pkg_summary "$DEB_FILE" '*.deb'

# Cleanup - the same function the EXIT trap runs, called here so the two cleanup
# lines land before the final line. The trap is what covers a build that dies
# half way through.
cd "$BASEDIR"
echo "Restoring the patched sources..."
pkg_cleanup
cleanup_deb_build

pkg_done "$DEB_FILE"
