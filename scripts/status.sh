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

echo "[автообновление]"
if systemctl cat astravpn-autoupdate.timer >/dev/null 2>&1; then
  if systemctl is-active --quiet astravpn-autoupdate.timer; then
    TIMER_LINE="$(systemctl list-timers astravpn-autoupdate.timer --no-pager 2>/dev/null | sed -n '2p')"
    ok "таймер включён"
    [[ -n "${TIMER_LINE}" ]] && echo "      следующая проверка: $(echo "${TIMER_LINE}" | awk '{print $1, $2, $3}')"
  else
    warn "таймер установлен, но выключен"
    echo "      → sudo systemctl enable --now astravpn-autoupdate.timer"
  fi

  STATE_FILE="${INSTALL_DIR}/data/autoupdate.state"
  if [[ -f "${STATE_FILE}" ]]; then
    RESULT="$(sed -nE 's/^result=(.*)$/\1/p' "${STATE_FILE}" | head -n1)"
    WHEN="$(sed -nE 's/^timestamp=(.*)$/\1/p' "${STATE_FILE}" | head -n1)"
    COMMIT="$(sed -nE 's/^commit=(.*)$/\1/p' "${STATE_FILE}" | head -n1)"
    TRIED_COMMIT="$(sed -nE 's/^tried_commit=(.*)$/\1/p' "${STATE_FILE}" | head -n1)"
    EXPECTED_COMMIT="$(sed -nE 's/^expected_commit=(.*)$/\1/p' "${STATE_FILE}" | head -n1)"
    APK_PUBLISH="$(sed -nE 's/^apk_publish=(.*)$/\1/p' "${STATE_FILE}" | head -n1)"
    PRICING_STATE="$(sed -nE 's/^pricing=(.*)$/\1/p' "${STATE_FILE}" | head -n1)"
    BOT_STATE="$(sed -nE 's/^bot=(.*)$/\1/p' "${STATE_FILE}" | head -n1)"
    case "${RESULT}" in
      ok|ok-with-warnings)
        if [[ "${RESULT}" == "ok" ]]; then
          ok "последняя проверка ${WHEN}: обновлено до ${COMMIT:0:8}"
        else
          warn "последняя проверка ${WHEN}: сервер обновлён до ${COMMIT:0:8}, но есть предупреждения"
        fi
        [[ "${APK_PUBLISH}" != "warning" ]] || warn "APK не прошли публикационный health-check; проверьте /tmp/astravpn-publish.log"
        case "${PRICING_STATE}" in
          verified) ok "тарифный API подтверждает целевые цены и скидки" ;;
          admin-change-preserved) warn "цены отличаются от целевых: изменения админ-панели сохранены; целевую сетку можно вернуть командой sudo ${INSTALL_DIR}/scripts/ensure-billing-pricing.sh --force" ;;
          warning|helper-missing) warn "тарифное API не подтверждено; проверьте ensure-billing-pricing.sh --check" ;;
          *) echo "      тарифное API: ${PRICING_STATE:-не проверено}" ;;
        esac
        case "${BOT_STATE}" in
          restarted) ok "Telegram-бот пересобран, перезапущен и загрузил тарифы из API" ;;
          stopped-preserved) warn "Telegram-бот остановлен; его состояние сохранено" ;;
          restarted-server-stopped) warn "бот перезапущен, но серверная служба была остановлена; API-тарифы не проверялись" ;;
          not-installed) echo "      Telegram-бот не установлен" ;;
          *) echo "      Telegram-бот: ${BOT_STATE:-не проверен}" ;;
        esac
        ;;
      up-to-date)              ok "последняя проверка ${WHEN}: обновлений не было" ;;
      updated-service-stopped) warn "последняя проверка ${WHEN}: обновлены бинарники, серверная служба оставлена остановленной; bot=${BOT_STATE:-?}" ;;
      release-skipped-service-stopped) warn "последний релиз не опубликован: VPS остановлен, служба не запускалась" ;;
      release-awaiting-ci)      warn "обновление сервера отложено до успешной CI-сборки Android APK (${TRIED_COMMIT:0:8})" ;;
      release-superseded)        warn "CI-деплой ${EXPECTED_COMMIT:0:8} отменён: ветка уже на ${COMMIT:0:8}; ожидайте новый запуск" ;;
      build-failed|bot-build-failed|bot-binary-unusable) warn "последняя проверка ${WHEN}: сборка сервера или Telegram-бота не прошла — рабочие бинарники не заменены" ;;
      binary-unusable)         warn "последняя проверка ${WHEN}: собранный бинарник не запускается — откат" ;;
      rolled-back|unit-update-failed-rolled-back|install-failed-rolled-back|apk-deploy-failed-rolled-back|bot-unit-update-failed-rolled-back|bot-install-failed-rolled-back|bot-restart-failed-rolled-back)
        warn "последняя проверка ${WHEN}: релиз не прошёл health-check, выполнен ОТКАТ на ${COMMIT:0:8}"
        ;;
      rollback-failed|unit-update-failed-rollback-failed|install-failed-rollback-failed|apk-deploy-failed-rollback-failed|bot-unit-update-failed-rollback-failed|bot-install-failed-rollback-failed|bot-restart-failed-rollback-failed)
        warn "последняя проверка ${WHEN}: КРИТИЧНО — откат не подтвердился, нужен ручной разбор"
        ;;
      *)                       echo "      последняя проверка: ${RESULT:-?} (${WHEN:-?})" ;;
    esac
  else
    echo "      проверок ещё не было"
  fi
else
  warn "автообновление не установлено"
  echo "      → sudo ./scripts/install-autoupdate.sh"
fi
echo

echo "[последние строки лога]"
journalctl -u "${UNIT}" -n 6 --no-pager -o cat 2>/dev/null | sed 's/^/      /' || warn "лог недоступен"
echo
echo "=========================================================="
