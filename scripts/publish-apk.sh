#!/usr/bin/env bash
# Публикация APK на своём сервере — клиенты качают приложение прямо с вашего домена,
# без GitHub и без VPN.
#
#   ./scripts/publish-apk.sh                       # скачать свежие Commercial + Admin APK
#   ./scripts/publish-apk.sh <url>                 # скачать по своей ссылке
#   ./scripts/publish-apk.sh <путь-к-файлу>        # опубликовать локальный .apk
#   ./scripts/publish-apk.sh <url> AstraVPN.apk    # своё имя файла
#
# После публикации файл доступен по адресу:
#   https://<ваш-домен>/download/<имя-файла>
set -euo pipefail

INSTALL_DIR="${ASTRAVPN_DIR:-/opt/astravpn}"
DOWNLOAD_DIR="${ASTRAVPN_DOWNLOAD_DIR:-${INSTALL_DIR}/downloads}"

RELEASE_BASE="https://github.com/i2319043-cyber/Vpn/releases/download/latest-apk"

# Which APK the Control Plane hands out:
#   /download/AstraVPN.apk        -> the COMMERCIAL client (com.astravpn.pro)
#   /download/AstraVPN-Admin.apk  -> the commercial admin (com.astravpn.pro.admin)
#
# This script used to default to AstraVPN-Android.apk, which is the *Lab* build
# (com.astravpn.client). The panel then advertised a Lab APK to paying customers, and a
# phone with the commercial app installed could not update at all: the package id did not
# match, so Android refused the install. Publishing the matching editions is the whole
# point of a self-hosted update loop.
#
# DEMO_APK_URL is for an explicitly requested Lab publication (second positional argument
# or no argument at all for the demo edition), never the default.
COMMERCIAL_APK_URL="${RELEASE_BASE}/AstraVPN-Commercial.apk"
ADMIN_APK_URL="${RELEASE_BASE}/AstraVPN-Admin-Commercial.apk"
DEMO_APK_URL="${RELEASE_BASE}/AstraVPN-Android.apk"

SOURCE="${1:-}"

# Refuse an ambiguous default. Half of "the update never arrived" reports are this script
# quietly publishing the wrong edition under the right name.
publish_one() {
  local src="$1" name="$2"
  local target="${DOWNLOAD_DIR}/${name}"
  local tmp="${target}.part"

  echo "==> Источник : ${src}" >&2
  echo "==> Назначение: ${target}" >&2

  if [ -f "$src" ]; then
    echo "    копирую локальный файл..." >&2
    cp -f "$src" "$tmp" || return 1
  else
    # -L: GitHub отдаёт 302 на CDN. --retry: мобильные сети рвут длинные загрузки.
    if ! curl -fL --retry 4 --retry-all-errors --retry-delay 3 \
          --connect-timeout 15 --max-time 900 \
          -o "$tmp" "$src"; then
      rm -f "$tmp"
      echo "!! Не удалось скачать ${src}" >&2
      return 1
    fi
  fi

  local size magic
  size=$(stat -c%s "$tmp" 2>/dev/null || echo 0)
  if [ "$size" -lt 1000000 ]; then
    echo "!! Файл слишком мал (${size} байт) — похоже, вместо APK страница ошибки." >&2
    head -c 300 "$tmp" >&2 2>/dev/null || true
    rm -f "$tmp"
    return 1
  fi
  magic=$(head -c 2 "$tmp" 2>/dev/null || true)
  if [ "$magic" != "PK" ]; then
    echo "!! Это не APK: файл не начинается с ZIP-заголовка 'PK'." >&2
    rm -f "$tmp"
    return 1
  fi

  mv -f "$tmp" "$target"
  chmod 644 "$target"
  printf '%s' "$size"
}

mkdir -p "$DOWNLOAD_DIR"

FAILED=0
if [ -n "$SOURCE" ]; then
  # Explicit source: one file, name from the second argument or the source itself.
  NAME="${2:-}"
  if [ -z "$NAME" ]; then
    if [ -f "$SOURCE" ]; then NAME="$(basename "$SOURCE")"; else NAME="$(basename "${SOURCE%%\?*}")"; fi
  fi
  case "$NAME" in *.apk) ;; *) NAME="${NAME}.apk" ;; esac
  SIZE=$(publish_one "$SOURCE" "$NAME") || exit 1
  PUBLISHED="${NAME} ($(numfmt --to=iec "$SIZE" 2>/dev/null || echo "${SIZE} B"))"
else
  # No argument: publish the two editions the panel actually advertises to customers.
  echo "==> Публикация коммерческих сборок (панель раздаёт именно их)"
  SIZE_C=$(publish_one "$COMMERCIAL_APK_URL" "AstraVPN.apk") \
    || { echo "   [✗] клиентская сборка не опубликована" >&2; FAILED=1; }
  SIZE_A=$(publish_one "$ADMIN_APK_URL" "AstraVPN-Admin.apk") \
    || { echo "   [✗] админская сборка не опубликована" >&2; FAILED=1; }
  [ "$FAILED" -eq 0 ] || exit 1
  PUBLISHED="AstraVPN.apk ($(numfmt --to=iec "$SIZE_C" 2>/dev/null || echo "$SIZE_C B")) + AstraVPN-Admin.apk ($(numfmt --to=iec "$SIZE_A" 2>/dev/null || echo "$SIZE_A B"))"
fi

DOMAIN=""
if [ -f "${INSTALL_DIR}/.env" ]; then
  # ASTRAVPN_PUBLIC_URL=https://<домен> — основной источник истины о домене.
  DOMAIN=$(grep -oE '^ASTRAVPN_PUBLIC_URL=.*' "${INSTALL_DIR}/.env" 2>/dev/null | cut -d= -f2- || true)
fi

# Fallback: the Caddyfile names the site it serves, and Caddy is the thing actually
# answering HTTPS. A .env that predates set-domain.sh otherwise leaves this script
# printing "домен не определён" on a server whose certificate is perfectly fine.
if [ -z "$DOMAIN" ]; then
  for caddyfile in /etc/caddy/Caddyfile "${INSTALL_DIR}/deploy/Caddyfile"; do
    [ -f "$caddyfile" ] || continue
    DOMAIN=$(grep -oE '^[a-z0-9.-]+\.[a-z]{2,}(\s|,|\{)' "$caddyfile" 2>/dev/null | head -n 1 | tr -d ' ,{' || true)
    [ -n "$DOMAIN" ] && { echo "    (домен взят из ${caddyfile})" >&2; break; }
  done
fi

DOMAIN="${ASTRAVPN_DOMAIN:-$DOMAIN}"
DOMAIN="${DOMAIN#http://}"; DOMAIN="${DOMAIN#https://}"; DOMAIN="${DOMAIN%%/*}"

echo
echo "    [✓] Опубликовано: ${PUBLISHED}"
if [ -n "$DOMAIN" ]; then
  echo "    Клиент скачивает: https://${DOMAIN}/download/AstraVPN.apk"
  echo "    Проверка:         curl -sI https://${DOMAIN}/download/AstraVPN.apk | head -n 1"
else
  echo "    Домен не определён — откройте https://<ваш-домен>/download/AstraVPN.apk"
fi
echo "    Файлы в каталоге: $(ls -1 "$DOWNLOAD_DIR"/*.apk 2>/dev/null | wc -l)"
echo
echo "    Важно: чтобы приложение увидело обновление, версия в панели"
echo "    (store.CurrentAndroidVersionCode) должна быть не меньше версии APK."
