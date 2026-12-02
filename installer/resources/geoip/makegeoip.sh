#!/bin/sh
#
# Fetch the latest GeoIP and ASN databases from db-ip.com
# Run this from installer/resources/geoip/
#
# Usage: ./makegeoip.sh [--host HOST] [--port PORT]
#
# Note: Set HTTP_PROXY if using a proxy, or remove the proxy settings
# to download directly.

# Parse optional --host and --port arguments that override the default proxy
host="127.0.0.1"
port="4444"
while [ $# -gt 0 ]; do
  case "$1" in
    --host)
      if [ $# -lt 2 ]; then
        echo " ! Error: --host requires an argument"
        exit 1
      fi
      host="$2"
      shift 2
      ;;
    --port)
      if [ $# -lt 2 ]; then
        echo " ! Error: --port requires an argument"
        exit 1
      fi
      port="$2"
      shift 2
      ;;
    *)
      echo " ! Error: Unknown argument: $1"
      exit 1
      ;;
  esac
done

HTTP_PROXY=${HTTP_PROXY:-"http://${host}:${port}"}

VER=$(date +%Y-%m)
UA="Mozilla/5.0 (X11; Linux x86_64; rv:152.0) Gecko/20100101 Firefox/152.0"

# Anything smaller than this is an error page, not a database
MIN_SIZE=2097152

COUNTRY_DL=dbip-country-lite-${VER}.mmdb.gz
COUNTRY_FILE=GeoLite2-Country.mmdb.gz
ASN_DL=dbip-asn-lite-${VER}.mmdb.gz
ASN_FILE=db-ip-asn.mmdb.gz

# Check for the presence of the update script in the current directory
if [ ! -f makegeoip.sh ]; then
    echo " ! Error: This script must be executed from the same folder where makegeoip.sh is located."
    exit 1
fi

if ! command -v curl >/dev/null 2>&1; then
    echo " ! Error: Please install curl before running this command."
    exit 1
fi

# Use curl to perform a test request and extract the IP address
IP=$(curl -sS -A "$UA" -x "$HTTP_PROXY" https://icanhazip.com/)
echo " > GeoIP database retrieval from db-ip.com"
echo " > Proxy server IP address: ${IP:-no reply from the proxy}"
echo " > Requesting: ${COUNTRY_DL} * ${ASN_DL}"

# Prompt the user to continue
printf ' > Press ENTER to continue or CTRL+C to cancel'
read -r _

# A size the terminal reader can scan at a glance, e.g. "5.0MB (5282796 bytes)"
size_of() {
    _bytes=$(stat -c%s "$1")
    _human=$(awk -v b="$_bytes" 'BEGIN {
        split("B KB MB GB TB", unit, " ")
        i = 1
        while (b >= 1024 && i < 5) { b = b / 1024; i = i + 1 }
        printf (i == 1 ? "%d %s" : "%.1f%s"), b, unit[i]
    }')
    printf '%s (%s bytes)' "$_human" "$_bytes"
}

# Put the backup back over a download we are not going to use
restore() {
    if [ -f "${1}.old" ]; then
        mv "${1}.old" "$1"
        echo " > Restored the previous database from ${1}.old"
    else
        rm -f "$1"
        echo " > Removed the unusable download $1 -> there was no backup to restore"
    fi
}

# Fetch one database. $1 is the remote name, $2 the local name, $3 the label
# the messages use. The copy being replaced is kept as <name>.old, and that
# backup is deleted only once the new database is verified to be a new version.
fetch() {
    _dl=$1
    _file=$2
    _label=$3
    _url=https://download.db-ip.com/free/${_dl}

    echo ""
    echo " > ${_label} database retrieval from db-ip.com"

    if [ -f "${_file}.old" ]; then
        echo " > Deleting the previous backup file ${_file}.old"
        rm -f "${_file}.old"
    fi

    if [ -f "$_file" ]; then
        echo " > Keeping the current database as ${_file}.old"
        mv "$_file" "${_file}.old"
    fi

    echo " > Downloading ${_url}"
    if ! curl -f -s -S -A "$UA" -x "$HTTP_PROXY" "$_url" -o "$_file"; then
        echo " ! Error: Download failed -> the proxy did not serve ${_dl}"
        restore "$_file"
        exit 1
    fi

    # A 404 or a truncated transfer never becomes the shipped database
    if [ ! -s "$_file" ]; then
        echo " ! Error: Downloaded file $_file is empty -> nothing was written"
        restore "$_file"
        exit 1
    fi
    if [ "$(stat -c%s "$_file")" -lt "$MIN_SIZE" ]; then
        echo " ! Error: Downloaded file $_file is too small -> $(size_of "$_file")"
        echo "   Expected at least 2MB, so this is an error page, not a database"
        restore "$_file"
        exit 1
    fi

    # The hashes are printed so the change can be confirmed by eye
    _old_hash=$(sha256sum "./${_file}.old" 2>/dev/null | cut -f 1 -d ' ')
    _new_hash=$(sha256sum "./$_file" | cut -f 1 -d ' ')
    echo " > Old hash: ${_old_hash:-none}"
    echo " > New hash: $_new_hash"

    if [ -z "$_old_hash" ]; then
        echo " > No previous backup to compare against"
    elif [ "$_old_hash" = "$_new_hash" ]; then
        echo " > Downloaded the same version -> keeping the backup ${_file}.old"
    else
        echo " > New version confirmed -> deleting the backup ${_file}.old"
        rm -f "${_file}.old"
    fi
}

fetch "$COUNTRY_DL" "$COUNTRY_FILE" "GeoIP country"
fetch "$ASN_DL" "$ASN_FILE" "ASN"

echo ""
echo " > Summary"
printf ' > Country database: %-24s %s\n' "$COUNTRY_FILE" "$(size_of "$COUNTRY_FILE")"
printf ' > ASN database:     %-24s %s\n' "$ASN_FILE" "$(size_of "$ASN_FILE")"
