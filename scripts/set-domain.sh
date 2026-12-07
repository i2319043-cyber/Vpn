#!/usr/bin/env bash
set -euo pipefail

# ==============================================================================
# AstraVPN — подключение домена к уже установленному серверу
#
#   sudo ./scripts/set-domain.sh vpn.example.com
#
# Делает три вещи:
#   1. Caddy начинает обслуживать домен и сам выпускает HTTPS-сертификат
#   2. Панель перестаёт слушать 0.0.0.0:8080 (возвращается на localhost)
#   3. Публичные адреса узла (UDP/TLS) переписываются на домен
#
# Нужен, когда установка шла без домена, а потом он появился.
# ==============================================================================

NEW_DOMAIN="${1:-}"
INSTALL_DIR="/opt/astravpn"

if [[ "${EUID}" -ne 0 ]]; then
  echo "Запустите от root: sudo ./scripts/set-domain.sh <домен>"
  exit 1
fi

if [[ -z "${NEW_DOMAIN}" ]]; then
  echo "Использование: sudo ./scripts/set-domain.sh <домен>"
  echo "Пример:        sudo ./scripts/set-domain.sh astravpn.duckdns.org"
  echo "Пример без DNS: sudo ./scripts/set-domain.sh 203-0-113-7.sslip.io"
  exit 2
fi

# A missing .env is recoverable: the domain is known right here, and nothing secret is
# required for links, downloads or the panel URL. Refusing to run left servers stuck in a
# state where doctor.sh warned about .env forever and links carried no address.
if [[ ! -f "${INSTALL_DIR}/.env" ]]; then
  echo "    .env не найден — создаю минимальный (секретов в нём нет):"
  echo "    ADMIN_PASSWORD останется пустым; задайте его в панели, если нужен."
  umask 077
  {
    echo "ADMIN_PASSWORD="
    echo "TELEGRAM_BOT_TOKEN="
    echo "ASTRAVPN_PUBLIC_URL=https://${NEW_DOMAIN}"
    echo "APK_DOWNLOAD_URL=https://${NEW_DOMAIN}/download/AstraVPN.apk"
    echo "ADMIN_APK_DOWNLOAD_URL=https://${NEW_DOMAIN}/download/AstraVPN-Admin.apk"
    echo "ASTRAVPN_DOWNLOAD_DIR=${INSTALL_DIR}/downloads"
    echo "ASTRAVPN_DOMAIN=${NEW_DOMAIN}"
  } > "${INSTALL_DIR}/.env"
  chmod 600 "${INSTALL_DIR}/.env"
  echo "    [✓] создан ${INSTALL_DIR}/.env"
fi

echo "==> [1/4] Проверка DNS для ${NEW_DOMAIN}..."
RESOLVED="$(getent hosts "${NEW_DOMAIN}" 2>/dev/null | awk '{print $1}' | head -n1 || true)"
PUBLIC_IP="$(curl -4 -fsSL --max-time 8 https://api.ipify.org 2>/dev/null || true)"
if [[ -z "${PUBLIC_IP}" ]]; then
  PUBLIC_IP="$(ip -4 route get 1.1.1.1 2>/dev/null | awk '{for(i=1;i<=NF;i++) if($i=="src"){print $(i+1); exit}}' || true)"
fi

if [[ -z "${RESOLVED}" ]]; then
  echo "    [!] ${NEW_DOMAIN} сейчас не резолвится."
  echo "        Для sslip.io/nip.io это нормально, если DNS-кеш провайдера ещё не обновился."
  echo "        Для своего домена проверьте A-запись -> ${PUBLIC_IP:-IP сервера}"
  echo "        Продолжаю: Caddy будет повторять попытки сам."
elif [[ -n "${PUBLIC_IP}" && "${RESOLVED}" != "${PUBLIC_IP}" ]]; then
  echo "    [!] ${NEW_DOMAIN} указывает на ${RESOLVED}, а у сервера ${PUBLIC_IP}."
  echo "        Сертификат не выпустится, пока A-запись не исправлена."
  echo "        Продолжаю настройку — Caddy повторит выпуск позже."
else
  echo "    [✓] ${NEW_DOMAIN} -> ${RESOLVED}"
fi

echo "==> [2/4] Настройка Caddy..."
if ! command -v caddy >/dev/null 2>&1; then
  echo "    Caddy не установлен. Установка..."
  curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/gpg.key' | gpg --dearmor -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
  curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt' | tee /etc/apt/sources.list.d/caddy-stable.list >/dev/null
  apt-get update -y && apt-get install -y caddy
fi
sed "s/{\$ASTRA_DOMAIN:vpn.example.com}/${NEW_DOMAIN}/g" "${INSTALL_DIR}/deploy/Caddyfile" > /etc/caddy/Caddyfile
caddy validate --config /etc/caddy/Caddyfile >/dev/null 2>&1 || true
systemctl restart caddy
echo "    [✓] Caddyfile обновлён для ${NEW_DOMAIN}"

echo "==> [3/4] Панель снова слушает только localhost..."
sed -i 's|--http 0.0.0.0:8080|--http 127.0.0.1:8080|' /etc/systemd/system/astravpn-server.service
systemctl daemon-reload
systemctl restart astravpn-server.service

echo "==> [4/4] Публикация адресов узла как ${NEW_DOMAIN}..."
API="http://127.0.0.1:8080"
ADMIN_PASS="$(sed -nE 's/^ADMIN_PASSWORD=(.*)$/\1/p' "${INSTALL_DIR}/.env" | head -n1)"
TOKEN=""
for attempt in $(seq 1 20); do
  TOKEN="$(curl -fsS --max-time 8 -X POST "${API}/api/auth/login" \
    -H "Content-Type: application/json" \
    -d "{\"password\":\"${ADMIN_PASS}\"}" 2>/dev/null |
    sed -nE 's/.*"token":"([^"]+)".*/\1/p' || true)"
  [[ -n "${TOKEN}" ]] && break
  sleep 1
done

if [[ -z "${TOKEN}" ]]; then
  echo "    [!] Автовход в панель не удался. Задайте вручную:"
  echo "        UDP ${NEW_DOMAIN}:51820, TLS ${NEW_DOMAIN}:8443"
else
  curl -fsS --max-time 10 -X PUT "${API}/api/settings" \
    -H "Authorization: Bearer ${TOKEN}" \
    -H "Content-Type: application/json" \
    -d "{\"public_endpoint\":\"${NEW_DOMAIN}:51820\",\"public_tls_endpoint\":\"${NEW_DOMAIN}:8443\"}" >/dev/null \
    && echo "    [✓] UDP ${NEW_DOMAIN}:51820" \
    && echo "    [✓] TLS ${NEW_DOMAIN}:8443" \
    || echo "    [!] Не удалось обновить настройки автоматически."
fi

# Обновляем адрес в .env, чтобы он не остался с IP.
# ВАЖНО: если строки в файле нет (установка без домена её не потеряла, но всякое бывает),
# sed молча ничего не сделает — .env останется с IP, и все скрипты будут думать, что домена
# нет. Поэтому сначала заменяем, а потом проверяем и при необходимости дописываем.
if grep -q '^ASTRAVPN_PUBLIC_URL=' "${INSTALL_DIR}/.env" 2>/dev/null; then
  sed -i "s|^ASTRAVPN_PUBLIC_URL=.*|ASTRAVPN_PUBLIC_URL=https://${NEW_DOMAIN}|" "${INSTALL_DIR}/.env"
else
  printf 'ASTRAVPN_PUBLIC_URL=https://%s\n' "${NEW_DOMAIN}" >> "${INSTALL_DIR}/.env"
fi
# Домен пишем отдельной переменной: её читают tls-cert.sh и publish-apk.sh,
# и она не зависит от того, в каком виде записан PUBLIC_URL.
if grep -q '^ASTRAVPN_DOMAIN=' "${INSTALL_DIR}/.env" 2>/dev/null; then
  sed -i "s|^ASTRAVPN_DOMAIN=.*|ASTRAVPN_DOMAIN=${NEW_DOMAIN}|" "${INSTALL_DIR}/.env"
else
  printf 'ASTRAVPN_DOMAIN=%s\n' "${NEW_DOMAIN}" >> "${INSTALL_DIR}/.env"
fi
echo "    [✓] .env обновлён: ASTRAVPN_DOMAIN=${NEW_DOMAIN}"
sed -i "s|^APK_DOWNLOAD_URL=.*|APK_DOWNLOAD_URL=https://${NEW_DOMAIN}/download/AstraVPN.apk|" "${INSTALL_DIR}/.env"
sed -i "s|^ADMIN_APK_DOWNLOAD_URL=.*|ADMIN_APK_DOWNLOAD_URL=https://${NEW_DOMAIN}/download/AstraVPN-Admin.apk|" "${INSTALL_DIR}/.env"

echo ""
echo "==> Ожидание выпуска сертификата (до 60 секунд)..."
for i in $(seq 1 20); do
  if curl -fsS --max-time 5 "https://${NEW_DOMAIN}/api/auth/status" >/dev/null 2>&1; then
    echo "    [✓] HTTPS работает: https://${NEW_DOMAIN}"
    break
  fi
  sleep 3
  [[ "${i}" -eq 20 ]] && {
    echo "    [!] HTTPS пока не отвечает. Скорее всего DNS ещё не указывает на сервер."
    echo "        Проверьте: getent hosts ${NEW_DOMAIN}"
    echo "        Логи Caddy: journalctl -u caddy -n 30 --no-pager"
  }
done

echo ""
echo "=================================================================="
echo "  Домен подключён: https://${NEW_DOMAIN}"
echo "  Панель:  https://${NEW_DOMAIN}"
echo "  Клиенты: UDP ${NEW_DOMAIN}:51820, TLS ${NEW_DOMAIN}:8443"
echo "=================================================================="
