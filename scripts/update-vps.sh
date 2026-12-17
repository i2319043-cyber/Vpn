#!/usr/bin/env bash
set -euo pipefail

# ==============================================================================
# AstraVPN — ручное обновление VPS
#
#   sudo ./scripts/update-vps.sh
#   sudo ./scripts/update-vps.sh --branch arena/782dbd1d-vpn
#
# Использует тот же безопасный механизм, что и systemd-таймер: сборка во временном
# каталоге, резервные копии, проверка API и откат. Вместе с сервером обновляет и
# перезапускает активный Telegram-бот — иначе в его меню могут оставаться старые цены.
# ==============================================================================

INSTALL_DIR="${ASTRAVPN_DIR:-/opt/astravpn}"
BRANCH="arena/782dbd1d-vpn"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --branch)
      [[ $# -ge 2 && -n "$2" ]] || { echo "После --branch укажите имя ветки"; exit 2; }
      BRANCH="$2"
      shift 2
      ;;
    -h|--help)
      sed -n '2,15p' "$0"
      exit 0
      ;;
    *)
      echo "Неизвестный аргумент: $1"
      exit 2
      ;;
  esac
done

if [[ "${EUID}" -ne 0 ]]; then
  echo "Запустите от root: sudo $0"
  exit 1
fi
if [[ ! -d "${INSTALL_DIR}/.git" ]]; then
  echo "В ${INSTALL_DIR} нет git-репозитория — обновлять нечего."
  exit 3
fi
if [[ ! -f "${INSTALL_DIR}/scripts/auto-update.sh" ]]; then
  echo "Не найден безопасный обновлятор: ${INSTALL_DIR}/scripts/auto-update.sh"
  exit 3
fi
if ! git -C "${INSTALL_DIR}" check-ref-format --branch "${BRANCH}" >/dev/null 2>&1; then
  echo "Недопустимое имя ветки: ${BRANCH}"
  exit 2
fi

exec env ASTRAVPN_DIR="${INSTALL_DIR}" bash "${INSTALL_DIR}/scripts/auto-update.sh" \
  --force --branch "${BRANCH}"
