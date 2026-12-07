#!/usr/bin/env bash
set -euo pipefail

# Компилирует Go-ядро протокола AstraVPN (pkg/mobilecore) в нативный Android архив (.aar)
# для подключения в Android Studio (apps/android-client/app/libs/astravpn.aar).

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="${ROOT_DIR}/apps/android-client/app/libs"
mkdir -p "${OUT_DIR}"

if ! command -v gomobile >/dev/null 2>&1; then
  echo "[!] Утилита gomobile не найдена. Устанавливаю..."
  go install golang.org/x/mobile/cmd/gomobile@latest
  go install golang.org/x/mobile/cmd/gobind@latest
  gomobile init
fi

echo "[+] Компиляция Go SDK pkg/mobilecore -> ${OUT_DIR}/astravpn.aar (arm64, amd64, arm)..."
cd "${ROOT_DIR}"
gomobile bind -v -target=android -androidapi 26 -o "${OUT_DIR}/astravpn.aar" ./pkg/mobilecore

echo "[✓] Сборка завершена: ${OUT_DIR}/astravpn.aar"
echo "Теперь откройте папку apps/android-client в Android Studio или выполните ./gradlew assembleDebug"
