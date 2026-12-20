#!/bin/sh
#
# Install the three Linux packages for real, one container each, and prove the
# half checkservicepackage.sh cannot reach.
#
# checkservicepackage.sh proves the artifact: the files, the modes, the owners,
# the scriptlets, the wrapper paths, and the helper functions run against a fake
# root. What only a package manager proves is that the package installs: that
# dpkg, rpm and pacman each accept it and run their scriptlets with their own
# arguments, that the wrapper finds libwrapper.so and the JVM survives bootstrap,
# and the acid test - that the router comes up and answers on 127.0.0.1:7657 as
# the service account the package created. Then that a removal leaves nothing:
# not the payload, not the launcher and native library the install hook placed,
# not the directories those were the last thing in. The $INSTALL_PATH bug and the
# /var 0770 bug both installed cleanly and both were only visible this way.
#
# Each format gets a container of its own distribution: debian for the .deb,
# fedora for the .rpm, archlinux for the .pkg.tar.zst. A container has its own
# network namespace, so 127.0.0.1:7657 is free inside even on a host already
# running a router, and the console port is polled from inside the container, not
# through a published port. No container runs systemd, which is deliberate: the
# install hooks have to install cleanly on a host systemd does not own, and the
# harness then starts the router through the package's own control script, as the
# service account, the way the unit's User= line does.
#
# Everything the harness writes goes under /tmp: the scratch tree, and the two
# state directories, bind-mounted into the container so the state the router
# creates is inspected from the host and goes with the run. The daemon's image
# store belongs there too - run it with 'dockerd --data-root /tmp/opencode/docker'
# (start it, do not enable it: 'systemctl start docker', never 'systemctl enable').
# The harness does not start the daemon and says so if it is not up.
#
# Usage: pkginstall-test.sh [deb|rpm|arch|all] [--keep] [--image fmt=img]
#
#   --keep   leave the containers and the scratch tree in place for poking
#   --image  override one format's image, e.g. --image deb=debian:bookworm
#
# The packages come from dist/ - build them first with 'ant buildDeb',
# 'ant buildRpm' and 'ant buildArch'.
#
# Returns nonzero on failure.
#
# public domain
#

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

show() {
  # show <file|text> - the captured output of a failed package-manager command,
  # indented under the check that failed
  sed 's/^/    /'
}

# ---------------------------------------------------------------------------
# Arguments

WANT=
KEEP=0
IMAGES=

while [ $# -gt 0 ]; do
  case $1 in
    deb|rpm|arch) WANT="$WANT $1" ;;
    all)          WANT="deb rpm arch" ;;
    --keep)       KEEP=1 ;;
    --image)      shift; IMAGES="$IMAGES $1" ;;
    -h|--help)    sed -n '3,33p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "usage: $(basename "$0") [deb|rpm|arch|all] [--keep] [--image fmt=img]" >&2
       exit 1 ;;
  esac
  shift
done

# no format named is every format
[ -z "$WANT" ] && WANT="deb rpm arch"

# Everything this script writes lives here. /tmp is tmpfs, so a run costs RAM and
# the cleanup is not optional.
BASE=${PKGTEST_ROOT:-${TMPDIR:-/tmp}/opencode/pkgtest}
DISTDIR=$PWD/dist
I2P_USER=i2psvc
I2P=/usr/share/i2p

if ! docker info >/dev/null 2>&1; then
  echo "! the docker daemon is not up. Start it without enabling it:" >&2
  echo "    sudo dockerd --data-root /tmp/opencode/docker &" >&2
  echo "  or 'sudo systemctl start docker' - and leave it 'systemctl disable docker'" >&2
  exit 1
fi

image_for() {
  # image_for <format> - the --image override if there is one, the stock image
  # for the format otherwise
  for o in $IMAGES; do
    case $o in
      "$1"=*) printf '%s\n' "${o#*=}"; return ;;
    esac
  done
  case $1 in
    deb)  printf 'debian:trixie-slim\n' ;;
    rpm)  printf 'fedora:42\n' ;;
    arch) printf 'archlinux:latest\n' ;;
  esac
}

package_for() {
  # package_for <format> - the highest-versioned artifact of that format in dist/.
  # Version and not mtime: a run that builds an earlier release last, to have
  # something to update from, must still find the newest one as the package under
  # test.
  case $1 in
    deb)  ls "$DISTDIR"/i2p_*_all.deb 2>/dev/null | sort -Vr | head -n 1 ;;
    rpm)  ls "$DISTDIR"/i2p-*.noarch.rpm 2>/dev/null | sort -Vr | head -n 1 ;;
    arch) ls "$DISTDIR"/i2p-*.pkg.tar.* 2>/dev/null | sort -Vr | head -n 1 ;;
  esac
}

package_prev() {
  # package_prev <format> - the highest version below what package_for picks, and
  # nothing when dist/ holds one build. The update checks are the ones that need
  # two artifacts: one version to install and a later one to install over it.
  top=$(package_for "$1")
  case $1 in
    deb)  ls "$DISTDIR"/i2p_*_all.deb 2>/dev/null | sort -Vr ;;
    rpm)  ls "$DISTDIR"/i2p-*.noarch.rpm 2>/dev/null | sort -Vr ;;
    arch) ls "$DISTDIR"/i2p-*.pkg.tar.* 2>/dev/null | sort -Vr ;;
  esac | awk -v top="$top" 'seen { print; exit } $0 == top { seen = 1 }'
}

# ---------------------------------------------------------------------------
# Container plumbing

run_in() {
  # run_in <container> <command...> - as root inside the test container
  c=$1
  shift
  docker exec "$c" sh -c "$*"
}

run_in_svc() {
  # run_in_svc <container> <command...> - as the service account the package
  # created, which is the account the unit names in User=
  c=$1
  shift
  docker exec "$c" su -s /bin/sh "$I2P_USER" -c "$*"
}

start_container() {
  # start_container <format> - a fresh container of that format's distribution,
  # the package read-only at /pkg, and the two state directories bind-mounted out
  # of the scratch tree so the router's own writes are inspected from the host
  fmt=$1
  work=$BASE/$fmt
  CNAME=i2p-pkgtest-$fmt
  PKG=$(package_for "$fmt")
  OLDPKG=$(package_prev "$fmt")
  # a --keep run leaves these owned by the container's service uid, so taking
  # them back is a root job
  sudo chown -R "$(id -u):$(id -g)" "$BASE" 2>/dev/null || true
  rm -rf "$work"
  mkdir -p "$work/state" "$work/logs"
  docker rm -f "$CNAME" >/dev/null 2>&1 || true
  if ! docker image inspect "$(image_for "$fmt")" >/dev/null 2>&1; then
    echo "- pulling $(image_for "$fmt")"
    docker pull -q "$(image_for "$fmt")" >/dev/null || return 1
  fi
  docker run -d --name "$CNAME" --hostname i2p-pkgtest \
    -v "$DISTDIR:/pkg:ro" \
    -v "$work/state:/var/lib/i2p" \
    -v "$work/logs:/var/log/i2p" \
    "$(image_for "$fmt")" sleep infinity >/dev/null
}

stop_container() {
  # stop_container - take the container down, and the scratch tree with it, unless
  # --keep asked for both to stay. The state directories are owned by the
  # container's service uid on the host, so the delete needs root either way.
  if [ "$KEEP" -eq 0 ]; then
    docker rm -f "$CNAME" >/dev/null 2>&1 || true
    sudo chown -R "$(id -u):$(id -g)" "$BASE" 2>/dev/null || true
    rm -rf "$BASE"
  fi
}

# ---------------------------------------------------------------------------
# The package manager's own commands - what each page tells the operator to type

install_prereqs() {
  # install_prereqs <format> - the dependencies the package names, asked for by
  # the same name it names them under, so this doubles as the proof that they
  # resolve on that distribution: a JRE, systemd for the unit file the package
  # ships, and acl, because the install hook puts an access entry on the install
  # tree with setfacl. Installing the systemd package does not start it - a
  # container has no /run/systemd/system - so the install hooks still take the
  # path where systemd is not running. curl is for the console probe.
  #
  # The slim Debian image tells dpkg to skip /usr/share/man and /usr/share/doc
  # outright, and the Arch image's pacman.conf carries the same idea as NoExtract
  # rules. This package ships man pages and the manifest check below compares what
  # landed with what the archive holds, so both exclusions come out first.
  case $1 in
    deb)  run_in "$CNAME" 'rm -f /etc/dpkg/dpkg.cfg.d/docker &&
             apt-get update -qq &&
             DEBIAN_FRONTEND=noninteractive apt-get install -y -qq -o Dpkg::Options::=--force-confnew default-jre-headless acl curl' ;;
    rpm)  run_in "$CNAME" 'dnf -q -y install java-headless systemd util-linux acl curl' ;;
    arch) run_in "$CNAME" 'sed -i "/^NoExtract/d" /etc/pacman.conf &&
             pacman -Sy --noconfirm --needed java-runtime-headless systemd acl curl' ;;
  esac
}

do_install() {
  # do_install <format> [allow-existing|overwrite] [artifact] - the install
  # command, with the documented override when the caller asks for it. Arch's
  # override is pacman's own --overwrite: pacman checks file conflicts before it
  # runs any install hook, so the hook's I2P_ALLOW_EXISTING never gets the chance
  # to refuse. The artifact defaults to the package under test.
  if [ "${2:-}" = allow-existing ]; then
    env='I2P_ALLOW_EXISTING=1 '
  else
    env=
  fi
  art=${3:-$PKG}
  case $1 in
    deb)  run_in "$CNAME" "${env}dpkg -i /pkg/$(basename "$art")" ;;
    rpm)  run_in "$CNAME" "${env}rpm -Uvh /pkg/$(basename "$art")" ;;
    arch) if [ "${2:-}" = overwrite ]; then
            run_in "$CNAME" "pacman -U --overwrite '*' --noconfirm /pkg/$(basename "$art")"
          else
            run_in "$CNAME" "${env}pacman -U --noconfirm /pkg/$(basename "$art")"
          fi ;;
  esac
}

do_upgrade() {
  # do_upgrade <format> <artifact> - the in-place update, which is the same command
  # as the install: the version is what makes it an update, and each manager then
  # runs its scriptlets with update arguments - dpkg prerm upgrade and postinst
  # configure, rpm %postun with 1, pacman the _upgrade hooks. rpm's -Uvh replaces
  # the old version; -ivh would keep both, which is not what the docs tell anyone
  # to type.
  case $1 in
    deb)  run_in "$CNAME" "dpkg -i /pkg/$(basename "$2")" ;;
    rpm)  run_in "$CNAME" "rpm -Uvh /pkg/$(basename "$2")" ;;
    arch) run_in "$CNAME" "pacman -U --noconfirm /pkg/$(basename "$2")" ;;
  esac
}

installed_version() {
  # installed_version <format> - the version the package manager believes it has
  case $1 in
    deb)  run_in "$CNAME" "dpkg-query -W -f='\${Version}' i2p 2>/dev/null" ;;
    rpm)  run_in "$CNAME" "rpm -q --qf '%{VERSION}-%{RELEASE}\n' i2p 2>/dev/null | head -n 1" ;;
    arch) run_in "$CNAME" "pacman -Q i2p 2>/dev/null | cut -d' ' -f2" ;;
  esac
}

installed_count() {
  # installed_count <format> - how many versions of the package the manager holds.
  # An update leaves exactly one: rpm -ivh instead of -Uvh would leave two and the
  # second one's files would own the tree.
  case $1 in
    deb)  run_in "$CNAME" "dpkg-query -W -f='\${Version}\n' i2p 2>/dev/null | wc -l" ;;
    rpm)  run_in "$CNAME" "rpm -q i2p 2>/dev/null | wc -l" ;;
    arch) run_in "$CNAME" "ls -d /var/lib/pacman/local/i2p-* 2>/dev/null | wc -l" ;;
  esac
}

do_reinstall() {
  # do_reinstall <format> - the same package again. Each manager calls that
  # something different and hands its scriptlets different arguments: dpkg runs
  # prerm upgrade, rpm needs --replacepkgs and runs %postun with 1, and pacman
  # runs the _upgrade hooks rather than the _remove ones.
  case $1 in
    deb)  run_in "$CNAME" "dpkg -i /pkg/$(basename "$PKG")" ;;
    rpm)  run_in "$CNAME" "rpm -Uvh --replacepkgs /pkg/$(basename "$PKG")" ;;
    arch) run_in "$CNAME" "pacman -U --noconfirm /pkg/$(basename "$PKG")" ;;
  esac
}

do_remove() {
  case $1 in
    deb)  run_in "$CNAME" 'dpkg -r i2p' ;;
    rpm)  run_in "$CNAME" 'rpm -e i2p' ;;
    arch) run_in "$CNAME" 'pacman -Rns --noconfirm i2p' ;;
  esac
}

# ---------------------------------------------------------------------------
# The checks

check_installs() {
  # check_installs <format> - the package manager accepts the package on a host
  # systemd does not own, and its own database then lists it
  if do_install "$1" >"$work/install.log" 2>&1; then
    ok "the $1 package installs on a host systemd does not own"
  else
    show <"$work/install.log"
    fail "the $1 package did not install"
    return 1
  fi
  case $1 in
    deb)  listed=$(run_in "$CNAME" 'dpkg -l i2p 2>/dev/null | grep -cE "^i[hi][[:space:]]+i2p[[:space:]]"') ;;
    rpm)  run_in "$CNAME" 'rpm -q i2p >/dev/null 2>&1' && listed=1 || listed=0 ;;
    arch) run_in "$CNAME" 'pacman -Q i2p >/dev/null 2>&1' && listed=1 || listed=0 ;;
  esac
  if [ "${listed:-0}" -ge 1 ]; then
    ok "the package manager lists the installed package"
  else
    fail "the package manager does not list the installed package"
  fi
}

check_manifest() {
  # check_manifest <format> - what the manager installed is what the packager put
  # in the archive. The two state directories are excluded: they are %ghost or
  # operator-owned and the install hooks chown them on purpose.
  case $1 in
    deb)  out=$(run_in "$CNAME" 'dpkg -V i2p' 2>&1)
          # wrapper.config is a conffile, and dpkg -V verifies a conffile against
          # the digest it recorded at install, so an edited one shows up here and
          # an untouched one says nothing at all
          if [ -z "$out" ]; then
            ok "dpkg -V reports no difference from the package"
          else
            printf '%s\n' "$out" | show
            fail "dpkg -V reports a difference from the package"
          fi ;;
    rpm)  out=$(run_in "$CNAME" 'rpm -V i2p 2>&1 | grep -v "^.................. /var/"' |
                 grep -v '/var/lib/i2p\|/var/log/i2p')
          if [ -z "$out" ]; then
            ok "rpm -V reports no difference from the package"
          else
            printf '%s\n' "$out" | show
            fail "rpm -V reports a difference from the package"
          fi ;;
    arch) unexpected=$(run_in "$CNAME" 'pacman -Qkk i2p 2>&1' | grep '^warning:' |
                 grep -vE '^warning: i2p: /var/(lib|log)/i2p \((UID|GID) mismatch\)$')
          # the two state directories are the install hook's to own: the archive
          # records them root-owned and the hook chowns them to the service
          # account, which is the point of the chown
          if [ -z "$unexpected" ]; then
            ok "pacman -Qkk reports no difference beyond the state directories the hook chowns"
          else
            printf '%s\n' "$unexpected" | show
            fail "pacman -Qkk reports a difference from the package"
          fi ;;
  esac
}

check_installed_shape() {
  # check_installed_shape - what the scriptlets left on disk, read from inside the
  # container for the install tree and from the host for the bind-mounted state
  if run_in "$CNAME" 'command -v java >/dev/null && java -version 2>&1 | head -n 1' |
     grep -q 'version'; then
    ok "the container has a JRE for the package's dependency to resolve to"
  else
    fail "no JRE in the container - the router cannot start"
  fi

  shell=$(run_in "$CNAME" "getent passwd $I2P_USER | cut -d: -f7")
  case $shell in
    */nologin|*/false)
      ok "the service account exists with no login shell ($shell)" ;;
    "")
      fail "the install created no $I2P_USER account" ;;
    *)
      fail "the service account shell is $shell - it should not be able to log in" ;;
  esac

  # the archive records the modes it carries and the manager applies them to the
  # host, so a /var recorded 0770 takes the machine's /var away from every account
  # not in group root - including the service user's route to its own data
  bad=
  for d in /var /var/lib /var/log; do
    m=$(run_in "$CNAME" "stat -c '%a' $d 2>/dev/null")
    case $m in
      755|775|75[0-9]) ;;
      *) bad="$bad $d($m)" ;;
    esac
  done
  if [ -z "$bad" ]; then
    ok "the system directories above the state trees are traversable (755)"
  else
    fail "the install left a system directory the service user cannot traverse:$bad"
  fi

  data=$(run_in "$CNAME" 'stat -c %a /var/lib/i2p')
  logs=$(run_in "$CNAME" 'stat -c %a /var/log/i2p')
  owner=$(run_in "$CNAME" "stat -c '%U:%G' /var/lib/i2p")
  if [ "$data" = 700 ] && [ "$logs" = 750 ] && [ "$owner" = "$I2P_USER:$I2P_USER" ]; then
    ok "the state directories are $data and $logs, owned by $I2P_USER"
  else
    fail "state directories wrong: /var/lib/i2p $data $owner, /var/log/i2p $logs"
  fi
  if run_in "$CNAME" '[ -d /var/lib/i2p/run ] &&
       [ "$(readlink -f /var/lib/i2p/logs)" = /var/log/i2p ]'; then
    ok "the pid directory is there and one log directory is reached from both roots"
  else
    fail "the install left no pid directory or no /var/lib/i2p/logs link"
  fi

  # The console offers an update only when the router can write its own install
  # tree, and InstallUpdate re-tests that at startup; a staged update the account
  # cannot write sits in the data directory and blocks every later one. These are
  # the questions those two ask: a jar to replace, a directory to create one in,
  # the config file an update replaces, and a brand new file in lib - what an
  # update actually does, replacing a jar with a new one, which only works if the
  # directory's default entry hands the new file over too. The access entry is
  # what makes this pass without a group change, and check_manifest above is what
  # keeps it an entry - a chgrp here would have every manager verify report the
  # whole tree as modified.
  if run_in_svc "$CNAME" 'f=$(ls '"$I2P"'/lib/*.jar 2>/dev/null | head -n 1)
       t='"$I2P"'/lib/update-probe.jar
       : >"$t" 2>/dev/null
       w=$( [ -w "$t" ] && echo yes )
       rm -f "$t"
       [ -n "$f" ] && [ -w "$f" ] && [ -w '"$I2P"' ] &&
       [ -w '"$I2P"'/wrapper.config ] && [ "$w" = yes ]'; then
    ok "the service account can write the install tree and leave a new jar in it, so a console update can install"
  else
    fail "$I2P is not writable by $I2P_USER - an update staged in the data directory can never install"
  fi

  # the wrapper resolves these itself; an unresolved one means the JVM dies at
  # bootstrap on a package that installed cleanly and answers on no port
  if run_in "$CNAME" "! grep -q '[$]INSTALL_PATH' $I2P/wrapper.config"; then
    ok "the installed wrapper.config holds no unsubstituted \$INSTALL_PATH"
  else
    fail "the installed wrapper.config still holds \$INSTALL_PATH"
  fi
  unresolved=
  for key in $(run_in "$CNAME" "grep -oE '^wrapper\.java\.(classpath|library\.path)\.[0-9]+' $I2P/wrapper.config"); do
    val=$(run_in "$CNAME" "sed -n 's|^$key=||p' $I2P/wrapper.config" | head -n 1)
    case $key in
      *.classpath.*) target=${val%/*} ;;
      *)             target=$val ;;
    esac
    run_in "$CNAME" "[ -d '$target' ]" || unresolved="$unresolved $key($target)"
  done
  if [ -z "$unresolved" ]; then
    ok "every classpath and library path the installed wrapper.config names exists"
  else
    fail "the installed wrapper.config names a path that is not there:$unresolved"
  fi
  logfile=$(run_in "$CNAME" "sed -n 's|^wrapper\.logfile=||p' $I2P/wrapper.config" | head -n 1)
  case $logfile in
    /var/log/i2p/*)
      ok "wrapper.logfile is in the log directory ($logfile)" ;;
    *)
      fail "wrapper.logfile is $logfile - not the log directory the package creates" ;;
  esac

  if run_in "$CNAME" '[ -x '"$I2P"'/i2psvc ] && [ -f '"$I2P"'/lib/libwrapper.so ]'; then
    ok "the install hook placed the launcher and the native library"
  else
    fail "the wrapper pick is missing - the router would run unsupervised"
  fi
  if run_in "$CNAME" '[ -f /usr/lib/systemd/system/i2p.service ] ||
       [ -f /lib/systemd/system/i2p.service ]'; then
    ok "the systemd unit is installed where that distribution keeps it"
  else
    fail "no systemd unit in the package"
  fi
}

check_reinstall() {
  # check_reinstall <format> - the same package again is an upgrade, not an erase,
  # so the pick the install hook made has to survive it: rpm hands %postun 1 and
  # not 0, and pacman runs the _upgrade hooks
  if ! do_reinstall "$1" >"$work/reinstall.log" 2>&1; then
    show <"$work/reinstall.log"
    fail "reinstalling the same $1 package failed"
    return
  fi
  if run_in "$CNAME" '[ -x '"$I2P"'/i2psvc ] && [ -f '"$I2P"'/lib/libwrapper.so ]'; then
    ok "a reinstall keeps the launcher and native library the hook placed"
  else
    fail "a reinstall removed the wrapper files the hook placed"
  fi
}

start_router() {
  # start_router - the acid test. Bring the router up the way the unit does, as
  # the service account through the package's own control script, and wait for the
  # console to answer on 127.0.0.1:7657 inside the container.
  if ! start_out=$(run_in_svc "$CNAME" "$I2P/i2prouter start" 2>&1); then
    printf '%s\n' "$start_out" | show
    fail "i2prouter start failed as $I2P_USER"
    return 1
  fi
  code=000
  waited=0
  while [ "$waited" -lt 150 ]; do
    code=$(run_in "$CNAME" \
      "curl -s -m 3 -o /dev/null -w '%{http_code}' http://127.0.0.1:7657/ 2>/dev/null")
    case $code in
      # anything but "no answer at all" is the console listening: the first
      # request of a fresh router is a redirect, not a page
      000|000000|"") ;;
      *) break ;;
    esac
    waited=$((waited + 2))
    sleep 2
  done
  case $code in
    000|000000|"")
      run_in "$CNAME" "tail -n 25 /var/log/i2p/wrapper.log 2>/dev/null" | show
      run_in "$CNAME" 'ls -l /var/log/i2p 2>/dev/null' | show
      fail "the console never answered on 127.0.0.1:7657 (last status $code)"
      return 1 ;;
  esac
  page=$(run_in "$CNAME" \
    "curl -sL -m 20 -o /dev/null -w '%{http_code}' http://127.0.0.1:7657/ 2>/dev/null")
  if [ "$page" = 200 ]; then
    ok "the console answers on 127.0.0.1:7657 in the container (HTTP $code, 200 after the redirect, ${waited}s)"
  else
    fail "the console answers on 127.0.0.1:7657 but the page is HTTP $page, not 200"
  fi
  return 0
}

check_running() {
  # check_running - the router is the service account's, its pid file names it,
  # and the log directory it was pointed at is one that account can write
  pid=$(run_in "$CNAME" 'cat /var/lib/i2p/run/i2p.pid 2>/dev/null')
  owner=$(run_in "$CNAME" "stat -c %U /proc/$pid 2>/dev/null")
  if [ -n "$pid" ] && [ "$owner" = "$I2P_USER" ]; then
    ok "the pid file names a live router running as $I2P_USER (pid $pid)"
  else
    fail "the pid file is '$pid' and that process is owned by '$owner'"
  fi
  # the two state directories belong to the service account at 700 and 750, so the
  # host cannot read into them even though they are bind-mounted out of the
  # scratch tree - these are read from inside the container, as root
  if run_in "$CNAME" '[ -s /var/log/i2p/wrapper.log ] &&
       [ "$(stat -c %U /var/log/i2p/wrapper.log)" = "'"$I2P_USER"'" ]'; then
    ok "wrapper.log is in /var/log/i2p and was written by the service account"
  else
    fail "no wrapper.log written by $I2P_USER in /var/log/i2p - the log path the package set is unwritable"
  fi
  # The router's own startup reads a logs/ entry in the install tree as the mark
  # of a pre-0.9 install that keeps its data beside the program, and then writes
  # its config, keys, identity and cache there. On a system install that tree is
  # root-owned, so the router comes up, answers on the console port, and has no
  # saved config, no identity and no graphs - the console alone cannot tell that
  # apart from a healthy router, so the state is checked from both sides.
  if run_in "$CNAME" '[ -f /var/lib/i2p/router.config ] &&
       [ -d /var/lib/i2p/PrivateKeys ] && [ -d /var/lib/i2p/routerId ] &&
       [ -d /var/lib/i2p/cache ] && [ -d /var/lib/i2p/addressbook ]'; then
    ok "the router keeps its config, keys, identity, cache and addressbook in the data directory"
  else
    run_in "$CNAME" 'ls -A /var/lib/i2p' | show
    fail "the data directory is missing part of what a running router writes"
  fi
  stray=$(run_in "$CNAME" "ls -d $I2P/router.config $I2P/logs $I2P/run $I2P/PrivateKeys $I2P/routerId $I2P/cache $I2P/addressbook 2>/dev/null")
  if [ -z "$stray" ]; then
    ok "the router wrote nothing into the read-only install tree"
  else
    printf '%s\n' "$stray" | show
    fail "the router is keeping state in the read-only install tree"
  fi
  if run_in_svc "$CNAME" "$I2P/i2prouter status" | grep -qi 'is running'; then
    ok "i2prouter status reports the router running"
  else
    fail "i2prouter status does not report the router running"
  fi
}

stop_router() {
  if run_in_svc "$CNAME" "$I2P/i2prouter stop" >/dev/null 2>&1; then
    code=000
    waited=0
    while [ "$waited" -lt 60 ]; do
      code=$(run_in "$CNAME" \
        "curl -s -m 2 -o /dev/null -w '%{http_code}' http://127.0.0.1:7657/ 2>/dev/null")
      case $code in
        000|000000|"") break ;;
      esac
      waited=$((waited + 2))
      sleep 2
    done
    case $code in
      000|000000|"")
        ok "i2prouter stop takes the router off the console port" ;;
      *)
        fail "the console still answers after i2prouter stop (HTTP $code)" ;;
    esac
  else
    fail "i2prouter stop failed"
  fi
}

check_update_gate() {
  # check_update_gate - the console's update gate, end to end on a running router.
  # The marker the package installed is what makes the page say the package manager
  # dispatches updates, and the key in the config directory is what hands updating
  # back to the console. Both are read by the router process, so this covers the
  # whole chain - the payload marker, the gate in NewsHelper, the page - where
  # check_manifest only covers the archive. The page is read without the advanced
  # flag, because that is the state an operator sees first.
  update_page() {
    run_in "$CNAME" 'curl -s -m 20 -L http://127.0.0.1:7657/configupdate 2>/dev/null'
  }
  page_markers() {
    # page_markers <page> - the three strings that say which way the gate went. The
    # package-manager line is printed by the else-branch of canInstall and proves
    # nothing on its own, since a read-only tarball install prints it too; the note
    # naming the key is printed only on a package install that has not opted in, and
    # the policy control only where an update may be installed. Read all three
    # together, they say which clause of the gate fired.
    printf '%s\n' "$1" |
      grep -o 'dispatched via your package manager\|To let the console install updates here\|name="updatePolicy"' |
      sort -u
  }
  gate_open() {
    printf '%s' "$1" | grep -q 'name="updatePolicy"'
  }
  page=$(update_page)
  if printf '%s' "$page" | grep -q 'dispatched via your package manager' &&
     printf '%s' "$page" | grep -q 'To let the console install updates here' &&
     ! gate_open "$page"; then
    ok "a package install defaults to its package manager and names the key to opt out"
  else
    page_markers "$page" | show
    fail "a package install does not default to the package manager - the marker or the gate is not read"
  fi

  # The opt-in is one line in the router's own config file, written by the service
  # account that owns it, and then the package's own stop and start.
  pid=$(run_in "$CNAME" 'cat /var/lib/i2p/run/i2p.pid 2>/dev/null')
  stop_router
  # The console port closes before the JVM is finished: the router writes
  # router.config as part of shutting down, so a key appended while the process is
  # still going down is a line that shutdown then throws away. Wait for the process
  # the pid file named to be gone, then write, then read the line back - a config
  # the router never sees would fail below as a gate that does not work. The line is
  # key=value with no spaces: router.config is not a java.util.Properties file, and
  # its parser rejects a key holding a space ("Invalid character (one of "#; =\r\n")
  # in key"), so "key = value" is a line the router reads as nothing at all.
  waited=0
  while [ -n "$pid" ] && [ "$waited" -lt 60 ]; do
    run_in "$CNAME" "kill -0 $pid 2>/dev/null" || break
    waited=$((waited + 2))
    sleep 2
  done
  if ! run_in_svc "$CNAME" \
       'printf "router.updateFromConsole=true\n" >> /var/lib/i2p/router.config'; then
    fail "the service account could not write router.updateFromConsole to router.config"
    return 0
  fi
  if ! run_in "$CNAME" 'grep -q "^router.updateFromConsole=true$" /var/lib/i2p/router.config'; then
    fail "router.updateFromConsole is not in router.config - the shutdown rewrote the file"
    return 0
  fi
  if ! start_router; then
    return 0
  fi
  # The console answers before this page has been compiled by Jasper, and the first
  # request of a fresh router is a redirect, so wait for the page to render at all
  # rather than reading one that is not there yet - and stop waiting as soon as it
  # has, so a gate that went the wrong way is reported, not timed out.
  waited=0
  page=$(update_page)
  while [ "$waited" -lt 60 ]; do
    case $page in *'package manager'*|*'name="updatePolicy"'*) break ;; esac
    waited=$((waited + 5))
    sleep 5
    page=$(update_page)
  done
  if gate_open "$page" &&
     ! printf '%s' "$page" | grep -q 'dispatched via your package manager' &&
     ! printf '%s' "$page" | grep -q 'To let the console install updates here'; then
    ok "router.updateFromConsole hands updating back to the console, note and all"
  else
    page_markers "$page" | show
    fail "router.updateFromConsole did not hand updating back to the console (${waited}s)"
  fi
}

check_removed() {
  # check_removed <format> - the removal leaves nothing of the package: not the
  # payload, not the launcher and native library the install hook placed, and not
  # the directories those were the last thing in. The state is the operator's and
  # stays.
  case $1 in
    deb)  run_in "$CNAME" 'dpkg -l i2p 2>/dev/null | grep -qE "^i[hi][[:space:]]+i2p[[:space:]]"' &&
            gone=no || gone=yes ;;
    rpm)  run_in "$CNAME" 'rpm -q i2p >/dev/null 2>&1' && gone=no || gone=yes ;;
    arch) run_in "$CNAME" 'pacman -Q i2p >/dev/null 2>&1' && gone=no || gone=yes ;;
  esac
  if [ "$gone" = yes ]; then
    ok "the package manager no longer lists the package"
  else
    fail "the package manager still lists the package"
  fi
  # The install tree goes, and with it the launcher and native library the install
  # hook placed. The .deb is the one exception, and it is the point of declaring
  # wrapper.config a config file: dpkg keeps the file the operator may have edited
  # and takes it only on --purge. rpm and pacman see an unedited file here, which
  # is removed as any other, and the check_upgrade run below covers the edited
  # case.
  case $1 in
    deb)  left=$(run_in "$CNAME" "find $I2P -mindepth 1 ! -path $I2P/wrapper.config 2>/dev/null")
          kept=$(run_in "$CNAME" "[ -f $I2P/wrapper.config ] && echo yes || echo no")
          if [ -z "$left" ] && [ "$kept" = yes ]; then
            ok "the removal leaves only the config file dpkg keeps - no launcher, no native library, no empty directory"
          else
            printf '%s\n' "$left" | show
            fail "the removal left $I2P holding something beyond the config file (kept config: $kept)"
          fi ;;
    *)    if run_in "$CNAME" '[ ! -e '"$I2P"' ]'; then
            ok "the install tree is gone - no launcher, no native library, no empty directory"
          else
            run_in "$CNAME" "find $I2P | head -n 12" | show
            fail "the removal left something under $I2P"
          fi ;;
  esac
  if run_in "$CNAME" '[ -f /var/lib/i2p/router.config ]'; then
    ok "the removal kept the keys and the router identity"
  else
    fail "the removal took the state it should have kept"
  fi
}

check_purge() {
  # check_purge <format> - only the .deb has a purge, and it takes the state and
  # the account with the package. rpm and pacman document taking the state by
  # hand, and the documented command has to work. The state directories are
  # bind-mounted here, so what is checked is that they are empty.
  case $1 in
    deb)
      if run_in "$CNAME" 'dpkg --purge i2p' >/dev/null 2>&1; then
        if run_in "$CNAME" 'for d in /var/lib/i2p /var/log/i2p; do
              [ ! -e $d ] || [ -z "$(ls -A $d)" ] || exit 1
            done' &&
           run_in "$CNAME" '[ ! -e '"$I2P"' ]' &&
           ! run_in "$CNAME" 'getent passwd '"$I2P_USER"' >/dev/null 2>&1'; then
          ok "dpkg --purge takes the state, the config file remove kept, and the account"
        else
          fail "dpkg --purge left state or the account behind"
        fi
      else
        fail "dpkg --purge failed"
      fi ;;
    rpm|arch)
      # the two directories are bind mounts here, so rm takes their contents and
      # the mount point stays behind - on a real host the documented command
      # takes the directories themselves, which is the same outcome for the
      # operator: no state left
      if run_in "$CNAME" 'rm -rf /var/lib/i2p /var/log/i2p 2>/dev/null;
           for d in /var/lib/i2p /var/log/i2p; do
             [ ! -e $d ] || [ -z "$(ls -A $d)" ] || exit 1
           done'; then
        ok "the documented way to take the state with the package works"
      else
        fail "the documented removal of the state directories did not work"
      fi ;;
  esac
}

check_refusal() {
  # check_refusal <format> - a fresh install on a host that already has an I2P
  # install tree is refused, and the documented override installs anyway. This is
  # the package manager refusing, not the checker running the hook against a fake
  # root: dpkg and rpm reach the pre-install hook, which names the rule, while
  # pacman's own file-conflict check runs first and refuses in its own words.
  if ! run_in "$CNAME" 'mkdir -p '"$I2P"' &&
       printf "#!/bin/sh\n" > '"$I2P"'/i2prouter &&
       chmod 755 '"$I2P"'/i2prouter'; then
    fail "could not put a foreign install tree in the container"
    return
  fi
  if do_install "$1" >"$work/refuse.log" 2>&1; then
    show <"$work/refuse.log"
    fail "the install went through over a foreign install tree with no refusal"
  else
    if grep -qi 'already set up\|already installed\|one host runs one router\|exists in filesystem' \
       "$work/refuse.log"; then
      ok "a fresh install refuses a host that already has an I2P install tree"
    else
      show <"$work/refuse.log"
      fail "the install failed over a foreign tree but did not say why"
    fi
  fi
  case $1 in
    arch) mode=overwrite;      how="pacman --overwrite" ;;
    *)    mode=allow-existing; how="I2P_ALLOW_EXISTING=1" ;;
  esac
  if do_install "$1" "$mode" >"$work/override.log" 2>&1; then
    ok "$how installs over it"
  else
    show <"$work/override.log"
    fail "$how did not install over it"
  fi
}

check_upgrade() {
  # check_upgrade <format> - the in-place update, which one artifact cannot show.
  # An earlier version goes on first and the router is run on it, so the update is
  # seen by a running router over a data directory holding a real config, keys and
  # identity. What has to come out the other side is all of that, plus the wrapper
  # pick the install hook placed and the operator's edit of the one config file the
  # package declares as its own.
  fmt=$1
  if [ -z "$OLDPKG" ]; then
    echo "> skip: dist/ holds one $fmt build - the update checks need an earlier version to update from"
    return 0
  fi
  # start from a host the package is not on, so the earlier version goes through
  # the fresh-install path and the update is the only upgrade in the story
  do_remove "$fmt" >/dev/null 2>&1 || true
  if ! do_install "$fmt" "" "$OLDPKG" >"$work/update-from.log" 2>&1; then
    show <"$work/update-from.log"
    fail "installing the earlier $(basename "$OLDPKG") failed"
    return 0
  fi
  from=$(installed_version "$fmt")
  if ! start_router; then
    fail "the router does not come up on the earlier $fmt package"
    return 0
  fi
  stop_router
  # a marker in the data directory, and an edit to wrapper.config in place rather
  # than appended, so putting the packaged copy back afterwards is byte for byte
  # what the archive holds and the verification below still means something
  if ! run_in "$CNAME" 'printf kept > /var/lib/i2p/pkgtest-marker &&
       sed -i "s/^wrapper.java.maxmemory=512$/wrapper.java.maxmemory=1024/" '"$I2P"'/wrapper.config'; then
    fail "could not mark the data directory and edit wrapper.config"
    return 0
  fi
  before=$(run_in "$CNAME" 'sha256sum /var/lib/i2p/router.config /var/lib/i2p/i2ptunnel.config 2>/dev/null')
  keys=$(run_in "$CNAME" 'find /var/lib/i2p/PrivateKeys /var/lib/i2p/routerId -type f 2>/dev/null | sort')
  if ! do_upgrade "$fmt" "$PKG" >"$work/update.log" 2>&1; then
    show <"$work/update.log"
    fail "updating $fmt from $from failed"
    return 0
  fi
  to=$(installed_version "$fmt")
  if [ -n "$to" ] && [ "$to" != "$from" ]; then
    ok "the update moves the package manager from $from to $to"
  else
    fail "the package manager reports $to after an update from $from"
  fi
  if [ "$(installed_count "$fmt")" = 1 ]; then
    ok "the update leaves one version of the package, not two owning the same tree"
  else
    fail "the update left more than one version of the package installed"
  fi
  after=$(run_in "$CNAME" 'sha256sum /var/lib/i2p/router.config /var/lib/i2p/i2ptunnel.config 2>/dev/null')
  if [ "$after" = "$before" ] && [ -n "$after" ]; then
    ok "the update leaves the router config and the tunnel config byte for byte as they were"
  else
    printf 'before: %s\nafter:  %s\n' "$before" "$after" | show
    fail "the update changed the router config or the tunnel config"
  fi
  if run_in "$CNAME" '[ "$(cat /var/lib/i2p/pkgtest-marker 2>/dev/null)" = kept ]' &&
     [ "$(run_in "$CNAME" 'find /var/lib/i2p/PrivateKeys /var/lib/i2p/routerId -type f 2>/dev/null | sort')" = "$keys" ]; then
    ok "the update keeps the router identity and the files the operator put in the data directory"
  else
    fail "the update took or moved the router identity or the data directory contents"
  fi
  if run_in "$CNAME" 'grep -qx wrapper.java.maxmemory=1024 '"$I2P"'/wrapper.config'; then
    ok "the update keeps the hand-edited wrapper.config and does not overwrite it"
  else
    run_in "$CNAME" "grep -n maxmemory $I2P/wrapper.config" | show
    fail "the update overwrote the hand-edited wrapper.config"
  fi
  if run_in "$CNAME" '[ -x '"$I2P"'/i2psvc ] && [ -f '"$I2P"'/lib/libwrapper.so ]'; then
    ok "the update leaves the launcher and native library the install hook placed"
  else
    fail "the update took the wrapper files the install hook placed"
  fi
  # back to the packaged bytes, so the manifest verification below is a real check
  # of the new package rather than a diff against an edited file. rpm -V compares
  # mtimes as well as digests and the edit moved this file's, so the recorded one
  # comes out of the header the update just wrote - it is the payload's own mtime,
  # which differs from file to file because the packager rewrites this one.
  run_in "$CNAME" 'sed -i "s/^wrapper.java.maxmemory=1024$/wrapper.java.maxmemory=512/" '"$I2P"'/wrapper.config'
  if [ "$fmt" = rpm ]; then
    wcmtime=$(run_in "$CNAME" "rpm -ql --dump i2p 2>/dev/null" |
              awk -v p="$I2P/wrapper.config" '$1 == p { print $3 }')
    run_in "$CNAME" "touch -d @${wcmtime:-0} $I2P/wrapper.config"
  fi
  check_manifest "$fmt"
  if ! start_router; then
    fail "the router does not come up on the updated package"
    return 0
  fi
  stop_router
  stray=$(run_in "$CNAME" "ls -d $I2P/router.config $I2P/logs $I2P/run $I2P/PrivateKeys $I2P/routerId $I2P/cache $I2P/addressbook 2>/dev/null")
  if [ -z "$stray" ]; then
    ok "the updated router still writes no state into the read-only install tree"
  else
    printf '%s\n' "$stray" | show
    fail "the updated router is keeping state in the read-only install tree"
  fi
}

# ---------------------------------------------------------------------------

for fmt in deb rpm arch; do
  case " $WANT " in
    *" $fmt "*) ;;
    *) continue ;;
  esac
  PKG=$(package_for "$fmt")
  OLDPKG=$(package_prev "$fmt")
  if [ -z "$PKG" ]; then
    echo "! no $fmt package in dist/ - build it first" >&2
    continue
  fi
  echo ""
  echo "==== $fmt: $(basename "$PKG") in $(image_for "$fmt") ===="

  if ! start_container "$fmt"; then
    fail "cannot start a $(image_for "$fmt") container for the $fmt package"
    continue
  fi
  echo "- container $CNAME, scratch tree $work"

  if ! install_prereqs "$fmt" >/dev/null 2>&1; then
    fail "the distribution has no package for a dependency the $fmt package names"
    stop_container
    continue
  fi

  if check_installs "$fmt"; then
    check_manifest "$fmt"
    check_installed_shape
    check_reinstall "$fmt"
    if start_router; then
      check_running
      check_update_gate
      stop_router
    fi
    if do_remove "$fmt" >"$work/remove.log" 2>&1; then
      ok "the $fmt removal command runs"
    else
      show <"$work/remove.log"
      fail "the $fmt removal command failed"
    fi
    check_removed "$fmt"
    check_purge "$fmt"
    check_refusal "$fmt"
    check_upgrade "$fmt"
  fi

  stop_container
done

echo ""
if [ "$FAIL" -ne 0 ]; then
  echo "******** ${FAIL} of ${TOTAL} checks failed ********"
else
  echo "> All ${TOTAL} checks passed"
fi
[ "$KEEP" -eq 1 ] && echo "> containers left up, scratch tree at $BASE"
[ "$FAIL" -eq 0 ]
