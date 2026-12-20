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
PKG_NAME="Arch package"

pkg_start

mkdir -p "$DISTDIR"

pkg_step 1 "Checking build tools"
# An Arch package is a tar with three metadata members, so tar, gzip and one
# compressor are the whole toolchain - makepkg is not needed, and its PKGBUILD
# would download and rebuild what this build has already staged.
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

pkg_step 2 "Staging the payload"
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

# The tree the archive holds, already in the layout pacman unpacks. The modes in
# the archive are the modes on this tree, so they are normalized the same way the
# deb and the rpm normalize theirs.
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

# The two directories the service user owns. They ship empty; the install hooks
# do the chown, since the user is created at install time.
mkdir -p "$STAGE$I2P_DATA" "$STAGE$I2P_LOGS"
chmod 700 "$STAGE$I2P_DATA"
chmod 750 "$STAGE$I2P_LOGS"
normalize_state_parent_dirs "$STAGE"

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
       -e "s|@I2P_PREFIX_REL@|${I2P_PREFIX#/}|g" \
       "$STAGE/.PKGINFO"

cp "$ARCH_RES/INSTALL.in" "$STAGE/.INSTALL"
substitute_pkg_paths "$STAGE/.INSTALL"
splice_service_helpers "$STAGE/.INSTALL" || exit 1

pkg_step 4 "Building the ${PKG_NAME}"
# pacman answers "has anything modified this install?" - pacman -Qkk - out of the
# .MTREE makepkg writes: a gzip mtree spec naming the type, mode, owner, size and
# digest of every payload file. pacman also builds its record of what the package
# owns from that spec, so its shape is not cosmetic: an entry for the archive root
# itself reads as an empty path, pacman then records no files at all, the removal
# leaves every file on disk and the next install conflicts with all of them. The
# spec therefore opens with the "#mtree" magic and a /set defaults line and names
# no root entry, as makepkg's does. The digests come in one sha256sum pass and the
# modes in one find pass, and the file is written outside the staged tree so the
# tree being described never holds the description being written.
# The three metadata members are read by pacman, not run, and the staged tree
# carries the build umask: 0660 here makes pacman's own record of the hook file
# disagree with the file it writes, and pacman -Qkk reports it as a permissions
# mismatch on a package nobody has touched. The .PKGINFO and .INSTALL modes are
# fixed before the mtree pass so the spec records what the archive carries.
chmod 644 "$STAGE/.PKGINFO" "$STAGE/.INSTALL"
(cd "$STAGE" &&
 find . -mindepth 1 -type f -printf '%P\0' | sort -z |
 xargs -0 -r sha256sum) >"$BUILD_DIR/digests"
{
    printf '#mtree\n/set type=file uid=0 gid=0 mode=644\n'
    (cd "$STAGE" && find . -mindepth 1 -printf '%P\t%y\t%#m\t%s\t%l\n') | sort |
    awk -F'\t' -v bd="$builddate" -v digfile="$BUILD_DIR/digests" '
        BEGIN { # sha256sum prints the 64-character digest, two spaces, the name
            while ((getline line < digfile) > 0) {
                    digest[substr(line, 67)] = substr(line, 1, 64) } }
        {
            if ($2 == "d") {
                printf "./%s time=%s.0 type=dir mode=%s\n", $1, bd, $3
            } else if ($2 == "l") {
                printf "./%s time=%s.0 type=link mode=%s link=%s\n",
                       $1, bd, $3, $5
            } else if ($3 == "0644") {
                printf "./%s time=%s.0 size=%s sha256digest=%s\n",
                       $1, bd, $4, digest[$1]
            } else {
                printf "./%s time=%s.0 mode=%s size=%s sha256digest=%s\n",
                       $1, bd, $3, $4, digest[$1]
            }
        }'
} | gzip -9 -n >"$BUILD_DIR/.MTREE"
chmod 644 "$BUILD_DIR/.MTREE"
mv "$BUILD_DIR/.MTREE" "$STAGE/.MTREE"

# pacman reads the archive's member names as paths from the filesystem root, so
# they carry no "./" prefix: an archive of "." names everything under "./" and
# pacman then finds no .PKGINFO and calls the package corrupted. --no-recursion
# with the list from find names every entry once, sort -z and --mtime make two
# builds of one tree one file, and --owner and --group so the archive does not
# record whoever ran the build.
ARCH_FILE="$DISTDIR/i2p-${arch_pkgver}-${arch_pkgrel}-${arch_arch}.pkg.tar.${COMP_EXT}"
(cd "$STAGE" &&
 find . -mindepth 1 -printf '%P\0' | sort -z |
 tar --format=gnu --owner=root --group=root --mtime="@$builddate" \
     --null --no-recursion -T - -cf -) | $COMP -9 >"$ARCH_FILE"

# Step 5: the artifact checks its own shape - the same invariants the .deb and
# the .rpm are held to, read out of an arch package instead. A package that fails
# them is not shipped.
pkg_step 5 "Checking the package"
if ! tools/scripts/tests/checkservicepackage.sh "$BASEDIR/$ARCH_FILE"; then
    echo "Error: $ARCH_FILE failed its package checks - not shipping it." >&2
    exit 1
fi

pkg_summary "$BASEDIR/$ARCH_FILE" '*.pkg.tar.*'

cd "$BASEDIR"
pkg_cleanup
cleanup_arch_build

pkg_done "$ARCH_FILE"
