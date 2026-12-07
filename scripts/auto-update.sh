#!/usr/bin/env bash
set -euo pipefail

# ==============================================================================
# AstraVPN — автообновление сервера (запускается таймером systemd)
#
#   sudo ./scripts/auto-update.sh            # проверить и обновиться, если вышло новое
#   sudo ./scripts/auto-update.sh --check    # только сказать, есть ли обновление
#   sudo ./scripts/auto-update.sh --force    # пересобрать даже на том же коммите
#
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
#   • одновременно может работать только один экземпляр (flock);
#   • всё пишется в журнал, состояние видно в ./scripts/status.sh.
# ==============================================================================

INSTALL_DIR="${ASTRAVPN_DIR:-/opt/astravpn}"
BRANCH="${ASTRAVPN_BRANCH:-arena/782dbd1d-vpn}"
SERVICE="astravpn-server.service"
STAGE_DIR="${INSTALL_DIR}/.autoupdate"
STATE_FILE="${INSTALL_DIR}/data/autoupdate.state"
LOG_TAG="astravpn-autoupdate"

MODE="apply"
case "${1:-}" in
  --check) MODE="check" ;;
  --force) MODE="force" ;;
  -h|--help) sed -n '2,30p' "$0"; exit 0 ;;
  "") ;;
  *) echo "Неизвестный аргумент: $1"; exit 2 ;;
esac

if [[ "${EUID}" -ne 0 ]]; then
  echo "Запустите от root: sudo $0"
  exit 1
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
if ! git fetch --quiet origin "${BRANCH}" 2>/dev/null; then
  say "ОШИБКА: не удалось получить данные из GitHub (сеть?) — повторим в следующий раз"
  exit 0
fi

LOCAL_SHA="$(git rev-parse HEAD)"
REMOTE_SHA="$(git rev-parse "origin/${BRANCH}")"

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
if [[ -f "${BIN}" ]]; then
  cp -f "${BIN}" "${BACKUP_DIR}/vpn-server.prev"
  say "    бинарник сохранён: ${BACKUP_DIR}/vpn-server.prev"
fi
say "    коммит для отката: ${PREV_COMMIT:0:8} (${PREV_SUBJECT})"

# ---------------------------------------------------------------- сборка в стороне
say "[4/6] Переключение на ${REMOTE_SHA:0:8} и сборка..."
if ! git checkout -q -B "${BRANCH}" "origin/${BRANCH}" 2>/dev/null; then
  say "ОШИБКА: не удалось переключиться на origin/${BRANCH} — остаёмся на старой версии"
  git checkout -q "${PREV_COMMIT}" 2>/dev/null || true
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
  git checkout -q "${PREV_COMMIT}" 2>/dev/null || true
  mkdir -p "$(dirname "${STATE_FILE}")"
  printf 'timestamp=%s\nresult=build-failed\ntried_commit=%s\nkept_commit=%s\n' \
    "$(date -u +%FT%TZ)" "${REMOTE_SHA}" "${PREV_COMMIT}" > "${STATE_FILE}"
  exit 5
fi

# Дымовой тест собранного бинарника. `go build` может успеть, а бинарник — падать на
# старте (несовместимая libsqlite3, битая линковка). Ловим это ДО подмены рабочего файла:
# иначе сервер ляжет уже после рестарта, и откатываться придётся по факту простоя.
#
# --help у vpn-server возвращает 0 и печатает флаги; это единственный безопасный способ
# потрогать бинарник, не открывая портов и не трогая базу.
if ! "${STAGE_DIR}/vpn-server" --help >/dev/null 2>&1; then
  say "ОШИБКА: собранный бинарник не запускается (--help не сработал). Откатываюсь."
  git checkout -q "${PREV_COMMIT}" 2>/dev/null || true
  mkdir -p "$(dirname "${STATE_FILE}")"
  printf 'timestamp=%s\nresult=binary-unusable\ncommit=%s\n' \
    "$(date -u +%FT%TZ)" "${PREV_COMMIT}" > "${STATE_FILE}"
  exit 5
fi
say "    [✓] бинарник запускается"

# ---------------------------------------------------------------- подмена бинарника
say "[5/6] Установка бинарника..."
WAS_ACTIVE=0
if systemctl is-active --quiet "${SERVICE}"; then
  WAS_ACTIVE=1
fi

# Unit-файл мог измениться (новые Environment=, флаги).
if [[ -f ./deploy/astravpn-server.service ]] && \
   ! cmp -s ./deploy/astravpn-server.service "/etc/systemd/system/${SERVICE}"; then
  say "    обновляю unit-файл службы"
  install -m 644 ./deploy/astravpn-server.service "/etc/systemd/system/${SERVICE}"
  systemctl daemon-reload
fi

# bin/ may not exist yet on a machine where install-vps.sh never ran to completion.
mkdir -p "$(dirname "${BIN}")"
# bin/ may not exist yet: install-vps.sh is what normally creates it, and this script
# can run on a machine where the install was interrupted.
mkdir -p "$(dirname "${BIN}")"
mv -f "${STAGE_DIR}/vpn-server" "${BIN}"
chmod 755 "${BIN}"

if [[ "${WAS_ACTIVE}" -eq 0 ]]; then
  # Служба была выключена пользователем. НЕ поднимаем её: это его решение и его деньги.
  say "    служба была остановлена — бинарник обновлён, но запускать её я не буду"
  say "    поднимешь сам: systemctl start ${SERVICE}"
  mkdir -p "$(dirname "${STATE_FILE}")"
  printf 'timestamp=%s\nresult=updated-service-stopped\ncommit=%s\nwas_commit=%s\n' \
    "$(date -u +%FT%TZ)" "${REMOTE_SHA}" "${PREV_COMMIT}" > "${STATE_FILE}"
  exit 0
fi

say "    перезапуск службы (активные соединения оборвутся)..."
systemctl restart "${SERVICE}"

PANEL_OK=0
for _ in $(seq 1 25); do
  sleep 2
  if curl -fsS --max-time 4 http://127.0.0.1:8080/api/auth/status >/dev/null 2>&1; then
    PANEL_OK=1
    break
  fi
done

# ---------------------------------------------------------------- проверка и откат
say "[6/6] Проверка..."
if [[ "${PANEL_OK}" -eq 1 ]]; then
  ADVERTISED="$(curl -fsS --max-time 8 http://127.0.0.1:8080/api/client/v1/app-update 2>/dev/null |
    sed -nE 's/.*"latest_version_code":([0-9]+).*/\1/p' || true)"
  say "[✓] обновление завершено: ${REMOTE_SHA:0:8}, панель отвечает (версия клиента: ${ADVERTISED:-?})"
  mkdir -p "$(dirname "${STATE_FILE}")"
  printf 'timestamp=%s\nresult=ok\ncommit=%s\nwas_commit=%s\nadvertised=%s\n' \
    "$(date -u +%FT%TZ)" "${REMOTE_SHA}" "${PREV_COMMIT}" "${ADVERTISED:-?}" > "${STATE_FILE}"

  # APK для клиентов: опубликовать новую сборку, если CI её уже выпустил.
  # Отдельным шагом и без падения всего сценария — сервер уже обновлён и работает.
  if [[ -x "${INSTALL_DIR}/scripts/publish-apk.sh" ]]; then
    say "    публикация свежего APK с GitHub Releases..."
    if ASTRAVPN_DIR="${INSTALL_DIR}" "${INSTALL_DIR}/scripts/publish-apk.sh" >/tmp/astravpn-publish.log 2>&1; then
      say "    [✓] APK опубликован"
    else
      say "    [!] APK опубликовать не удалось (сборка CI могла ещё не закончиться) — см. /tmp/astravpn-publish.log"
    fi
  fi
  exit 0
fi

# Панель не поднялась — откат. Молча оставить нерабочий сервер нельзя.
say "ОШИБКА: панель не отвечает после перезапуска — ОТКАТ на ${PREV_COMMIT:0:8}"
systemctl stop "${SERVICE}" 2>/dev/null || true
if [[ -f "${BACKUP_DIR}/vpn-server.prev" ]]; then
  mv -f "${BACKUP_DIR}/vpn-server.prev" "${BIN}"
  chmod 755 "${BIN}"
fi
git checkout -q "${PREV_COMMIT}" 2>/dev/null || true
systemctl start "${SERVICE}" 2>/dev/null || true
sleep 5
if curl -fsS --max-time 6 http://127.0.0.1:8080/api/auth/status >/dev/null 2>&1; then
  say "откат выполнен, панель снова отвечает на ${PREV_COMMIT:0:8}"
  RESULT="rolled-back"
else
  say "КРИТИЧНО: откат не помог — панель не отвечает. Нужен ручной разбор:"
  say "  journalctl -u ${SERVICE} -n 40 --no-pager"
  RESULT="rollback-failed"
fi
mkdir -p "$(dirname "${STATE_FILE}")"
printf 'timestamp=%s\nresult=%s\ncommit=%s\ntried_commit=%s\n' \
  "$(date -u +%FT%TZ)" "${RESULT}" "${PREV_COMMIT}" "${REMOTE_SHA}" > "${STATE_FILE}"

[[ "${STASHED}" == "1" ]] && say "ваши правки лежат в git stash"
exit 6
