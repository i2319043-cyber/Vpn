#!/usr/bin/env bash
set -euo pipefail

# ==============================================================================
# AstraVPN — обновление сервера до текущей ветки без переустановки
#
#   sudo ./scripts/update-vps.sh
#
#   sudo ./scripts/update-vps.sh --branch arena/782dbd1d-vpn
#
# Что делает:
#   1. git fetch + переход на нужную ветку (с сохранением локальных правок в stash)
#   2. пересборка vpn-server
#   3. перезапуск службы, ожидание ответа панели
#   4. подсказка, что проверить дальше
#
# Не трогает базу, сертификаты, .env и настройки в панели.
# ==============================================================================

INSTALL_DIR="/opt/astravpn"
BRANCH="arena/782dbd1d-vpn"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --branch) BRANCH="${2:-}"; shift 2 ;;
    -h|--help) sed -n '2,20p' "$0"; exit 0 ;;
    *) echo "Неизвестный аргумент: $1"; exit 2 ;;
  esac
done

if [[ "${EUID}" -ne 0 ]]; then
  echo "Запустите от root: sudo ./scripts/update-vps.sh"
  exit 1
fi

if [[ ! -d "${INSTALL_DIR}/.git" ]]; then
  echo "В ${INSTALL_DIR} нет git-репозитория — обновлять нечего."
  echo "Первичная установка: sudo ./scripts/install-vps.sh <домен> '<пароль>'"
  exit 3
fi

cd "${INSTALL_DIR}"

echo "==> [1/5] Текущая версия..."
git log --oneline -1 || true

echo "==> [2/5] Получение обновлений (ветка ${BRANCH})..."
git fetch --all --prune
if git rev-parse --verify --quiet "origin/${BRANCH}" >/dev/null; then
  TARGET="${BRANCH}"
else
  echo "    [!] ветки origin/${BRANCH} нет; беру origin/main"
  TARGET="main"
fi

# Локальные правки (например, подкрученный Caddyfile) не выбрасываем.
if [[ -n "$(git status --porcelain --untracked-files=no)" ]]; then
  echo "    локальные изменения → git stash"
  git stash push -u -m "update-vps $(date -u +%FT%TZ)" >/dev/null
  STASHED=1
else
  STASHED=0
fi

git checkout -B "${TARGET}" "origin/${TARGET}"
echo "    теперь: $(git log --oneline -1)"

# Чиним права: git не хранит их для всех файлов, и после ручных правок скрипты
# легко теряют бит исполнения — тогда update-vps падает на «Permission denied».
if [[ -d ./scripts ]]; then
  chmod +x ./scripts/*.sh 2>/dev/null || true
fi

echo "==> [3/5] Сборка vpn-server..."
mkdir -p bin
if ! CGO_ENABLED=1 go build -o bin/vpn-server ./cmd/vpn-server; then
  echo "    [✗] Сборка не удалась — служба НЕ перезапущена, старая версия работает."
  [[ "${STASHED}" == "1" ]] && echo "    ваши правки лежат в: git stash list"
  exit 4
fi
echo "    [✓] bin/vpn-server пересобран"

echo "==> [4/5] Перезапуск службы..."
# The systemd unit itself can change (new Environment=, new flags). Copying it on every
# update keeps the running service and the repository in step: a unit file that is only
# installed once silently diverges, and changes like ASTRAVPN_DOWNLOAD_DIR never apply.
if [[ -f ./deploy/astravpn-server.service ]]; then
  if ! cmp -s ./deploy/astravpn-server.service /etc/systemd/system/astravpn-server.service; then
    echo "    unit-файл изменился — обновляю и делаю daemon-reload"
    install -m 644 ./deploy/astravpn-server.service /etc/systemd/system/astravpn-server.service
    systemctl daemon-reload
  fi
fi
# ВАЖНО: если ты сидишь по SSH ЧЕРЕЗ свой же VPN, этот рестарт оборвёт сессию — туннель
# поднимется заново через 2-3 секунды, и надо просто переподключиться.
# Чтобы обрыв не выглядел как «всё сломалось», пишем это до, а не после.
echo "    (если ты подключён через VPN — сессия оборвётся, это ожидаемо;"
echo "     служба поднимется сама, переподключись и запусти: sudo ./scripts/status.sh)"
systemctl restart astravpn-server.service
for i in $(seq 1 20); do
  if curl -fsS --max-time 3 http://127.0.0.1:8080/api/auth/status >/dev/null 2>&1; then
    echo "    [✓] панель отвечает"
    break
  fi
  [[ "${i}" -eq 20 ]] && {
    echo "    [✗] панель не ответила за 20 с"
    echo "        journalctl -u astravpn-server -n 40 --no-pager"
    exit 5
  }
  sleep 1
done

echo "==> [5/5] Что дальше..."
echo "    0) Всё ли поднялось:          sudo ./scripts/status.sh"
echo "    0а) Здоровье туннеля:         sudo ./scripts/tunnel-health.sh"
echo "    1) Проверить здоровье:        sudo ./scripts/doctor.sh"
if [[ -x ./scripts/tls-cert.sh ]]; then
  echo "    2) Сертификат для туннеля:   sudo ./scripts/tls-cert.sh <ваш-домен>"
fi
echo "    3) Новые ключи/настройки выдаются в панели без изменений."
[[ "${STASHED}" == "1" ]] && echo "    Ваши локальные правки сохранены в git stash (git stash list)."

echo ""
echo "=================================================================="
echo "  Обновление завершено: $(git log --oneline -1)"
echo "=================================================================="
