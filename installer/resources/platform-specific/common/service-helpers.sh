# --- service install helpers (shared by the deb, rpm and arch packages) ---
# tools/scripts/build-deb.sh, build-rpm.sh and build-arch.sh splice this file
# into each package's scriptlets at the "@INCLUDE service-helpers@" line: a
# package manager runs a scriptlet before the payload is on disk, so the
# scriptlet cannot source a file out of the install tree. The caller sets I2P,
# I2P_DATA, I2P_LOGS and I2P_USER first.
# tools/scripts/tests/checkservicepackage.sh lifts this block back out of the
# built package and runs it against a fake root, so the checks below are tested
# and not just asserted.

find_existing() {
    # find_existing <root> <probe> <own_recorded> - one line per I2P install or
    # service this package did not install, and one per router already running.
    # <root> is the filesystem to look at, so a test can point it at a fake root;
    # <probe> is the process search, empty when the host has none;
    # <own_recorded> is yes when the package manager already has this package in
    # its database, which makes an install tree in $I2P this package's own.
    root=$1
    probe=$2
    own=$3
    for unit in i2p.service i2pplus.service i2prouter.service; do
        for d in "$root/etc/systemd/system" "$root/lib/systemd/system" \
                 "$root/usr/lib/systemd/system"; do
            if [ -e "$d/$unit" ]; then
                printf 'systemd unit %s\n' "$d/$unit"
            fi
        done
    done
    if [ -e "$root/etc/init.d/i2p" ]; then
        printf 'init script %s\n' "$root/etc/init.d/i2p"
    fi
    # an install tree the package manager has no record of is a tarball or
    # IzPack install, not a previous copy of this package
    if [ -e "$root$I2P/i2prouter" ] && [ "$own" != yes ]; then
        printf 'install tree %s\n' "$root$I2P"
    fi
    if [ -n "$probe" ]; then
        pid=$("$probe" -f 'i2p.dir.base=' 2>/dev/null | head -n 1)
        if [ -n "$pid" ]; then
            printf 'router already running (pid %s)\n' "$pid"
        fi
    fi
}

report_existing() {
    # report_existing <findings> <install command> - name what is already on the
    # host, say why it blocks this install, and stop. One host runs one router:
    # it holds the console and peer ports, so a second one cannot bind them.
    printf '%s\n' "$1" | sed 's/^/  /' >&2
    echo "" >&2
    echo "This package installs a system service, and one host runs one router -" >&2
    echo "a second one cannot bind the console port or the peer ports the first holds." >&2
    echo "Uninstall the existing install first (its own uninstall-i2p.sh, or stop and" >&2
    echo "remove its service), then install this package." >&2
    echo "" >&2
    echo "To install over it anyway: I2P_ALLOW_EXISTING=1 $2" >&2
    exit 1
}

stop_service() {
    # stop_service - take the router down before the files under it are replaced
    # or removed. The wrapper's own process is i2psvc and the JVM holds
    # libwrapper.so open, so replacing them under a running router leaves the old
    # process mapped against deleted files.
    if [ -x "$I2P/i2prouter" ]; then
        "$I2P/i2prouter" stop >/dev/null 2>&1 || true
    fi
}

create_service_account() {
    # create_service_account - the system account the router runs as. No login
    # shell and no home of its own: the home is the config directory, which
    # make_state_dirs creates and owns.
    if ! getent group "$I2P_USER" >/dev/null 2>&1; then
        addgroup --system "$I2P_USER" 2>/dev/null ||
            groupadd -r "$I2P_USER" 2>/dev/null || true
    fi
    if ! getent passwd "$I2P_USER" >/dev/null 2>&1; then
        adduser --system --ingroup "$I2P_USER" --home "$I2P_DATA" \
                --shell /usr/sbin/nologin --no-create-home "$I2P_USER" 2>/dev/null ||
            useradd -r -g "$I2P_USER" -d "$I2P_DATA" -s /usr/sbin/nologin \
                    "$I2P_USER" 2>/dev/null || true
    fi
}

make_state_dirs() {
    # make_state_dirs - the two writable directories, and the pid directory. The
    # data directory holds the router's keys, so it is not world-readable; the
    # log directory is group-readable so an operator can read the logs without
    # being root. Only the directories themselves are chowned - an upgrade must
    # not rewrite the ownership of a router's whole home.
    mkdir -p "$I2P_DATA" "$I2P_LOGS" "$I2P_DATA/run"
    chown "$I2P_USER:$I2P_USER" "$I2P_DATA" "$I2P_LOGS" "$I2P_DATA/run"
    chmod 700 "$I2P_DATA"
    chmod 750 "$I2P_LOGS"
    chmod 700 "$I2P_DATA/run"
    # One log directory, reached from both roots that write logs.
    ln -sfn "$I2P_LOGS" "$I2P_DATA/logs"
}

wrapper_dir_for() {
    # wrapper_dir_for <os> <machine> - the lib/wrapper subdirectory for that
    # host, empty when the payload has none for it
    case "$1" in
        Linux)
            case "$2" in
                arm64 | aarch64) printf 'linux64-armv8\n' ;;
                *)               printf 'linux64\n' ;;
            esac
            ;;
        *) printf '\n' ;;
    esac
}

place_wrapper() {
    # place_wrapper <install-root> <os> <machine> - copy the launcher and the
    # native library into place. The package carries the wrapper for more than
    # one architecture and the pick is only known here, at install time - the
    # same pick postinstall.sh makes for the tarball and the IzPack installer.
    # Fails when the payload has no files for this host.
    root=$1
    sub=$(wrapper_dir_for "$2" "$3")
    if [ -z "$sub" ] || [ ! -d "$root/lib/wrapper/$sub" ]; then
        return 1
    fi
    for f in "$root"/lib/wrapper/"$sub"/i2psvc*; do
        if [ -f "$f" ]; then
            cp -f "$f" "$root/" || return 1
            chmod 755 "$root/$(basename "$f")" || return 1
        fi
    done
    for f in "$root"/lib/wrapper/"$sub"/libwrapper*; do
        if [ -f "$f" ]; then
            cp -f "$f" "$root/lib/" || return 1
            chmod 644 "$root/lib/$(basename "$f")" || return 1
        fi
    done
    return 0
}

warn_no_wrapper() {
    # warn_no_wrapper - a host the payload has no wrapper for still gets a
    # router, just one nothing restarts.
    echo "warning: no service wrapper for $(uname -s) $(uname -m) in $I2P/lib/wrapper;" >&2
    echo "         the router starts without a supervisor" >&2
}

remove_placed_wrapper() {
    # remove_placed_wrapper <install-root> - delete the launcher and the native
    # library place_wrapper copied out of lib/wrapper/<arch>/ into the install
    # root. The package owns the per-architecture copies under lib/wrapper/; the
    # pick it made at install time belongs to no package, so a purge or an erase
    # leaves a root-owned 580 KB binary and a shared library behind in a tree the
    # package manager has just emptied, and dpkg warns that /usr/share/i2p/lib is
    # not empty. Only the placed names are removed - the payload's own copies are
    # the package manager's to remove.
    #
    # rpm and pacman take the payload off before the removal hook runs, so by the
    # time this is called the pick is the last thing in lib/ and in the install
    # root, and those two directories stay up behind it because the manager
    # already tried and failed to remove them. rmdir takes them only when they
    # are empty, so a tree the operator has left a file in is left alone.
    root=$1
    rm -f "$root"/i2psvc* "$root"/lib/libwrapper* 2>/dev/null || true
    rmdir "$root/lib" "$root" 2>/dev/null || true
}

systemd_is_running() {
    # systemd_is_running - true only on a host systemd actually owns. A chroot, a
    # container or a build root has systemctl but no systemd, and there the
    # calls fail and must not fail the install with them.
    command -v systemctl >/dev/null 2>&1 && [ -d /run/systemd/system ]
}

enable_start_service() {
    # enable_start_service - the unit is in the payload by now, so tell systemd
    # about it, make it come back after a reboot, and bring it up. restart, not
    # start, so an upgrade comes back up on the new files.
    if systemd_is_running; then
        systemctl daemon-reload || true
        systemctl enable i2p.service || true
        systemctl restart i2p.service || true
    fi
}

disable_stop_service() {
    # disable_stop_service - stop and unship the unit before the files it runs
    # go away, so systemd is not left holding a unit whose ExecStart does not
    # resolve.
    if systemd_is_running; then
        systemctl stop i2p.service || true
        systemctl disable i2p.service || true
    fi
}

reload_systemd() {
    if systemd_is_running; then
        systemctl daemon-reload || true
        systemctl reset-failed i2p.service || true
    fi
}

remove_service_account() {
    deluser "$I2P_USER" 2>/dev/null || userdel "$I2P_USER" 2>/dev/null || true
    delgroup "$I2P_USER" 2>/dev/null || groupdel "$I2P_USER" 2>/dev/null || true
}

purge_state() {
    # purge_state - on a purge the data, the logs and the account go with the
    # package. A plain remove keeps them: the keys and the router identity
    # belong to the operator, not to the package.
    rm -rf "$I2P_DATA" "$I2P_LOGS" 2>/dev/null || true
    remove_service_account
}
# --- end service install helpers ---
