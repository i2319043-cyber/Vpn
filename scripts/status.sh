#!/usr/bin/env bash
set -uo pipefail

# ==============================================================================
# AstraVPN — «что сейчас на сервере» в одном экране
#
#   sudo ./scripts/status.sh
#
# Читает только состояние, ничего не меняет. Нужен после обновления или если
# сессию оборвало: одна команда — сразу видно, всё ли поднялось.
# ==============================================================================

INSTALL_DIR="/opt/astravpn"
UNIT="astravpn-server.service"

ok()   { echo "  [✓] $*"; }
bad()  { echo "  [✗] $*"; }
warn() { echo "  [!] $*"; }

echo "=========================================================="
echo "  AstraVPN — состояние"
echo "=========================================================="
echo

echo "[служба]"
if systemctl is-active --quiet "${UNIT}"; then
  ok "активна"
  echo "      $(systemctl show -p ActiveEnterTimestamp --value "${UNIT}" 2>/dev/null | sed 's/^/      с /')"
  echo "      перезапусков: $(systemctl show -p NRestarts --value "${UNIT}" 2>/dev/null)"
else
  bad "НЕ активна"
  echo "      → sudo journalctl -u ${UNIT} -n 30 --no-pager"
fi
echo

echo "[порты]"
if ss -lun 2>/dev/null | grep -q ':51820 '; then ok "UDP 51820"; else bad "UDP 51820 не слушается"; fi
if ss -ltn 2>/dev/null | grep -q ':8443 ';  then ok "TCP 8443 (TLS)"; else bad "TCP 8443 не слушается"; fi
if ss -ltn 2>/dev/null | grep -q ':443 ';   then ok "TCP 443 (панель/HTTPS)"; else warn "TCP 443 не слушается"; fi
echo

echo "[сертификат туннеля]"
# Домен ищем в нескольких местах: .env может содержать голый IP (установка без домена),
# и тогда единственные надёжные источники — Caddyfile и лог самой службы, где сертификат
# уже назван по имени.
domain_from_env() {
  local d=""
  if [[ -f "${INSTALL_DIR}/.env" ]]; then
    d="$(sed -nE 's/^ASTRAVPN_DOMAIN=([^[:space:]]+).*/\1/p' "${INSTALL_DIR}/.env" | head -n1)"
    if [[ -z "${d}" ]]; then
      d="$(sed -nE 's|^ASTRAVPN_PUBLIC_URL=(https?://)?([^/[:space:]]+).*|\2|p' "${INSTALL_DIR}/.env" | head -n1)"
    fi
  fi
  d="${d%%:*}"
  [[ "${d}" =~ ^[0-9.]+$ || "${d}" == "localhost" ]] && d=""
  echo "${d}"
}
domain_from_caddy() {
  [[ -f /etc/caddy/Caddyfile ]] || return 0
  grep -oE '^[a-zA-Z0-9][a-zA-Z0-9.-]+\.[a-zA-Z]{2,}' /etc/caddy/Caddyfile 2>/dev/null | head -n1
}
domain_from_log() {
  journalctl -u "${UNIT}" -n 200 --no-pager -o cat 2>/dev/null |
    grep -oE 'cert: [a-zA-Z0-9][a-zA-Z0-9.-]+\.[a-zA-Z]{2,}' | tail -n1 | sed 's/^cert: //'
}
DOMAIN="$(domain_from_env)"
[[ -z "${DOMAIN}" ]] && DOMAIN="$(domain_from_caddy)"
[[ -z "${DOMAIN}" ]] && DOMAIN="$(domain_from_log)"
if [[ -n "${DOMAIN}" ]] && ss -ltn 2>/dev/null | grep -q ':8443 '; then
  INFO="$(echo | timeout 8 openssl s_client -connect 127.0.0.1:8443 -servername "${DOMAIN}" 2>/dev/null |
          openssl x509 -noout -issuer -subject -dates 2>/dev/null || true)"
  if [[ -z "${INFO}" ]]; then
    bad "8443 не отдал сертификат"
  else
    echo "${INFO}" | sed 's/^/      /'
    if echo "${INFO}" | grep -qi "let's encrypt\|zerossl"; then
      ok "публичный сертификат"
    else
      bad "самоподпись — ТСПУ видит «не настоящий сайт»"
      echo "      → sudo ./scripts/tls-cert.sh ${DOMAIN}"
    fi
  fi
else
  warn "домен не определён или 8443 закрыт"
  echo "      что видно в логе службы:"
  journalctl -u "${UNIT}" -n 50 --no-pager -o cat 2>/dev/null | grep -i "cert" | tail -2 | sed 's/^/      /'
  echo "      → sudo ./scripts/tls-cert.sh --check <домен>"
fi
echo

echo "[горячая перезагрузка сертификата]"
if [[ -f "${INSTALL_DIR}/bin/vpn-server" ]] && "${INSTALL_DIR}/bin/vpn-server" -h 2>&1 | grep -q 'tls-cert'; then
  ok "бинарник знает -tls-cert (продление без рестарта)"
else
  warn "бинарник старый — продление потребует перезапуска"
  echo "      → sudo ./scripts/update-vps.sh"
fi
echo

echo "[APK]"
if [[ -d "${INSTALL_DIR}/downloads" ]] && ls "${INSTALL_DIR}/downloads"/*.apk >/dev/null 2>&1; then
  ok "раздаются свои APK:"
  ls -1sh "${INSTALL_DIR}/downloads"/*.apk 2>/dev/null | sed 's/^/      /'
else
  warn "своих APK нет — клиенты обновляются с GitHub"
fi
echo

echo "[последние строки лога]"
journalctl -u "${UNIT}" -n 6 --no-pager -o cat 2>/dev/null | sed 's/^/      /' || warn "лог недоступен"
echo
echo "=========================================================="
