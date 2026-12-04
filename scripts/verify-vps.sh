#!/usr/bin/env bash
set -uo pipefail

# ==============================================================================
# AstraVPN — Проверка уже установленного сервера (запускать НА VPS, от root)
#
#   sudo ./scripts/verify-vps.sh <домен-или-IP> '<пароль-админки>'
#
# Ничего не меняет: только читает состояние и печатает отчёт.
# Коды выхода: 0 — всё критичное в порядке, 1 — есть проблемы.
# ==============================================================================

HOST="${1:-}"
ADMIN_PASS="${2:-}"
# Необязательный третий аргумент: проверить панель по другому адресу.
# Нужен, если панель за прокси, на нестандартном порту или при отладке.
BASE_OVERRIDE="${3:-}"

if [[ -z "${HOST}" ]]; then
  echo "Использование: sudo ./scripts/verify-vps.sh <домен-или-IP> '<пароль-админки>' [адрес-панели]"
  exit 2
fi

if [[ "${EUID}" -ne 0 ]]; then
  echo "  [!] Скрипт запущен не от root: часть проверок (iptables) будет пропущена."
  echo "      Полный отчёт: sudo ./scripts/verify-vps.sh ${HOST} '<пароль>'"
  echo
fi

FAIL=0
WARN=0
ok()   { echo "  [✓] $*"; }
bad()  { echo "  [✗] $*"; FAIL=$((FAIL + 1)); }
warn() { echo "  [!] $*"; WARN=$((WARN + 1)); }

# Определяем, домен это или голый IP.
if [[ "${HOST}" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
  IS_IP=1
else
  IS_IP=0
fi

if [[ -n "${BASE_OVERRIDE}" ]]; then
  BASE="${BASE_OVERRIDE}"
elif [[ "${IS_IP}" -eq 1 ]]; then
  BASE="http://${HOST}:8080"
else
  BASE="https://${HOST}"
fi

echo "=================================================================="
echo "  AstraVPN — проверка ${HOST}"
echo "  Панель: ${BASE}"
echo "=================================================================="

# ---------------------------------------------------------------- 1. сервисы
echo
echo "[1] Службы systemd"
if systemctl is-active --quiet astravpn-server.service; then
  ok "astravpn-server активен (uptime: $(systemctl show -p ActiveEnterTimestamp --value astravpn-server.service))"
else
  bad "astravpn-server НЕ активен"
  journalctl -u astravpn-server.service -n 20 --no-pager 2>/dev/null | sed 's/^/      /'
fi

if systemctl list-unit-files astravpn-bot.service >/dev/null 2>&1 &&
   systemctl cat astravpn-bot.service >/dev/null 2>&1; then
  if systemctl is-active --quiet astravpn-bot.service; then
    ok "astravpn-bot активен"
  else
    warn "astravpn-bot установлен, но не активен (VPN при этом работает)"
  fi
else
  warn "astravpn-bot не установлен (Telegram-бот не настроен — это не блокер)"
fi

if [[ "${IS_IP}" -eq 0 ]]; then
  if systemctl is-active --quiet caddy.service; then
    ok "caddy активен"
  else
    bad "caddy НЕ активен — HTTPS работать не будет"
  fi
fi

# ---------------------------------------------------------------- 2. процессы
echo
echo "[2] Процессы и порты"
if pgrep -f 'bin/vpn-server' >/dev/null 2>&1; then
  ok "процесс vpn-server запущен"
else
  bad "процесс vpn-server не найден"
fi

for spec in "51820:udp" "8443:tcp" "8080:tcp"; do
  port="${spec%%:*}"
  proto="${spec##*:}"
  if ss -lun 2>/dev/null | grep -q ":${port} " && [[ "${proto}" == "udp" ]]; then
    ok "UDP ${port} слушается"
  elif ss -ltn 2>/dev/null | grep -q ":${port} " && [[ "${proto}" == "tcp" ]]; then
    ok "TCP ${port} слушается"
  else
    bad "${proto^^} ${port} НЕ слушается"
  fi
done

if [[ "${IS_IP}" -eq 0 ]]; then
  for p in 80 443; do
    if ss -ltn 2>/dev/null | grep -q ":${p} "; then
      ok "TCP ${p} слушается (Caddy)"
    else
      bad "TCP ${p} НЕ слушается — Caddy не поднялся"
    fi
  done
fi

# ---------------------------------------------------------------- 3. NAT
echo
echo "[3] Выход в интернет для клиентов (NAT)"
if [[ "${EUID}" -ne 0 ]]; then
  warn "не root: проверка ip_forward и MASQUERADE пропущена"
else
  if [[ "$(sysctl -n net.ipv4.ip_forward 2>/dev/null)" == "1" ]]; then
    ok "ip_forward = 1"
  else
    bad "ip_forward = 0 — клиенты не получат интернет"
  fi
  if iptables -t nat -C POSTROUTING -s 10.8.0.0/24 -j MASQUERADE 2>/dev/null; then
    ok "MASQUERADE для 10.8.0.0/24 на месте"
  else
    warn "правило MASQUERADE не найдено (может отличаться интерфейс) — проверьте: iptables -t nat -L POSTROUTING -n"
  fi
fi

# ---------------------------------------------------------------- 4. панель
echo
echo "[4] Панель управления"
STATUS_BODY="$(curl -fsS --max-time 10 "${BASE}/api/auth/status" 2>/dev/null || true)"
if [[ -n "${STATUS_BODY}" ]]; then
  ok "панель отвечает: ${STATUS_BODY}"
else
  bad "панель не отвечает по ${BASE}/api/auth/status"
fi

TOKEN=""
if [[ -n "${ADMIN_PASS}" ]]; then
  TOKEN="$(curl -fsS --max-time 10 -X POST "${BASE}/api/auth/login" \
    -H "Content-Type: application/json" \
    -d "{\"password\":\"${ADMIN_PASS}\"}" 2>/dev/null |
    sed -nE 's/.*"token":"([^"]+)".*/\1/p' || true)"
  if [[ -n "${TOKEN}" ]]; then
    ok "вход в панель с паролем работает"
  else
    bad "не удалось войти с указанным паролем"
  fi
else
  warn "пароль не передан — вход в панель не проверялся"
fi

# ---------------------------------------------------------------- 5. адреса
if [[ -n "${TOKEN}" ]]; then
  echo
  echo "[5] Публичные адреса узла (то, что получит клиент)"
  SETTINGS="$(curl -fsS --max-time 10 "${BASE}/api/settings" \
    -H "Authorization: Bearer ${TOKEN}" 2>/dev/null || true)"
  UDP_EP="$(printf '%s' "${SETTINGS}" | sed -nE 's/.*"public_endpoint":"([^"]*)".*/\1/p')"
  TLS_EP="$(printf '%s' "${SETTINGS}" | sed -nE 's/.*"public_tls_endpoint":"([^"]*)".*/\1/p')"
  if [[ -n "${UDP_EP}" ]]; then
    if [[ "${UDP_EP}" == *"127.0.0.1"* || "${UDP_EP}" == *"localhost"* ]]; then
      bad "UDP endpoint указывает на localhost: ${UDP_EP}"
    else
      ok "UDP endpoint: ${UDP_EP}"
    fi
  else
    warn "UDP endpoint не найден в настройках"
  fi
  if [[ -n "${TLS_EP}" ]]; then
    if [[ "${TLS_EP}" == *"127.0.0.1"* || "${TLS_EP}" == *"localhost"* ]]; then
      bad "TLS endpoint указывает на localhost: ${TLS_EP}"
    else
      ok "TLS endpoint: ${TLS_EP}"
    fi
  else
    warn "TLS endpoint не найден в настройках"
  fi

  # ------------------------------------------------------------ 6. селфтест
  echo
  echo "[6] Сквозной self-test туннеля"
  PEER_ID="$(curl -fsS --max-time 10 "${BASE}/api/peers" \
    -H "Authorization: Bearer ${TOKEN}" 2>/dev/null |
    sed -nE 's/.*"id":"(peer_[^"]+)".*/\1/p' | head -n1)"
  if [[ -z "${PEER_ID}" ]]; then
    warn "ни одного пира нет — self-test пропущен"
    echo "      Создайте пира в панели и повторите проверку."
  else
    ok "пир для теста: ${PEER_ID}"
    for transport in udp tls; do
      REPORT="$(curl -fsS --max-time 40 -X POST "${BASE}/api/diagnostics/selftest" \
        -H "Authorization: Bearer ${TOKEN}" \
        -H "Content-Type: application/json" \
        -d "{\"peer_id\":\"${PEER_ID}\",\"transport\":\"${transport}\"}" 2>/dev/null || true)"
      if printf '%s' "${REPORT}" | grep -q '"overall_success":true'; then
        RTT="$(printf '%s' "${REPORT}" | sed -nE 's/.*"rtt_ms":([0-9.]+).*/\1/p' | head -n1)"
        ok "${transport^^}: туннель работает${RTT:+ (RTT ${RTT} ms)}"
      else
        bad "${transport^^}: self-test не прошёл"
        printf '%s' "${REPORT}" | head -c 400 | sed 's/^/      /'
        echo
      fi
    done
  fi
fi

# ---------------------------------------------------------------- 7. снаружи
echo
echo "[7] Доступность из интернета"
if [[ "${IS_IP}" -eq 0 ]]; then
  RESOLVED="$(getent hosts "${HOST}" 2>/dev/null | awk '{print $1}' | head -n1)"
  if [[ -n "${RESOLVED}" ]]; then
    ok "DNS: ${HOST} → ${RESOLVED}"
  else
    bad "домен ${HOST} не резолвится — проверьте A-запись"
  fi
  CERT_END="$(echo | timeout 15 openssl s_client -servername "${HOST}" -connect "${HOST}:443" 2>/dev/null |
    openssl x509 -noout -enddate 2>/dev/null | cut -d= -f2 || true)"
  if [[ -n "${CERT_END}" ]]; then
    ok "TLS-сертификат выпущен, действует до: ${CERT_END}"
  else
    bad "не удалось получить TLS-сертификат для ${HOST}:443"
  fi
fi

echo
echo "=================================================================="
if [[ "${FAIL}" -eq 0 ]]; then
  echo "  ИТОГ: критичных проблем нет (${WARN} предупреждений)."
else
  echo "  ИТОГ: ${FAIL} критичных проблем, ${WARN} предупреждений."
fi
echo "=================================================================="
[[ "${FAIL}" -eq 0 ]] && exit 0 || exit 1
