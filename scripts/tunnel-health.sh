#!/usr/bin/env bash
set -uo pipefail

# ==============================================================================
# AstraVPN — «что происходило с туннелем» за последние минуты
#
#   sudo ./scripts/tunnel-health.sh          # последние 10 минут
#   sudo ./scripts/tunnel-health.sh 30       # последние 30 минут
#
# Отвечает на вопрос «VPN включён, но соединение рвётся» без гадания:
#   * сколько раз телефон переподключался (каждый раз — новый handshake);
#   * рвалась ли сессия по таймауту без пакетов от телефона;
#   * сколько пакетов сервер не смог отдать в интернет (потери на записи).
#
# Ничего не меняет — только читает журнал и панель.
# ==============================================================================

MINUTES="${1:-10}"
INSTALL_DIR="/opt/astravpn"
UNIT="astravpn-server.service"
API="${ASTRAVPN_API:-http://127.0.0.1:8080}"

ok()   { echo "  [✓] $*"; }
bad()  { echo "  [✗] $*"; }
warn() { echo "  [!] $*"; }

if ! [[ "${MINUTES}" =~ ^[0-9]+$ ]] || [[ "${MINUTES}" -lt 1 ]]; then
  echo "Использование: sudo ./scripts/tunnel-health.sh [минут]"
  exit 2
fi

echo "=========================================================="
echo "  AstraVPN — здоровье туннеля за ${MINUTES} мин"
echo "=========================================================="
echo

SINCE="-${MINUTES} min"
LOGS="$(journalctl -u "${UNIT}" --since "${SINCE}" --no-pager -o cat 2>/dev/null || true)"

if [[ -z "${LOGS}" ]]; then
  warn "в журнале нет строк за это время (служба не перезапускалась и молчит)"
  echo "      → sudo ./scripts/status.sh"
  exit 0
fi

# ---------------------------------------------------------------- 1. подключения
echo "[1] Подключения телефона"
AUTH_COUNT="$(printf '%s\n' "${LOGS}" | grep -c 'authenticated via' || true)"
if [[ "${AUTH_COUNT}" -eq 0 ]]; then
  warn "за ${MINUTES} мин никто не подключался"
else
  ok "handshake'ов: ${AUTH_COUNT}"
  printf '%s\n' "${LOGS}" | grep 'authenticated via' | tail -n 6 |
    sed -E 's/^[0-9]{4}\/[0-9]{2}\/[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2} //' | sed 's/^/      /'
  if [[ "${AUTH_COUNT}" -ge 4 ]]; then
    warn "больше 3 подключений за ${MINUTES} мин — клиент переподключается сам"
    echo "      причина ищется в блоке [2] и [3] ниже"
  fi
fi
echo

# ---------------------------------------------------------------- 2. обрывы
echo "[2] Почему сессии заканчивались"
EXPIRED="$(printf '%s\n' "${LOGS}" | grep -c 'Session expired for idle peer' || true)"
GRACEFUL="$(printf '%s\n' "${LOGS}" | grep -c 'disconnected gracefully' || true)"
KICKED="$(printf '%s\n' "${LOGS}" | grep -c 'Disconnected peer' || true)"
echo "      по таймауту (телефон замолчал): ${EXPIRED}"
echo "      штатно (пользователь выключил): ${GRACEFUL}"
echo "      принудительно сервером:         ${KICKED}"
if [[ "${EXPIRED}" -gt 0 ]]; then
  warn "телефон перестал присылать пакеты раньше, чем сервер их ждал"
  echo "      это путь «телефон → сервер»: мобильная сеть/NAT отбрасывает поток"
fi
echo

# ---------------------------------------------------------------- 3. потери
echo "[3] Потери на стороне сервера"
WRITE_ERR="$(printf '%s\n' "${LOGS}" | grep -c 'Transport write failed' || true)"
if [[ "${WRITE_ERR}" -gt 0 ]]; then
  bad "сервер не смог записать пакеты ${WRITE_ERR} раз"
  printf '%s\n' "${LOGS}" | grep 'Transport write failed' | tail -n 3 |
    sed -E 's/^[0-9]{4}\/[0-9]{2}\/[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2} //' | sed 's/^/      /'
else
  ok "ошибок записи в транспорт нет"
fi
echo

# ---------------------------------------------------------------- 4. живые сессии
echo "[4] Живые сессии и счётчики пакетов"
PASS=""
if [[ -f "${INSTALL_DIR}/.env" ]]; then
  PASS="$(sed -nE 's/^ADMIN_PASSWORD=(.*)$/\1/p' "${INSTALL_DIR}/.env" | head -n1)"
fi
[[ -n "${ASTRAVPN_ADMIN_PASSWORD:-}" ]] && PASS="${ASTRAVPN_ADMIN_PASSWORD}"
if [[ -z "${PASS}" ]]; then
  warn "пароль панели не найден в ${INSTALL_DIR}/.env — счётчики пропущены"
else
  JAR="$(mktemp)"
  TOKEN="$(curl -fsS --max-time 8 -c "${JAR}" -X POST "${API}/api/auth/login" \
            -H 'Content-Type: application/json' \
            -d "{\"password\":\"${PASS}\"}" 2>/dev/null |
            sed -nE 's/.*"token":"([^"]+)".*/\1/p')"
  if [[ -z "${TOKEN}" ]]; then
    warn "панель не пустила (${API}) — счётчики пропущены"
    echo "      проверьте: sudo ./scripts/status.sh"
  else
    curl -fsS --max-time 8 -b "${JAR}" "${API}/api/overview" 2>/dev/null | python3 -c '
import json, sys
try:
    d = json.load(sys.stdin)
except Exception:
    print("      [!] панель не отдала JSON")
    raise SystemExit(0)
sessions = d.get("sessions") or []
if not sessions:
    print("      [!] активных сессий нет")
for s in sessions:
    print("      %s (%s) via %s:" % (s.get("peer_name","?"), s.get("assigned_ip","?"), s.get("transport","?").upper()))
    print("        пакетов от телефона: %s, в интернет: %s, потеряно: %s" % (
        s.get("session_packets_rx",0), s.get("session_packets_tx",0), s.get("tx_dropped",0)))
    if s.get("last_write_error"):
        print("        последняя ошибка записи: %s (%s)" % (s["last_write_error"], s.get("last_write_error_at","")))
' || warn "не удалось прочитать /api/overview"
  fi
  rm -f "${JAR}"
fi
echo

echo "=========================================================="
echo "  Готово. Если проблема повторится — запустите эту же"
echo "  команду сразу после ошибки: sudo ./scripts/tunnel-health.sh"
echo "=========================================================="
