#!/bin/bash
# Build the I2P+ RPM: one noarch .rpm that installs the router as a started,
# enabled system service supervised by the Java Service Wrapper, with the same
# layout as the .deb - see docs/DEBIAN.md.
# Usage: build-rpm.sh [version] [payload dir]

set -e

# The argument resolution and the eight steps every Linux system package needs -
# the layout, the payload pruning, the mode normalization, the systemd unit, the
# launcher, the man pages, the wrapper.config keys and the placeholder
# substitution - are shared with the deb and arch builds.
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/pkg-common.sh"

pkg_init "$@" || exit 1

DISTDIR="dist"
PKG_NAME="RPM package"

pkg_start

mkdir -p "$DISTDIR"

pkg_step 1 "Checking build tools"
# rpmbuild is the one tool this build cannot do without: unlike a .deb, an RPM
# carries a binary header of digests, dependencies and scriptlets, and only the
# rpm toolchain writes it. Checked here so the answer is a package name, not a
# "command not found" three quarters of the way through a 42 MB build.
if ! command -v rpmbuild >/dev/null 2>&1; then
    echo "Error: rpmbuild is missing."
    echo "  Fedora/RHEL: 'dnf install rpm-build'.   openSUSE: 'zypper install rpm-build'."
    echo "  Debian/Ubuntu (to build an rpm here): 'apt install rpm'."
    exit 1
fi
if ! command -v rpm >/dev/null 2>&1; then
    echo "Error: rpm is missing - the query tool the package checks read the"
    echo "  metadata out of. Install it with the same package as rpmbuild."
    exit 1
fi

# Everything this build stages lives under the build root, which both builds
# wipe, so an aborted run leaves nothing in the workspace but dist/*.rpm.
BUILD_DIR="${PKG_BUILD_ROOT}/rpm-pkg"
TOPDIR="${PKG_BUILD_ROOT}/rpm-topdir"

cleanup_rpm_build() {
    rm -rf "$BUILD_DIR" "$TOPDIR"
}
trap cleanup_rpm_build EXIT

pkg_step 2 "Staging the payload"
rm -rf "$BUILD_DIR" "$TOPDIR"
mkdir -p "$BUILD_DIR/I2P" "$TOPDIR/SPECS" "$TOPDIR/SOURCES" "$TOPDIR/BUILD" \
         "$TOPDIR/RPMS" "$TOPDIR/SRPMS"

echo "Copying $PKG_TEMP_DIR to build directory..."
cp -a "$PKG_TEMP_DIR"/* "$BUILD_DIR/I2P/" 2>/dev/null

# Copy jbigi native libs for multi-arch Linux support
if [ -d "installer/lib/jbigi" ]; then
    mkdir -p "$BUILD_DIR/I2P/lib/jbigi"
    cp installer/lib/jbigi/libjbigi-linux-*.so "$BUILD_DIR/I2P/lib/jbigi/" 2>/dev/null || true
fi

prune_payload "$BUILD_DIR/I2P"
move_man_out "$BUILD_DIR/I2P" "$BUILD_DIR"

pkg_step 3 "Creating ${PKG_NAME} files"
install_service_launcher "$BUILD_DIR/I2P" || exit 1
rewrite_wrapper_config "$BUILD_DIR/I2P/wrapper.config" || exit 1
add_wrapper_config_dirs "$BUILD_DIR/I2P/wrapper.config"
make_bin_shim "$BUILD_DIR/i2prouter-bin"
if [ ! -f "$UNIX_RES/i2prouter.service" ]; then
    echo "Error: $UNIX_RES/i2prouter.service is missing."
    exit 1
fi
make_service_unit "$UNIX_RES/i2prouter.service" "$BUILD_DIR/i2p.service"

# The tree rpmbuild's %install copies into its buildroot, already in the layout
# the package installs. rpm records the modes it finds here, so they are
# normalized the same way the deb normalizes them.
STAGE="$BUILD_DIR/root"
mkdir -p "$STAGE/usr/share/i2p" "$STAGE/usr/bin" "$STAGE/usr/lib/systemd/system"
cp -a "$BUILD_DIR/I2P/"* "$STAGE/usr/share/i2p/"
# No config/ or logs/ pointer in the install tree - see build-deb.sh. The router
# reads a logs/ entry there as a legacy install and keeps its state in the
# read-only tree, where the service user cannot write it.
cp "$BUILD_DIR/i2prouter-bin" "$STAGE/usr/bin/i2prouter"
cp "$BUILD_DIR/i2p.service" "$STAGE/usr/lib/systemd/system/i2p.service"
install_man_pages "$BUILD_DIR" "$STAGE"
add_package_marker "$STAGE"
normalize_payload_modes "$STAGE"

# rpm's Version and Release are separate fields and neither may hold a "-": the
# version is compared with rpm's own ordering, and the release is what makes two
# builds of one version upgrade each other. The tree's full.version is
# "2.14.1-17+", so it splits at the first "-" and anything rpm will not take in
# either field becomes "_".
rpm_version=${VERSION%%-*}
if [ "$rpm_version" = "$VERSION" ]; then
    rpm_release=1
else
    rpm_release=${VERSION#*-}
fi
rpm_version=$(printf '%s' "$rpm_version" | tr -c 'A-Za-z0-9._' '_')
rpm_release=$(printf '%s' "$rpm_release" | tr -c 'A-Za-z0-9._' '_')
if [ -z "$rpm_release" ]; then
    rpm_release=1
fi

# The spec, with the layout filled in and the shared service helpers spliced into
# the scriptlets. rpm runs a scriptlet before the payload is unpacked, so the
# helpers have to be in it, and they are the same functions the deb's preinst and
# postinst get.
if [ ! -f "$RPM_RES/i2p.spec.in" ]; then
    echo "Error: $RPM_RES/i2p.spec.in is missing."
    exit 1
fi
spec="$TOPDIR/SPECS/i2p.spec"
cp "$RPM_RES/i2p.spec.in" "$spec"
substitute_pkg_paths "$spec"
sed -i -e "s|@RPM_VERSION@|$rpm_version|g" \
       -e "s|@RPM_RELEASE@|$rpm_release|g" \
       -e "s|@STAGE@|$STAGE|g" \
       "$spec"
splice_service_helpers "$spec" || exit 1

pkg_step 4 "Building the ${PKG_NAME}"
rpmbuild --define "_topdir $TOPDIR" -bb "$spec" 2>&1 |
    sed -n '/^Wrote: /p;/^error:/p;/^RPM build errors:/,$p'

built=$(find "$TOPDIR/RPMS" -name '*.rpm' -type f | head -n 1)
if [ -z "$built" ]; then
    echo "Error: rpmbuild wrote no package." >&2
    exit 1
fi
RPM_FILE="$DISTDIR/$(basename "$built")"
cp -f "$built" "$RPM_FILE"

# Step 5: the artifact checks its own shape - the same invariants the .deb is
# held to, read out of an rpm instead of a deb. A package that fails them is not
# shipped.
pkg_step 5 "Checking the package"
if ! tools/scripts/tests/checkservicepackage.sh "$BASEDIR/$RPM_FILE"; then
    echo "Error: $RPM_FILE failed its package checks - not shipping it." >&2
    exit 1
fi

pkg_summary "$BASEDIR/$RPM_FILE" '*.rpm'

cd "$BASEDIR"
pkg_cleanup
cleanup_rpm_build

pkg_done "$RPM_FILE"
