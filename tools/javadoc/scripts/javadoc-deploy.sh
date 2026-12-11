#!/usr/bin/env bash
#
# Deploy the generated Javadoc to a web root with rsync.
#
# The build driver (javadoc-fork.py) writes the documentation to dist/javadoc;
# this script mirrors that directory onto the served location. The target is
# given with --output so the same script works for the live site, a staging
# directory, or a throwaway check without editing it.
#
# Usage:
#   tools/javadoc/scripts/javadoc-deploy.sh --output /path/to/webroot
#   tools/javadoc/scripts/javadoc-deploy.sh -o /path/to/webroot --dry-run
#   tools/javadoc/scripts/javadoc-deploy.sh -s dist/other -o /path/to/webroot
#
# Options:
#   -o, --output DIR   destination web root (required)
#   -s, --source DIR   documentation to deploy (default: <repo>/dist/javadoc)
#       --no-delete    keep files in the destination that are not in the source
#       --dry-run      show what would change, change nothing
#       --verbose      show the source path and the rsync transfer list
#   -h, --help         show this help
#
# A perms-watching job on the live root re-owns files shortly after they land,
# which makes rsync fail to set directory mtimes and exit non-zero even though
# every file transferred. --omit-dir-times skips that step so a clean deploy
# reports success.

set -euo pipefail

# Repo root, resolved from this script's location so the default source does
# not depend on the current directory or on any absolute path.
SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd -- "$SCRIPT_DIR/../../.." && pwd)"

source_dir="$REPO/dist/javadoc"
target_dir=""
delete="--delete"
dry_run=""
verbose=""

usage() {
    sed -n '3,26p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
}

while [ $# -gt 0 ]; do
    case "$1" in
        -o|--output)
            [ $# -ge 2 ] || { echo "error: $1 needs a directory" >&2; exit 2; }
            target_dir="$2"; shift 2 ;;
        -s|--source)
            [ $# -ge 2 ] || { echo "error: $1 needs a directory" >&2; exit 2; }
            source_dir="$2"; shift 2 ;;
        --no-delete) delete=""; shift ;;
        --dry-run)   dry_run="--dry-run"; shift ;;
        --verbose)   verbose="1"; shift ;;
        -h|--help)   usage; exit 0 ;;
        *)           echo "error: unknown argument: $1" >&2; usage >&2; exit 2 ;;
    esac
done

if [ -z "$target_dir" ]; then
    echo "error: --output is required (the destination web root)" >&2
    usage >&2
    exit 2
fi

# Canonicalise the destination before handing it to rsync. rsync 3.5.0's receiver
# fails with "Too many levels of symbolic links" when the destination path runs
# through a symlink - here, a --output under a ~/www that is itself a symlink to
# another volume. The directory is real and chdir() into it succeeds; only rsync's
# own resolution trips. Resolving the path first sidesteps it, and the safety
# check below then inspects the directory that is actually written to.
if [ -d "$target_dir" ]; then
    target_dir="$(realpath -- "$target_dir")"
fi

# Resolve a relative --source against the repo, so "-s dist/other" works from
# anywhere.
case "$source_dir" in
    /*) ;;
    *)  source_dir="$REPO/$source_dir" ;;
esac

if [ ! -d "$source_dir" ]; then
    echo "error: source does not exist: $source_dir" >&2
    echo "       run the build first (javadoc-fork.py) or pass --source" >&2
    exit 1
fi

# Trailing slashes make rsync copy the contents of the source into the
# destination rather than nesting the source directory inside it.
src="${source_dir%/}/"
dst="${target_dir%/}/"

# Safety: --delete removes anything in the destination that is not in the
# source. That is right for a directory dedicated to this documentation, but a
# mistyped --output could otherwise wipe an unrelated web root. Refuse to delete
# into a non-empty directory that does not already look like a javadoc
# deployment - the build always emits index.html and assets/css/javadoc.css, so
# their absence means the target holds something other than our output. --dry-run
# is exempt so it can still preview what a given target would do.
if [ -n "$delete" ] && [ -z "$dry_run" ] && [ -d "$dst" ] \
        && [ -n "$(ls -A "$dst" 2>/dev/null)" ]; then
    if [ ! -f "${dst}index.html" ] || [ ! -f "${dst}assets/css/javadoc.css" ]; then
        echo "error: refusing to --delete into a non-javadoc directory:" >&2
        echo "         $dst" >&2
        echo "       it is non-empty but has no index.html + assets/css/javadoc.css," >&2
        echo "       so deleting its contents would destroy unrelated files." >&2
        echo "       point --output at a dedicated javadoc directory, or use --no-delete." >&2
        exit 1
    fi
fi

if [ -n "$verbose" ]; then
    echo "Deploy: $src -> $dst"
    rsync -rlt --omit-dir-times -v $delete $dry_run "$src" "$dst"
    echo "Done"
else
    rsync -rlt --omit-dir-times $delete $dry_run "$src" "$dst"
    echo "Deployed  $dst"
fi
