#!/usr/bin/env bash
set -euo pipefail

# ==============================================================================
# AstraVPN — настоящий TLS-сертификат для туннеля (план А)
#
#   sudo ./scripts/tls-cert.sh astravpn79.duckdns.org
#
# Проблема, которую решает скрипт:
#   TLS-фолбэк раньше отдавал САМОПОДПИСАННЫЙ сертификат на имя «cdn.cloudflare-ech.com».
#   Для DPI это двойная улика: чужой домен + самоподпись. После скрипта на порту 8443
#   лежит обычный сертификат Let's Encrypt на НАШ домен, и трафик неотличим от HTTPS.
#
#   Схема: Caddy (уже держит 443 и умеет автоматически продлевать) забирает сертификат,
#   скрипт копирует его в /opt/astravpn/data/tls/ и перезапускает туннель.
#   Хук deploy-hook обновляет копию при каждом продлении — руками больше ничего не нужно.
# ==============================================================================

DOMAIN="${1:-}"
INSTALL_DIR="/opt/astravpn"
CERT_DIR="${INSTALL_DIR}/data/tls"
UNIT_FILE="/etc/systemd/system/astravpn-server.service"
# Caddy 2 хранит выпущенные сертификаты под своим data-каталогом; CA (Let's Encrypt или
# ZeroSSL) и путь зависят от версии, поэтому ищем динамически, а не угадываем.
find_caddy_cert_dir() {
  local root
  for root in /var/lib/caddy/.local/share/caddy /root/.local/share/caddy /var/lib/caddy/caddy; do
    [[ -d "${root}" ]] || continue
    local hit
    hit="$(find "${root}" -maxdepth 4 -type d -name "${DOMAIN}" 2>/dev/null | head -n1 || true)"
    if [[ -n "${hit}" && -f "${hit}/${DOMAIN}.crt" ]]; then
      echo "${hit}"
      return 0
    fi
  done
  return 1
}
LIVE_DIR="$(find_caddy_cert_dir || true)"

if [[ "${EUID}" -ne 0 ]]; then
  echo "Запустите от root: sudo ./scripts/tls-cert.sh <домен>"
  exit 1
fi

if [[ -z "${DOMAIN}" ]]; then
  echo "Использование: sudo ./scripts/tls-cert.sh astravpn79.duckdns.org"
  echo "Нужен домен, который уже обслуживает Caddy (см. scripts/set-domain.sh)."
  exit 2
fi

if [[ ! -f "${UNIT_FILE}" ]]; then
  echo "Не найден ${UNIT_FILE} — похоже, AstraVPN ещё не установлен."
  exit 3
fi

echo "==> [1/5] Проверка, что Caddy выпустил сертификат для ${DOMAIN}..."
for i in $(seq 1 12); do
  LIVE_DIR="$(find_caddy_cert_dir || true)"
  if [[ -n "${LIVE_DIR}" && -f "${LIVE_DIR}/${DOMAIN}.crt" && -f "${LIVE_DIR}/${DOMAIN}.key" ]]; then
    echo "    [✓] сертификат на месте: ${LIVE_DIR}"
    break
  fi
  if [[ "${i}" -eq 12 ]]; then
    echo "    [!] Caddy пока не выпустил сертификат."
    echo "        Проверьте DNS: getent hosts ${DOMAIN}"
    echo "        И логи:        journalctl -u caddy -n 40 --no-pager"
    echo "        Скрипт можно запустить повторно через минуту."
    exit 4
  fi
  sleep 5
done

echo "==> [2/5] Копирование сертификата в ${CERT_DIR}..."
install -d -m 0750 "${CERT_DIR}"
install -m 0644 "${LIVE_DIR}/${DOMAIN}.crt" "${CERT_DIR}/fullchain.pem"
install -m 0600 "${LIVE_DIR}/${DOMAIN}.key" "${CERT_DIR}/privkey.pem"
echo "    [✓] fullchain.pem + privkey.pem"

echo "==> [3/5] Автообновление копии при продлении..."
# Внимание: у Caddy (OSS) нет хуков на продление сертификата, поэтому обновление делает
# systemd-таймер: раз в сутки сверяет файлы и перезапускает туннель ТОЛЬКО если сертификат
# действительно сменился. Продление Let's Encrypt раз в 60 дней, поэтому запас огромный.
cat > /usr/local/sbin/astravpn-tls-sync <<EOF
#!/usr/bin/env bash
# Копирует свежий сертификат Caddy в каталог туннеля и перезапускает его при изменении.
set -euo pipefail
src="${LIVE_DIR}"
dst="${CERT_DIR}"
[[ -f "\${src}/${DOMAIN}.crt" ]] || exit 0
install -d -m 0750 "\${dst}"
if ! cmp -s "\${src}/${DOMAIN}.crt" "\${dst}/fullchain.pem" 2>/dev/null; then
  install -m 0644 "\${src}/${DOMAIN}.crt" "\${dst}/fullchain.pem"
  install -m 0600 "\${src}/${DOMAIN}.key" "\${dst}/privkey.pem"
  systemctl restart astravpn-server.service
  logger -t astravpn-tls "certificate renewed, tunnel restarted"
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
echo "    [✓] systemd-таймер astravpn-tls-sync.timer"

echo "==> [4/5] Прописываем сертификат в юните туннеля..."
# Юнит перестраиваем целиком, а не sed'ом: sed с обратными слэшами и \n в шаблоне —
# главный источник «команда прошла, а юнит молча остался прежним».
if ! grep -qE '^ExecStart=' "${UNIT_FILE}"; then
  echo "    [✗] в ${UNIT_FILE} нет строки ExecStart= — юнит не трогаю."
  exit 6
fi

# Бинарник должен знать флаги --tls-cert/--tls-key, иначе служба не поднимется после
# перестройки юнита. Это защита от «обновил скрипт, но не пересобрал сервер».
BIN_PATH="$(sed -nE 's|^ExecStart=([^ ]+).*|\1|p' "${UNIT_FILE}" | head -n1)"
if [[ -n "${BIN_PATH}" && -x "${BIN_PATH}" ]]; then
  if ! "${BIN_PATH}" -h 2>&1 | grep -q -- '--tls-cert\|-tls-cert'; then
    echo "    [✗] ${BIN_PATH} не знает флаг -tls-cert: он собран из старого кода."
    echo "        Юнит НЕ изменён, служба продолжает работать как раньше."
    echo "        Сначала: sudo ./scripts/update-vps.sh"
    exit 7
  fi
  echo "    [✓] бинарник поддерживает -tls-cert"
fi

EXEC_LINE="$(grep -nE '^ExecStart=' "${UNIT_FILE}" | head -n1 | cut -d: -f1)"
{
  # 1. всё до ExecStart
  sed -n "1,$((EXEC_LINE-1))p" "${UNIT_FILE}"
  # 2. сама строка ExecStart целиком (она уже содержит бинарник и --data)
  sed -n "${EXEC_LINE}p" "${UNIT_FILE}"
  # 3. наши флаги сертификата
  printf '  --tls-cert %s \\\n' "${CERT_DIR}/fullchain.pem"
  printf '  --tls-key %s \\\n' "${CERT_DIR}/privkey.pem"
  # 4. остальной хвост юнита, без прежних --tls-cert/--tls-key
  tail -n +$((EXEC_LINE+1)) "${UNIT_FILE}" | grep -vE '^[[:space:]]*--tls-(cert|key)'
} > "${UNIT_FILE}.new"

mv "${UNIT_FILE}.new" "${UNIT_FILE}"
echo "    [✓] юнит перестроен:"
grep -E '^ExecStart=|^  --' "${UNIT_FILE}" | sed 's/^/        /'

systemctl daemon-reload
systemctl restart astravpn-server.service
sleep 2
echo "    [✓] туннель перезапущен"

echo "==> [5/5] Проверка, что на 8443 отдаётся именно наш сертификат..."
if command -v openssl >/dev/null 2>&1; then
  SUBJ="$(echo | timeout 8 openssl s_client -connect 127.0.0.1:8443 -servername "${DOMAIN}" 2>/dev/null |
    openssl x509 -noout -subject -issuer 2>/dev/null | tr '\n' ' ' || true)"
  if [[ -n "${SUBJ}" ]]; then
    echo "    ${SUBJ}"
    echo "${SUBJ}" | grep -qi "let's encrypt" &&
      echo "    [✓] сертификат Let's Encrypt — DPI видит обычный HTTPS" ||
      echo "    [!] издатель не Let's Encrypt — проверьте, что взялся нужный файл"
  else
    echo "    [!] не удалось прочитать сертификат с 8443"
    echo "        Логи: journalctl -u astravpn-server -n 30 --no-pager"
  fi
fi

echo ""
echo "=================================================================="
echo "  TLS-фолбэк теперь под настоящим доменом ${DOMAIN}"
echo "  Сертификат: ${CERT_DIR}/fullchain.pem (продлевается автоматически)"
echo "  Проверка вручную:"
echo "    echo | openssl s_client -connect ${DOMAIN}:8443 \\"
echo "      -servername ${DOMAIN} 2>/dev/null | openssl x509 -noout -issuer -dates"
echo "=================================================================="
