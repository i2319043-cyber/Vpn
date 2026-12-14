#!/usr/bin/env bash
set -euo pipefail

# ==============================================================================
# AstraVPN — выпуск новой версии одной командой
#
#   sudo ./scripts/release.sh 2.9.7            # поднять версии на 2.9.7 и выпустить
#   sudo ./scripts/release.sh 2.9.7 --dry-run  # только показать, что изменится
#   sudo ./scripts/release.sh --check          # проверить согласованность версий
#
# Что делает:
#   1. Проверяет, что номер версии не меньше уже выпущенного
#   2. Поднимает versionCode/versionName в ОДНОМ месте каждого файла:
#        apps/android-client/app/build.gradle.kts   (клиент)
#        internal/store/store.go                    (что панель объявляет клиенту)
#   3. Коммитит и пушит — GitHub Actions собирает и публикует APK
#   4. Ждёт CI и автоматическую публикацию на настроенный VPS
#   5. Если VPS job пропущен, сохраняет ручную публикацию как резервный путь
#   6. Проверяет, что панель объявляет новый номер
#
# Почему это существует: номер версии живёт в двух местах, и раньше они
# разъезжались молча. Панель говорила «новее нет», телефон не обновлялся, и
# поломка выглядела как «обновления перестали приходить». Здесь один источник
# правды — аргумент командной строки — и проверка в конце.
#
# Можно запускать на сервере или машине разработчика. GitHub Actions автоматически
# деплоит настроенную production-ветку на VPS после успешной сборки; если job пропущен
# (например, для другой ветки), скрипт оставляет ручной резервный путь.
# ==============================================================================

INSTALL_DIR="${ASTRAVPN_DIR:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
CURRENT_BRANCH="$(git -C "${INSTALL_DIR}" symbolic-ref --quiet --short HEAD 2>/dev/null || true)"
BRANCH="${ASTRAVPN_BRANCH:-${CURRENT_BRANCH:-arena/782dbd1d-vpn}}"
APP_GRADLE="apps/android-client/app/build.gradle.kts"
STORE_GO="internal/store/store.go"
WORKFLOW=".github/workflows/build-android-apk.yml"

NEW_VERSION=""
DRY_RUN=0
CHECK_ONLY=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --dry-run) DRY_RUN=1; shift ;;
    --check)   CHECK_ONLY=1; shift ;;
    -h|--help) sed -n '2,30p' "$0"; exit 0 ;;
    -*) echo "Неизвестный аргумент: $1"; exit 2 ;;
    *)  NEW_VERSION="$1"; shift ;;
  esac
done

cd "${INSTALL_DIR}"

# ---------------------------------------------------------------- чтение версий
read_app_version()   { sed -nE 's/^[[:space:]]*versionCode = ([0-9]+).*/\1/p' "${APP_GRADLE}" | head -n1; }
read_app_vname()     { sed -nE 's/^[[:space:]]*versionName = "([^"]+)".*/\1/p' "${APP_GRADLE}" | head -n1; }
read_store_version() { sed -nE 's/^[[:space:]]*CurrentAndroidVersionCode = ([0-9]+).*/\1/p' "${STORE_GO}" | head -n1; }
read_store_vname()   { sed -nE 's/^[[:space:]]*CurrentAndroidVersionName = "([^"]+)".*/\1/p' "${STORE_GO}" | head -n1; }

APP_CODE="$(read_app_version)"
APP_NAME="$(read_app_vname)"
STORE_CODE="$(read_store_version)"
STORE_NAME="$(read_store_vname)"

echo "=========================================================="
echo "  AstraVPN — версии"
echo "=========================================================="
printf "  клиент (build.gradle.kts): %s / %s\n" "${APP_CODE:-?}" "${APP_NAME:-?}"
printf "  панель (store.go)        : %s / %s\n" "${STORE_CODE:-?}" "${STORE_NAME:-?}"

if [[ -z "${APP_CODE}" || -z "${STORE_CODE}" ]]; then
  echo "  [✗] не удалось прочитать одну из версий — проверьте файлы"
  exit 1
fi

# ---------------------------------------------------------------- --check
if [[ "${CHECK_ONLY}" -eq 1 ]]; then
  if [[ "${APP_CODE}" == "${STORE_CODE}" && "${APP_NAME}" == "${STORE_NAME}" ]]; then
    echo "  [✓] версии согласованы"
    exit 0
  fi
  echo "  [✗] РАСХОЖДЕНИЕ: клиент ${APP_CODE}/${APP_NAME}, панель ${STORE_CODE}/${STORE_NAME}"
  echo "      Телефоны не увидят обновление, пока панель не объявит ту же версию."
  echo "      Исправление: sudo ./scripts/release.sh <новая-версия>"
  exit 1
fi

# ---------------------------------------------------------------- новая версия
if [[ -z "${NEW_VERSION}" ]]; then
  echo
  echo "  Использование: sudo ./scripts/release.sh <X.Y.Z> [--dry-run]"
  echo "  Текущая версия: ${APP_NAME} (${APP_CODE})"
  exit 2
fi

if ! [[ "${NEW_VERSION}" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
  echo "  [✗] версия должна быть вида X.Y.Z, получено: ${NEW_VERSION}"
  exit 2
fi

# versionCode обязан только расти: Android не поставит поверх APK с меньшим числом.
NEW_CODE="${APP_CODE}"
if [[ "${NEW_VERSION}" != "${APP_NAME}" ]]; then
  NEW_CODE=$((APP_CODE + 1))
fi

echo
echo "  новая версия: ${NEW_VERSION} (versionCode ${NEW_CODE})"

if [[ "${NEW_CODE}" -le "${STORE_CODE}" && "${NEW_VERSION}" != "${STORE_NAME}" ]]; then
  echo "  [✗] панель уже объявляет ${STORE_CODE} — номер должен расти"
  exit 2
fi

if [[ "${DRY_RUN}" -eq 1 ]]; then
  echo
  echo "  --dry-run: изменения не вносятся."
  echo "  Было бы изменено:"
  echo "    ${APP_GRADLE}: versionCode ${APP_CODE} -> ${NEW_CODE}, versionName ${APP_NAME} -> ${NEW_VERSION}"
  echo "    ${STORE_GO}: CurrentAndroidVersionCode ${STORE_CODE} -> ${NEW_CODE}, CurrentAndroidVersionName ${STORE_NAME} -> ${NEW_VERSION}"
  exit 0
fi

# ---------------------------------------------------------------- доступ к GitHub
# Проверяем ДО правки файлов. Иначе версия поднимается, сборка проходит, а пуш
# упирается в "Username for 'https://github.com':" — и дерево уже изменено впустую.
# Именно так и случилось в первый раз: результат выглядел как «скрипт завис».
echo
echo "==> Проверка доступа к GitHub..."
PUSH_URL="$(git remote get-url origin 2>/dev/null || true)"
if [[ "${PUSH_URL}" == https://* ]]; then
  # Для https нужен сохранённый токен. Без него git спросит логин в интерактиве,
  # а в скрипте это выглядит как зависание.
  if ! gh auth status >/dev/null 2>&1; then
    echo "  [✗] нет доступа к GitHub — git попросит пароль, а пароль больше не подходит"
    echo "      войти один раз (по коду в браузере):"
    echo "        gh auth login -h github.com -p https -w"
    echo "        gh auth setup-git"
    echo "      затем повторите: sudo ./scripts/release.sh ${NEW_VERSION}"
    exit 1
  fi
  if ! git ls-remote --exit-code origin "${BRANCH}" >/dev/null 2>&1; then
    echo "  [✗] не удалось прочитать origin/${BRANCH} — проверьте доступ и сеть"
    exit 1
  fi
  echo "  [✓] доступ есть"
else
  echo "  [i] origin не по https (${PUSH_URL:-нет remote}) — пропускаю проверку токена"
fi

# ---------------------------------------------------------------- правка файлов
# sed с якорем по ключу, а не по номеру строки: форматирование файла может меняться.
sed -i -E "s/^([[:space:]]*)versionCode = [0-9]+/\1versionCode = ${NEW_CODE}/" "${APP_GRADLE}"
sed -i -E "s/^([[:space:]]*)versionName = \"[^\"]+\"/\1versionName = \"${NEW_VERSION}\"/" "${APP_GRADLE}"
sed -i -E "s/^([[:space:]]*)CurrentAndroidVersionCode = [0-9]+/\1CurrentAndroidVersionCode = ${NEW_CODE}/" "${STORE_GO}"
sed -i -E "s/^([[:space:]]*)CurrentAndroidVersionName = \"[^\"]+\"/\1CurrentAndroidVersionName = \"${NEW_VERSION}\"/" "${STORE_GO}"

# Заголовок релиза и маркер versionCode в заметках — то, по чему Lab-сборка понимает,
# что вышло обновление.
# Только номер версии перед «—», без спецсимволов в шаблоне: тире многобайтное,
# и [0-9.]+ рядом с ним ведёт себя по-разному в разных sed.
sed -i -E "s/(name: \"AstraVPN v)[0-9]+\.[0-9]+\.[0-9]+/\1${NEW_VERSION}/" "${WORKFLOW}"
sed -i -E "s/^([[:space:]]*)\[versionCode=[0-9]+\]/\1[versionCode=${NEW_CODE}]/" "${WORKFLOW}"

echo "  [✓] файлы обновлены"

# Проверяем, что правка действительно применилась — молчаливый sed хуже отсутствия sed.
if [[ "$(read_app_version)" != "${NEW_CODE}" || "$(read_store_version)" != "${NEW_CODE}" ]]; then
  echo "  [✗] правка не применилась (versionCode). Проверьте формат файлов вручную."
  exit 1
fi
if [[ "$(read_app_vname)" != "${NEW_VERSION}" || "$(read_store_vname)" != "${NEW_VERSION}" ]]; then
  echo "  [✗] правка не применилась (versionName). Проверьте формат файлов вручную."
  exit 1
fi
echo "  [✓] проверка: оба файла на ${NEW_VERSION} (${NEW_CODE})"

# ---------------------------------------------------------------- сборка сервера
echo
echo "==> Сборка vpn-server с новым номером версии..."
BUILD_CHECK_BINARY="$(mktemp /tmp/astravpn-release-check.XXXXXX)"
if ! CGO_ENABLED=1 go build -o "${BUILD_CHECK_BINARY}" ./cmd/vpn-server; then
  rm -f "${BUILD_CHECK_BINARY}"
  echo "  [✗] сборка не удалась — правки оставлены, разберитесь и повторите"
  exit 1
fi
rm -f "${BUILD_CHECK_BINARY}"
echo "  [✓] собирается"

# ---------------------------------------------------------------- git
echo
echo "==> Коммит и пуш (ветка ${BRANCH})..."

# Git on a fresh server has no identity, and `git commit` refuses with
# "Author identity unknown" — after the version bump has already been applied,
# which leaves the tree half-changed for no reason. Fill it in if missing.
if [[ -z "$(git config user.email || true)" ]]; then
  git config user.email "i2319043-cyber@users.noreply.github.com"
  echo "    задан user.email для коммитов"
fi
if [[ -z "$(git config user.name || true)" ]]; then
  git config user.name "i2319043-cyber"
  echo "    задан user.name для коммитов"
fi

git add "${APP_GRADLE}" "${STORE_GO}" "${WORKFLOW}"

if git diff --cached --quiet; then
  echo "  [i] файлы версий не изменились — коммит не нужен"
else
  if ! git commit -q -m "release: v${NEW_VERSION} (versionCode ${NEW_CODE})"; then
    echo "  [✗] коммит не удался — правки версий остались в рабочем дереве"
    echo "      отмените их: git checkout -- ${APP_GRADLE} ${STORE_GO} ${WORKFLOW}"
    exit 1
  fi
fi

# The push used to be piped into `tail`, which hides its exit status: a rejected push
# still printed "[✓] отправлено" and the script went on to wait for a CI run that had
# never been triggered. Push without a pipe, and treat failure as fatal.
echo "    отправка в origin/${BRANCH}..."
if ! git push origin "${BRANCH}"; then
  echo
  echo "  [✗] пуш не удался — версия НЕ выпущена"
  echo "      обычно это доступ к GitHub: нужен вход и токен"
  echo "      проверьте:  gh auth status"
  echo "      войти:      gh auth login -h github.com -p https -w"
  echo "      настроить:  gh auth setup-git"
  echo
  echo "      правки версий остались локально. После починки доступа:"
  echo "        sudo ./scripts/release.sh ${NEW_VERSION}"
  exit 1
fi
echo "  [✓] отправлено — GitHub Actions собирает APK"

# ---------------------------------------------------------------- ожидание CI
echo
echo "==> Ожидание сборки APK (до 15 минут)..."
CI_OK=0
RUN_ID=""
DEPLOY_RESULT=""
RELEASE_SHA="$(git rev-parse HEAD)"
for i in $(seq 1 90); do
  sleep 10
  RUN_INFO="$(gh run list --workflow build-android-apk.yml --branch "${BRANCH}" --limit 100 \
    --json headSha,status,conclusion,databaseId \
    --jq "map(select(.headSha == \"${RELEASE_SHA}\")) | .[0] // empty | [.databaseId, .headSha, .status, .conclusion] | @tsv" \
    2>/dev/null || true)"
  [[ -z "${RUN_INFO}" ]] && continue
  IFS=$'\t' read -r RUN_ID RUN_SHA STATUS CONCLUSION <<< "${RUN_INFO}"
  [[ "${RUN_SHA}" == "${RELEASE_SHA}" ]] || continue
  if [[ "${STATUS}" == "completed" ]]; then
    BUILD_RESULT="$(gh run view "${RUN_ID}" --json jobs \
      --jq '.jobs[] | select(.name|test("Compile")) | .conclusion' 2>/dev/null || true)"
    if [[ "${BUILD_RESULT}" == "success" ]]; then
      CI_OK=1
      DEPLOY_RESULT="$(gh run view "${RUN_ID}" --json jobs \
        --jq '.jobs[] | select(.name == "Deploy release to VPS") | .conclusion' 2>/dev/null || true)"
      echo "  [✓] APK собран (run ${RUN_ID})"
      case "${DEPLOY_RESULT}" in
        success) echo "  [✓] VPS обновлён автоматически; health-check пройден" ;;
        failure|cancelled|timed_out) echo "  [✗] автоматическая публикация на VPS завершилась ошибкой (${DEPLOY_RESULT})" ;;
      esac
    else
      echo "  [✗] сборка APK не удалась — версия в репозитории уже поднята."
      echo "      Исправьте ошибку и запустите сборку повторно, номер менять не нужно."
    fi
    break
  fi
done

if [[ "${CI_OK}" -ne 1 ]]; then
  echo
  echo "  [!] версия ${NEW_VERSION} закоммичена, но APK ещё не подтверждён."
  echo "      Проверить:  gh run list --limit 3"
  echo "      После исправления сборки ручной деплой:"
  echo "        sudo ${INSTALL_DIR}/scripts/auto-update.sh --force --require-apk --branch ${BRANCH}"
  exit 4
fi

if [[ "${DEPLOY_RESULT}" == "success" ]]; then
  echo
  echo "==> Релиз ${NEW_VERSION} автоматически опубликован на VPS и проверен."
  echo "    Дополнительный ручной перезапуск не требуется."
  exit 0
fi
if [[ "${DEPLOY_RESULT}" != "skipped" ]]; then
  echo
  echo "  [✗] GitHub Actions не подтвердил публикацию на VPS (${DEPLOY_RESULT:-статус неизвестен})."
  echo "      Health-check мог инициировать откат. Проверьте: gh run view ${RUN_ID}"
  echo "      После разбора причины вручную: sudo ${INSTALL_DIR}/scripts/auto-update.sh --force --require-apk --branch ${BRANCH}"
  echo "      Автоматический повтор не выполняю, чтобы не перекрыть состояние предыдущего деплоя."
  exit 5
fi

# ---------------------------------------------------------------- сервер
# Публикация имеет смысл только там, где есть живая служба и каталог загрузок.
if ! [[ -d /opt/astravpn ]] || ! systemctl is-active --quiet astravpn-server.service 2>/dev/null; then
  echo
  echo "  APK готов в GitHub Releases, но auto-deploy job был пропущен для этой ветки."
  echo "  На VPS выполните безопасный деплой с health-check и откатом:"
  echo "    sudo /opt/astravpn/scripts/auto-update.sh --force --require-apk --branch ${BRANCH}"
  exit 0
fi

echo
echo "==> Безопасный деплой сервера и APK (health-check + откат при сбое)..."
"${INSTALL_DIR}/scripts/auto-update.sh" --force --require-apk --branch "${BRANCH}"

echo
echo "==> Проверка, что панель объявляет ${NEW_CODE}..."
ADVERTISED="$(curl -fsS --max-time 10 "http://127.0.0.1:8080/api/client/v1/app-update" 2>/dev/null |
  sed -nE 's/.*"latest_version_code":([0-9]+).*/\1/p' || true)"

echo
echo "=========================================================="
if [[ "${ADVERTISED}" == "${NEW_CODE}" ]]; then
  echo "  [✓] Выпуск ${NEW_VERSION} завершён"
  echo "      панель объявляет ${ADVERTISED}, APK на сервере"
  echo "      телефоны увидят обновление сами"
else
  echo "  [!] панель объявляет «${ADVERTISED:-?}», ожидалось ${NEW_CODE}"
  echo "      Проверьте: systemctl status astravpn-server"
  echo "                 sudo ${INSTALL_DIR}/scripts/doctor.sh"
  exit 5
fi
echo "=========================================================="
