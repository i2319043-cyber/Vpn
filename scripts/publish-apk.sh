#!/usr/bin/env bash
# Публикация APK на своём сервере — клиенты качают приложение прямо с вашего домена,
# без GitHub и без VPN.
#
#   ./scripts/publish-apk.sh                       # скачать свежий Lab APK с GitHub Releases
#   ./scripts/publish-apk.sh <url>                 # скачать по своей ссылке
#   ./scripts/publish-apk.sh <путь-к-файлу>        # опубликовать локальный .apk
#   ./scripts/publish-apk.sh <url> AstraVPN.apk    # своё имя файла
#
# После публикации файл доступен по адресу:
#   https://<ваш-домен>/download/<имя-файла>
set -euo pipefail

INSTALL_DIR="${ASTRAVPN_DIR:-/opt/astravpn}"
DOWNLOAD_DIR="${ASTRAVPN_DOWNLOAD_DIR:-${INSTALL_DIR}/downloads}"

DEFAULT_URL="https://github.com/i2319043-cyber/Vpn/releases/download/latest-apk/AstraVPN-Android.apk"

SOURCE="${1:-$DEFAULT_URL}"

# Имя по умолчанию: из ссылки, иначе из имени файла.
if [ -n "${2:-}" ]; then
  NAME="$2"
elif [ -f "$SOURCE" ]; then
  NAME="$(basename "$SOURCE")"
else
  NAME="$(basename "${SOURCE%%\?*}")"
fi
case "$NAME" in
  *.apk) ;;
  *) NAME="${NAME}.apk" ;;
esac

mkdir -p "$DOWNLOAD_DIR"
TARGET="${DOWNLOAD_DIR}/${NAME}"
TMP="${TARGET}.part"

echo "==> Источник : ${SOURCE}"
echo "==> Назначение: ${TARGET}"

cleanup() { rm -f "$TMP"; }
trap cleanup EXIT

if [ -f "$SOURCE" ]; then
  echo "==> Копирую локальный файл..."
  cp -f "$SOURCE" "$TMP"
else
  echo "==> Скачиваю..."
  # -L: GitHub отдаёт 302 на CDN. --retry: мобильные сети рвут длинные загрузки.
  if ! curl -fL --retry 4 --retry-all-errors --retry-delay 3 \
        --connect-timeout 15 --max-time 900 \
        -o "$TMP" "$SOURCE"; then
    echo "!! Не удалось скачать файл." >&2
    echo "   Проверьте ссылку или передайте путь к APK: ./scripts/publish-apk.sh /root/AstraVPN.apk" >&2
    exit 1
  fi
fi

SIZE=$(stat -c%s "$TMP" 2>/dev/null || echo 0)
if [ "$SIZE" -lt 1000000 ]; then
  echo "!! Файл слишком мал (${SIZE} байт) — похоже, вместо APK скачалась страница ошибки." >&2
  echo "   Первые байты:" >&2
  head -c 300 "$TMP" >&2 || true
  echo >&2
  exit 1
fi

# Проверка, что это действительно APK (ZIP-контейнер начинается с "PK").
MAGIC=$(head -c 2 "$TMP" 2>/dev/null || true)
if [ "$MAGIC" != "PK" ]; then
  echo "!! Это не APK: файл не начинается с ZIP-заголовка 'PK'." >&2
  exit 1
fi

mv -f "$TMP" "$TARGET"
trap - EXIT
chmod 644 "$TARGET"
# systemd-процесс работает от своего пользователя, но каталог обычно root-овый —
# права на чтение обязательны, иначе /download/ ответит 404/403.
chmod 755 "$DOWNLOAD_DIR"

DOMAIN=""
if [ -f "${INSTALL_DIR}/.env" ]; then
  # ASTRAVPN_PUBLIC_URL=https://<домен> — единственный источник истины о домене.
  DOMAIN=$(grep -oE '^ASTRAVPN_PUBLIC_URL=.*' "${INSTALL_DIR}/.env" 2>/dev/null | cut -d= -f2- || true)
fi
DOMAIN="${ASTRAVPN_DOMAIN:-$DOMAIN}"
DOMAIN="${DOMAIN#http://}"; DOMAIN="${DOMAIN#https://}"; DOMAIN="${DOMAIN%%/*}"

echo
echo "    [✓] Опубликовано: ${NAME} ($(numfmt --to=iec "$SIZE" 2>/dev/null || echo "${SIZE} B"))"
if [ -n "$DOMAIN" ]; then
  echo "    Скачать:  https://${DOMAIN}/download/${NAME}"
  echo "    Проверка: curl -sI https://${DOMAIN}/download/${NAME} | head -n 1"
else
  echo "    Домен не определён — откройте https://<ваш-домен>/download/${NAME}"
fi
echo "    Файлы в каталоге: $(ls -1 "$DOWNLOAD_DIR"/*.apk 2>/dev/null | wc -l)"
