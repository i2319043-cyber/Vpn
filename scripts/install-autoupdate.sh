#!/usr/bin/env bash
set -euo pipefail

# ==============================================================================
# AstraVPN — включить/выключить автоматическое обновление сервера
#
#   sudo ./scripts/install-autoupdate.sh            # включить (раз в сутки)
#   sudo ./scripts/install-autoupdate.sh --disable   # выключить
#   sudo ./scripts/install-autoupdate.sh --status    # что сейчас
#
# После включения сервер сам раз в сутки проверяет ветку на GitHub, пересобирается
# и перезапускается — но только если сборка прошла и панель ответила. Если служба
# остановлена вручную (почасовая оплата), она НЕ будет запущена обновлением.
#
# Проверить вручную, не дожидаясь таймера:
#   sudo ./scripts/auto-update.sh --check     только посмотреть, есть ли новое
#   sudo ./scripts/auto-update.sh             обновиться, если есть
# ==============================================================================

INSTALL_DIR="${ASTRAVPN_DIR:-/opt/astravpn}"
SYSTEMD_DIR="/etc/systemd/system"
TIMER="astravpn-autoupdate.timer"
SVC="astravpn-autoupdate.service"

if [[ "${EUID}" -ne 0 ]]; then
  echo "Запустите от root: sudo $0"
  exit 1
fi

case "${1:-}" in
  --disable)
    systemctl disable --now "${TIMER}" 2>/dev/null || true
    echo "[✓] автообновление выключено"
    echo "    сервер больше не будет обновляться сам; вручную: sudo ./scripts/update-vps.sh"
    exit 0
    ;;
  --status)
    if systemctl is-enabled --quiet "${TIMER}" 2>/dev/null; then
      echo "автообновление: включено"
      systemctl list-timers "${TIMER}" --no-pager 2>/dev/null | sed 's/^/  /'
      [[ -f "${INSTALL_DIR}/data/autoupdate.state" ]] && {
        echo "  последнее состояние:"
        sed 's/^/    /' "${INSTALL_DIR}/data/autoupdate.state"
      }
    else
      echo "автообновление: выключено"
    fi
    exit 0
    ;;
  -h|--help)
    sed -n '2,20p' "$0"; exit 0
    ;;
  "") ;;
  *) echo "Неизвестный аргумент: $1"; exit 2 ;;
esac

if [[ ! -d "${INSTALL_DIR}/.git" ]]; then
  echo "[✗] ${INSTALL_DIR} не git-репозиторий — автообновление работать не сможет"
  exit 3
fi

for f in auto-update.sh; do
  if [[ ! -x "${INSTALL_DIR}/scripts/${f}" ]]; then
    echo "[✗] нет ${INSTALL_DIR}/scripts/${f}"
    exit 3
  fi
done

# Go обязателен: обновление пересобирает сервер, а не качает готовый бинарник.
if ! command -v go >/dev/null 2>&1; then
  echo "[✗] Go не найден в PATH — пересборка при обновлении невозможна"
  echo "    Установка: https://go.dev/dl/  или apt install golang-go"
  exit 3
fi

echo "==> Установка юнитов systemd..."
install -m 644 "${INSTALL_DIR}/deploy/astravpn-autoupdate.service" "${SYSTEMD_DIR}/${SVC}"
install -m 644 "${INSTALL_DIR}/deploy/astravpn-autoupdate.timer" "${SYSTEMD_DIR}/${TIMER}"
systemctl daemon-reload

echo "==> Включение таймера..."
systemctl enable --now "${TIMER}"

echo
echo "    [✓] автообновление включено"
systemctl list-timers "${TIMER}" --no-pager 2>/dev/null | sed 's/^/    /'
echo
echo "    Как это работает:"
echo "      • раз в сутки (04:30 + случайная задержка до 45 мин) проверка ветки"
echo "      • пересборка в отдельном каталоге, рабочая версия не трогается до успеха"
echo "      • при неудачной сборке — остаётесь на прежней версии, ничего не перезапускается"
echo "      • если панель не поднялась после рестарта — автоматический откат"
echo "      • если служба была остановлена — обновится только бинарник, запуска не будет"
echo
echo "    Проверить сейчас, не дожидаясь ночи:  sudo ${INSTALL_DIR}/scripts/auto-update.sh --check"
echo "    Выключить:                            sudo $0 --disable"
echo "    Состояние:                            sudo $0 --status"
