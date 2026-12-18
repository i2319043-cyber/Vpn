#!/usr/bin/env bash
set -euo pipefail

# ==============================================================================
# AstraVPN — One-Command Production Installer for Ubuntu 22.04+ / Debian 12+ VPS
# Устанавливает Go, собирает SQLite WAL Control Plane + Telegram-бота,
# настраивает NAT/iptables, systemd-сервисы и автоматический HTTPS (Caddy).
# ==============================================================================

if [[ "${EUID}" -ne 0 ]]; then
  echo "Пожалуйста, запустите установщик от root: sudo ./scripts/install-vps.sh <ваш-домен> <пароль-админки>"
  exit 1
fi

DOMAIN="${1:-}"
ADMIN_PASS="${2:-$(openssl rand -hex 8)}"
TG_BOT_TOKEN="${3:-}"
INSTALL_DIR="/opt/astravpn"

# Публичный IPv4. Не роняем установку, если внешние сервисы недоступны с этого VPS:
# берём локальный адрес по маршруту по умолчанию и только потом спрашиваем интернет.
detect_public_ip() {
  local ip="" url
  for url in https://api.ipify.org https://ifconfig.me https://icanhazip.com; do
    ip="$(curl -4 -fsSL --max-time 5 "${url}" 2>/dev/null | tr -d '[:space:]' || true)"
    [[ "${ip}" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]] && { echo "${ip}"; return 0; }
  done
  ip="$(ip -4 route get 1.1.1.1 2>/dev/null | awk '{for(i=1;i<=NF;i++) if($i=="src"){print $(i+1); exit}}')"
  [[ "${ip}" =~ ^169\.254\. ]] && ip=""
  [[ -n "${ip}" ]] && { echo "${ip}"; return 0; }
  ip="$(hostname -I 2>/dev/null | tr ' ' '\n' | grep -vE '^169\.254\.' | head -n1 || true)"
  echo "${ip:-неизвестен}"
}
PUBLIC_IP="$(detect_public_ip)"

echo "==> [1/7] Установка системных пакетов (gcc для SQLite, iproute2, iptables, caddy)..."
apt-get update -y
apt-get install -y build-essential pkg-config libsqlite3-dev iproute2 iptables curl git ca-certificates debian-keyring debian-archive-keyring apt-transport-https

if ! command -v caddy >/dev/null 2>&1; then
  curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/gpg.key' | gpg --dearmor -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
  curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt' | tee /etc/apt/sources.list.d/caddy-stable.list
  apt-get update -y && apt-get install -y caddy
fi

if ! command -v go >/dev/null 2>&1; then
  echo "==> [2/7] Установка Go 1.23..."
  curl -fsSL --max-time 300 https://go.dev/dl/go1.23.9.linux-amd64.tar.gz -o /tmp/go.tgz
  rm -rf /usr/local/go && tar -C /usr/local -xzf /tmp/go.tgz
  ln -sf /usr/local/go/bin/go /usr/local/bin/go
fi

echo "==> [3/7] Копирование и компиляция бинарников AstraVPN в ${INSTALL_DIR}..."
mkdir -p "${INSTALL_DIR}/bin" "${INSTALL_DIR}/data" "${INSTALL_DIR}/downloads"
# Установщик можно запускать из любой папки: берём каталог самого скрипта,
# иначе при вызове по полному пути cp -r . скопировал бы не тот каталог.
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cp -r "${SCRIPT_DIR}/." "${INSTALL_DIR}/"
cd "${INSTALL_DIR}"

CGO_ENABLED=1 go build -trimpath -ldflags="-s -w" -o "${INSTALL_DIR}/bin/vpn-server" ./cmd/vpn-server
CGO_ENABLED=1 go build -trimpath -ldflags="-s -w" -o "${INSTALL_DIR}/bin/vpn-node" ./cmd/vpn-node
CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o "${INSTALL_DIR}/bin/telegram-bot" ./cmd/telegram-bot
CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o "${INSTALL_DIR}/bin/vpn-client" ./cmd/vpn-client

cat > "${INSTALL_DIR}/.env" <<EOF
ADMIN_PASSWORD=${ADMIN_PASS}
TELEGRAM_BOT_TOKEN=${TG_BOT_TOKEN}
ASTRAVPN_PUBLIC_URL=https://${DOMAIN:-$PUBLIC_IP}
APK_DOWNLOAD_URL=https://${DOMAIN:-$PUBLIC_IP}/download/AstraVPN.apk
ADMIN_APK_DOWNLOAD_URL=https://${DOMAIN:-$PUBLIC_IP}/download/AstraVPN-Admin.apk
ASTRAVPN_DOWNLOAD_DIR=${INSTALL_DIR}/downloads
EOF
chmod 600 "${INSTALL_DIR}/.env"

# Optional Crypto Pay API token is kept outside the app directory in a root-only file.
# Both systemd services load it; the file is intentionally empty until the operator configures Crypto Pay.
install -d -o root -g root -m 700 /etc/astravpn
if [[ ! -e /etc/astravpn/cryptopay.env ]]; then
  install -o root -g root -m 600 /dev/null /etc/astravpn/cryptopay.env
else
  chown root:root /etc/astravpn/cryptopay.env
  chmod 600 /etc/astravpn/cryptopay.env
fi

# Self-hosted APK distribution: put the signed commercial APKs here once.
# Clients then auto-update straight from this VPS — no GitHub, no third-party stores.
cat > "${INSTALL_DIR}/downloads/README.txt" <<'EOF'
Положите сюда два подписанных файла:
  AstraVPN.apk        — клиент для пользователей (commercial)
  AstraVPN-Admin.apk  — пульт владельца (commercial)
Ссылки для клиентов: https://<ваш-домен>/download/AstraVPN.apk
EOF

echo "==> [4/7] Включение IPv4 NAT и открытие портов (UDP 51820 + TLS Fallback 8443)..."
chmod +x "${INSTALL_DIR}/scripts/"*.sh 2>/dev/null || true
"${INSTALL_DIR}/scripts/enable-nat.sh" "10.8.0.0/24"

# Without these rules a default ufw install silently blocks the tunnel.
if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -q "Status: active"; then
  ufw allow 51820/udp >/dev/null || true
  ufw allow 8443/tcp  >/dev/null || true
  ufw allow 80/tcp    >/dev/null || true
  ufw allow 443/tcp   >/dev/null || true
  echo "    ufw: разрешены UDP 51820 и TCP 8443/80/443"
fi

echo "==> [5/7] Регистрация systemd-сервисов..."
cp "${INSTALL_DIR}/deploy/astravpn-server.service" /etc/systemd/system/astravpn-server.service
# Инициализируем пароль при первом старте
sed -i "s|--data /opt/astravpn/data/astravpn.db|--data /opt/astravpn/data/astravpn.db --admin-pass ${ADMIN_PASS}|" /etc/systemd/system/astravpn-server.service
systemctl daemon-reload
systemctl enable --now astravpn-server.service

if [[ -n "${TG_BOT_TOKEN}" ]]; then
  cp "${INSTALL_DIR}/deploy/astravpn-bot.service" /etc/systemd/system/astravpn-bot.service
  systemctl daemon-reload
  systemctl enable --now astravpn-bot.service
fi

if [[ -n "${DOMAIN}" ]]; then
  echo "==> [6/7] Настройка автоматического HTTPS (Let's Encrypt) через Caddy для ${DOMAIN}..."
  sed "s/{\$ASTRA_DOMAIN:vpn.example.com}/${DOMAIN}/g" "${INSTALL_DIR}/deploy/Caddyfile" > /etc/caddy/Caddyfile
  systemctl restart caddy
  PANEL_URL="https://${DOMAIN}"
  # Настоящий сертификат и для ТУННЕЛЯ (порт 8443): без него TLS-фолбэк отдаёт
  # самоподписанную заглушку на чужое имя, что для DPI является яркой сигнатурой.
  if [[ -x "${INSTALL_DIR}/scripts/tls-cert.sh" ]]; then
    echo "==> Дополнительно: сертификат для TLS-фолбэка туннеля..."
    "${INSTALL_DIR}/scripts/tls-cert.sh" "${DOMAIN}" || \
      echo "    [!] Пропущено. Повторить позже: sudo ${INSTALL_DIR}/scripts/tls-cert.sh ${DOMAIN}"
  fi
else
  # Панель слушает только localhost, поэтому без домена и Caddy снаружи она недоступна.
  # Открываем её напрямую, чтобы установка без домена не осталась «немой».
  echo "==> [6/7] Домен не указан — панель будет доступна по IP."
  echo "    [!] Без домена нет HTTPS: трафик панели пойдёт открытым текстом."
  echo "        Вариант 1 (без регистрации вообще): домен из IP — см. подсказку после установки."
  echo "        Вариант 2: свой домен или duckdns.org, затем:"
  echo "        ./scripts/set-domain.sh имя.duckdns.org"
  echo ""
  sed -i 's|--http 127.0.0.1:8080|--http 0.0.0.0:8080|' /etc/systemd/system/astravpn-server.service
  systemctl daemon-reload
  systemctl restart astravpn-server.service
  API="http://127.0.0.1:8080"
  PANEL_URL="http://${PUBLIC_IP}:8080"
fi

echo "==> [7/7] Публикация реальных адресов узла (UDP + TLS) в панели..."

# A fresh store ships with 127.0.0.1 placeholders. Without this step every client would be
# handed 127.0.0.1:51820 and the tunnel could never come up on a real VPS.
if [[ -n "${DOMAIN}" ]]; then
  PUBLIC_HOST="${DOMAIN}"
else
  PUBLIC_HOST="${PUBLIC_IP}"
fi
PUBLIC_UDP="${PUBLIC_HOST}:51820"
PUBLIC_TLS="${PUBLIC_HOST}:8443"

API="http://127.0.0.1:8080"
for attempt in $(seq 1 30); do
  TOKEN="$(curl -fsS --max-time 10 -X POST "${API}/api/auth/login" \
    -H "Content-Type: application/json" \
    -d "{\"password\":\"${ADMIN_PASS}\"}" 2>/dev/null | sed -nE 's/.*"token":"([^"]+)".*/\1/p' || true)"
  [[ -n "${TOKEN}" ]] && break
  sleep 2
done

if [[ -z "${TOKEN:-}" ]]; then
  echo "    [!] Не удалось войти в панель автоматически — задайте адреса вручную:"
  echo "        ${PANEL_URL:-панель} → Настройки: UDP ${PUBLIC_UDP}, TLS ${PUBLIC_TLS}"
else
  curl -fsS --max-time 15 -X PUT "${API}/api/settings" \
    -H "Authorization: Bearer ${TOKEN}" \
    -H "Content-Type: application/json" \
    -d "{\"public_endpoint\":\"${PUBLIC_UDP}\",\"public_tls_endpoint\":\"${PUBLIC_TLS}\"}" >/dev/null \
    && echo "    UDP endpoint: ${PUBLIC_UDP}" \
    && echo "    TLS endpoint: ${PUBLIC_TLS}" \
    || echo "    [!] Автонастройка не удалась — задайте адреса в панели вручную."
fi

echo ""
echo "==> Проверка, что сервисы действительно поднялись..."

FAILED=0
if ! systemctl is-active --quiet astravpn-server.service; then
  FAILED=1
  echo "    [!] astravpn-server не запущен. Последние строки журнала:"
  journalctl -u astravpn-server.service -n 25 --no-pager 2>/dev/null | sed 's/^/        /' || true
fi

if [[ -n "${TG_BOT_TOKEN}" ]] && ! systemctl is-active --quiet astravpn-bot.service; then
  echo "    [!] astravpn-bot не запущен (VPN при этом работает). Журнал:"
  journalctl -u astravpn-bot.service -n 15 --no-pager 2>/dev/null | sed 's/^/        /' || true
fi

# Панель обязана отвечать по HTTP — иначе проблема не в клиенте, а на сервере.
if ! curl -fsS --max-time 5 "http://127.0.0.1:8080/api/auth/status" >/dev/null 2>&1; then
  FAILED=1
  echo "    [!] Панель не отвечает на 127.0.0.1:8080 (порт занят или сервис падает)."
fi

# Caddy обязан получить сертификат. Это самая частая причина «сайт не открывается».
if [[ -n "${DOMAIN}" ]]; then
  if curl -fsS --max-time 20 "https://${DOMAIN}/api/auth/status" >/dev/null 2>&1; then
    echo "    [✓] HTTPS работает: https://${DOMAIN}"
  else
    echo "    [!] HTTPS для ${DOMAIN} пока не отвечает. Чаще всего это DNS:"
    echo "        A-запись ${DOMAIN} должна указывать на ${PUBLIC_IP}."
    echo "        Проверьте: dig +short ${DOMAIN}"
    echo "        Caddy выпустит сертификат сам, как только DNS начнёт резолвиться."
    journalctl -u caddy.service -n 15 --no-pager 2>/dev/null | sed 's/^/        /' || true
  fi
fi

if [[ "${FAILED}" -eq 0 ]]; then
  echo "    [✓] Все сервисы в норме."
fi

echo ""
echo "=================================================================="
echo "  AstraVPN успешно установлен и запущен!"
echo "  Панель управления:    ${PANEL_URL}"
echo "  Пароль администратора: ${ADMIN_PASS}"
echo "  UDP Endpoint:         ${PUBLIC_IP}:51820"
echo "  TLS 1.3 Fallback:     ${PUBLIC_HOST}:8443"
echo ""
echo "  APK для клиентов положите в ${INSTALL_DIR}/downloads/"
echo "    AstraVPN.apk        -> ${PANEL_URL}/download/AstraVPN.apk"
echo "    AstraVPN-Admin.apk  -> ${PANEL_URL}/download/AstraVPN-Admin.apk"
echo "  База данных:          ${INSTALL_DIR}/data/astravpn.db (SQLite WAL)"
echo "=================================================================="
