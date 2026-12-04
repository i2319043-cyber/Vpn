#!/usr/bin/env bash
set -euo pipefail

# ==============================================================================
# AstraVPN — показать все ключи доступа, которые реально лежат в базе
#
#   sudo ./scripts/show-peers.sh
#
# Печатает имя устройства, точный ключ sub_... и его длину.
# Длина нужна, чтобы поймать опечатку при ручном вводе: правильно = 20 символов.
# ==============================================================================

INSTALL_DIR="/opt/astravpn"

if [[ "${EUID}" -ne 0 ]]; then
  echo "Запустите от root: sudo ./scripts/show-peers.sh"
  exit 1
fi

if [[ ! -f "${INSTALL_DIR}/.env" ]]; then
  echo "Не найден ${INSTALL_DIR}/.env — AstraVPN не установлен."
  exit 2
fi

API="http://127.0.0.1:8080"
ADMIN_PASS="$(sed -nE 's/^ADMIN_PASSWORD=(.*)$/\1/p' "${INSTALL_DIR}/.env" | head -n1)"
BASE_URL="$(sed -nE 's/^ASTRAVPN_PUBLIC_URL=(.*)$/\1/p' "${INSTALL_DIR}/.env" | head -n1)"
BASE_URL="${BASE_URL%/}"

TOKEN=""
for attempt in $(seq 1 10); do
  TOKEN="$(curl -fsS --max-time 6 -X POST "${API}/api/auth/login" \
    -H "Content-Type: application/json" \
    -d "{\"password\":\"${ADMIN_PASS}\"}" 2>/dev/null |
    sed -nE 's/.*"token":"([^"]+)".*/\1/p' || true)"
  [[ -n "${TOKEN}" ]] && break
  sleep 1
done

if [[ -z "${TOKEN}" ]]; then
  echo "Не удалось войти в панель. Проверьте: systemctl status astravpn-server"
  exit 3
fi

PEERS="$(curl -fsS --max-time 10 "${API}/api/peers" -H "Authorization: Bearer ${TOKEN}" 2>/dev/null || true)"
if [[ -z "${PEERS}" ]]; then
  echo "Панель не вернула список устройств."
  exit 4
fi

echo "=================================================================="
echo "  Ключи доступа AstraVPN"
echo "  Сервер: ${BASE_URL}"
echo "=================================================================="
echo

printf '%s' "${PEERS}" | python3 -c '
import sys, json
data = json.load(sys.stdin)
peers = data.get("peers") or []
if not peers:
    print("  Ключей нет. Выдайте первый:")
    print("    ./scripts/new-peer.sh \"Мой телефон\"")
    raise SystemExit(0)

print(f"  Всего устройств: {len(peers)}\n")
for i, p in enumerate(peers, 1):
    tok = p.get("subscription_token") or ""
    name = p.get("name") or "—"
    ip = p.get("assigned_ip") or "—"
    ok = "OK" if len(tok) == 20 else f"ВНИМАНИЕ: длина {len(tok)} вместо 20"
    print(f"  [{i}] {name}")
    print(f"      ключ:  {tok}")
    print(f"      длина: {len(tok)}  ({ok})")
    print(f"      внутр. IP: {ip}")
    print()
' 2>/dev/null || printf '%s\n' "${PEERS}"

BASE_URL_FOR_LINKS="${BASE_URL}"
echo "=================================================================="
echo "  Как подключить телефон"
echo "=================================================================="
echo
echo "  1. В приложении откройте: Профиль -> Указать сервер вручную"
echo "  2. Адрес сервера:  ${BASE_URL_FOR_LINKS}"
echo "  3. Ключ: впишите ВРУЧНУЮ один из ключей выше (20 символов)"
echo "     подчёркивания и дефисы — часть ключа, не потеряйте их"
echo
echo "  Онлайн-активация (открыть в браузере телефона):"
printf '%s' "${PEERS}" | python3 -c '
import sys, json
data = json.load(sys.stdin)
base = sys.argv[1]
for p in (data.get("peers") or []):
    tok = p.get("subscription_token") or ""
    if tok:
        print(f"    {base}/connect/{tok}")
' "${BASE_URL_FOR_LINKS}" 2>/dev/null || true
echo "=================================================================="
