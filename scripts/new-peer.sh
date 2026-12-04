#!/usr/bin/env bash
set -euo pipefail

# ==============================================================================
# AstraVPN — выдать ключ доступа для устройства
#
#   sudo ./scripts/new-peer.sh "Мой телефон"
#   sudo ./scripts/new-peer.sh "iPhone Ани" --days 30 --gb 100
#
# Печатает одну строку вида:
#   astra-sub://<домен>/sub_XXXX
# Её достаточно вставить в поле «Ключ доступа» приложения — сервер подставится сам.
# ==============================================================================

INSTALL_DIR="/opt/astravpn"
PEER_NAME=""
EXPIRES_DAYS=0
TRAFFIC_GB=0

# ---- разбор аргументов (имя может содержать пробелы) ----
while [[ $# -gt 0 ]]; do
  case "$1" in
    --days) EXPIRES_DAYS="${2:-0}"; shift 2 ;;
    --gb)   TRAFFIC_GB="${2:-0}";   shift 2 ;;
    -h|--help)
      sed -n '2,14p' "$0" | sed 's/^# \{0,1\}//'
      exit 0 ;;
    *)
      if [[ -z "${PEER_NAME}" ]]; then PEER_NAME="$1"; else PEER_NAME="${PEER_NAME} $1"; fi
      shift ;;
  esac
done

if [[ "${EUID}" -ne 0 ]]; then
  echo "Запустите от root: sudo ./scripts/new-peer.sh \"Мой телефон\""
  exit 1
fi

if [[ ! -f "${INSTALL_DIR}/.env" ]]; then
  echo "Не найден ${INSTALL_DIR}/.env — AstraVPN ещё не установлен."
  echo "Сначала: sudo ./scripts/install-vps.sh '' '<пароль>'"
  exit 2
fi

if [[ -z "${PEER_NAME}" ]]; then
  PEER_NAME="Устройство $(date +%d.%m.%Y)"
fi

API="http://127.0.0.1:8080"
ADMIN_PASS="$(sed -nE 's/^ADMIN_PASSWORD=(.*)$/\1/p' "${INSTALL_DIR}/.env" | head -n1)"
if [[ -z "${ADMIN_PASS}" ]]; then
  echo "В ${INSTALL_DIR}/.env нет ADMIN_PASSWORD — задайте пароль и повторите."
  exit 3
fi

# Домен берём из .env (его пишет install-vps.sh или set-domain.sh).
BASE_URL="$(sed -nE 's/^ASTRAVPN_PUBLIC_URL=(.*)$/\1/p' "${INSTALL_DIR}/.env" | head -n1)"
BASE_URL="${BASE_URL%/}"

echo "==> Вход в панель..."
TOKEN=""
for attempt in $(seq 1 15); do
  TOKEN="$(curl -fsS --max-time 8 -X POST "${API}/api/auth/login" \
    -H "Content-Type: application/json" \
    -d "{\"password\":\"${ADMIN_PASS}\"}" 2>/dev/null |
    sed -nE 's/.*"token":"([^"]+)".*/\1/p' || true)"
  [[ -n "${TOKEN}" ]] && break
  sleep 1
done
if [[ -z "${TOKEN}" ]]; then
  echo "    [!] Не удалось войти. Проверьте: systemctl status astravpn-server"
  exit 4
fi
echo "    [✓] Вошли"

# Имя экранируем для JSON (кавычки, обратные слэши).
SAFE_NAME="$(printf '%s' "${PEER_NAME}" | sed 's/\\/\\\\/g; s/"/\\"/g')"

echo "==> Создание ключа для «${PEER_NAME}»..."
BODY="{\"name\":\"${SAFE_NAME}\""
[[ "${EXPIRES_DAYS}" != "0" ]] && BODY="${BODY},\"expires_in_days\":${EXPIRES_DAYS}"
[[ "${TRAFFIC_GB}"   != "0" ]] && BODY="${BODY},\"traffic_limit_gb\":${TRAFFIC_GB}"
BODY="${BODY}}"

RESP="$(curl -fsS --max-time 15 -X POST "${API}/api/peers" \
  -H "Authorization: Bearer ${TOKEN}" \
  -H "Content-Type: application/json" \
  -d "${BODY}" 2>/dev/null || true)"

SUB_TOKEN="$(printf '%s' "${RESP}" | sed -nE 's/.*"subscription_token":"([^"]+)".*/\1/p' | head -n1)"
PEER_ID="$(printf '%s' "${RESP}" | sed -nE 's/.*"id":"(peer_[^"]+)".*/\1/p' | head -n1)"
ASSIGNED_IP="$(printf '%s' "${RESP}" | sed -nE 's/.*"assigned_ip":"([^"]+)".*/\1/p' | head -n1)"

if [[ -z "${SUB_TOKEN}" ]]; then
  echo "    [!] Панель не вернула ключ. Ответ:"
  printf '%s\n' "${RESP}" | head -c 500
  echo
  exit 5
fi

if [[ -z "${BASE_URL}" ]]; then
  echo "    [!] В .env нет ASTRAVPN_PUBLIC_URL — ключ будет без адреса сервера."
  LINK="astra-sub:///${SUB_TOKEN}"
else
  HOSTPORT="${BASE_URL#*://}"
  LINK="astra-sub://${HOSTPORT}/${SUB_TOKEN}"
fi

echo
echo "=================================================================="
echo "  Устройство:  ${PEER_NAME}"
echo "  Внутр. IP:   ${ASSIGNED_IP:-—}"
[[ "${EXPIRES_DAYS}" != "0" ]] && echo "  Действует:   ${EXPIRES_DAYS} дн."
[[ "${TRAFFIC_GB}"   != "0" ]] && echo "  Лимит:       ${TRAFFIC_GB} ГБ"
echo "=================================================================="
echo
echo "  ВСТАВЬТЕ ЭТУ СТРОКУ В ПРИЛОЖЕНИЕ"
echo "  (Профиль -> Вход по ключу доступа -> Вставить -> Активировать)"
echo
echo "  ${LINK}"
echo
echo "  Только ключ:  ${SUB_TOKEN}"
echo "  Страница активации: ${BASE_URL}/connect/${SUB_TOKEN}"
echo "=================================================================="
