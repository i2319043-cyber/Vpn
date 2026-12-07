#!/usr/bin/env bash
# Verifies that the four shipped APKs are truly independent applications and that the
# Lab editions carry their own launcher icon (so users never mix them up).
#
# Usage:  ./scripts/verify-apks.sh <apk-dir> [aapt2-path]
set -euo pipefail

APK_DIR="${1:-.}"
AAPT="${2:-${AAPT2:-aapt2}}"

if ! command -v "$AAPT" >/dev/null 2>&1 && [ ! -x "$AAPT" ]; then
  echo "::error::aapt2 not found ($AAPT)"
  exit 1
fi

fail=0
tmp="$(mktemp)"
trap 'rm -f "$tmp"' EXIT

badging_dump() {
  "$AAPT" dump badging "$1" >"$tmp" 2>/dev/null || {
    echo "::error::aapt2 could not read $1"
    exit 1
  }
}

field() { sed -nE "$1" "$tmp" | head -n 1; }

# resolve_icon_source <apk>
# `aapt2 dump badging` reports the compiled resource name (e.g. "res/DM.xml"), which is
# obfuscated and differs on every build. `dump resources` maps it back to the real
# @mipmap/<name> together with the source file path, so we can prove the flavor override
# actually reached the APK.
resolve_icon_source() {
  local apk="$1" compiled="$2" base
  base="$(basename "$compiled")"
  # In `aapt2 dump resources` the resource name sits on the line ABOVE its file entry:
  #   resource 0x7f0a0003 mipmap/ic_launcher_lab
  #     (anydpi) (file) res/DM.xml type=XML
  # Remember the last resource header and print it once the matching file line appears.
  "$AAPT" dump resources "$apk" 2>/dev/null | awk -v base="$base" '
    /^[[:space:]]*resource 0x/ { res=$0 }
    index($0, base) && /[(]file[)]/ {
      if (res != "") print res
      print $0
      exit
    }
  '
}

verify() {
  local apk="$APK_DIR/$1" want_pkg="$2" want_label="$3"
  if [ ! -f "$apk" ]; then
    echo "::error::missing APK: $apk"
    fail=1
    return
  fi

  badging_dump "$apk"
  local pkg label icon
  pkg="$(field "s/^package: name='([^']+)'.*/\1/p")"
  label="$(field "s/^application-label:'([^']*)'.*/\1/p")"
  icon="$(field "s/^application:.*icon='([^']*)'.*/\1/p")"

  echo "-------------------------------------------------------------"
  echo "APK     : $1"
  echo "package : ${pkg:-<none>}   (expected $want_pkg)"
  echo "label   : ${label:-<none>}   (expected $want_label)"
  echo "icon    : ${icon:-<none>}"

  if [ "$pkg" != "$want_pkg" ]; then
    echo "::error::package id mismatch in $1: '${pkg:-}' != '$want_pkg'"
    fail=1
  fi
  if [ "$label" != "$want_label" ]; then
    echo "::error::launcher label mismatch in $1: '${label:-}' != '$want_label'"
    fail=1
  fi

  case "$1" in
    AstraVPN-Android.apk|AstraVPN-Admin.apk)
      RESOLVED="$(resolve_icon_source "$apk" "$icon")"
      echo "icon src: $(printf '%s' "$RESOLVED" | tr '\n' ' ')"
      if ! printf '%s' "$RESOLVED" | grep -qi "ic_launcher_lab"; then
        echo "::error::Lab edition $1 is not using @mipmap/ic_launcher_lab"
        fail=1
      else
        echo "OK      : Lab edition uses its own @mipmap/ic_launcher_lab"
      fi
      ;;
  esac
}

# The baked control-plane hostname lives inside classes.dex, not in a manifest attribute,
# so it is checked with a plain string search over the APK zip. Without this, a build whose
# DEFAULT_CONTROL_PLANE_URL silently stayed empty would ship and open on «Укажите адрес
# сервера» — which is exactly the regression this verification exists to prevent.
verify_baked_server() {
  local apk="$1"
  local want="${2:-astravpn79.duckdns.org}"
  if unzip -p "$apk" 'classes*.dex' 2>/dev/null | grep -qa "$want"; then
    echo "OK      : $apk carries baked server $want"
  else
    echo "::error::$apk does NOT contain the baked server $want (DEFAULT_CONTROL_PLANE_URL is empty?)"
    fail=1
  fi
}

verify_baked_server "AstraVPN-Commercial.apk"
verify_baked_server "AstraVPN-Admin-Commercial.apk"

verify "AstraVPN-Commercial.apk"       "com.astravpn.pro"       "AstraVPN"
verify "AstraVPN-Admin-Commercial.apk" "com.astravpn.pro.admin" "AstraVPN Admin"
verify "AstraVPN-Android.apk"          "com.astravpn.client"    "AstraVPN Lab"
verify "AstraVPN-Admin.apk"            "com.astravpn.admin"     "AstraVPN Admin Lab"

echo "-------------------------------------------------------------"
if [ "$fail" -ne 0 ]; then
  echo "::error::APK verification failed"
  exit 1
fi
echo "All 4 APKs verified: distinct package ids, distinct labels, Lab icons in place."
