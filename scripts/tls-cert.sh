#!/usr/bin/env bash
set -uo pipefail

# ==============================================================================
# AstraVPN — настоящий TLS-сертификат для туннеля (план А)
#
#   sudo ./scripts/tls-cert.sh astravpn79.duckdns.org     — установить
#   sudo ./scripts/tls-cert.sh --check                    — только показать состояние
#
# Зачем: TLS-фолбэк раньше отдавал САМОПОДПИСАННЫЙ сертификат на имя
# «cdn.cloudflare-ech.com». Для DPI это двойная улика: чужой домен + самоподпись.
# После скрипта на 8443 лежит обычный сертификат Let's Encrypt на НАШ домен.
#
# Сертификат берётся у Caddy (он уже держит 443 и сам продлевает), копируется в
# /opt/astravpn/data/tls/ и прописывается в службу. Таймер раз в сутки сверяет
# копию с оригиналом и перезапускает туннель только если сертификат сменился.
# ==============================================================================

INSTALL_DIR="/opt/astravpn"
CERT_DIR="${INSTALL_DIR}/data/tls"
UNIT_FILE="/etc/systemd/system/astravpn-server.service"
CHECK_ONLY=0

DOMAIN=""
for arg in "$@"; do
  case "${arg}" in
    --check|-c) CHECK_ONLY=1 ;;
    -h|--help) sed -n '2,18p' "$0"; exit 0 ;;
    -*) echo "Неизвестный флаг: ${arg}"; exit 2 ;;
    *) DOMAIN="${arg}" ;;
  esac
done

if [[ "${EUID}" -ne 0 ]]; then
  echo "Запустите от root: sudo ./scripts/tls-cert.sh <домен>"
  exit 1
fi

# Домен ищем в нескольких местах: явный аргумент → .env → Caddyfile → настройки панели.
# Установка без домена пишет в .env голый IP, и подпись «https://» там может отсутствовать,
# поэтому шаблон не должен на неё рассчитывать.
detect_domain() {
  local d=""

  # 1. .env: ASRAVPN_PUBLIC_URL с https:// или без, либо отдельная переменная ASTRAVPN_DOMAIN
  if [[ -f "${INSTALL_DIR}/.env" ]]; then
    d="$(sed -nE 's/^ASTRAVPN_DOMAIN=([^[:space:]]+).*/\1/p' "${INSTALL_DIR}/.env" | head -n1)"
    if [[ -z "${d}" ]]; then
      d="$(sed -nE 's|^ASTRAVPN_PUBLIC_URL=(https?://)?([^/[:space:]]+).*|\2|p' "${INSTALL_DIR}/.env" | head -n1)"
    fi
  fi

  # Порт не нужен, а IP доменом не считается.
  d="${d%%:*}"
  d="${d#[}"

  # 2. Caddyfile: первая строка-адрес сайта, не похожая на IP и не директива.
  if [[ -z "${d}" || "${d}" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    if [[ -f "${CADDYFILE:-/etc/caddy/Caddyfile}" ]]; then
      local c
      c="$(grep -oE '^[a-zA-Z0-9][a-zA-Z0-9.-]+\.[a-zA-Z]{2,}' "${CADDYFILE:-/etc/caddy/Caddyfile}" 2>/dev/null | head -n1)"
      [[ -n "${c}" ]] && d="${c}"
    fi
  fi

  # 3. Настройки панели: public_endpoint / public_tls_endpoint — там всегда домен.
  if [[ -z "${d}" || "${d}" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    local st
    st="$(curl -fsS --max-time 4 http://127.0.0.1:8080/api/auth/status 2>/dev/null || true)"
    if [[ -n "${st}" ]]; then
      local cand
      for cand in $(printf '%s' "${st}" | grep -oE '[a-zA-Z0-9][a-zA-Z0-9.-]+\.[a-zA-Z]{2,}(:[0-9]+)?' | head -5); do
        cand="${cand%%:*}"
        if [[ ! "${cand}" =~ ^[0-9.]+$ ]]; then d="${cand}"; break; fi
      done
    fi
  fi

  # Голый IP (и localhost) доменом не считается: сертификат на них не выпускается.
  if [[ "${d}" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ || "${d}" == "localhost" ]]; then d=""; fi
  echo "${d}"
}

if [[ -z "${DOMAIN}" ]]; then
  DOMAIN="$(detect_domain)"
fi
if [[ -z "${DOMAIN}" && "${CHECK_ONLY}" == "0" ]]; then
  echo "Использование: sudo ./scripts/tls-cert.sh astravpn79.duckdns.org"
  exit 2
fi

ok()   { echo "  [✓] $*"; }
bad()  { echo "  [✗] $*"; }
warn() { echo "  [!] $*"; }

# ------------------------------------------------------------------ поиск сертификата
# Caddy 2 кладёт файлы в <data-dir>/certificates/<CA-каталог>/<домен>/<домен>.crt.
# Точный путь зависит от версии, пользователя и CA (Let's Encrypt или ZeroSSL),
# поэтому ищем по дереву, а не угадываем одну строку.
find_caddy_cert_dir() {
  local root hit
  local -a roots=(
    /var/lib/caddy
    /root/.local/share/caddy
    /home/*/.local/share/caddy
    /var/snap/caddy/common
    /etc/caddy
    /opt/caddy
  )
  for root in "${roots[@]}"; do
    [[ -d "${root}" ]] || continue
    hit="$(find "${root}" -maxdepth 8 -type d -name "${DOMAIN}" 2>/dev/null | head -n1 || true)"
    if [[ -n "${hit}" && -f "${hit}/${DOMAIN}.crt" && -f "${hit}/${DOMAIN}.key" ]]; then
      echo "${hit}"
      return 0
    fi
  done
  # Последняя попытка: по всему диску, но без чужих файловых систем и без мусора.
  hit="$(timeout 25 find / -xdev -type f -name "${DOMAIN}.crt" \
      -not -path "/proc/*" -not -path "/sys/*" -not -path "/dev/*" 2>/dev/null | head -n1 || true)"
  if [[ -n "${hit}" ]]; then
    echo "$(dirname "${hit}")"
    return 0
  fi
  return 1
}

# ------------------------------------------------------------------ --check
# Если домен передан явно, запоминаем его в .env: следующие запуски скриптов
# (update-vps, doctor, publish-apk) должны видеть домен, а не голый IP.
if [[ -n "${DOMAIN}" && "${CHECK_ONLY}" == "0" && -d "${INSTALL_DIR}" ]]; then
  if [[ -f "${INSTALL_DIR}/.env" ]]; then
    if grep -q '^ASTRAVPN_DOMAIN=' "${INSTALL_DIR}/.env"; then
      sed -i "s|^ASTRAVPN_DOMAIN=.*|ASTRAVPN_DOMAIN=${DOMAIN}|" "${INSTALL_DIR}/.env"
    else
      printf 'ASTRAVPN_DOMAIN=%s\n' "${DOMAIN}" >> "${INSTALL_DIR}/.env"
    fi
    chmod 600 "${INSTALL_DIR}/.env" 2>/dev/null || true
  fi
fi

if [[ "${CHECK_ONLY}" == "1" ]]; then
  echo "=========================================================="
  echo "  Проверка TLS туннеля"
  echo "=========================================================="
  echo
  echo "[домен]"
  if [[ -n "${DOMAIN}" ]]; then
    ok "домен: ${DOMAIN}"
  else
    bad "домен не определён — без него нельзя ни найти сертификат, ни проверить 8443"
    echo "      Укажите его явно: sudo ./scripts/tls-cert.sh --check astravpn79.duckdns.org"
    echo "      Или проверьте, что домен вообще настроен:"
    echo "        grep -n . ${INSTALL_DIR}/.env | head"
    echo "        head -5 /etc/caddy/Caddyfile"
  fi
  echo
  echo "[сертификат Caddy]"
  if CADDY_DIR="$(find_caddy_cert_dir)" && [[ -n "${CADDY_DIR}" ]]; then
    ok "найден: ${CADDY_DIR}"
    [[ -n "${DOMAIN}" ]] && openssl x509 -in "${CADDY_DIR}/${DOMAIN}.crt" -noout -issuer -dates 2>/dev/null | sed 's/^/      /'
  else
    bad "сертификат Caddy для домена не найден на диске"
  fi
  echo
  echo "[копия для туннеля]"
  if [[ -f "${CERT_DIR}/fullchain.pem" ]]; then
    ok "файлы есть: ${CERT_DIR}"
    openssl x509 -in "${CERT_DIR}/fullchain.pem" -noout -issuer -dates 2>/dev/null | sed 's/^/      /'
  else
    bad "файлов нет: ${CERT_DIR}"
  fi
  echo
  echo "[служба]"
  if [[ -f "${UNIT_FILE}" ]]; then
    if grep -q -- '--tls-cert' "${UNIT_FILE}"; then
      ok "в юните есть --tls-cert"
      grep -E '^ExecStart=|--tls' "${UNIT_FILE}" | sed 's/^/      /'
    else
      bad "в юните НЕТ --tls-cert — служба работает на самоподписи"
    fi
  else
    bad "юнит ${UNIT_FILE} не найден"
  fi
  echo
  echo "[что реально отдаётся на 8443]"
  if [[ -n "${DOMAIN}" ]] && command -v openssl >/dev/null 2>&1; then
    S="$(echo | timeout 8 openssl s_client -connect 127.0.0.1:8443 -servername "${DOMAIN}" 2>/dev/null |
         openssl x509 -noout -issuer -subject 2>/dev/null || true)"
    if [[ -n "${S}" ]]; then
      echo "${S}" | sed 's/^/      /'
      echo "${S}" | grep -qi "let's encrypt\|zerossl" &&
        ok "настоящий публичный сертификат" ||
        bad "это самоподпись — ТСПУ видит «не настоящий сайт»"
    else
      bad "8443 не ответил"
    fi
  fi
  echo
  if [[ -n "${DOMAIN}" ]]; then
    echo "Исправление: sudo ./scripts/tls-cert.sh ${DOMAIN}"
  else
    echo "Исправление: sudo ./scripts/tls-cert.sh ваш-домен"
  fi
  exit 0
fi

if [[ ! -f "${UNIT_FILE}" ]]; then
  echo "Не найден ${UNIT_FILE} — похоже, AstraVPN ещё не установлен."
  exit 3
fi

echo "==> [1/6] Ищем сертификат Caddy для ${DOMAIN}..."
CADDY_DIR=""
for i in $(seq 1 12); do
  CADDY_DIR="$(find_caddy_cert_dir || true)"
  [[ -n "${CADDY_DIR}" ]] && break
  [[ "${i}" -lt 12 ]] && { echo "      ждём выпуска... (${i}/12)"; sleep 5; }
done
if [[ -z "${CADDY_DIR}" ]]; then
  echo "    [!] Caddy-сертификат для ${DOMAIN} не найден."
  echo
  echo "    --- что есть на диске (первые 10) ---"
  timeout 30 find / -xdev -type f -name "*.crt" \
      -not -path "/proc/*" -not -path "/sys/*" -not -path "/dev/*" \
      -not -path "/usr/share/ca-certificates/*" -not -path "/etc/ssl/certs/*" \
      2>/dev/null | head -10 | sed 's/^/      /' || true
  echo
  echo "    --- caddy ---"
  systemctl is-active caddy 2>/dev/null | sed 's/^/      служба: /'
  if [[ -f /etc/caddy/Caddyfile ]]; then
    grep -vE '^[[:space:]]*#|^[[:space:]]*$' /etc/caddy/Caddyfile 2>/dev/null | head -12 | sed 's/^/      /'
  else
    echo "      /etc/caddy/Caddyfile отсутствует"
  fi
  echo
  echo "    Пришлите этот вывод — скажу точный путь и добавлю его в поиск."
  exit 4
fi
ok "сертификат: ${CADDY_DIR}"
openssl x509 -in "${CADDY_DIR}/${DOMAIN}.crt" -noout -issuer -dates 2>/dev/null | sed 's/^/      /'

echo "==> [2/6] Копируем в ${CERT_DIR}..."
install -d -m 0750 "${CERT_DIR}"
install -m 0644 "${CADDY_DIR}/${DOMAIN}.crt" "${CERT_DIR}/fullchain.pem"
install -m 0600 "${CADDY_DIR}/${DOMAIN}.key" "${CERT_DIR}/privkey.pem"
ok "fullchain.pem + privkey.pem"

echo "==> [3/6] Таймер автообновления..."
cat > /usr/local/sbin/astravpn-tls-sync <<EOF
#!/usr/bin/env bash
# Сверяет копию сертификата с оригиналом Caddy и, если он сменился, подсовывает его
# работающей службе через SIGHUP.
#
# ПОЧЕМУ НЕ restart: рестарт рвёт все туннели, включая SSH того, кто в этот момент
# работает на сервере через свой же VPN. SIGHUP меняет сертификат только для НОВЫХ
# подключений, живые сессии продолжают работать.
set -euo pipefail
src="${CADDY_DIR}"
dst="${CERT_DIR}"
unit="astravpn-server.service"
[[ -f "\${src}/${DOMAIN}.crt" ]] || exit 0
install -d -m 0750 "\${dst}"
if cmp -s "\${src}/${DOMAIN}.crt" "\${dst}/fullchain.pem" 2>/dev/null; then
  exit 0
fi
install -m 0644 "\${src}/${DOMAIN}.crt" "\${dst}/fullchain.pem"
install -m 0600 "\${src}/${DOMAIN}.key" "\${dst}/privkey.pem"

mainpid="\$(systemctl show -p MainPID --value "\${unit}" 2>/dev/null || echo 0)"
if [[ "\${mainpid}" != "0" && -n "\${mainpid}" ]] && kill -HUP "\${mainpid}" 2>/dev/null; then
  logger -t astravpn-tls "certificate renewed, hot-reloaded via SIGHUP (no restart, tunnels kept)"
else
  # Старая версия сервиса не умеет SIGHUP — тогда и только тогда перезапускаем.
  logger -t astravpn-tls "certificate renewed, SIGHUP unavailable — restarting service"
  systemctl restart astravpn-server
fi
EOF
chmod 0755 /usr/local/sbin/astravpn-tls-sync
cat > /etc/systemd/system/astravpn-tls-sync.service <<'EOF'
[Unit]
Description=AstraVPN — copy Caddy certificate into the tunnel and restart on renewal
After=caddy.service

[Service]
Type=oneshot
ExecStart=/usr/local/sbin/astravpn-tls-sync
EOF
cat > /etc/systemd/system/astravpn-tls-sync.timer <<'EOF'
[Unit]
Description=AstraVPN — daily certificate sync check

[Timer]
OnCalendar=*-*-* 04:17:00
RandomizedDelaySec=30m
Persistent=true

[Install]
WantedBy=timers.target
EOF
systemctl daemon-reload
systemctl enable --now astravpn-tls-sync.timer >/dev/null 2>&1 || true
ok "astravpn-tls-sync.timer"

echo "==> [4/6] Правка юнита службы..."
BIN_PATH="$(sed -nE 's|^ExecStart=([^ ]+).*|\1|p' "${UNIT_FILE}" | head -n1)"
if [[ -n "${BIN_PATH}" && -x "${BIN_PATH}" ]]; then
  if ! "${BIN_PATH}" -h 2>&1 | grep -q -- '-tls-cert'; then
    echo "    [✗] ${BIN_PATH} не знает флаг -tls-cert: он собран из старого кода."
    echo "        Юнит НЕ изменён, служба работает как раньше."
    echo "        Сначала: sudo ./scripts/update-vps.sh"
    exit 7
  fi
  ok "бинарник поддерживает -tls-cert"
fi

# Перестраиваем ExecStart через awk: разбиваем склеенные \n, выкидываем старые
# --tls-cert/--tls-key (в том числе если прошлый запуск вклеил их в одну строку)
# и вставляем наши сразу после ExecStart.
awk '
  # Нормализация: прошлый запуск мог вклеить литерал «\n» внутрь одной строки.
  # Разбиваем и дописываем «\», иначе получается флаг без продолжения строки.
  {
    line = $0
    while (match(line, /\\n[[:space:]]*/)) {
      pre = substr(line, 1, RSTART - 1)
      line = substr(line, RSTART + RLENGTH)
      if (pre !~ /\\[[:space:]]*$/) pre = pre " \\"
      print pre
    }
    print line
  }
' "${UNIT_FILE}" | awk -v cert="${CERT_DIR}/fullchain.pem" -v key="${CERT_DIR}/privkey.pem" '
  BEGIN { inexec = 0; done = 0 }
  /^ExecStart=/ {
    if (!done) {
      print
      printf "  --tls-cert %s \\\n", cert
      printf "  --tls-key %s \\\n", key
      done = 1
    } else {
      print
    }
    inexec = 1
    next
  }
  inexec && /^[[:space:]]*--tls-(cert|key)/ { next }
  inexec && !/^[[:space:]]*--/ && !/\\[[:space:]]*$/ { inexec = 0 }
  { print }
' > "${UNIT_FILE}.new"

if ! grep -q -- '--tls-cert' "${UNIT_FILE}.new"; then
  rm -f "${UNIT_FILE}.new"
  bad "не удалось перестроить ExecStart — юнит не изменён"
  exit 6
fi
mv "${UNIT_FILE}.new" "${UNIT_FILE}"
ok "юнит обновлён:"
grep -E '^ExecStart=|^  --' "${UNIT_FILE}" | sed 's/^/      /'

echo "==> [5/6] Применяем без разрыва соединений..."
systemctl daemon-reload
MAINPID="$(systemctl show -p MainPID --value astravpn-server.service 2>/dev/null || echo 0)"
HOT="no"
if [[ "${MAINPID}" != "0" && -n "${MAINPID}" ]]; then
  # SIGHUP = перечитать сертификат. Живые туннели (и SSH через VPN) остаются.
  if kill -HUP "${MAINPID}" 2>/dev/null; then
    sleep 2
    HOT="yes"
    ok "сертификат перечитан на ходу (PID ${MAINPID} не перезапускался)"
  fi
fi
if [[ "${HOT}" == "no" ]]; then
  warn "горячая перезагрузка недоступна (старая версия службы) — перезапускаю"
  if ! systemctl restart astravpn-server.service; then
    bad "служба не перезапустилась"
    journalctl -u astravpn-server -n 20 --no-pager | sed 's/^/      /'
    exit 8
  fi
  sleep 3
  ok "туннель перезапущен"
fi

echo "==> [6/6] Самопроверка: что отдаёт 8443..."
SERVED=""
for i in $(seq 1 10); do
  SERVED="$(echo | timeout 8 openssl s_client -connect 127.0.0.1:8443 -servername "${DOMAIN}" 2>/dev/null |
            openssl x509 -noout -issuer -subject -dates 2>/dev/null || true)"
  [[ -n "${SERVED}" ]] && break
  sleep 2
done

if [[ -z "${SERVED}" ]]; then
  bad "8443 не ответил — проверьте логи:"
  journalctl -u astravpn-server -n 25 --no-pager | sed 's/^/      /'
  exit 9
fi

echo "${SERVED}" | sed 's/^/      /'
if echo "${SERVED}" | grep -qi "let's encrypt\|zerossl"; then
  echo
  echo "=================================================================="
  echo "  ГОТОВО: на 8443 обычный публичный сертификат."
  echo "  Для провайдера это обычный HTTPS-сайт, а не самоподпись."
  echo "  Домен: ${DOMAIN}"
  echo "=================================================================="
  exit 0
fi

echo
bad "сертификат всё ещё не тот — служба не подхватила файл."
echo "      Проверьте руками:"
echo "        grep -A8 ExecStart ${UNIT_FILE}"
echo "        ls -l ${CERT_DIR}"
echo "        journalctl -u astravpn-server -n 30 --no-pager"
exit 10
