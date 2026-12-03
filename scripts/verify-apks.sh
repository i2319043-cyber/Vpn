#!/usr/bin/env bash
# Verifies that the four shipped APKs are truly independent applications and that the
# Lab editions carry their own launcher icon (so users never mix them up).
#
# Usage:  ./scripts/verify-apks.sh <apk-dir> [aapt2-path]
#   apk-dir defaults to the repository root (where CI copies the built APKs).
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

# badging_dump <apk> — writes `aapt2 dump badging` output into $tmp
badging_dump() {
  "$AAPT" dump badging "$1" >"$tmp" 2>/dev/null || {
    echo "::error::aapt2 could not read $1"
    exit 1
  }
}

# field <sed-expression> — first match from the current dump
field() {
  sed -nE "$1" "$tmp" | head -n 1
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
  echo "APK    : $1"
  echo "package: ${pkg:-<none>}   (expected $want_pkg)"
  echo "label  : ${label:-<none>}   (expected $want_label)"
  echo "icon   : ${icon:-<none>}"

  if [ "$pkg" != "$want_pkg" ]; then
    echo "::error::package id mismatch in $1: '${pkg:-}' != '$want_pkg'"
    fail=1
  fi
  if [ "$label" != "$want_label" ]; then
    echo "::error::launcher label mismatch in $1: '${label:-}' != '$want_label'"
    fail=1
  fi
  # Remember the Lab icons for the distinctness check below.
  case "$1" in
    AstraVPN-Android.apk)     LAB_CLIENT_ICON="$icon" ;;
    AstraVPN-Admin.apk)       LAB_ADMIN_ICON="$icon" ;;
  esac
}

LAB_CLIENT_ICON=""
LAB_ADMIN_ICON=""

verify "AstraVPN-Commercial.apk"       "com.astravpn.pro"       "AstraVPN"
verify "AstraVPN-Admin-Commercial.apk" "com.astravpn.pro.admin" "AstraVPN Admin"
verify "AstraVPN-Android.apk"          "com.astravpn.client"    "AstraVPN Lab"
verify "AstraVPN-Admin.apk"            "com.astravpn.admin"     "AstraVPN Admin Lab"

# Lab editions must resolve their own launcher mipmap, not the production drawable.
for pair in "client:$LAB_CLIENT_ICON" "admin:$LAB_ADMIN_ICON"; do
  who="${pair%%:*}"
  icn="${pair#*:}"
  case "$icn" in
    *ic_launcher_lab*) echo "OK   : $who Lab uses its own icon ($icn)" ;;
    "")
      echo "::error::$who Lab icon could not be resolved"
      fail=1
      ;;
    *)
      echo "::error::$who Lab still uses the production icon ($icn)"
      fail=1
      ;;
  esac
done

echo "-------------------------------------------------------------"
if [ "$fail" -ne 0 ]; then
  echo "::error::APK verification failed"
  exit 1
fi
echo "All 4 APKs verified: distinct package ids, distinct labels, Lab icons in place."
