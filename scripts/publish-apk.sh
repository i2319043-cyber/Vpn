#!/usr/bin/env bash
# Publish signed Android APKs to the self-hosted Control Plane.
#
#   ./scripts/publish-apk.sh                       # latest Commercial + Admin APKs
#   ./scripts/publish-apk.sh <url>                 # one APK from a URL
#   ./scripts/publish-apk.sh <path-to-file>        # one local APK
#   ./scripts/publish-apk.sh <url-or-file> AstraVPN.apk
#   ./scripts/publish-apk.sh --files <Commercial.apk> <Admin-Commercial.apk>
#
# Publication is staged on the same filesystem, committed atomically per file, then
# checked through the public download/API endpoints. If a check fails, every changed
# APK is restored to its previous version (or removed if it did not exist before).
set -euo pipefail

INSTALL_DIR="${ASTRAVPN_DIR:-/opt/astravpn}"
DOWNLOAD_DIR="${ASTRAVPN_DOWNLOAD_DIR:-${INSTALL_DIR}/downloads}"
RELEASE_BASE="https://github.com/i2319043-cyber/Vpn/releases/download/latest-apk"

COMMERCIAL_APK_URL="${RELEASE_BASE}/AstraVPN-Commercial.apk"
ADMIN_APK_URL="${RELEASE_BASE}/AstraVPN-Admin-Commercial.apk"
SOURCE="${1:-}"
PUBLISH_FILES=0
if [[ "${SOURCE}" == "--files" ]]; then
  [[ $# -eq 3 ]] || { echo "Использование: $0 --files <client-commercial.apk> <admin-commercial.apk>" >&2; exit 2; }
  PUBLISH_FILES=1
  SOURCE=""
fi

mkdir -p "${DOWNLOAD_DIR}"
if ! command -v flock >/dev/null 2>&1; then
  echo "!! Не найден flock — безопасная публикация невозможна." >&2
  exit 1
fi
exec 9>"${DOWNLOAD_DIR}/.publish-apk.lock"
if ! flock -n 9; then
  echo "!! Другая публикация APK уже выполняется." >&2
  exit 1
fi

STAGE_DIR="$(mktemp -d "${DOWNLOAD_DIR}/.apk-publish.XXXXXX")"
BACKUP_DIR="${STAGE_DIR}/backup"
mkdir -p "${BACKUP_DIR}"

declare -a TARGET_NAMES=()
declare -A SIZE_BY_NAME=()
declare -A HAD_OLD=()
ROLLBACK_PENDING=0

rollback_published_files() {
  local name target restore_path failed=0
  for name in "${TARGET_NAMES[@]}"; do
    target="${DOWNLOAD_DIR}/${name}"
    if [[ "${HAD_OLD[$name]:-0}" == "1" ]]; then
      restore_path="${target}.rollback.$$"
      if [[ -f "${BACKUP_DIR}/${name}" ]] &&
         cp -p -- "${BACKUP_DIR}/${name}" "${restore_path}" &&
         mv -f -- "${restore_path}" "${target}"; then
        echo "    [✓] восстановлена предыдущая версия ${name}" >&2
      else
        rm -f -- "${restore_path}"
        echo "    [✗] не удалось восстановить ${name}" >&2
        failed=1
      fi
    elif ! rm -f -- "${target}"; then
      echo "    [✗] не удалось убрать новую версию ${name}" >&2
      failed=1
    fi
  done
  if [[ "${failed}" -eq 0 ]]; then
    ROLLBACK_PENDING=0
    return 0
  fi
  return 1
}

cleanup() {
  local exit_code=$?
  trap - EXIT
  if [[ "${ROLLBACK_PENDING}" == "1" ]]; then
    echo "!! Публикация прервана — восстанавливаю прежние APK..." >&2
    rollback_published_files || exit_code=1
  fi
  rm -rf -- "${STAGE_DIR}"
  exit "${exit_code}"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

stage_one() {
  local src="$1" name="$2" part size magic
  if [[ ! "${name}" =~ ^[A-Za-z0-9][A-Za-z0-9._-]*\.apk$ || "${name}" == *..* ]]; then
    echo "!! Недопустимое имя APK: ${name}" >&2
    return 1
  fi
  if [[ " ${TARGET_NAMES[*]} " == *" ${name} "* ]]; then
    echo "!! APK ${name} указан более одного раза." >&2
    return 1
  fi

  part="${STAGE_DIR}/${name}.part"
  echo "==> Источник : ${src}" >&2
  echo "==> Назначение: ${DOWNLOAD_DIR}/${name}" >&2
  if [[ -f "${src}" ]]; then
    echo "    копирую локальный файл..." >&2
    cp -- "${src}" "${part}"
  elif ! curl -fL --retry 4 --retry-all-errors --retry-delay 3 \
      --connect-timeout 15 --max-time 900 -o "${part}" "${src}"; then
    rm -f -- "${part}"
    echo "!! Не удалось скачать ${src}" >&2
    return 1
  fi

  size="$(wc -c < "${part}" | tr -d '[:space:]')"
  if [[ "${size}" -lt 1000000 ]]; then
    echo "!! Файл слишком мал (${size} байт) — похоже, вместо APK страница ошибки." >&2
    head -c 300 "${part}" >&2 2>/dev/null || true
    rm -f -- "${part}"
    return 1
  fi
  magic="$(head -c 2 "${part}" 2>/dev/null || true)"
  if [[ "${magic}" != "PK" ]]; then
    echo "!! Это не APK: файл не начинается с ZIP-заголовка 'PK'." >&2
    rm -f -- "${part}"
    return 1
  fi

  chmod 644 "${part}"
  mv -- "${part}" "${STAGE_DIR}/${name}"
  TARGET_NAMES+=("${name}")
  SIZE_BY_NAME["${name}"]="${size}"
}

if [[ "${PUBLISH_FILES}" == "1" ]]; then
  stage_one "$2" "AstraVPN.apk"
  stage_one "$3" "AstraVPN-Admin.apk"
elif [[ -n "${SOURCE}" ]]; then
  NAME="${2:-}"
  if [[ -z "${NAME}" ]]; then
    if [[ -f "${SOURCE}" ]]; then
      NAME="$(basename -- "${SOURCE}")"
    else
      NAME="$(basename -- "${SOURCE%%\?*}")"
    fi
  fi
  [[ "${NAME}" == *.apk ]] || NAME="${NAME}.apk"
  stage_one "${SOURCE}" "${NAME}"
else
  echo "==> Подготавливаю коммерческие сборки (клиент и админ-панель)" >&2
  stage_one "${COMMERCIAL_APK_URL}" "AstraVPN.apk"
  stage_one "${ADMIN_APK_URL}" "AstraVPN-Admin.apk"
fi

# Determine the same public origin that clients use. On an IP-only installation, fall back
# to the local listener so publication can still be checked without a working public TLS URL.
HEALTH_OVERRIDE="${ASTRAVPN_HEALTH_URL:-}"
PUBLIC_URL="${ASTRAVPN_PUBLIC_URL:-}"
DOMAIN="${ASTRAVPN_DOMAIN:-}"
if [[ -f "${INSTALL_DIR}/.env" ]]; then
  if [[ -z "${PUBLIC_URL}" ]]; then
    PUBLIC_URL="$(grep -m1 '^ASTRAVPN_PUBLIC_URL=' "${INSTALL_DIR}/.env" 2>/dev/null | cut -d= -f2- || true)"
  fi
  if [[ -z "${DOMAIN}" ]]; then
    DOMAIN="$(grep -m1 '^ASTRAVPN_DOMAIN=' "${INSTALL_DIR}/.env" 2>/dev/null | cut -d= -f2- || true)"
  fi
fi
if [[ -z "${DOMAIN}" ]]; then
  for caddyfile in /etc/caddy/Caddyfile "${INSTALL_DIR}/deploy/Caddyfile"; do
    [[ -f "${caddyfile}" ]] || continue
    DOMAIN="$(grep -oE '^[a-zA-Z0-9][a-zA-Z0-9.-]+\.[a-zA-Z]{2,}' "${caddyfile}" 2>/dev/null | head -n1 || true)"
    [[ -n "${DOMAIN}" ]] && break
  done
fi
DOMAIN="${DOMAIN#http://}"
DOMAIN="${DOMAIN#https://}"
DOMAIN="${DOMAIN%%/*}"
if [[ -z "${PUBLIC_URL}" && -n "${DOMAIN}" ]]; then
  PUBLIC_URL="https://${DOMAIN}"
fi
if [[ -n "${HEALTH_OVERRIDE}" ]]; then
  HEALTH_BASE="${HEALTH_OVERRIDE%/}"
  [[ "${HEALTH_BASE}" == http://* || "${HEALTH_BASE}" == https://* ]] || HEALTH_BASE="https://${HEALTH_BASE}"
elif [[ -n "${PUBLIC_URL}" ]]; then
  HEALTH_BASE="${PUBLIC_URL%/}"
  [[ "${HEALTH_BASE}" == http://* || "${HEALTH_BASE}" == https://* ]] || HEALTH_BASE="https://${HEALTH_BASE}"
  HEALTH_HOST="${HEALTH_BASE#http://}"
  HEALTH_HOST="${HEALTH_HOST#https://}"
  HEALTH_HOST="${HEALTH_HOST%%/*}"
  if [[ -z "${DOMAIN}" && "${HEALTH_HOST}" =~ ^([0-9]{1,3}\.){3}[0-9]{1,3}(:[0-9]+)?$ && "${HEALTH_BASE}" == https://* ]]; then
    # An IP-only installation has no trusted TLS certificate yet; probe the local listener.
    HEALTH_BASE="http://127.0.0.1:8080"
  fi
else
  HEALTH_BASE="http://127.0.0.1:8080"
fi

read_store_constant() {
  local key="$1"
  local file="${INSTALL_DIR}/internal/store/store.go"
  [[ -f "${file}" ]] || return 0
  sed -nE "s/^[[:space:]]*${key}[[:space:]]*=[[:space:]]*([0-9]+).*$/\1/p" "${file}" | head -n1
}

check_public_health() {
  local response client_json admin_json expected actual name expected_size headers content_length content_type
  echo "==> Проверяю публичную панель и версию релиза: ${HEALTH_BASE}" >&2
  if ! response="$(curl -fsS --connect-timeout 10 --max-time 20 "${HEALTH_BASE}/api/auth/status" 2>/dev/null)" ||
     ! printf '%s' "${response}" | grep -q '"authenticated"'; then
    echo "!! Health-check панели не прошёл: ${HEALTH_BASE}/api/auth/status" >&2
    return 1
  fi

  if [[ " ${TARGET_NAMES[*]} " == *" AstraVPN.apk "* ]]; then
    if ! client_json="$(curl -fsS --connect-timeout 10 --max-time 20 "${HEALTH_BASE}/api/client/v1/app-update" 2>/dev/null)"; then
      echo "!! Не удалось прочитать версию клиента из API панели." >&2
      return 1
    fi
    actual="$(printf '%s' "${client_json}" | sed -nE 's/.*"latest_version_code"[[:space:]]*:[[:space:]]*([0-9]+).*/\1/p')"
    expected="$(read_store_constant CurrentAndroidVersionCode)"
    if [[ -n "${expected}" && "${actual}" != "${expected}" ]]; then
      echo "!! Панель объявляет versionCode ${actual:-?}, ожидался ${expected}." >&2
      return 1
    fi
  fi
  if [[ " ${TARGET_NAMES[*]} " == *" AstraVPN-Admin.apk "* ]]; then
    if ! admin_json="$(curl -fsS --connect-timeout 10 --max-time 20 "${HEALTH_BASE}/api/admin/v1/app-update" 2>/dev/null)"; then
      echo "!! Не удалось прочитать версию админ-приложения из API панели." >&2
      return 1
    fi
    actual="$(printf '%s' "${admin_json}" | sed -nE 's/.*"latest_version_code"[[:space:]]*:[[:space:]]*([0-9]+).*/\1/p')"
    expected="$(read_store_constant CurrentAdminVersionCode)"
    if [[ -n "${expected}" && "${actual}" != "${expected}" ]]; then
      echo "!! Панель объявляет Admin versionCode ${actual:-?}, ожидался ${expected}." >&2
      return 1
    fi
  fi

  for name in "${TARGET_NAMES[@]}"; do
    expected_size="${SIZE_BY_NAME[${name}]}"
    headers="${STAGE_DIR}/headers-${name}"
    if ! curl -fLsSI --connect-timeout 10 --max-time 30 \
        "${HEALTH_BASE}/download/${name}" -o "${headers}"; then
      echo "!! Публичная ссылка не отвечает: ${HEALTH_BASE}/download/${name}" >&2
      return 1
    fi
    content_length="$(awk 'tolower($1) == "content-length:" { gsub(/\r/, "", $2); value=$2 } END { print value }' "${headers}")"
    content_type="$(awk 'tolower($1) == "content-type:" { sub(/^[^:]*:[[:space:]]*/, ""); sub(/\r$/, ""); value=$0 } END { print value }' "${headers}")"
    content_type="${content_type,,}"
    if [[ "${content_length}" != "${expected_size}" ]]; then
      echo "!! Размер ${name} на публичном URL (${content_length:-?}) не совпадает с опубликованным (${expected_size})." >&2
      return 1
    fi
    if [[ "${content_type}" != *"application/vnd.android.package-archive"* &&
          "${content_type}" != *"application/octet-stream"* ]]; then
      echo "!! Неверный Content-Type для ${name}: ${content_type:-отсутствует}" >&2
      return 1
    fi
  done
  return 0
}

# Snapshot every previous target before touching any live path. The staging directory is
# under DOWNLOAD_DIR, so final renames stay on one filesystem and each file switch is atomic.
for name in "${TARGET_NAMES[@]}"; do
  target="${DOWNLOAD_DIR}/${name}"
  if [[ -L "${target}" ]]; then
    echo "!! Путь публикации не должен быть symlink: ${target}" >&2
    exit 1
  fi
  if [[ -f "${target}" ]]; then
    cp -p -- "${target}" "${BACKUP_DIR}/${name}"
    HAD_OLD["${name}"]=1
  else
    HAD_OLD["${name}"]=0
  fi
done

ROLLBACK_PENDING=1
for name in "${TARGET_NAMES[@]}"; do
  if ! mv -f -- "${STAGE_DIR}/${name}" "${DOWNLOAD_DIR}/${name}"; then
    echo "!! Не удалось установить ${name}; выполняю откат." >&2
    rollback_published_files || echo "!! Критическая ошибка: не удалось полностью откатить APK." >&2
    exit 1
  fi
  chmod 644 "${DOWNLOAD_DIR}/${name}"
done

if ! check_public_health; then
  echo "!! Health-check не пройден — откатываю публикацию APK." >&2
  rollback_published_files || echo "!! Критическая ошибка: не удалось полностью откатить APK." >&2
  exit 1
fi
ROLLBACK_PENDING=0

if [[ -n "${SOURCE}" ]]; then
  PUBLISHED="${TARGET_NAMES[0]} ($(numfmt --to=iec "${SIZE_BY_NAME[${TARGET_NAMES[0]}]}" 2>/dev/null || echo "${SIZE_BY_NAME[${TARGET_NAMES[0]}]} B"))"
else
  PUBLISHED="AstraVPN.apk ($(numfmt --to=iec "${SIZE_BY_NAME[AstraVPN.apk]}" 2>/dev/null || echo "${SIZE_BY_NAME[AstraVPN.apk]} B")) + AstraVPN-Admin.apk ($(numfmt --to=iec "${SIZE_BY_NAME[AstraVPN-Admin.apk]}" 2>/dev/null || echo "${SIZE_BY_NAME[AstraVPN-Admin.apk]} B"))"
fi

echo
echo "    [✓] Опубликовано и проверено: ${PUBLISHED}"
echo "    Проверка панели: ${HEALTH_BASE}/api/auth/status"
if [[ -n "${DOMAIN}" ]]; then
  echo "    Клиент скачивает: https://${DOMAIN}/download/AstraVPN.apk"
else
  echo "    Клиент скачивает: ${HEALTH_BASE}/download/AstraVPN.apk"
fi
echo "    Файлы в каталоге: $(find "${DOWNLOAD_DIR}" -maxdepth 1 -type f -name '*.apk' | wc -l | tr -d '[:space:]')"
echo
echo "    Важно: чтобы приложение увидело обновление, версия в панели"
echo "    должна совпадать с versionCode нового APK."
