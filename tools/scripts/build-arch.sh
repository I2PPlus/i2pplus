#!/bin/bash
# Build the I2P+ Arch package: one .pkg.tar.zst that installs the router as a
# started, enabled system service supervised by the Java Service Wrapper, with
# the same layout as the .deb and the .rpm - see docs/DEBIAN.md.
# Usage: build-arch.sh [version] [payload dir]

set -e

# The argument resolution and the eight steps every Linux system package needs -
# the layout, the payload pruning, the mode normalization, the systemd unit, the
# launcher, the man pages, the wrapper.config keys and the placeholder
# substitution - are shared with the deb and rpm builds.
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/pkg-common.sh"

pkg_init "$@" || exit 1

DISTDIR="dist"

echo "Building I2P+ Arch package v${VERSION}..."

mkdir -p "$DISTDIR"

echo "Step 1: Checking build tools..."
# An Arch package is a tar with two metadata members, so tar and one compressor
# are the whole toolchain - makepkg is not needed, and its PKGBUILD would download
# and rebuild what this build has already staged.
if ! command -v tar >/dev/null 2>&1; then
    echo "Error: tar is missing."
    exit 1
fi
COMP=gzip
COMP_EXT=gz
if command -v zstd >/dev/null 2>&1; then
    COMP=zstd
    COMP_EXT=zst
fi

# Arch's pkgver may hold alphanumerics and . @ _ + -, and the version and the
# release are joined with a "-": the tree's full.version is "2.14.1-17+", so the
# "-" that separates the build number becomes "_" and the release is added back
# by the packager.
arch_pkgver=$(printf '%s' "$VERSION" | tr '-' '_')
arch_pkgrel=1
# The package name carries the architecture, and pacman reads "any" out of
# .PKGINFO; a mismatch between the two is a package pacman refuses to install.
arch_arch=any

BUILD_DIR="${PKG_BUILD_ROOT}/arch-pkg"
STAGE="$BUILD_DIR/root"

cleanup_arch_build() {
    rm -rf "$BUILD_DIR"
}
trap cleanup_arch_build EXIT

echo "Step 2: Staging the payload..."
rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/I2P"

echo "Copying $PKG_TEMP_DIR to build directory..."
cp -a "$PKG_TEMP_DIR"/* "$BUILD_DIR/I2P/" 2>/dev/null

# Copy jbigi native libs for multi-arch Linux support
if [ -d "installer/lib/jbigi" ]; then
    mkdir -p "$BUILD_DIR/I2P/lib/jbigi"
    cp installer/lib/jbigi/libjbigi-linux-*.so "$BUILD_DIR/I2P/lib/jbigi/" 2>/dev/null || true
fi

prune_payload "$BUILD_DIR/I2P"
move_man_out "$BUILD_DIR/I2P" "$BUILD_DIR"

echo "Step 3: Creating arch package files..."
install_service_launcher "$BUILD_DIR/I2P" || exit 1
add_wrapper_config_dirs "$BUILD_DIR/I2P/wrapper.config"
make_bin_shim "$BUILD_DIR/i2prouter-bin"
if [ ! -f "$UNIX_RES/i2prouter.service" ]; then
    echo "Error: $UNIX_RES/i2prouter.service is missing."
    exit 1
fi
make_service_unit "$UNIX_RES/i2prouter.service" "$BUILD_DIR/i2p.service"

# The tree the archive holds, already in the layout pacman unpacks. The modes in
# the archive are the modes on this tree, so they are normalized the same way the
# deb and the rpm normalize theirs.
mkdir -p "$STAGE/usr/share/i2p" "$STAGE/usr/bin" "$STAGE/usr/lib/systemd/system"
cp -a "$BUILD_DIR/I2P/"* "$STAGE/usr/share/i2p/"
ln -sf "$I2P_DATA" "$STAGE/usr/share/i2p/config"
ln -sf "$I2P_LOGS" "$STAGE/usr/share/i2p/logs"
cp "$BUILD_DIR/i2prouter-bin" "$STAGE/usr/bin/i2prouter"
cp "$BUILD_DIR/i2p.service" "$STAGE/usr/lib/systemd/system/i2p.service"
install_man_pages "$BUILD_DIR" "$STAGE"
normalize_payload_modes "$STAGE"

# The two directories the service user owns. They ship empty; the install hooks
# do the chown, since the user is created at install time.
mkdir -p "$STAGE$I2P_DATA" "$STAGE$I2P_LOGS"
chmod 700 "$STAGE$I2P_DATA"
chmod 750 "$STAGE$I2P_LOGS"

# .PKGINFO is the metadata pacman reads - the name, the version, the dependencies
# and the installed size, which is what pacman checks free space against before
# unpacking. .INSTALL holds the hooks, with the shared service helpers spliced
# in: pacman runs a hook before the payload is on disk, so the hook cannot source
# a file out of it.
if [ ! -f "$ARCH_RES/PKGINFO.in" ] || [ ! -f "$ARCH_RES/INSTALL.in" ]; then
    echo "Error: $ARCH_RES/PKGINFO.in or $ARCH_RES/INSTALL.in is missing."
    exit 1
fi
builddate=$(date -u +%s)
installed_size=$(du -sb "$STAGE" | cut -f1)

cp "$ARCH_RES/PKGINFO.in" "$STAGE/.PKGINFO"
sed -i -e "s|@ARCH_PKGVER@|$arch_pkgver|g" \
       -e "s|@ARCH_PKGREL@|$arch_pkgrel|g" \
       -e "s|@ARCH_ARCH@|$arch_arch|g" \
       -e "s|@BUILDDATE@|$builddate|g" \
       -e "s|@INSTALLED_SIZE@|$installed_size|g" \
       -e "s|@PACKAGER@|$PKG_PACKAGER|g" \
       "$STAGE/.PKGINFO"

cp "$ARCH_RES/INSTALL.in" "$STAGE/.INSTALL"
substitute_pkg_paths "$STAGE/.INSTALL"
splice_service_helpers "$STAGE/.INSTALL" || exit 1

echo "Step 4: Building the Arch package..."
# --owner and --group so the archive does not record whoever ran the build, and
# --mtime and --sort so two builds of one tree produce one file.
ARCH_FILE="$DISTDIR/i2p-${arch_pkgver}-${arch_pkgrel}-${arch_arch}.pkg.tar.${COMP_EXT}"
tar --format=gnu --owner=root --group=root --mtime="@$builddate" --sort=name \
    -C "$STAGE" -cf - . | $COMP -9 >"$ARCH_FILE"

# Step 5: the artifact checks its own shape - the same 88 invariants the .deb and
# the .rpm are held to, read out of an arch package instead. A package that fails
# them is not shipped.
echo "Step 5: Checking the package..."
if ! tools/scripts/tests/checkservicepackage.sh "$BASEDIR/$ARCH_FILE"; then
    echo "Error: $ARCH_FILE failed its package checks - not shipping it." >&2
    exit 1
fi

print_pkg_sha256 "$BASEDIR/$ARCH_FILE"

echo "Packages in $DISTDIR:"
ls -la "$BASEDIR/$DISTDIR/"*.pkg.tar.* 2>/dev/null || echo "No .pkg.tar.* files found"

cd "$BASEDIR"
echo "Clearing the staging directories..."
cleanup_arch_build

echo "Done! Arch package in $DISTDIR/"
