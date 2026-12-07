#!/usr/bin/env bash
set -uo pipefail

# ==============================================================================
# AstraVPN — диагностика «что установлено и что сломано»
#
#   sudo ./scripts/doctor.sh
#
# Не требует ни домена, ни пароля. Ничего не меняет — только читает.
# В конце печатает конкретную следующую команду.
# ==============================================================================

INSTALL_DIR="/opt/astravpn"
OK=0; BAD=0; WARN=0

ok()   { echo "  [✓] $*"; OK=$((OK+1)); }
bad()  { echo "  [✗] $*"; BAD=$((BAD+1)); }
warn() { echo "  [!] $*"; WARN=$((WARN+1)); }
act()  { echo "      → $*"; }

echo "=========================================================="
echo "  AstraVPN — диагностика"
echo "=========================================================="

# ---------------------------------------------------------------- 1. файлы
echo
echo "[1] Файлы установки"
if [[ ! -d "${INSTALL_DIR}" ]]; then
  bad "каталога ${INSTALL_DIR} нет — установка не запускалась"
  act "cd /opt/astravpn-src && ./scripts/install-vps.sh '' 'Пароль'"
  echo
  echo "=========================================================="
  echo "  ИТОГ: установка не выполнялась."
  echo "=========================================================="
  exit 1
fi
ok "каталог ${INSTALL_DIR} есть"

BINS_MISSING=""
for b in vpn-server vpn-node telegram-bot vpn-client; do
  [[ -x "${INSTALL_DIR}/bin/${b}" ]] || BINS_MISSING="${BINS_MISSING} ${b}"
done
if [[ -z "${BINS_MISSING}" ]]; then
  ok "все 4 бинарника собраны"
else
  bad "не собраны:${BINS_MISSING}"
  act "Обычно не хватило gcc/libsqlite3-dev. Повторите установку:"
  act "cd /opt/astravpn-src && ./scripts/install-vps.sh '' 'Пароль'"
fi

if [[ -f "${INSTALL_DIR}/.env" ]]; then
  ok ".env создан"
  ADMIN_PASS="$(sed -nE 's/^ADMIN_PASSWORD=(.*)$/\1/p' "${INSTALL_DIR}/.env" | head -n1)"
  [[ -n "${ADMIN_PASS}" ]] && ok "пароль администратора задан (${#ADMIN_PASS} симв.)" \
                            || warn "в .env пустой ADMIN_PASSWORD"
  BASE_URL="$(sed -nE 's/^ASTRAVPN_PUBLIC_URL=(.*)$/\1/p' "${INSTALL_DIR}/.env" | head -n1)"
  echo "      адрес по .env: ${BASE_URL:-не задан}"
else
  warn ".env отсутствует — установка прервалась до его создания"
fi

# ---------------------------------------------------------------- 2. служба
echo
echo "[2] Служба systemd"
if ! command -v systemctl >/dev/null 2>&1; then
  warn "systemctl недоступен (не systemd-система)"
elif [[ ! -f /etc/systemd/system/astravpn-server.service ]]; then
  bad "юнит astravpn-server.service не зарегистрирован"
  act "Установка не дошла до шага [5/7]. Повторите: ./scripts/install-vps.sh '' 'Пароль'"
elif systemctl is-active --quiet astravpn-server.service; then
  ok "astravpn-server активен"
else
  bad "astravpn-server НЕ активен"
  echo "      последние строки журнала:"
  journalctl -u astravpn-server.service -n 12 --no-pager 2>/dev/null | sed 's/^/        /'
  act "Часто это занятый порт или битый пароль в ExecStart. Смотрите строки выше."
fi

# ---------------------------------------------------------------- 3. панель
echo
echo "[3] Панель управления"
STATUS="$(curl -fsS --max-time 6 http://127.0.0.1:8080/api/auth/status 2>/dev/null || true)"
if [[ -n "${STATUS}" ]]; then
  ok "панель отвечает: ${STATUS}"
else
  bad "панель на 127.0.0.1:8080 не отвечает"
  act "Проверьте: ss -ltnp | grep 8080"
fi

# Домен (нужен и для проверки сертификата ниже): берём из .env или из BASE_URL.
if [[ -z "${DOMAIN:-}" ]]; then
  DOMAIN="$(sed -nE 's/^ASTRAVPN_PUBLIC_URL=https:\/\/([^\/]+).*/\1/p' /opt/astravpn/.env 2>/dev/null | head -n1 || true)"
  [[ -z "${DOMAIN}" && -n "${BASE_URL:-}" ]] && DOMAIN="${BASE_URL#https://}" && DOMAIN="${DOMAIN%%/*}"
fi

# Запасной источник — Caddyfile: именно Caddy отвечает по HTTPS, и он всегда знает имя
# сайта, даже когда .env остался от установки без set-domain.sh. Без этого «домен не
# подключён» печаталось на сервере с работающим HTTPS и живым сертификатом.
if [[ -z "${DOMAIN:-}" ]]; then
  for _caddy in /etc/caddy/Caddyfile /opt/astravpn/deploy/Caddyfile; do
    [[ -f "${_caddy}" ]] || continue
    DOMAIN="$(grep -oE '^[a-z0-9.-]+\.[a-z]{2,}(\s|,|\{)' "${_caddy}" 2>/dev/null | head -n1 | tr -d ' ,{' || true)"
    [[ -n "${DOMAIN}" ]] && { echo "      домен из ${_caddy}: ${DOMAIN}"; break; }
  done
fi

# ---------------------------------------------------------------- 4. порты
echo
echo "[4] Порты туннеля"
port_line() {
  local port="$1" proto="$2"
  if [[ "${proto}" == "udp" ]]; then
    ss -lun 2>/dev/null | grep -q ":${port} " && echo yes || echo no
  else
    ss -ltn 2>/dev/null | grep -q ":${port} " && echo yes || echo no
  fi
}
[[ "$(port_line 51820 udp)" == "yes" ]] && ok "UDP 51820 слушается" || bad "UDP 51820 не слушается"
[[ "$(port_line 8443 tcp)"  == "yes" ]] && ok "TCP 8443 слушается"  || bad "TCP 8443 не слушается"

# Сертификат туннеля: если на 8443 отдаётся самоподпись, DPI видит «не настоящий сайт».
if [[ "$(port_line 8443 tcp)" == "yes" ]] && command -v openssl >/dev/null 2>&1; then
  CN_NAME="${DOMAIN:-astravpn79.duckdns.org}"
  TLS_ISSUER="$(echo | timeout 6 openssl s_client -connect 127.0.0.1:8443 -servername "${CN_NAME}" 2>/dev/null |
    openssl x509 -noout -issuer 2>/dev/null || true)"
  if [[ -z "${TLS_ISSUER}" ]]; then
    warn "не удалось прочитать сертификат с 8443"
  elif [[ "${TLS_ISSUER}" == *"Let's Encrypt"* || "${TLS_ISSUER}" == *"R11"* || "${TLS_ISSUER}" == *"R10"* || "${TLS_ISSUER}" == *"E5"* || "${TLS_ISSUER}" == *"E6"* ]]; then
    ok "сертификат туннеля: Let's Encrypt (обычный HTTPS для DPI)"
  else
    warn "сертификат туннеля самоподписанный — заметная сигнатура для ТСПУ"
    act "sudo ./scripts/tls-cert.sh ${CN_NAME}"
  fi
fi

# ---------------------------------------------------------------- 5. NAT
echo
echo "[5] Выход в интернет для клиентов"
if [[ "${EUID}" -ne 0 ]]; then
  warn "не root — проверка NAT пропущена"
else
  [[ "$(sysctl -n net.ipv4.ip_forward 2>/dev/null)" == "1" ]] \
    && ok "ip_forward = 1" \
    || { bad "ip_forward = 0"; act "sysctl -w net.ipv4.ip_forward=1 && /opt/astravpn/scripts/enable-nat.sh"; }
  if iptables -t nat -S POSTROUTING 2>/dev/null | grep -q "10.8.0.0/24"; then
    ok "MASQUERADE для 10.8.0.0/24 есть"
  else
    warn "правило MASQUERADE не найдено"
    act "/opt/astravpn/scripts/enable-nat.sh 10.8.0.0/24"
  fi

  # MSS clamping. Без него короткие запросы работают, а первая же большая страница
  # или видео «зависает»: пакеты больше MTU туннеля просто не влезают.
  if iptables -t mangle -S FORWARD 2>/dev/null | grep -q "TCPMSS --set-mss"; then
    MSS_NOW="$(iptables -t mangle -S FORWARD 2>/dev/null | sed -nE 's/.*--set-mss ([0-9]+).*/\1/p' | head -n1)"
    ok "MSS clamping включён (MSS ${MSS_NOW:-?})"
  else
    bad "MSS clamping не настроен — крупные пакеты будут теряться"
    act "/opt/astravpn/scripts/enable-nat.sh 10.8.0.0/24"
  fi

  # Буферы UDP-сокета. Маленький rmem_max = потери именно в моменты реаттача сети,
  # то есть ровно тогда, когда клиент переподключается.
  RMEM="$(sysctl -n net.core.rmem_max 2>/dev/null || echo 0)"
  WMEM="$(sysctl -n net.core.wmem_max 2>/dev/null || echo 0)"
  if [[ "${RMEM:-0}" -ge 4194304 && "${WMEM:-0}" -ge 4194304 ]]; then
    ok "буферы сокетов: rmem_max=${RMEM} wmem_max=${WMEM}"
  else
    warn "маленькие буферы сокетов: rmem_max=${RMEM} wmem_max=${WMEM} (нужно ≥ 4194304)"
    act "/opt/astravpn/scripts/enable-nat.sh 10.8.0.0/24   # запишет /etc/sysctl.d/99-astravpn.conf"
  fi
fi

# ---------------------------------------------------------------- 6. домен
echo
echo "[6] Домен и HTTPS"
# The check is driven by the DOMAIN discovered above (from .env, BASE_URL or the Caddyfile),
# not by .env alone. Previously a .env without ASTRAVPN_PUBLIC_URL made this section report
# "домен не подключён" while HTTPS on that very domain was answering fine.
if [[ -n "${DOMAIN:-}" ]]; then
  echo "      домен: ${DOMAIN}"
  if [[ -z "${BASE_URL:-}" ]]; then
    warn "в .env нет ASTRAVPN_PUBLIC_URL — ссылки из бота будут без адреса"
    act "sudo ./scripts/set-domain.sh ${DOMAIN}"
  fi
  if [[ "${DOMAIN}" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    warn "вместо домена записан голый IP — HTTPS невозможен"
    act "sudo ./scripts/set-domain.sh ИМЯ.duckdns.org"
  fi
  RESOLVED="$(getent hosts "${DOMAIN}" 2>/dev/null | awk '{print $1}' | head -n1 || true)"
  PUBLIC_IP="$(curl -4 -fsSL --max-time 6 https://api.ipify.org 2>/dev/null || true)"
  if [[ -z "${RESOLVED}" ]]; then
    bad "домен не резолвится"
    act "Проверьте A-запись ${DOMAIN} → ${PUBLIC_IP:-IP сервера}"
  elif [[ -n "${PUBLIC_IP}" && "${RESOLVED}" != "${PUBLIC_IP}" ]]; then
    bad "домен ведёт на ${RESOLVED}, а сервер ${PUBLIC_IP}"
    act "Исправьте IP в DuckDNS/у регистратора"
  else
    ok "домен → ${RESOLVED}"
  fi
  if [[ "$(port_line 443 tcp)" == "yes" ]]; then
    ok "TCP 443 слушается (Caddy)"
    if curl -fsS --max-time 15 "https://${DOMAIN}/api/auth/status" >/dev/null 2>&1; then
      ok "HTTPS работает"
    else
      bad "HTTPS не отвечает — сертификат не выпущен"
      act "journalctl -u caddy -n 30 --no-pager"
    fi
  else
    bad "TCP 443 не слушается — Caddy не запущен или не настроен"
    act "sudo ./scripts/set-domain.sh ${DOMAIN}"
  fi
else
  warn "домен не подключён — панель по голому IP, без HTTPS"
  act "sudo ./scripts/set-domain.sh ИМЯ.duckdns.org"
fi

# ---------------------------------------------------------------- 6б. самообновление APK
echo
echo "[6б] Самообновление приложения"
DL_DIR="${ASTRAVPN_DOWNLOAD_DIR:-${INSTALL_DIR}/downloads}"
if [[ -f "${DL_DIR}/AstraVPN.apk" ]]; then
  DL_SIZE="$(stat -c%s "${DL_DIR}/AstraVPN.apk" 2>/dev/null || echo 0)"
  if [[ "${DL_SIZE}" -gt 1000000 ]]; then
    ok "клиентский APK на сервере: $(numfmt --to=iec "${DL_SIZE}" 2>/dev/null || echo "${DL_SIZE} B")"
    # The panel advertises a version number compiled INTO the binary. If that number is lower
    # than the APK actually published, every phone concludes there is nothing to install —
    # a silent dead end that looks exactly like "updates stopped working".
    ADVERTISED="$(curl -fsS --max-time 6 "http://127.0.0.1:8080/api/client/v1/app-update" 2>/dev/null |
      sed -nE 's/.*"latest_version_code":([0-9]+).*/\1/p' || true)"
    if [[ -n "${ADVERTISED}" ]]; then
      echo "      панель объявляет клиенту версию: ${ADVERTISED}"
      echo "      если она меньше версии опубликованного APK — обновите сервер (update-vps.sh),"
      echo "      иначе телефоны не увидят обновление."
    else
      warn "не удалось прочитать /api/client/v1/app-update"
    fi
  else
    bad "файл ${DL_DIR}/AstraVPN.apk подозрительно мал (${DL_SIZE} B) — вероятно, скачалась страница ошибки"
    act "sudo ./scripts/publish-apk.sh"
  fi
else
  warn "APK для клиентов не опубликован — приложение не сможет обновиться с вашего сервера"
  act "sudo ./scripts/publish-apk.sh"
fi
if [[ -f "${DL_DIR}/AstraVPN-Admin.apk" ]]; then
  ok "админский APK на сервере есть"
else
  warn "админский APK не опубликован (/download/AstraVPN-Admin.apk отдаст 404)"
  act "sudo ./scripts/publish-apk.sh"
fi

echo
echo "[7] Ключи доступа"
if [[ -n "${STATUS}" && -n "${ADMIN_PASS:-}" ]]; then
  T="$(curl -fsS --max-time 8 -X POST http://127.0.0.1:8080/api/auth/login \
    -H "Content-Type: application/json" -d "{\"password\":\"${ADMIN_PASS}\"}" 2>/dev/null |
    sed -nE 's/.*"token":"([^"]+)".*/\1/p' || true)"
  if [[ -n "${T}" ]]; then
    PEERS="$(curl -fsS --max-time 8 http://127.0.0.1:8080/api/peers -H "Authorization: Bearer ${T}" 2>/dev/null || true)"
    COUNT="$(printf '%s' "${PEERS}" | grep -o '"subscription_token"' | wc -l | tr -d ' ')"
    if [[ "${COUNT}" -gt 0 ]]; then
      ok "ключей выдано: ${COUNT}"
      printf '%s' "${PEERS}" | sed -nE 's/.*"name":"([^"]*)".*/      устройство: \1/p' | head -5
    else
      warn "ключей нет — устройство не сможет подключиться"
      act "sudo ./scripts/new-peer.sh \"Мой телефон\""
    fi
  else
    warn "не удалось войти в панель паролем из .env"
  fi
fi

echo
echo "=========================================================="
if [[ "${BAD}" -eq 0 ]]; then
  echo "  ИТОГ: всё на месте (${OK} ок, ${WARN} предупр.)"
  [[ "${WARN}" -gt 0 ]] && echo "  Устраните пункты «!» выше."
else
  echo "  ИТОГ: ${BAD} критичных проблем, ${WARN} предупреждений"
  echo "  Начните с первой «✗» — остальное часто следствие."
fi
echo "=========================================================="
[[ "${BAD}" -eq 0 ]] && exit 0 || exit 1
