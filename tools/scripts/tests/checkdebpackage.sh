#!/bin/sh
#
# Check the shape of the .deb that tools/scripts/build-deb.sh produces.
#
# The package is a tree plus a control file plus four maintainer scripts, and
# every one of those parts has been wrong at least once: the scripts were
# written to a staging directory nothing installed, so the built package had no
# preinst and created no service user; the payload's real wrapper control script
# was overwritten by a shim that exec'd i2prouter-nowrapper, a launcher this tree
# never ships, which is where "./i2prouter-nowrapper: not found" came from; the
# launchers were shipped with the IzPack placeholders still in them; the wrapper
# natives were left under lib/wrapper where the launcher does not look, at mode
# 0640; and the unit named a user and a program that did not exist and was never
# enabled or started.
#
# None of that shows up in a build log, so it is pinned here against the built
# artifact. The maintainer scripts are also run where they can be: the wrapper
# placement helper is lifted out of postinst and exercised against a fake install
# for three hosts.
#
# Usage: checkdebpackage.sh [path/to/i2p_all.deb]   (default: newest in dist/)
#
# Returns nonzero on failure.
#
# public domain
#

# this script lives in tools/scripts/tests, so the repo root is three levels up
cd "$(dirname "$0")/../../.." || exit 1
set -u

TOTAL=0
FAIL=0

ok() {
  TOTAL=$((TOTAL + 1))
  echo "> ok: $1"
}

fail() {
  TOTAL=$((TOTAL + 1))
  echo "! FAIL: $1"
  FAIL=$((FAIL + 1))
}

DEB=${1:-}
if [ -z "$DEB" ]; then
  DEB=$(ls -t dist/i2p_*_all.deb 2>/dev/null | head -n 1)
fi
if [ -z "$DEB" ] || [ ! -f "$DEB" ]; then
  echo "! no package to check - build one with 'ant buildDeb' or pass its path" >&2
  exit 1
fi
for tool in dpkg-deb ar tar; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "! $tool is needed to inspect $DEB - install dpkg-dev (apt install dpkg-dev)" >&2
    exit 1
  fi
done

work=$(mktemp -d "${TMPDIR:-/tmp}/checkdeb.XXXXXX") || exit 1
trap 'rm -rf "$work"' EXIT HUP INT TERM

root="$work/root"
ctrl="$work/ctrl"
mkdir -p "$root" "$ctrl"
dpkg-deb -x "$DEB" "$root" || { echo "! cannot unpack $DEB" >&2; exit 1; }
dpkg-deb -e "$DEB" "$ctrl" || { echo "! cannot read $DEB's control data" >&2; exit 1; }

# The package listing, reduced to tab-separated "mode owner path". The size
# field is space-padded and a path may hold spaces, so the path is taken from the
# first " ./" in the line rather than by field number, and the fields are
# separated by tabs so a path with spaces stays one field.
listing="$work/listing"
dpkg-deb -c "$DEB" |
  awk '{ p = index($0, " ./"); if (p == 0) next
         rest = substr($0, p + 1); sub(/ -> .*/, "", rest); sub(/^\./, "", rest)
         owner = $2; sub(/\/.*/, "", owner)
         print $1 "\t" owner "\t" rest }' >"$listing"

# mode_of <path> - the recorded mode, as three octal digits, or empty
mode_of() {
  awk -F'\t' -v p="$1" '$3 == p {
    m = substr($1, 2, 9)
    v = 0
    for (i = 1; i <= 9; i++) {
      c = substr(m, i, 1)
      v = v * 2
      if (c != "-") v = v + 1
    }
    print v
    exit
  }' "$listing"
}

# type_of <path> - the recorded type letter, or empty when the path is not there
type_of() {
  awk -F'\t' -v p="$1" '$3 == p { print substr($1, 1, 1); exit }' "$listing"
}

# is_readable <path> - world-readable, so the service user can read it whatever
# group it lands in
is_readable() {
  m=$(mode_of "$1")
  [ -n "$m" ] && [ $((m % 8)) -ge 4 ]
}

# 1. the maintainer scripts are in the package and executable. This is the bug
#    that made the whole install inert: they were generated and never installed.
for s in preinst postinst prerm postrm; do
  if [ -f "$ctrl/$s" ]; then
    ok "$s is in the package"
    if sh -n "$ctrl/$s"; then
      ok "$s parses as POSIX shell"
    else
      fail "$s is not Bourne-compatible"
    fi
    if [ -x "$ctrl/$s" ]; then
      ok "$s is executable in the archive"
    else
      fail "$s is not executable in the archive"
    fi
  else
    fail "$s is not in the package - dpkg never runs it"
  fi
done

# 2. the control file carries what a package manager displays
control="$ctrl/control"
if [ ! -f "$control" ]; then
  fail "no control file"
else
  for field in Package Version Architecture Maintainer Description; do
    if grep -q "^$field:" "$control"; then
      ok "control has $field"
    else
      fail "control has no $field"
    fi
  done
  summary=$(sed -n 's/^Description: //p' "$control" | head -n 1)
  if [ -n "$summary" ] && [ "${#summary}" -le 60 ]; then
    ok "the summary line is short enough for apt and gdebi (${#summary} chars)"
  else
    fail "the summary line is missing or ${#summary} chars: $summary"
  fi
  if printf '%s\n' "$summary" | grep -q 'I2P+'; then
    ok "the summary names I2P+, not plain I2P"
  else
    fail "the summary does not name I2P+: $summary"
  fi
  if grep -q '^Homepage:' "$control"; then
    ok "control has a Homepage, which gdebi and apt show"
  else
    fail "control has no Homepage"
  fi
  # libjbigi-jni is declared nowhere in this build and produced by nothing, so a
  # dependency on it is an install that cannot be satisfied.
  if grep -q 'libjbigi-jni' "$control"; then
    fail "control depends on libjbigi-jni, which this build never produces"
  else
    ok "control does not depend on the unbuilt libjbigi-jni"
  fi
fi

# 3. the payload keeps the real wrapper control script, and it is executable
I2P=/usr/share/i2p
if [ -f "$root$I2P/i2prouter" ]; then
  if [ "$(wc -c <"$root$I2P/i2prouter")" -gt 1000 ] && grep -q '^WRAPPER_CMD=' "$root$I2P/i2prouter"; then
    ok "i2prouter is the Java Service Wrapper control script, not a shim"
  else
    fail "i2prouter is not the wrapper control script - the wrapper is bypassed"
  fi
  m=$(mode_of "$I2P/i2prouter")
  if [ -n "$m" ] && [ $((m % 8)) -ge 5 ]; then
    ok "i2prouter is executable"
  else
    fail "i2prouter is not executable (mode ${m:-absent})"
  fi
else
  fail "$I2P/i2prouter is not in the package"
fi

# 4. no IzPack placeholder survives: dpkg substitutes nothing, and a launcher
#    whose I2P is "%INSTALL_PATH" cd's to a directory that does not exist
left=$(grep -l '%INSTALL_PATH\|%USER_HOME\|%SYSTEM_java_io_tmpdir' \
        "$root$I2P/i2prouter" 2>/dev/null)
if [ -z "$left" ]; then
  ok "no IzPack placeholders are left in the launchers"
else
  fail "IzPack placeholders survive in: $(printf '%s' "$left" | tr '\n' ' ')"
fi

# 4b. and no build placeholder of this script's own: the launcher and the four
#     maintainer scripts are copied out of installer/resources/platform-specific/
#     debian/ with @I2P_*@ and @VERSION@ in them, so a substitution that stops
#     matching installs a script whose paths are the literal words @I2P_DATA@.
left=$(grep -l '@I2P_[A-Z_]*@\|@VERSION@' "$root$I2P/i2prouter" \
        "$ctrl/preinst" "$ctrl/postinst" "$ctrl/prerm" "$ctrl/postrm" 2>/dev/null)
if [ -z "$left" ]; then
  ok "no @I2P_*@ or @VERSION@ placeholder is left unsubstituted"
else
  fail "a build placeholder survives in: $(printf '%s' "$left" | tr '\n' ' ')"
fi

# 5. /usr/bin/i2prouter is a PATH entry for that script, not a second launcher
if [ -f "$root/usr/bin/i2prouter" ]; then
  if grep -q "$I2P/i2prouter" "$root/usr/bin/i2prouter"; then
    ok "/usr/bin/i2prouter execs the installed control script"
  else
    fail "/usr/bin/i2prouter does not exec $I2P/i2prouter"
  fi
  if grep -q 'i2prouter-nowrapper' "$root/usr/bin/i2prouter"; then
    fail "/usr/bin/i2prouter still execs i2prouter-nowrapper, which this tree does not ship"
  else
    ok "/usr/bin/i2prouter does not reference the nonexistent i2prouter-nowrapper"
  fi
  m=$(mode_of "/usr/bin/i2prouter")
  if [ -n "$m" ] && [ $((m % 8)) -ge 5 ]; then
    ok "/usr/bin/i2prouter is executable"
  else
    fail "/usr/bin/i2prouter is not executable (mode ${m:-absent})"
  fi
else
  fail "/usr/bin/i2prouter is not in the package"
fi

# 5b. the launcher runs. Rewritten to point at the unpacked tree, it is the same
#     script the unit's ExecStart and ExecStop call, so its commands are
#     exercised here rather than assumed: with nothing running it must say so and
#     exit 3, a pid file left by a crash must not be read as a running router, and
#     a start with no wrapper must fail with the reason instead of silently.
launcher="$work/launcher"
sed -e "s|^I2P=.*|I2P=$root$I2P|" \
    -e "s|^I2P_DATA=.*|I2P_DATA=$work/data|" \
    -e "s|^I2P_LOGS=.*|I2P_LOGS=$work/logs|" \
    "$root$I2P/i2prouter" >"$launcher"
chmod 755 "$launcher"
mkdir -p "$work/data/run"
out=$("$launcher" status 2>&1)
rc=$?
case "$out" in
  *"not running"*) ok "status says the router is not running" ;;
  *)               fail "status does not report the router's state: $out" ;;
esac
if [ "$rc" = 3 ]; then
  ok "status exits 3 when the router is down, the code systemd and update-rc.d read"
else
  fail "status exits $rc when the router is down, expected 3"
fi
echo 999999 >"$work/data/run/i2p.pid"
out=$("$launcher" status 2>&1)
case "$out" in
  *"not running"*)
    if [ ! -e "$work/data/run/i2p.pid" ]; then
      ok "a pid file for a process that is not this wrapper is stale, and is removed"
    else
      fail "the stale pid file was left behind, so the next start would see a router"
    fi ;;
  *) fail "a stale pid file was read as a running router: $out" ;;
esac
out=$("$launcher" start 2>&1)
rc=$?
case "$out" in
  *"not installed"*) ok "start names the missing wrapper instead of failing quietly" ;;
  *)                 fail "start with no wrapper says: $out" ;;
esac
if [ "$rc" != 0 ]; then
  ok "start with no wrapper exits non-zero"
else
  fail "start with no wrapper claimed success"
fi
out=$("$launcher" bogus-command 2>&1)
rc=$?
if [ "$rc" = 1 ] && [ -n "$out" ]; then
  ok "an unknown command prints the usage and exits 1"
else
  fail "an unknown command exits $rc with: $out"
fi

# 6. the unit names things that exist, and is installable
unit="$root/lib/systemd/system/i2p.service"
if [ ! -f "$unit" ]; then
  fail "no systemd unit in the package"
else
  ok "the systemd unit is installed at /lib/systemd/system/i2p.service"
  for directive in 'Type=forking' 'ExecStart=' 'ExecStop=' 'PIDFile=' 'User=' 'WantedBy='; do
    if grep -q "^$directive" "$unit"; then
      ok "the unit carries $directive"
    else
      fail "the unit has no $directive"
    fi
  done
  exec1=$(sed -n 's/^ExecStart=\([^ ]*\).*/\1/p' "$unit" | head -n 1)
  if [ -n "$exec1" ] && [ -f "$root$exec1" ]; then
    ok "the unit's ExecStart names a file the package installs ($exec1)"
  else
    fail "the unit's ExecStart names ${exec1:-nothing}, which the package does not install"
  fi
  if grep -v '^#' "$unit" | grep -q '@[A-Z_][A-Z_]*@'; then
    fail "the unit still holds an unsubstituted placeholder"
  else
    ok "no placeholders are left in the unit"
  fi
  if grep -q 'nowrapper' "$unit"; then
    fail "the unit references i2prouter-nowrapper"
  else
    ok "the unit does not reference i2prouter-nowrapper"
  fi
fi

# 7. the router is told which directories are writable. i2p.dir.base defaults to
#    the JVM's working directory and i2p.dir.config to the base, so without both
#    a service started from the install tree writes its keys into read-only files
wconf="$root$I2P/wrapper.config"
if [ ! -f "$wconf" ]; then
  fail "no wrapper.config in the package"
else
  for prop in 'i2p.dir.base=/usr/share/i2p' 'i2p.dir.config=/var/lib/i2p'; do
    if grep -q -- "-D$prop" "$wconf"; then
      ok "wrapper.config sets -D$prop"
    else
      fail "wrapper.config does not set -D$prop - the router writes into the install tree"
    fi
  done
  # the wrapper reads wrapper.java.additional as a contiguous sequence and stops
  # at the first gap, so a numbered jump silently drops every key after it
  seq=$(grep -oE '^wrapper\.java\.additional\.[0-9]+' "$wconf" | sed 's/.*\.//' | sort -n)
  n=0
  gap=0
  for i in $seq; do
    n=$((n + 1))
    if [ "$i" -ne "$n" ]; then gap=1; fi
  done
  if [ "$gap" -eq 0 ] && [ "$n" -gt 0 ]; then
    ok "wrapper.java.additional is numbered without a gap ($n keys)"
  else
    fail "wrapper.java.additional has a numbering gap - the wrapper stops reading at it"
  fi
fi

# 8. the wrapper natives are where the launcher looks, and executable. The
#    package is Architecture: all, so the pick happens in postinst; what has to
#    be true in the archive is that every candidate is executable and readable.
if [ -d "$root$I2P/lib/wrapper" ]; then
  found=0
  bad=0
  for f in "$root$I2P"/lib/wrapper/*/i2psvc*; do
    if [ -f "$f" ]; then
      found=$((found + 1))
      rel=${f#"$root"}
      m=$(mode_of "$rel")
      if [ -z "$m" ] || [ $((m % 8)) -lt 5 ]; then
        bad=$((bad + 1))
      fi
    fi
  done
  if [ "$found" -eq 0 ]; then
    fail "no i2psvc launcher anywhere under lib/wrapper"
  elif [ "$bad" -ne 0 ]; then
    fail "$bad of $found i2psvc launchers are not executable in the archive"
  else
    ok "all $found i2psvc launchers are executable in the archive"
  fi
  libs=$(find "$root$I2P/lib/wrapper" -name 'libwrapper*' | wc -l)
  if [ "$libs" -gt 0 ]; then
    ok "the payload carries $libs libwrapper native libraries"
  else
    fail "no libwrapper native library in the payload - wrapper.jar cannot dlopen it"
  fi
else
  fail "no lib/wrapper tree in the payload"
fi

# 9. the payload is readable by the service user. dpkg-deb records the modes it
#    finds, so a build run under a restrictive umask ships jars that i2psvc
#    cannot read.
unreadable=$(awk -F'\t' '$1 !~ /^l/ && $3 ~ /^\/usr\/share\/i2p\/(lib|webapps|docs|geoip)\// {
  m = substr($1, 2, 9)
  if (substr(m, 7, 1) == "-") print $3
}' "$listing" | head -n 3)
if [ -z "$unreadable" ]; then
  ok "the jars, webapps, docs and geoip are world-readable"
else
  fail "not world-readable (the service user is not in group root): $(printf '%s' "$unreadable" | tr '\n' ' ')"
fi
for jar in "$I2P/lib/i2p.jar" "$I2P/lib/router.jar" "$I2P/lib/streaming.jar"; do
  if is_readable "$jar"; then
    ok "$jar is readable by the service user"
  else
    fail "$jar is not readable by the service user"
  fi
done

# 10. the install tree points at the two writable directories
for pair in "$I2P/config:/var/lib/i2p" "$I2P/logs:/var/log/i2p"; do
  path=${pair%%:*}
  target=${pair##*:}
  t=$(type_of "$path")
  if [ "$t" = "l" ]; then
    ok "$path is a symlink into the writable layout"
  else
    fail "$path is not a symlink in the package (type ${t:-absent})"
  fi
  if [ -L "$root$path" ] && [ "$(readlink "$root$path")" = "$target" ]; then
    ok "$path points at $target"
  else
    fail "$path does not point at $target"
  fi
done

# 11. the maintainer scripts do the four things an install needs
if [ -f "$ctrl/preinst" ] && grep -q 'adduser\|useradd' "$ctrl/preinst" &&
   grep -q 'getent passwd' "$ctrl/preinst"; then
  ok "preinst creates the service account when it is missing"
else
  fail "preinst does not create the service account the unit runs as"
fi
if [ -f "$ctrl/preinst" ] && grep -q 'chown' "$ctrl/preinst" && grep -q 'mkdir -p' "$ctrl/preinst"; then
  ok "preinst creates and owns the data and log directories"
else
  fail "preinst does not create and own the data and log directories"
fi
if [ -f "$ctrl/postinst" ] && grep -q 'systemctl daemon-reload' "$ctrl/postinst" &&
   grep -q 'systemctl enable' "$ctrl/postinst" && grep -q 'systemctl restart\|systemctl start' "$ctrl/postinst"; then
  ok "postinst reloads, enables and starts the service"
else
  fail "postinst does not enable and start the service - installing leaves it down"
fi
if [ -f "$ctrl/postinst" ] && grep -q '/run/systemd/system' "$ctrl/postinst"; then
  ok "the systemctl calls are guarded for a chroot or a host without systemd"
else
  fail "the systemctl calls are unguarded - a chroot install fails"
fi
if [ -f "$ctrl/prerm" ] && grep -q 'systemctl stop' "$ctrl/prerm"; then
  ok "prerm stops the service before the files go away"
else
  fail "prerm does not stop the service"
fi
if [ -f "$ctrl/postrm" ] && grep -q 'purge' "$ctrl/postrm" && grep -q 'deluser' "$ctrl/postrm"; then
  ok "postrm removes the data and the account on purge"
else
  fail "postrm does not clean up on purge"
fi

# 12. the wrapper placement helper, run for real. The markers are in postinst and
#     name this test, so moving the helper is a deliberate edit that fails loudly
#     here rather than a silent loss of coverage.
if [ -f "$ctrl/postinst" ]; then
  helpers=$(sed -n '/^# --- wrapper placement helpers /,/^# --- end wrapper placement helpers ---/p' "$ctrl/postinst")
  if [ -z "$helpers" ]; then
    fail "no wrapper placement helper block in postinst"
  else
    # shellcheck disable=SC3037
    eval "$helpers"
    fake="$work/fake"
    mkfake() {
      rm -rf "$fake"
      mkdir -p "$fake/lib/wrapper/linux64" "$fake/lib/wrapper/linux64-armv8" "$fake/lib"
      printf 'x86\n'  >"$fake/lib/wrapper/linux64/i2psvc"
      printf 'x86\n'  >"$fake/lib/wrapper/linux64/libwrapper.so"
      printf 'arm\n'  >"$fake/lib/wrapper/linux64-armv8/i2psvc"
      printf 'arm\n'  >"$fake/lib/wrapper/linux64-armv8/libwrapper.so"
      chmod 644 "$fake"/lib/wrapper/*/i2psvc
    }
    mkfake
    if place_wrapper "$fake" Linux x86_64; then
      if [ -f "$fake/i2psvc" ] && grep -q 'x86' "$fake/i2psvc" &&
         [ -f "$fake/lib/libwrapper.so" ] && grep -q 'x86' "$fake/lib/libwrapper.so"; then
        ok "place_wrapper puts the x86_64 launcher at the install root and the library in lib/"
      else
        fail "place_wrapper put the x86_64 files in the wrong place"
      fi
      if [ -x "$fake/i2psvc" ]; then
        ok "place_wrapper makes the launcher executable, whatever the archive mode was"
      else
        fail "place_wrapper left the launcher non-executable"
      fi
    else
      fail "place_wrapper failed for Linux x86_64"
    fi
    mkfake
    place_wrapper "$fake" Linux aarch64
    if [ -f "$fake/i2psvc" ] && grep -q 'arm' "$fake/i2psvc"; then
      ok "place_wrapper picks the arm64 build for aarch64"
    else
      fail "place_wrapper picked the wrong wrapper build for aarch64"
    fi
    if place_wrapper "$fake" Plan9 riscv 2>/dev/null; then
      fail "place_wrapper claimed success for a host the payload has no files for"
    else
      ok "place_wrapper fails for a host the payload has no files for"
    fi
  fi
fi

# 13. preinst refuses a host that already has an I2P service or install tree.
#     The helper is lifted out of preinst and run against a fake root, so the
#     refusal itself is tested and not just asserted. The markers are in preinst
#     and name this test.
if [ -f "$ctrl/preinst" ]; then
  prehelp=$(sed -n '/^# --- existing-install helpers /,/^# --- end existing-install helpers ---/p' "$ctrl/preinst")
  if [ -z "$prehelp" ]; then
    fail "no existing-install helper block in preinst"
  else
    # shellcheck disable=SC3037
    eval "$prehelp"
    pre="$work/pre"
    mkpre() {
      rm -rf "$pre"
      mkdir -p "$pre/etc/systemd/system" "$pre/etc/init.d" "$pre/lib/systemd/system" \
               "$pre/usr/share/i2p" "$pre/var/lib/dpkg/info"
    }
    mkpre
    if [ -z "$(find_existing "$pre" "")" ]; then
      ok "a host with no I2P service and no install tree is accepted"
    else
      fail "a clean host was refused: $(find_existing "$pre" "" | tr '\n' ' ')"
    fi
    mkpre
    : >"$pre/lib/systemd/system/i2p.service"
    case "$(find_existing "$pre" "")" in
      *i2p.service*) ok "an existing systemd unit aborts the install" ;;
      *)             fail "an existing systemd unit was not noticed" ;;
    esac
    mkpre
    : >"$pre/etc/init.d/i2p"
    case "$(find_existing "$pre" "")" in
      *"init script"*) ok "an existing init script aborts the install" ;;
      *)               fail "an existing init script was not noticed" ;;
    esac
    mkpre
    : >"$pre/usr/share/i2p/i2prouter"
    case "$(find_existing "$pre" "")" in
      *"install tree"*) ok "an install tree dpkg has no record of aborts the install" ;;
      *)                fail "a foreign install tree was not noticed" ;;
    esac
    mkpre
    : >"$pre/usr/share/i2p/i2prouter"
    : >"$pre/var/lib/dpkg/info/i2p.list"
    if [ -z "$(find_existing "$pre" "")" ]; then
      ok "a previous install of this package is not treated as foreign"
    else
      fail "this package's own previous install was reported as foreign"
    fi
    mkpre
    cat >"$pre/probe" << 'PROBE'
#!/bin/sh
echo 4242
PROBE
    chmod 755 "$pre/probe"
    case "$(find_existing "$pre" "$pre/probe")" in
      *running*) ok "a router already running on the host aborts the install" ;;
      *)         fail "a router already running was not noticed" ;;
    esac
    if grep -q 'I2P_ALLOW_EXISTING' "$ctrl/preinst" && grep -q 'exit 1' "$ctrl/preinst"; then
      ok "preinst aborts, and names the override that installs anyway"
    else
      fail "preinst does not abort with a documented override"
    fi
  fi
fi

# 14. every path is recorded as root:root whatever uid ran the build. A package
#     built without --root-owner-group (or fakeroot on an older dpkg) carries the
#     builder's uid, and dpkg then installs files owned by a user that does not
#     exist on the target.
notroot=$(awk -F'\t' '$3 != "/" && $2 != "root" { print $3; exit }' "$listing")
if [ -z "$notroot" ]; then
  ok "every path is recorded as root:root"
else
  fail "a path is not owned by root in the archive (built without --root-owner-group): $notroot"
fi

# 15. the payload carries only what a Debian install uses. Every one of these is
#     a file some other platform's install or some other install method reads,
#     and none of them can be read on this one.
# The test is a { } block, not a pattern with the action on the next line: gawk
# ends a pattern rule at the newline and reads the { } as a second rule matching
# every line, so the check reported the root directory instead of a foreign file.
foreign=$(awk -F'\t' '{
  if ($3 ~ /(\.bat|\.ps1|\.command|\.plist\.template|\.exe)$/ ||
      $3 ~ /^\/usr\/share\/i2p\/lib\/wrapper\/(win64|macosx|macosx-arm64|freebsd64|solaris)\// ||
      $3 ~ /^\/usr\/share\/i2p\/Start I2P Router\.app\// ||
      $3 ~ /^\/usr\/share\/i2p\/README-Windows\.md$/ ||
      $3 ~ /^\/usr\/share\/i2p\/(postinstall\.sh|uninstall-i2p\.sh|osid|runplain\.sh|man\/)/) {
    print $3; exit
  }
}' "$listing")
if [ -z "$foreign" ]; then
  ok "no Windows, macOS, FreeBSD or Solaris files and no tarball install helpers"
else
  fail "the payload carries a file this install cannot use: $foreign"
fi
for keep in "$I2P/lib/wrapper/linux64/i2psvc" "$I2P/lib/wrapper/linux64-armv8/i2psvc" \
            "$I2P/lib/wrapper.jar" "$I2P/wrapper.config" "$I2P/clients.config" \
            "$I2P/graceful_update" "$I2P/i2ping"; do
  if [ -n "$(type_of "$keep")" ]; then
    ok "kept $keep"
  else
    fail "the payload is missing $keep"
  fi
done

# 16. the man pages are where man looks, and none of them documents a command
#     this package does not install.
if [ -n "$(type_of /usr/share/man/man1/i2prouter.1)" ] &&
   [ -n "$(type_of /usr/share/man/man1/eepget.1)" ]; then
  ok "the English man pages are installed under /usr/share/man/man1"
else
  fail "no man pages under /usr/share/man/man1 - man cannot find them"
fi
if awk -F'\t' '$3 ~ /^\/usr\/share\/man\/[a-z]{2}(_[A-Z]{2})?\/man1\/i2prouter\.1$/ { found = 1 }
               END { exit !found }' "$listing"; then
  ok "a localized man page is installed under its locale directory"
else
  fail "no localized man pages in Debian layout"
fi
if awk -F'\t' '$3 ~ /nowrapper/ { found = 1 } END { exit !found }' "$listing"; then
  fail "the package ships a file for i2prouter-nowrapper, a command it does not install"
else
  ok "nothing in the package references i2prouter-nowrapper"
fi

if [ "$FAIL" -ne 0 ]; then
  echo "******** ${FAIL} of ${TOTAL} checks failed ********"
else
  echo "> All ${TOTAL} checks passed"
fi
exit "$FAIL"
