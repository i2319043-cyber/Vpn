#!/usr/bin/env bash
set -euo pipefail

# ==============================================================================
# AstraVPN — автообновление сервера (запускается таймером systemd)
#
#   sudo ./scripts/auto-update.sh            # проверить и обновиться, если вышло новое
#   sudo ./scripts/auto-update.sh --check    # только сказать, есть ли обновление
#   sudo ./scripts/auto-update.sh --force    # пересобрать даже на том же коммите
#   sudo ./scripts/auto-update.sh --force --require-apk --branch main --expected-commit <SHA> --apk-dir /tmp/release
#
# CI использует --require-apk: если новый сервер, публичная раздача APK или API-проверка
# не проходят, возвращаются предыдущие бинарник, systemd unit, код и APK.
# Таймер: astravpn-autoupdate.timer (см. deploy/), раз в сутки + при загрузке.
# Отключить:  sudo systemctl disable --now astravpn-autoupdate.timer
#
# ЧТО ЗДЕСЬ ГЛАВНОЕ — БЕЗОПАСНОСТЬ. Автообновление VPN-сервера, сделанное наивно,
# рвёт соединения и оставляет сервер с нерабочей сборкой. Поэтому:
#
#   • пересборка идёт в ОТДЕЛЬНЫЙ каталог, рабочее дерево не трогается до успеха;
#   • если сборка не удалась — ничего не перезапускается, старый бинарник остаётся;
#   • точки отката: коммит и бинарник сохраняются, откат — одна команда;
#   • если служба была ОСТАНОВЛЕНА (ты платишь почасово и выключил сервер) —
#     бинарник обновится, но служба НЕ поднимется сама;
#   • после рестарта проверяется, что панель отвечает; если нет — откат;
#   • Telegram-бот собирается и (если был активен) перезапускается вместе с API-тарифами;
#     при неудаче откатываются оба бинарника;
#   • одновременно может работать только один экземпляр (flock);
#   • всё пишется в журнал, состояние видно в ./scripts/status.sh.
# ==============================================================================

INSTALL_DIR="${ASTRAVPN_DIR:-/opt/astravpn}"
CURRENT_BRANCH="$(git -C "${INSTALL_DIR}" symbolic-ref --quiet --short HEAD 2>/dev/null || true)"
BRANCH="${ASTRAVPN_BRANCH:-${CURRENT_BRANCH:-arena/782dbd1d-vpn}}"
SERVICE="astravpn-server.service"
BOT_SERVICE="astravpn-bot.service"
STAGE_DIR="${INSTALL_DIR}/.autoupdate"
STATE_FILE="${INSTALL_DIR}/data/autoupdate.state"
LOG_TAG="astravpn-autoupdate"

MODE="apply"
REQUIRE_APK=0
EXPECTED_COMMIT=""
APK_DIR=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --check) MODE="check"; shift ;;
    --force) MODE="force"; shift ;;
    --require-apk) REQUIRE_APK=1; shift ;;
    --apk-dir)
      [[ $# -ge 2 && -n "$2" ]] || { echo "После --apk-dir укажите каталог с двумя Commercial APK"; exit 2; }
      APK_DIR="$2"
      shift 2
      ;;
    --branch)
      [[ $# -ge 2 && -n "$2" ]] || { echo "После --branch укажите имя ветки"; exit 2; }
      BRANCH="$2"
      shift 2
      ;;
    --expected-commit)
      [[ $# -ge 2 && -n "$2" ]] || { echo "После --expected-commit укажите полный commit SHA"; exit 2; }
      EXPECTED_COMMIT="$2"
      shift 2
      ;;
    -h|--help) sed -n '2,35p' "$0"; exit 0 ;;
    *) echo "Неизвестный аргумент: $1"; exit 2 ;;
  esac
done
if ! git check-ref-format --branch "$BRANCH" >/dev/null 2>&1; then
  echo "Недопустимое имя ветки: ${BRANCH}"
  exit 2
fi
if [[ -n "${EXPECTED_COMMIT}" && ! "${EXPECTED_COMMIT}" =~ ^[a-fA-F0-9]{40}$ ]]; then
  echo "--expected-commit должен быть полным 40-символьным Git SHA"
  exit 2
fi
if [[ -n "${EXPECTED_COMMIT}" && "${MODE}" == "check" ]]; then
  echo "--expected-commit нельзя использовать вместе с --check"
  exit 2
fi
if [[ "${REQUIRE_APK}" == "1" && "${MODE}" == "check" ]]; then
  echo "--require-apk нельзя использовать вместе с --check"
  exit 2
fi
if [[ -n "${APK_DIR}" && "${APK_DIR}" != /* ]]; then
  echo "--apk-dir должен быть абсолютным путём"
  exit 2
fi
if [[ -n "${APK_DIR}" && "${REQUIRE_APK}" != "1" ]]; then
  echo "--apk-dir требует --require-apk"
  exit 2
fi

if [[ "${EUID}" -ne 0 ]]; then
  echo "Запустите от root: sudo $0"
  exit 1
fi
if [[ -n "${APK_DIR}" ]]; then
  for apk in AstraVPN-Commercial.apk AstraVPN-Admin-Commercial.apk; do
    apk_path="${APK_DIR}/${apk}"
    if [[ ! -f "${apk_path}" || "$(wc -c < "${apk_path}" | tr -d '[:space:]')" -lt 1000000 ]] ||
       [[ "$(head -c 2 "${apk_path}" 2>/dev/null || true)" != "PK" ]]; then
      echo "Некорректный staged APK: ${apk_path}"
      exit 2
    fi
  done
fi

log()  { echo "[$(date -u +%H:%M:%S)] $*"; }
say()  { log "$*"; logger -t "${LOG_TAG}" "$*" 2>/dev/null || true; }

# Только один экземпляр за раз: таймер мог сработать во время ручного прогона.
exec 9>/var/lock/astravpn-autoupdate.lock
if ! flock -n 9; then
  log "уже выполняется другой экземпляр — выходим"
  exit 0
fi

cd "${INSTALL_DIR}"

# Каталог для бинарника создаём ДО переключения коммитов.
# Этот скрипт переписывает сам себя: git checkout подменяет scripts/*.sh на диске,
# а bash продолжает читать уже открытый старый файл. Значит всё, что должно
# существовать, надо создать до checkout — иначе «исправленный» скрипт не сработает
# до следующего запуска, и это выглядит как мистика.
mkdir -p "${INSTALL_DIR}/bin"

if [[ ! -d .git ]]; then
  say "ОШИБКА: ${INSTALL_DIR} не git-репозиторий — автообновление невозможно"
  exit 3
fi

# ---------------------------------------------------------------- есть ли новое
say "[1/6] Проверка обновлений (ветка ${BRANCH})..."
if ! git fetch --quiet origin "+refs/heads/${BRANCH}:refs/remotes/origin/${BRANCH}" 2>/dev/null; then
  say "ОШИБКА: не удалось получить данные из GitHub (сеть?) — повторим в следующий раз"
  exit 0
fi

LOCAL_SHA="$(git rev-parse HEAD)"
REMOTE_SHA="$(git rev-parse "origin/${BRANCH}")"
if [[ -n "${EXPECTED_COMMIT}" && "${REMOTE_SHA}" != "${EXPECTED_COMMIT}" ]]; then
  say "ОТЛОЖЕНО: CI собрала ${EXPECTED_COMMIT:0:8}, а ${BRANCH} уже указывает на ${REMOTE_SHA:0:8}."
  mkdir -p "$(dirname "${STATE_FILE}")"
  printf 'timestamp=%s\nresult=release-superseded\ncommit=%s\nexpected_commit=%s\n' \
    "$(date -u +%FT%TZ)" "${REMOTE_SHA}" "${EXPECTED_COMMIT}" > "${STATE_FILE}"
  exit 10
fi

if [[ "${LOCAL_SHA}" == "${REMOTE_SHA}" && "${MODE}" != "force" ]]; then
  say "обновлений нет (${LOCAL_SHA:0:8})"
  mkdir -p "$(dirname "${STATE_FILE}")"
  printf 'timestamp=%s\nresult=up-to-date\ncommit=%s\n' "$(date -u +%FT%TZ)" "${LOCAL_SHA}" > "${STATE_FILE}"
  exit 0
fi

NEW_COMMITS="$(git log --oneline "${LOCAL_SHA}..${REMOTE_SHA}" 2>/dev/null | head -n 10 || true)"
say "есть обновление: ${LOCAL_SHA:0:8} -> ${REMOTE_SHA:0:8}"
if [[ -n "${NEW_COMMITS}" ]]; then
  printf '%s\n' "${NEW_COMMITS}" | sed 's/^/        /'
fi

if [[ "${MODE}" == "check" ]]; then
  log "режим --check: обновление есть, ничего не меняем"
  exit 0
fi

# The scheduled updater must not move the server to an Android source/version change
# before CI has built and published the matching APKs. The release workflow passes
# --require-apk and the exact artifact directory; ordinary timer runs wait for it.
if [[ "${REQUIRE_APK}" != "1" && -z "${APK_DIR}" ]] &&
   ! git diff --quiet "${LOCAL_SHA}" "${REMOTE_SHA}" -- apps/android-client internal/store/store.go; then
  say "ОТЛОЖЕНО: изменён Android-клиент — жду успешную CI-сборку и публикацию APK."
  mkdir -p "$(dirname "${STATE_FILE}")"
  printf 'timestamp=%s\nresult=release-awaiting-ci\ncommit=%s\ntried_commit=%s\n' \
    "$(date -u +%FT%TZ)" "${LOCAL_SHA}" "${REMOTE_SHA}" > "${STATE_FILE}"
  exit 9
fi

# ---------------------------------------------------------------- были ли локальные правки
# Правки в рабочем дереве — признак ручного вмешательства (подкрученный конфиг, отладка).
# Молча их выбрасывать нельзя: сохраняем в stash и говорим об этом.
STASHED=0
if [[ -n "$(git status --porcelain --untracked-files=no)" ]]; then
  say "[2/6] локальные правки -> git stash (вернуть: git stash list / git stash pop)"
  git stash push -u -m "auto-update $(date -u +%FT%TZ)" >/dev/null || true
  STASHED=1
else
  say "[2/6] локальных правок нет"
fi

# ---------------------------------------------------------------- точка отката
say "[3/6] Точка отката..."
BIN="${INSTALL_DIR}/bin/vpn-server"
BACKUP_DIR="${INSTALL_DIR}/data/backups"
mkdir -p "${BACKUP_DIR}"
PREV_COMMIT="$(git rev-parse HEAD)"
PREV_SUBJECT="$(git log -1 --pretty=%s | cut -c1-80)"
PREV_UNIT_FILE="${BACKUP_DIR}/${SERVICE}.prev"
PREV_UNIT_EXISTS=0
if [[ -f "/etc/systemd/system/${SERVICE}" ]]; then
  cp -p "/etc/systemd/system/${SERVICE}" "${PREV_UNIT_FILE}"
  PREV_UNIT_EXISTS=1
fi
if [[ -f "${BIN}" ]]; then
  cp -f "${BIN}" "${BACKUP_DIR}/vpn-server.prev"
  say "    бинарник сохранён: ${BACKUP_DIR}/vpn-server.prev"
fi
BOT_BIN="${INSTALL_DIR}/bin/telegram-bot"
BOT_BACKUP="${BACKUP_DIR}/telegram-bot.prev"
BOT_UNIT_FILE="/etc/systemd/system/${BOT_SERVICE}"
BOT_PREV_UNIT_FILE="${BACKUP_DIR}/${BOT_SERVICE}.prev"
BOT_PREV_EXISTS=0
BOT_UNIT_PREV_EXISTS=0
BOT_WAS_ACTIVE=0
if systemctl is-active --quiet "${BOT_SERVICE}"; then
  BOT_WAS_ACTIVE=1
fi
if [[ -f "${BOT_BIN}" ]]; then
  cp -f "${BOT_BIN}" "${BOT_BACKUP}"
  BOT_PREV_EXISTS=1
  say "    бинарник Telegram-бота сохранён: ${BOT_BACKUP}"
fi
if [[ -f "${BOT_UNIT_FILE}" ]]; then
  cp -p "${BOT_UNIT_FILE}" "${BOT_PREV_UNIT_FILE}"
  BOT_UNIT_PREV_EXISTS=1
fi
say "    коммит для отката: ${PREV_COMMIT:0:8} (${PREV_SUBJECT})"

rollback_deployment() {
  local reason="$1" rollback_ok=1
  say "ОТКАТ: ${reason} — возвращаю ${PREV_COMMIT:0:8}"
  systemctl stop "${SERVICE}" 2>/dev/null || true
  if [[ "${BOT_WAS_ACTIVE}" == "1" ]]; then
    systemctl stop "${BOT_SERVICE}" 2>/dev/null || true
  fi

  if [[ -f "${BACKUP_DIR}/vpn-server.prev" ]]; then
    if cp -f "${BACKUP_DIR}/vpn-server.prev" "${BIN}" && chmod 755 "${BIN}"; then
      :
    else
      say "КРИТИЧНО: не удалось восстановить предыдущий бинарник"
      rollback_ok=0
    fi
  else
    say "КРИТИЧНО: резервный бинарник не найден"
    rollback_ok=0
  fi

  if [[ "${BOT_PREV_EXISTS}" == "1" ]]; then
    if cp -f "${BOT_BACKUP}" "${BOT_BIN}" && chmod 755 "${BOT_BIN}"; then
      say "    восстановлен предыдущий бинарник Telegram-бота"
    else
      say "КРИТИЧНО: не удалось восстановить предыдущий бинарник Telegram-бота"
      rollback_ok=0
    fi
  elif [[ -n "${BOT_BIN}" ]]; then
    rm -f "${BOT_BIN}" || rollback_ok=0
  fi

  if [[ "${BOT_UNIT_PREV_EXISTS}" == "1" ]]; then
    if ! install -m 644 "${BOT_PREV_UNIT_FILE}" "${BOT_UNIT_FILE}"; then
      say "КРИТИЧНО: не удалось восстановить systemd unit Telegram-бота"
      rollback_ok=0
    fi
  elif [[ -n "${BOT_UNIT_FILE}" ]]; then
    rm -f "${BOT_UNIT_FILE}" || rollback_ok=0
  fi

  if [[ "${PREV_UNIT_EXISTS}" == "1" ]]; then
    if ! install -m 644 "${PREV_UNIT_FILE}" "/etc/systemd/system/${SERVICE}"; then
      say "КРИТИЧНО: не удалось восстановить systemd unit"
      rollback_ok=0
    fi
  else
    rm -f "/etc/systemd/system/${SERVICE}"
  fi
  systemctl daemon-reload 2>/dev/null || rollback_ok=0
  git checkout -q -B "${BRANCH}" "${PREV_COMMIT}" 2>/dev/null || rollback_ok=0
  if [[ "${WAS_ACTIVE:-0}" == "1" ]]; then
    systemctl start "${SERVICE}" 2>/dev/null || rollback_ok=0
  fi
  if [[ "${BOT_WAS_ACTIVE}" == "1" ]]; then
    systemctl start "${BOT_SERVICE}" 2>/dev/null || rollback_ok=0
    systemctl is-active --quiet "${BOT_SERVICE}" || rollback_ok=0
  fi

  if [[ "${WAS_ACTIVE:-0}" != "1" ]]; then
    if [[ "${rollback_ok}" == "1" ]]; then
      say "откат выполнен; службы оставлены в прежнем остановленном состоянии"
      return 0
    fi
    say "КРИТИЧНО: часть отката не удалась, хотя серверная служба была остановлена"
    return 1
  fi

  local healthy=0 expected_code actual_code update_json
  expected_code="$(sed -nE 's/^[[:space:]]*CurrentAndroidVersionCode[[:space:]]*=[[:space:]]*([0-9]+).*$/\1/p' \
    "${INSTALL_DIR}/internal/store/store.go" 2>/dev/null | head -n1)"
  for _ in $(seq 1 15); do
    sleep 2
    if curl -fsS --max-time 4 http://127.0.0.1:8080/api/auth/status >/dev/null 2>&1; then
      update_json="$(curl -fsS --max-time 4 http://127.0.0.1:8080/api/client/v1/app-update 2>/dev/null || true)"
      actual_code="$(printf '%s' "${update_json}" | sed -nE 's/.*\"latest_version_code\"[[:space:]]*:[[:space:]]*([0-9]+).*/\1/p')"
      if [[ -z "${expected_code}" || "${actual_code}" == "${expected_code}" ]]; then
        healthy=1
        break
      fi
    fi
  done
  if [[ "${healthy}" == "1" && "${rollback_ok}" == "1" ]]; then
    say "откат выполнен, панель снова отвечает на ${PREV_COMMIT:0:8}"
    return 0
  fi
  say "КРИТИЧНО: откат не подтвердился — нужен ручной разбор: journalctl -u ${SERVICE} -n 40 --no-pager"
  return 1
}

# ---------------------------------------------------------------- сборка в стороне
say "[4/6] Переключение на ${REMOTE_SHA:0:8} и сборка..."
if ! git checkout -q -B "${BRANCH}" "origin/${BRANCH}" 2>/dev/null; then
  say "ОШИБКА: не удалось переключиться на origin/${BRANCH} — остаёмся на старой версии"
  git checkout -q -B "${BRANCH}" "${PREV_COMMIT}" 2>/dev/null || true
  exit 4
fi

# Чиним права: git не хранит бит исполнения, и после обновления скрипты могут не запуститься.
chmod +x "${INSTALL_DIR}/scripts/"*.sh 2>/dev/null || true

rm -rf "${STAGE_DIR}"
mkdir -p "${STAGE_DIR}"
BUILD_OK=0
if CGO_ENABLED=1 go build -trimpath -ldflags="-s -w" \
     -o "${STAGE_DIR}/vpn-server" ./cmd/vpn-server > "${STAGE_DIR}/build.log" 2>&1; then
  BUILD_OK=1
  say "    [✓] собрано"
else
  say "ОШИБКА: сборка не удалась. Старая версия продолжает работать."
  tail -n 15 "${STAGE_DIR}/build.log" | sed 's/^/        /' | tee -a "${STAGE_DIR}/build.log" >/dev/null
  tail -n 8 "${STAGE_DIR}/build.log" | sed 's/^/        /'
  git checkout -q -B "${BRANCH}" "${PREV_COMMIT}" 2>/dev/null || true
  mkdir -p "$(dirname "${STATE_FILE}")"
  printf 'timestamp=%s\nresult=build-failed\ntried_commit=%s\nkept_commit=%s\n' \
    "$(date -u +%FT%TZ)" "${REMOTE_SHA}" "${PREV_COMMIT}" > "${STATE_FILE}"
  exit 5
fi

if CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" \
     -o "${STAGE_DIR}/telegram-bot" ./cmd/telegram-bot > "${STAGE_DIR}/bot-build.log" 2>&1; then
  say "    [✓] Telegram-бот собран"
else
  say "ОШИБКА: сборка Telegram-бота не удалась. Старая версия продолжает работать."
  tail -n 8 "${STAGE_DIR}/bot-build.log" | sed 's/^/        /'
  git checkout -q -B "${BRANCH}" "${PREV_COMMIT}" 2>/dev/null || true
  mkdir -p "$(dirname "${STATE_FILE}")"
  printf 'timestamp=%s\nresult=bot-build-failed\ntried_commit=%s\nkept_commit=%s\n' \
    "$(date -u +%FT%TZ)" "${REMOTE_SHA}" "${PREV_COMMIT}" > "${STATE_FILE}"
  exit 5
fi
if ! "${STAGE_DIR}/telegram-bot" --help >/dev/null 2>&1; then
  say "ОШИБКА: собранный Telegram-бот не проходит запуск (--help). Старая версия продолжает работать."
  git checkout -q -B "${BRANCH}" "${PREV_COMMIT}" 2>/dev/null || true
  mkdir -p "$(dirname "${STATE_FILE}")"
  printf 'timestamp=%s\nresult=bot-binary-unusable\ntried_commit=%s\nkept_commit=%s\n' \
    "$(date -u +%FT%TZ)" "${REMOTE_SHA}" "${PREV_COMMIT}" > "${STATE_FILE}"
  exit 5
fi

# Дымовой тест собранных бинарников выполняется ДО подмены рабочих файлов.
# --help не открывает портов и не трогает базу.
if ! "${STAGE_DIR}/vpn-server" --help >/dev/null 2>&1; then
  say "ОШИБКА: собранный бинарник не запускается (--help не сработал). Откатываюсь."
  git checkout -q -B "${BRANCH}" "${PREV_COMMIT}" 2>/dev/null || true
  mkdir -p "$(dirname "${STATE_FILE}")"
  printf 'timestamp=%s\nresult=binary-unusable\ncommit=%s\n' \
    "$(date -u +%FT%TZ)" "${PREV_COMMIT}" > "${STATE_FILE}"
  exit 5
fi
say "    [✓] бинарник запускается"

restart_bot_service() {
  local verify_pricing="${1:-0}" start_time bot_pid bot_log
  start_time="$(date -u +%FT%TZ)"
  systemctl restart "${BOT_SERVICE}" || return 1
  for _ in $(seq 1 20); do
    if systemctl is-active --quiet "${BOT_SERVICE}"; then
      if [[ "${verify_pricing}" != "1" ]]; then
        return 0
      fi
      bot_pid="$(systemctl show -p MainPID --value "${BOT_SERVICE}" 2>/dev/null || true)"
      if [[ "${bot_pid}" =~ ^[1-9][0-9]*$ ]]; then
        bot_log="$(journalctl -u "${BOT_SERVICE}" --since "${start_time}" --no-pager -o cat 2>/dev/null || true)"
        if printf '%s' "${bot_log}" | grep -Fq "Billing plans refreshed by pid=${bot_pid} from Control Plane"; then
          if [[ "${PRICING_STATE}" != "verified" ]] || {
            printf '%s' "${bot_log}" | grep -Fq '190 RUB/100 Stars/2.20 USDT' &&
            printf '%s' "${bot_log}" | grep -Fq '456 RUB/240 Stars/5.28 USDT' &&
            printf '%s' "${bot_log}" | grep -Fq '1596 RUB/840 Stars/18.48 USDT'
          }; then
            return 0
          fi
        fi
      fi
    fi
    sleep 2
  done
  return 1
}

# ---------------------------------------------------------------- подмена бинарника
say "[5/6] Установка бинарника..."
WAS_ACTIVE=0
if systemctl is-active --quiet "${SERVICE}"; then
  WAS_ACTIVE=1
fi

if [[ "${WAS_ACTIVE}" == "0" && "${REQUIRE_APK}" == "1" ]]; then
  # A release deployment must not advertise a new version while the VPS is intentionally
  # offline (for example, on a stopped hourly-billed instance). Preserve the stopped state.
  say "ОШИБКА: служба остановлена — автоматический релиз не будет её запускать."
  git checkout -q -B "${BRANCH}" "${PREV_COMMIT}" 2>/dev/null || true
  mkdir -p "$(dirname "${STATE_FILE}")"
  printf 'timestamp=%s\nresult=release-skipped-service-stopped\ncommit=%s\n' \
    "$(date -u +%FT%TZ)" "${PREV_COMMIT}" > "${STATE_FILE}"
  exit 7
fi

# Unit-файл мог измениться (новые Environment=, флаги). The old unit was snapshotted
# before the branch switch so the rollback restores the actual running configuration.
if [[ -f ./deploy/astravpn-server.service ]] && \
   ! cmp -s ./deploy/astravpn-server.service "/etc/systemd/system/${SERVICE}"; then
  say "    обновляю unit-файл службы"
  if ! install -m 644 ./deploy/astravpn-server.service "/etc/systemd/system/${SERVICE}" ||
     ! systemctl daemon-reload; then
    if rollback_deployment "не удалось установить новый systemd unit"; then
      RESULT="unit-update-failed-rolled-back"
      EXIT_CODE=6
    else
      RESULT="unit-update-failed-rollback-failed"
      EXIT_CODE=8
    fi
    mkdir -p "$(dirname "${STATE_FILE}")"
    printf 'timestamp=%s\nresult=%s\ncommit=%s\ntried_commit=%s\n' \
      "$(date -u +%FT%TZ)" "${RESULT}" "${PREV_COMMIT}" "${REMOTE_SHA}" > "${STATE_FILE}"
    exit "${EXIT_CODE}"
  fi
fi

if [[ "${BOT_UNIT_PREV_EXISTS}" == "1" && -f ./deploy/astravpn-bot.service ]] && \
   ! cmp -s ./deploy/astravpn-bot.service "${BOT_UNIT_FILE}"; then
  say "    обновляю unit-файл Telegram-бота"
  if ! install -m 644 ./deploy/astravpn-bot.service "${BOT_UNIT_FILE}" ||
     ! systemctl daemon-reload; then
    if rollback_deployment "не удалось установить systemd unit Telegram-бота"; then
      RESULT="bot-unit-update-failed-rolled-back"
      EXIT_CODE=6
    else
      RESULT="bot-unit-update-failed-rollback-failed"
      EXIT_CODE=8
    fi
    mkdir -p "$(dirname "${STATE_FILE}")"
    printf 'timestamp=%s\nresult=%s\ncommit=%s\ntried_commit=%s\n' \
      "$(date -u +%FT%TZ)" "${RESULT}" "${PREV_COMMIT}" "${REMOTE_SHA}" > "${STATE_FILE}"
    exit "${EXIT_CODE}"
  fi
fi

mkdir -p "$(dirname "${BIN}")"
if ! mv -f "${STAGE_DIR}/vpn-server" "${BIN}" || ! chmod 755 "${BIN}"; then
  if rollback_deployment "не удалось установить новый бинарник"; then
    RESULT="install-failed-rolled-back"
    EXIT_CODE=6
  else
    RESULT="install-failed-rollback-failed"
    EXIT_CODE=8
  fi
  mkdir -p "$(dirname "${STATE_FILE}")"
  printf 'timestamp=%s\nresult=%s\ncommit=%s\ntried_commit=%s\n' \
    "$(date -u +%FT%TZ)" "${RESULT}" "${PREV_COMMIT}" "${REMOTE_SHA}" > "${STATE_FILE}"
  exit "${EXIT_CODE}"
fi

mkdir -p "$(dirname "${BOT_BIN}")"
if ! mv -f "${STAGE_DIR}/telegram-bot" "${BOT_BIN}" || ! chmod 755 "${BOT_BIN}"; then
  if rollback_deployment "не удалось установить новый бинарник Telegram-бота"; then
    RESULT="bot-install-failed-rolled-back"
    EXIT_CODE=6
  else
    RESULT="bot-install-failed-rollback-failed"
    EXIT_CODE=8
  fi
  mkdir -p "$(dirname "${STATE_FILE}")"
  printf 'timestamp=%s\nresult=%s\ncommit=%s\ntried_commit=%s\n' \
    "$(date -u +%FT%TZ)" "${RESULT}" "${PREV_COMMIT}" "${REMOTE_SHA}" > "${STATE_FILE}"
  exit "${EXIT_CODE}"
fi
say "    [✓] бинарник Telegram-бота установлен"

if [[ "${WAS_ACTIVE}" -eq 0 ]]; then
  # Preserve the operator's stopped state. If the bot itself was running, restart it so
  # the process also switches to the new binary; it will keep retrying the unavailable API.
  BOT_STATE="not-installed"
  if [[ "${BOT_UNIT_PREV_EXISTS}" == "1" || "${BOT_WAS_ACTIVE}" == "1" ]]; then
    BOT_STATE="stopped-preserved"
  fi
  if [[ "${BOT_WAS_ACTIVE}" == "1" ]]; then
    if restart_bot_service; then
      BOT_STATE="restarted-server-stopped"
      say "    [✓] Telegram-бот перезапущен; серверная служба оставлена остановленной"
    else
      if rollback_deployment "Telegram-бот не запустился при остановленной серверной службе"; then
        RESULT="bot-restart-failed-rolled-back"
        EXIT_CODE=6
      else
        RESULT="bot-restart-failed-rollback-failed"
        EXIT_CODE=8
      fi
      mkdir -p "$(dirname "${STATE_FILE}")"
      printf 'timestamp=%s\nresult=%s\ncommit=%s\ntried_commit=%s\n' \
        "$(date -u +%FT%TZ)" "${RESULT}" "${PREV_COMMIT}" "${REMOTE_SHA}" > "${STATE_FILE}"
      exit "${EXIT_CODE}"
    fi
  fi
  say "    серверная служба была остановлена — обновлены бинарники, сервер не запускал"
  say "    для запуска: systemctl start ${SERVICE}"
  mkdir -p "$(dirname "${STATE_FILE}")"
  printf 'timestamp=%s\nresult=updated-service-stopped\ncommit=%s\nwas_commit=%s\nbot=%s\n' \
    "$(date -u +%FT%TZ)" "${REMOTE_SHA}" "${PREV_COMMIT}" "${BOT_STATE}" > "${STATE_FILE}"
  exit 0
fi

say "    перезапуск службы (активные соединения оборвутся)..."
PANEL_OK=0
if systemctl restart "${SERVICE}"; then
  for _ in $(seq 1 25); do
    sleep 2
    if curl -fsS --max-time 4 http://127.0.0.1:8080/api/auth/status >/dev/null 2>&1; then
      PANEL_OK=1
      break
    fi
  done
else
  say "ОШИБКА: systemctl restart завершился с ошибкой"
fi

EXPECTED_ANDROID_CODE="$(sed -nE 's/^[[:space:]]*CurrentAndroidVersionCode[[:space:]]*=[[:space:]]*([0-9]+).*$/\1/p' \
  "${INSTALL_DIR}/internal/store/store.go" 2>/dev/null | head -n1)"
ADVERTISED=""
if [[ "${PANEL_OK}" == "1" ]]; then
  ADVERTISED_JSON="$(curl -fsS --max-time 8 http://127.0.0.1:8080/api/client/v1/app-update 2>/dev/null || true)"
  ADVERTISED="$(printf '%s' "${ADVERTISED_JSON}" | sed -nE 's/.*"latest_version_code"[[:space:]]*:[[:space:]]*([0-9]+).*/\1/p')"
  if [[ -n "${EXPECTED_ANDROID_CODE}" && "${ADVERTISED}" != "${EXPECTED_ANDROID_CODE}" ]]; then
    say "ОШИБКА: панель объявляет versionCode ${ADVERTISED:-?}, ожидался ${EXPECTED_ANDROID_CODE}"
    PANEL_OK=0
  fi
fi

# The one-time pricing migration checks the persisted API values before the bot restarts.
# Its marker preserves later intentional edits made from the Admin Panel.
PRICING_STATE="not-checked"
if [[ "${PANEL_OK}" == "1" && -x "${INSTALL_DIR}/scripts/ensure-billing-pricing.sh" ]]; then
  if ASTRAVPN_DIR="${INSTALL_DIR}" "${INSTALL_DIR}/scripts/ensure-billing-pricing.sh"; then
    PRICING_STATE="verified"
  else
    PRICING_RC=$?
    if [[ "${PRICING_RC}" == "10" ]]; then
      PRICING_STATE="admin-change-preserved"
      say "    [!] в админ-панели уже меняли тарифы после первичной настройки — оставил эти цены без изменений"
    else
      PRICING_STATE="warning"
      say "    [!] тарифное API не удалось привести/проверить; см. запуск ensure-billing-pricing.sh --check"
    fi
  fi
elif [[ "${PANEL_OK}" == "1" ]]; then
  PRICING_STATE="helper-missing"
  say "    [!] ensure-billing-pricing.sh отсутствует — тарифное API отдельно не проверено"
fi

BOT_STATE="not-installed"
if [[ "${BOT_UNIT_PREV_EXISTS}" == "1" || "${BOT_WAS_ACTIVE}" == "1" ]]; then
  BOT_STATE="stopped-preserved"
fi
if [[ "${PANEL_OK}" == "1" && "${BOT_WAS_ACTIVE}" == "1" ]]; then
  say "    перезапуск Telegram-бота для обновления тарифного меню..."
  if ! restart_bot_service 1; then
    if rollback_deployment "Telegram-бот не запустился или не подтвердил тарифы из API"; then
      RESULT="bot-restart-failed-rolled-back"
      EXIT_CODE=6
    else
      RESULT="bot-restart-failed-rollback-failed"
      EXIT_CODE=8
    fi
    mkdir -p "$(dirname "${STATE_FILE}")"
    printf 'timestamp=%s\nresult=%s\ncommit=%s\ntried_commit=%s\n' \
      "$(date -u +%FT%TZ)" "${RESULT}" "${PREV_COMMIT}" "${REMOTE_SHA}" > "${STATE_FILE}"
    exit "${EXIT_CODE}"
  fi
  BOT_STATE="restarted"
  say "    [✓] Telegram-бот перезапущен и подтвердил загрузку тарифов из API"
elif [[ "${BOT_STATE}" == "stopped-preserved" ]]; then
  say "    Telegram-бот был остановлен — сохранил его состояние, перезапуск не выполнялся"
fi

# ---------------------------------------------------------------- проверка и откат
say "[6/6] Проверка..."
if [[ "${PANEL_OK}" == "1" ]]; then
  APK_PUBLISH_OK=0
  if [[ -x "${INSTALL_DIR}/scripts/publish-apk.sh" ]]; then
    say "    публикация и health-check APK..."
    PUBLISH_ARGS=()
    if [[ -n "${APK_DIR}" ]]; then
      PUBLISH_ARGS=(--files "${APK_DIR}/AstraVPN-Commercial.apk" "${APK_DIR}/AstraVPN-Admin-Commercial.apk")
    fi
    if ASTRAVPN_DIR="${INSTALL_DIR}" "${INSTALL_DIR}/scripts/publish-apk.sh" "${PUBLISH_ARGS[@]}" >/tmp/astravpn-publish.log 2>&1; then
      APK_PUBLISH_OK=1
      say "    [✓] APK опубликованы и health-check прошёл"
    else
      say "    [!] APK не опубликованы или health-check не прошёл — вывод публикации:"
      if [[ -f /tmp/astravpn-publish.log ]]; then
        tail -n 40 /tmp/astravpn-publish.log | sed 's/^/        /'
      fi
    fi
  else
    say "    [!] scripts/publish-apk.sh отсутствует или не исполняемый"
  fi

  if [[ "${REQUIRE_APK}" == "1" && "${APK_PUBLISH_OK}" != "1" ]]; then
    if rollback_deployment "публикация APK или внешний health-check завершились ошибкой"; then
      RESULT="apk-deploy-failed-rolled-back"
      EXIT_CODE=7
    else
      RESULT="apk-deploy-failed-rollback-failed"
      EXIT_CODE=8
    fi
    mkdir -p "$(dirname "${STATE_FILE}")"
    printf 'timestamp=%s\nresult=%s\ncommit=%s\ntried_commit=%s\nadvertised=%s\n' \
      "$(date -u +%FT%TZ)" "${RESULT}" "${PREV_COMMIT}" "${REMOTE_SHA}" "${ADVERTISED:-?}" > "${STATE_FILE}"
    [[ "${STASHED}" == "1" ]] && say "ваши правки лежат в git stash"
    exit "${EXIT_CODE}"
  fi

  RESULT="ok"
  APK_STATE="verified"
  if [[ "${APK_PUBLISH_OK}" != "1" ]]; then APK_STATE="warning"; fi
  if [[ "${PRICING_STATE}" == "warning" || "${PRICING_STATE}" == "helper-missing" ]]; then
    RESULT="ok-with-warnings"
    say "[!] сервер обновлён, но тарифное API не подтверждено: pricing=${PRICING_STATE}, bot=${BOT_STATE}, APK=${APK_STATE}"
  else
    say "[✓] обновление сервера завершено: ${REMOTE_SHA:0:8}, versionCode=${ADVERTISED:-?}, pricing=${PRICING_STATE}, bot=${BOT_STATE}, APK=${APK_STATE}"
  fi
  mkdir -p "$(dirname "${STATE_FILE}")"
  printf 'timestamp=%s\nresult=%s\ncommit=%s\nwas_commit=%s\nadvertised=%s\napk_publish=%s\npricing=%s\nbot=%s\n' "$(date -u +%FT%TZ)" "${RESULT}" "${REMOTE_SHA}" "${PREV_COMMIT}" "${ADVERTISED:-?}" "${APK_STATE}" "${PRICING_STATE}" "${BOT_STATE}" > "${STATE_FILE}"
  exit 0
fi

if rollback_deployment "панель или API версии не прошли health-check после перезапуска"; then
  RESULT="rolled-back"
  EXIT_CODE=6
else
  RESULT="rollback-failed"
  EXIT_CODE=8
fi
mkdir -p "$(dirname "${STATE_FILE}")"
printf 'timestamp=%s\nresult=%s\ncommit=%s\ntried_commit=%s\n' \
  "$(date -u +%FT%TZ)" "${RESULT}" "${PREV_COMMIT}" "${REMOTE_SHA}" > "${STATE_FILE}"
[[ "${STASHED}" == "1" ]] && say "ваши правки лежат в git stash"
exit "${EXIT_CODE}"
