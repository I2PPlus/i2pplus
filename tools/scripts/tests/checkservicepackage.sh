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

PKG=${1:-}
if [ -z "$PKG" ]; then
  PKG=$(ls -t dist/i2p_*_all.deb dist/i2p-*.rpm dist/i2p-*.pkg.tar.* 2>/dev/null | head -n 1)
fi
if [ -z "$PKG" ] || [ ! -f "$PKG" ]; then
  echo "! no package to check - build one with 'ant buildDeb', 'ant buildRpm' or" >&2
  echo "  'ant buildArch', or pass its path" >&2
  exit 1
fi

# The format is decided by the name, because that is also how the packer decided
# it. Each format then gets one extraction backend, and everything below this is
# one set of invariants applied to all three.
case "$PKG" in
  *.deb)       KIND=deb ;;
  *.rpm)       KIND=rpm ;;
  *.pkg.tar.*) KIND=arch ;;
  *) echo "! $PKG is not a .deb, an .rpm or a .pkg.tar.* - cannot tell what it is" >&2
     exit 1 ;;
esac

case "$KIND" in
  deb)  need="dpkg-deb tar" ;;
  rpm)  need="rpm rpm2cpio cpio" ;;
  arch) need="tar $(case "$PKG" in
                     *.zst) printf zstd ;;
                     *.gz)  printf gzip ;;
                     *.xz)  printf xz ;;
                     *)     printf zstd ;;
                   esac)" ;;
esac
for tool in $need; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "! $tool is needed to inspect a $KIND package - install the packaging tools for it" >&2
    exit 1
  fi
done

work=$(mktemp -d "${TMPDIR:-/tmp}/checkpkg.XXXXXX") || exit 1
trap 'rm -rf "$work"' EXIT HUP INT TERM

root="$work/root"
ctrl="$work/ctrl"
mkdir -p "$root" "$ctrl"

# Every backend produces the same three things: the unpacked payload in $root, the
# control data and scriptlets in $ctrl as control, preinst, postinst, prerm and
# postrm, and a normalized control file so the metadata checks below do not have
# to know which packer wrote them.
case "$KIND" in
  deb)
    dpkg-deb -x "$PKG" "$root" || { echo "! cannot unpack $PKG" >&2; exit 1; }
    dpkg-deb -e "$PKG" "$ctrl" || { echo "! cannot read $PKG's control data" >&2; exit 1; }
    ;;
  rpm)
    rpm2cpio "$PKG" | (cd "$root" && cpio -idm --quiet) ||
      { echo "! cannot unpack $PKG" >&2; exit 1; }
    # rpm keeps the scriptlets in the header, not as files, and rpm 6.1 has no
    # --scripts option, so each one is read out of its own tag
    for tag in PREIN:preinst POSTIN:postinst PREUN:prerm POSTUN:postrm; do
      rpm -qp --qf "%{${tag%%:*}}" "$PKG" >"$ctrl/${tag#*:}"
    done
    {
      printf 'Package: %s\n' "$(rpm -qp --qf '%{NAME}' "$PKG")"
      printf 'Version: %s\n' "$(rpm -qp --qf '%{VERSION}-%{RELEASE}' "$PKG")"
      printf 'Architecture: %s\n' "$(rpm -qp --qf '%{ARCH}' "$PKG")"
      printf 'Maintainer: %s\n' "$(rpm -qp --qf '%{PACKAGER}' "$PKG")"
      printf 'Homepage: %s\n' "$(rpm -qp --qf '%{URL}' "$PKG")"
      printf 'Summary: %s\n' "$(rpm -qp --qf '%{SUMMARY}' "$PKG")"
      printf 'Description: %s\n' "$(rpm -qp --qf '%{SUMMARY}' "$PKG")"
      # the bracket form is what iterates an array tag: without it rpm 6.1 prints
      # only the first element, and the first is always the /bin/sh its
      # scriptlets need
      printf 'Depends: %s\n' "$(rpm -qp --qf '[%{REQUIRENAME} ]' "$PKG")"
    } >"$ctrl/control"
    ;;
  arch)
    tar -xf "$PKG" -C "$root" || { echo "! cannot unpack $PKG" >&2; exit 1; }
    if [ -f "$root/.PKGINFO" ]; then
      mv "$root/.PKGINFO" "$ctrl/PKGINFO"
    fi
    if [ -f "$root/.INSTALL" ]; then
      # pacman's one install-hook file holds every hook, so the checker reads the
      # same four names out of it that the other formats ship as four files
      cp "$root/.INSTALL" "$ctrl/INSTALL"
      for h in pre_install post_install pre_remove post_remove; do
        case "$h" in
          pre_install)  f=preinst ;;
          post_install) f=postinst ;;
          pre_remove)   f=prerm ;;
          post_remove)  f=postrm ;;
        esac
        awk -v fn="$h" '
          $0 ~ "^" fn "\\(\\)" { infn = 1; depth = 0 }
          infn { print; if (/\{/) depth += gsub(/\{/, "&"); if (/\}/) depth -= gsub(/\}/, "&")
                 if (depth <= 0 && /^\}/) infn = 0 }
        ' "$root/.INSTALL" >"$ctrl/$f"
      done
    fi
    {
      printf 'Package: %s\n' "$(sed -n 's/^pkgname = //p' "$ctrl/PKGINFO")"
      printf 'Version: %s\n' "$(sed -n 's/^pkgver = //p' "$ctrl/PKGINFO")"
      printf 'Architecture: %s\n' "$(sed -n 's/^arch = //p' "$ctrl/PKGINFO")"
      printf 'Maintainer: %s\n' "$(sed -n 's/^packager = //p' "$ctrl/PKGINFO")"
      printf 'Homepage: %s\n' "$(sed -n 's/^url = //p' "$ctrl/PKGINFO")"
      printf 'Summary: %s\n' "$(sed -n 's/^pkgdesc = //p' "$ctrl/PKGINFO")"
      printf 'Description: %s\n' "$(sed -n 's/^pkgdesc = //p' "$ctrl/PKGINFO")"
      printf 'Depends: %s\n' "$(sed -n 's/^depend = //p' "$ctrl/PKGINFO" | tr '\n' ' ')"
    } >"$ctrl/control"
    ;;
esac

# The package listing, reduced to tab-separated "mode owner path" - the same
# three columns for every format, so the mode, ownership and payload checks below
# do not have to know which packer wrote the archive. The size field of a tar
# listing is space-padded and a path may hold spaces, so the path is taken from
# the first " ./" in the line rather than by field number, and the columns are
# separated by tabs so a path with spaces stays one field.
listing="$work/listing"
case "$KIND" in
  deb)
    dpkg-deb -c "$PKG" |
      awk '{ p = index($0, " ./"); if (p == 0) next
             rest = substr($0, p + 1); sub(/ -> .*/, "", rest); sub(/^\./, "", rest)
             owner = $2; sub(/\/.*/, "", owner)
             print $1 "\t" owner "\t" rest }' >"$listing"
    ;;
  rpm)
    # rpm records the modes and the owners in the header rather than in an
    # archive. -qlpv prints them in ls -l form: mode, link count, owner, group,
    # size, month, day and time, then the path, which may hold spaces and may
    # end in " -> target" for a symlink.
    rpm -qlpv "$PKG" |
      awk '{ if ($1 !~ /^[-dl]/) next
             path = $9
             for (i = 10; i <= NF; i++) path = path " " $i
             sub(/ -> .*/, "", path)
             print $1 "\t" $3 "\t" path }' >"$listing"
    ;;
  arch)
    # tar -tvf prints mode, owner/group, size, date, time, then the path, which
    # may hold spaces and may end in " -> target" for a symlink
    tar -tvf "$PKG" |
      awk '{ if ($1 !~ /^[-dl]/) next
             path = $0
             for (i = 1; i <= 5; i++) sub(/^[^ ]*[ ]+/, "", path)
             sub(/ -> .*/, "", path)
             sub(/^\.\//, "", path)
             # the archive is rooted at the filesystem root, so a member name is
             # the path with its leading "/" left off
             if (path !~ /^\//) path = "/" path
             owner = $2; sub(/\/.*/, "", owner)
             print $1 "\t" owner "\t" path }' >"$listing"
    ;;
esac

# An arch archive's member names are paths from the filesystem root and pacman
# reads them as they are: an archive built from "." names everything under "./",
# pacman finds no .PKGINFO there, and calls the package corrupted.
if [ "$KIND" = arch ]; then
  if tar -tf "$PKG" | grep -q '^\./'; then
    fail "the archive names its members under ./ - pacman reads them from the filesystem root"
  else
    ok "the archive names its members from the filesystem root"
  fi
  if tar -tf "$PKG" | grep -qxF '.MTREE'; then
    ok "the archive carries the .MTREE that pacman -Qkk verifies the install against"
  else
    fail "the archive carries no .MTREE - pacman -Qkk reports no mtree file"
  fi
  # pacman builds its record of which files the package owns out of the .MTREE, so
  # the spec's shape is not cosmetic: an entry naming the archive root reads there
  # as an empty path, pacman records no files at all, the removal leaves every file
  # on disk, and the next install conflicts with all of them.
  mtree=$(tar -xOf "$PKG" .MTREE 2>/dev/null | gzip -dc)
  case $(printf '%s\n' "$mtree" | head -n 1) in
    '#mtree') ok "the .MTREE opens with the mtree magic line" ;;
    *)        fail "the .MTREE does not open with the mtree magic line" ;;
  esac
  if printf '%s\n' "$mtree" | grep -qE '^\./[[:space:]]'; then
    fail "the .MTREE names the archive root - pacman reads an empty path there and records no files the package owns"
  else
    ok "the .MTREE names no entry for the archive root"
  fi
fi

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
    if [ "$KIND" = deb ]; then
      # dpkg runs a scriptlet as a file it unpacks, so the mode is part of the
      # artifact. rpm runs its scriptlets out of the header and pacman out of one
      # .INSTALL file, so for those two the check is that the hook is not empty.
      if [ -x "$ctrl/$s" ]; then
        ok "$s is executable in the archive"
      else
        fail "$s is not executable in the archive"
      fi
    elif [ -s "$ctrl/$s" ]; then
      ok "$s is not empty"
    else
      fail "$s is empty - the package manager would run nothing"
    fi
  else
    fail "$s is not in the package - the package manager never runs it"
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
  # the router is a Java program and the wrapper script needs a java to exec, so
  # a package that declares no runtime dependency installs something that cannot
  # start. Each distribution names its JRE differently; every one of them has a
  # package name holding "java", "jre" or "jdk".
  if grep '^Depends:' "$control" | grep -qi 'java\|jre\|jdk'; then
    ok "the package depends on a Java runtime"
  else
    fail "the package declares no Java runtime - a fresh host gets a router that cannot start"
  fi
  # create_service_account runs adduser or useradd, and a host with neither has
  # no way to run the unit the package installs
  if grep '^Depends:' "$control" | grep -qi 'adduser\|shadow'; then
    ok "the package depends on the tools that create the service account"
  else
    fail "the package declares no adduser or shadow - the service user cannot be created"
  fi
  # own_install_tree hands the install tree to the service account with setfacl,
  # which is what lets the router install an update it downloaded from the
  # console. Without the acl tools the tree stays as this package left it and the
  # console can only ever offer an update it cannot apply.
  if grep '^Depends:' "$control" | grep -qi 'acl'; then
    ok "the package depends on the acl tools that hand the install tree to the router"
  else
    fail "the package declares no acl - the router cannot write its own install tree"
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
case "$KIND" in
  deb) unit_dir=/lib/systemd/system ;;
  *)   unit_dir=/usr/lib/systemd/system ;;
esac
unit="$root$unit_dir/i2p.service"
if [ ! -f "$unit" ]; then
  fail "no systemd unit in the package"
else
  ok "the systemd unit is installed at $unit_dir/i2p.service"
  for directive in 'Type=forking' 'ExecStart=' 'ExecStop=' 'PIDFile=' 'User=' 'Restart=' 'WantedBy='; do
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
  # The wrapper.config in the payload is the IzPack template, which spells the
  # install directory as $INSTALL_PATH for the installer to substitute. The
  # wrapper does not expand it: it reads the value as a path relative to itself,
  # so an unsubstituted template resolves wrapper.java.library.path to
  # /usr/share/i2p/$INSTALL_PATH/lib, never finds libwrapper.so, kills the JVM at
  # bootstrap and leaves a package that installed cleanly and answers on no port.
  # A Devuan container install of the .deb failed exactly that way.
  if grep -q '[$]INSTALL_PATH' "$wconf"; then
    fail "wrapper.config holds an unsubstituted \$INSTALL_PATH - the wrapper reads it as a relative path"
  else
    ok "wrapper.config holds no unsubstituted \$INSTALL_PATH"
  fi
  # every path the wrapper resolves for itself has to be absolute and present in
  # the payload, or the JVM starts and dies before the router loads. A classpath
  # entry names a jar or a glob, so the directory is everything before the last
  # '/'; a library.path entry is the directory itself.
  unresolved=
  for key in $(grep -oE '^wrapper\.java\.(classpath|library\.path)\.[0-9]+' "$wconf"); do
    val=$(sed -n "s/^$key=//p" "$wconf" | head -n 1)
    case $key in
      *.classpath.*) dir=${val%/*} ;;
      *)             dir=$val ;;
    esac
    case $dir in
      /*) [ -d "$root$dir" ] || unresolved="$unresolved $key($dir)" ;;
      *)  unresolved="$unresolved $key($val)" ;;
    esac
  done
  if [ -z "$unresolved" ]; then
    ok "the classpath and library paths wrapper.config names are absolute and in the payload"
  else
    fail "wrapper.config names a path it cannot resolve:$unresolved"
  fi
  # the router runs as i2psvc and the install tree is root-owned, so a log file
  # under the install root is a log the wrapper cannot write
  logfile=$(sed -n 's/^wrapper\.logfile=//p' "$wconf" | head -n 1)
  case $logfile in
    /var/log/i2p/*)
      ok "wrapper.logfile is in the log directory the service user can write" ;;
    *)
      fail "wrapper.logfile is $logfile - i2psvc cannot write there" ;;
  esac
  # the wrapper reads its numbered keys as a contiguous sequence and stops at the
  # first gap, so a numbered jump silently drops every key after it
  for family in 'wrapper\.java\.additional' 'wrapper\.java\.library\.path'; do
    seq=$(grep -oE "^$family\.[0-9]+" "$wconf" | sed 's/.*\.//' | sort -n)
    n=0
    gap=0
    for i in $seq; do
      n=$((n + 1))
      if [ "$i" -ne "$n" ]; then gap=1; fi
    done
    name=$(printf '%s' "$family" | tr -d '\\')
    if [ "$gap" -eq 0 ] && [ "$n" -gt 0 ]; then
      ok "$name is numbered without a gap ($n keys)"
    else
      fail "$name has a numbering gap - the wrapper stops reading at it"
    fi
  done
fi

# 7c. wrapper.config is declared as the package's own configuration file. It is
#     the one packaged file the operator edits - the memory limit is line 10 of
#     it - and a package that does not declare it replaces a hand edit on every
#     upgrade and leaves no trace of the edit. Each manager has its own word for
#     the declaration and its own behaviour: dpkg prompts and keeps the edited
#     file, rpm and pacman keep it without asking and put the new default beside
#     it as .rpmnew or .pacnew.
case "$KIND" in
  deb)
    if [ -f "$ctrl/conffiles" ] &&
       grep -qxF "$I2P/wrapper.config" "$ctrl/conffiles"; then
      ok "the deb declares wrapper.config a conffile, so an upgrade keeps an edited one"
    else
      fail "the deb declares no conffile for wrapper.config - an upgrade overwrites an edited one"
    fi ;;
  rpm)
    if rpm -qpc --configfiles "$PKG" 2>/dev/null |
       grep -qxF "$I2P/wrapper.config"; then
      ok "the rpm marks wrapper.config %config(noreplace), so an upgrade keeps an edited one"
    else
      fail "the rpm marks no config file - an upgrade overwrites an edited wrapper.config"
    fi ;;
  arch)
    if grep -qxF "backup = ${I2P#/}/wrapper.config" "$ctrl/PKGINFO"; then
      ok "the arch package backs up wrapper.config, so an upgrade keeps an edited one"
    else
      printf '    %s\n' "$(grep '^backup' "$ctrl/PKGINFO" | tr '\n' ' ')"
      fail "the arch package declares no backup entry for wrapper.config - pacman overwrites an edited one"
    fi
    # pacman's entries are paths from the filesystem root with no leading slash,
    # the way makepkg writes them, and its key is "backup" - a "%config" key is an
    # unknown key pacman warns about and ignores.
    if grep -q '^backup = /' "$ctrl/PKGINFO"; then
      fail "the arch backup entry carries a leading slash - pacman matches it against the filesystem root"
    else
      ok "the arch backup entry is rooted at the filesystem root, as pacman reads it"
    fi
    if grep -q '^%config' "$ctrl/PKGINFO"; then
      fail "the arch package uses a %config key - pacman 7 warns that it is unknown and ignores it"
    fi ;;
esac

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

# 10. the install tree holds no pointer into the two writable directories. The
# install tree is the read-only tree the FHS puts under /usr/share, and a logs/
# entry in it is the marker the router's own startup reads to decide the install
# is a pre-0.9 install that keeps its data beside the program. On that path the
# router writes router.config, its keys, its cache and its logs into the install
# tree, where the service user cannot write them, and it ignores the data
# directory the package set up.
for path in "$I2P/config" "$I2P/logs"; do
  if [ -e "$root$path" ] || [ -L "$root$path" ]; then
    fail "$path is in the package - the install tree must hold no pointer into the state trees"
  else
    ok "$path is not in the package - the install tree holds no state pointer"
  fi
done

# The file each scriptlet's own text lives in. pacman has one hook file holding
# every hook, so for an arch package that one file is all four.
hook_file() {
  if [ "$KIND" = arch ]; then
    printf '%s\n' "$ctrl/INSTALL"
  else
    printf '%s\n' "$ctrl/$1"
  fi
}
hooksrc=$(hook_file postinst)
presrc=$(hook_file preinst)

# 11. the scriptlets do the work an install needs. They do it by calling the
#     shared helpers, and the helper text is spliced into every scriptlet, so
#     what is pinned here is the call - a grep for the helper body would pass on
#     a scriptlet that defines it and never runs it.
# hook_body <scriptlet> - what that scriptlet runs, with the shared helper block
# cut out, so a function definition cannot answer for a call. pacman has one hook
# file holding every hook, so for an arch package that file is every hook's text.
hook_body() {
  sed '/^# --- service install helpers /,/^# --- end service install helpers ---/d' \
      "$(hook_file "$1")"
}
if [ -f "$ctrl/preinst" ] && hook_body preinst | grep -Eq '^[[:space:]]*create_service_account$'; then
  ok "preinst creates the service account the unit runs as"
else
  fail "preinst never calls create_service_account - the unit runs as a user that does not exist"
fi
if [ -f "$ctrl/preinst" ] && hook_body preinst | grep -Eq '^[[:space:]]*make_state_dirs$'; then
  ok "preinst creates and owns the data and log directories"
else
  fail "preinst never calls make_state_dirs - the router cannot write its keys"
fi
if [ -f "$ctrl/postinst" ] && hook_body postinst | grep -Eq '^[[:space:]]*enable_start_service$'; then
  ok "postinst reloads, enables and starts the service"
else
  fail "postinst never calls enable_start_service - installing leaves the router down"
fi
if [ -f "$ctrl/postinst" ] && hook_body postinst | grep -q 'place_wrapper "$I2P"' &&
   hook_body postinst | grep -q 'warn_no_wrapper'; then
  ok "postinst places the wrapper, and says so when the payload has none for this host"
else
  fail "postinst never places the wrapper - the router runs unsupervised"
fi
if [ -f "$ctrl/postinst" ] && hook_body postinst | grep -Eq '^[[:space:]]*own_install_tree$'; then
  ok "postinst hands the install tree to the account the router runs as"
else
  fail "postinst never calls own_install_tree - an update staged in the data directory can never install"
fi
if [ -f "$ctrl/postinst" ] && grep -q '/run/systemd/system' "$hooksrc"; then
  ok "the systemctl calls are guarded for a chroot or a host without systemd"
else
  fail "the systemctl calls are unguarded - a chroot install fails"
fi
if [ -f "$ctrl/prerm" ] && hook_body prerm | grep -q 'disable_stop_service' &&
   hook_body prerm | grep -Eq '^[[:space:]]*stop_service$'; then
  ok "prerm stops the service before the files go away"
else
  fail "prerm does not stop the service"
fi
if [ -f "$ctrl/postrm" ] && hook_body postrm | grep -Eq '^[[:space:]]*reload_systemd$'; then
  ok "postrm reloads systemd after the files are gone"
else
  fail "postrm leaves systemd holding a unit that no longer exists"
fi
if [ -f "$ctrl/postrm" ] && hook_body postrm | grep -Eq '^[[:space:]]*purge_state$'; then
  ok "postrm removes the data, the logs and the account on purge"
elif hook_body postrm | grep -qi 'keeps /var/lib/i2p'; then
  ok "the package names what takes the state, since $KIND has no purge"
else
  fail "postrm neither removes the state on purge nor says what does"
fi
# the launcher and the native library the install hook copies to the install root
# are not payload files, so the package manager has no record of them and an
# erase leaves them in an otherwise empty /usr/share/i2p
if [ -f "$ctrl/postrm" ] && hook_body postrm | grep -q 'remove_placed_wrapper'; then
  ok "postrm removes the wrapper the install hook placed"
else
  fail "postrm leaves the placed launcher and native library in the install tree"
fi

# 12. the wrapper placement helper, run for real. The markers are in the hook
#     source and name this test, so moving the helper is a deliberate edit that
#     fails loudly here rather than a silent loss of coverage.
if [ -f "$ctrl/postinst" ]; then
  helpers=$(sed -n '/^# --- service install helpers /,/^# --- end service install helpers ---/p' "$hooksrc")
  if [ -z "$helpers" ]; then
    fail "no shared service-install helper block in postinst"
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
    # and the removal half, run for real: the pick goes, the payload's copies stay
    mkfake
    place_wrapper "$fake" Linux x86_64
    remove_placed_wrapper "$fake"
    if [ ! -e "$fake/i2psvc" ] && [ ! -e "$fake/lib/libwrapper.so" ]; then
      ok "remove_placed_wrapper takes the launcher and the library the hook placed"
    else
      fail "remove_placed_wrapper left a placed file in the install tree"
    fi
    if [ -f "$fake/lib/wrapper/linux64/i2psvc" ] &&
       [ -f "$fake/lib/wrapper/linux64/libwrapper.so" ]; then
      ok "remove_placed_wrapper leaves the payload's own copies for the package manager"
    else
      fail "remove_placed_wrapper removed files the package manager owns"
    fi
    # on an erase rpm and pacman have taken the payload off already, so the pick
    # is the last thing in lib/ and in the install root, and it is what keeps
    # both directories up behind it
    rm -rf "$fake/lib/wrapper"
    remove_placed_wrapper "$fake"
    if [ ! -e "$fake/lib" ] && [ ! -d "$fake" ]; then
      ok "remove_placed_wrapper takes the directories the pick was the last thing in"
    else
      fail "remove_placed_wrapper left an emptied install tree standing"
    fi
    # a tree the operator has left a file in is not ours to remove
    mkfake
    place_wrapper "$fake" Linux x86_64
    printf 'kept\n' >"$fake/local.conf"
    remove_placed_wrapper "$fake"
    if [ -f "$fake/local.conf" ] && [ -d "$fake/lib/wrapper/linux64" ]; then
      ok "remove_placed_wrapper leaves an install tree that is not empty"
    else
      fail "remove_placed_wrapper removed a directory it did not place"
    fi
  fi
fi

# 13. preinst refuses a host that already has an I2P service or install tree.
#     The helper is lifted out of preinst and run against a fake root, so the
#     refusal itself is tested and not just asserted. The markers are in preinst
#     and name this test.
if [ -f "$ctrl/preinst" ]; then
  prehelp=$(sed -n '/^# --- service install helpers /,/^# --- end service install helpers ---/p' "$hooksrc")
  if [ -z "$prehelp" ]; then
    fail "no shared service-install helper block in preinst"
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
    if [ -z "$(find_existing "$pre" "" no)" ]; then
      ok "a host with no I2P service and no install tree is accepted"
    else
      fail "a clean host was refused: $(find_existing "$pre" "" no | tr '\n' ' ')"
    fi
    mkpre
    : >"$pre/lib/systemd/system/i2p.service"
    case "$(find_existing "$pre" "" no)" in
      *i2p.service*) ok "an existing systemd unit aborts the install" ;;
      *)             fail "an existing systemd unit was not noticed" ;;
    esac
    mkpre
    : >"$pre/etc/init.d/i2p"
    case "$(find_existing "$pre" "" no)" in
      *"init script"*) ok "an existing init script aborts the install" ;;
      *)               fail "an existing init script was not noticed" ;;
    esac
    mkpre
    : >"$pre/usr/share/i2p/i2prouter"
    case "$(find_existing "$pre" "" no)" in
      *"install tree"*) ok "an install tree dpkg has no record of aborts the install" ;;
      *)                fail "a foreign install tree was not noticed" ;;
    esac
    mkpre
    : >"$pre/usr/share/i2p/i2prouter"
    : >"$pre/var/lib/dpkg/info/i2p.list"
    if [ -z "$(find_existing "$pre" "" yes)" ]; then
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
    case "$(find_existing "$pre" "$pre/probe" no)" in
      *running*) ok "a router already running on the host aborts the install" ;;
      *)         fail "a router already running was not noticed" ;;
    esac
    case "$KIND" in
      deb) ownprobe='/var/lib/dpkg/info/i2p.list' ;;
      rpm) ownprobe='rpm -q i2p' ;;
      arch) ownprobe='var/lib/pacman/local' ;;
    esac
    if grep -q "$ownprobe" "$presrc"; then
      ok "preinst asks the package database whether this package is already installed"
    else
      fail "preinst cannot tell this package's own previous install from a tarball install"
    fi
    if grep -q 'I2P_ALLOW_EXISTING' "$presrc" && grep -q 'exit 1' "$presrc"; then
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
#     this package does not install. rpm's brp-compress step gzips man pages on
#     some distros and man reads a .gz page transparently, so either form is
#     installed correctly and both are accepted here.
man_page() {
  awk -F'\t' -v p="$1" '$3 == p || $3 == p ".gz" { found = 1 } END { exit !found }' "$listing"
}
if man_page /usr/share/man/man1/i2prouter.1 &&
   man_page /usr/share/man/man1/eepget.1; then
  ok "the English man pages are installed under /usr/share/man/man1"
else
  fail "no man pages under /usr/share/man/man1 - man cannot find them"
fi
if awk -F'\t' '$3 ~ /^\/usr\/share\/man\/[a-z]{2}(_[A-Z]{2})?\/man1\/i2prouter\.1(\.gz)?$/ { found = 1 }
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

# 17. the description only advertises what the package carries. The suite list is
#     prose in three templates, so it goes stale when an application leaves the
#     product: BOB was removed from the tree and stayed in the deb and rpm
#     descriptions. Each advertised name is checked against the artifact that
#     claim needs, and a name the product no longer ships is a finding on its own.
desc_body() {
  case "$KIND" in
    deb) sed -n 's/^ //p' "$ctrl/control" ;;
    rpm) rpm -qp --qf '%{DESCRIPTION}\n' "$PKG" ;;
    arch) sed -n 's/^pkgdesc = //p' "$ctrl/PKGINFO" ;;
  esac
}
description=$(desc_body)
unshipped=
for claim in 'I2PSnark:/usr/share/i2p/webapps/i2psnark.war' \
             'SusiMail:/usr/share/i2p/webapps/susimail.war' \
             'SusiDNS:/usr/share/i2p/webapps/susidns.war' \
             'SAM:/usr/share/i2p/lib/sam.jar'; do
  app=${claim%%:*} artifact=${claim#*:}
  if printf '%s\n' "$description" | grep -qiwy "$app" &&
     [ -z "$(type_of "$artifact")" ]; then
    unshipped="$unshipped $app"
  fi
done
if [ -z "$unshipped" ]; then
  ok "every application the description advertises is in the package"
else
  fail "the description advertises$unshipped and the package carries none of them"
fi
if printf '%s\n' "$description" | grep -qiw bob; then
  fail "the description advertises BOB, which this product no longer ships"
else
  ok "the description does not advertise BOB, which this product no longer ships"
fi

# 18. every packaged directory outside the install tree and the two state
#     trees stays world-traversable. The archive records the modes it
#     carries and the package manager applies them to the host, so a /var
#     recorded 0770 - what a 007 build umask leaves behind when the state
#     directories are mkdir -p'd after the mode pass - takes the machine's /var
#     away from every account not in group root, including the service user's
#     route to its own data directory.
narrow=
while IFS="$(printf '\t')" read -r mode owner path; do
  path=${path%/}
  case $path in
    "$I2P"|"$I2P"/*|/var/lib/i2p|/var/lib/i2p/*|/var/log/i2p|/var/log/i2p/*) continue ;;
  esac
  case $mode in d*r?x) continue ;; esac
  case $mode in d*) narrow="$narrow $path($mode)" ;; esac
done < "$listing"
if [ -z "$narrow" ]; then
  ok "every packaged system directory is world-traversable"
else
  fail "packaged directories the service user cannot traverse:$narrow"
fi

# 19. every path in the install tree is group-writable as recorded. The install
#     hook hands the tree to the service account with an access entry, and an
#     entry's mask is stored in the mode's group bits: put the entry on a 0644
#     file and the file becomes 0664 on disk, which is a mode difference rpm -V
#     and pacman -Qkk both report against the mode this archive records. Opening
#     the group bits here is what keeps that entry from moving the mode at all.
unwrit=
while IFS="$(printf '\t')" read -r mode owner path; do
  path=${path%/}
  case $path in
    "$I2P"|"$I2P"/*) ;;
    *) continue ;;
  esac
  case $mode in
    ?????w*) continue ;;
  esac
  unwrit="$unwrit $path($mode)"
done < "$listing"
if [ -z "$unwrit" ]; then
  ok "every path in the install tree is group-writable, so an access entry cannot move its mode"
else
  fail "install tree paths recorded without the group write bit:$unwrit"
fi

# 20. the install tree carries the marker that tells the router a package manager
#     owns it. Without it the console cannot tell a package install from a tarball
#     one, and offers to update a router whose jars its package manager is going to
#     replace underneath it. Read from the listing, not the unpacked tree: the
#     wrapper-placement test above runs the shared install helpers, and they assign
#     to the same variable name this script uses for the unpacked payload.
case $(type_of "$I2P/package-install") in
  -) if is_readable "$I2P/package-install"; then
       ok "the package leaves $I2P/package-install for the router to read"
     else
       fail "$I2P/package-install is not world-readable - the service user cannot read it"
     fi ;;
  "") fail "no $I2P/package-install - the router cannot tell this from a tarball install" ;;
  *) fail "$I2P/package-install is not a regular file" ;;
esac

# 21. rpm only: the install tree is exempt from the mode comparison. The install hook
#     puts an access entry on every path there, and rpm reports a mode difference for
#     any packaged path that carries an ACL at all, even when the mode bits are
#     exactly what the header records - measured with rpm 6.1 on Fedora 42, adding
#     u:i2psvc:rw- to a 0664 jar, mask and mode unchanged, verifies as .M....... So
#     without this exemption rpm -V reads the whole install tree as modified for as
#     long as the router is installed. rpm keeps the per-file comparison mask in
#     FILEVERIFYFLAGS, all bits set meaning compare everything, and the bit for the
#     mode is 64: the tree must have it clear, everything else must have it set.
if [ "$KIND" = rpm ]; then
  vmask=$(rpm -qp --qf '[%{FILEVERIFYFLAGS} %{FILENAMES}\n]' "$PKG")
  notskip=$(printf '%s\n' "$vmask" |
            awk -v i2p="$I2P" '($2 == i2p || index($2, i2p "/") == 1) &&
                                int($1 / 64) % 2 == 1 { print $2 }')
  outside=$(printf '%s\n' "$vmask" |
            awk -v i2p="$I2P" '$2 != i2p && index($2, i2p "/") != 1 &&
                                int($1 / 64) % 2 == 0 { print $2 }')
  intree=$(printf '%s\n' "$vmask" |
           awk -v i2p="$I2P" '$2 == i2p || index($2, i2p "/") == 1 { n++ } END { print n + 0 }')
  if [ "$intree" -gt 0 ] && [ -z "$notskip" ] && [ -z "$outside" ]; then
    ok "rpm skips the mode comparison for all $intree install-tree paths and nothing else"
  else
    printf '%s\n' "$notskip" "$outside" | grep . | head -n 6 | show
    printf 'tree paths: %s, still compared: %s, exempt outside: %s\n' "$intree" \
      "$(printf '%s\n' "$notskip" | grep -c .)" "$(printf '%s\n' "$outside" | grep -c .)" | show
    fail "rpm does not exempt exactly the install tree from the mode comparison"
  fi
fi

if [ "$FAIL" -ne 0 ]; then
  echo "******** ${FAIL} of ${TOTAL} checks failed ********"
else
  echo "> All ${TOTAL} checks passed"
fi
exit "$FAIL"
