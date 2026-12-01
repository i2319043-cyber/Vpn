# AstraVPN — Custom Commercial VPN Platform (Go + Android + Multi-Node + Telegram Billing)

Полный стек собственного коммерческого VPN-сервиса на Go с кастомным протоколом шифрования **AstraVPN v1**, Android-клиентом (Jetpack Compose + `gomobile` SDK), горизонтальным кластером VPS-узлов, продажами через Telegram-бота и автодеплоем на сервер.

---

## Что реализовано

1. **Собственный Dual-Transport протокол `AstraVPN v1` (`internal/crypto`, `internal/protocol`, `internal/engine`)**:
   - Взаимная аутентификация **X25519 + PSK + HKDF-SHA256**, шифрование **AES-256-GCM**, защита от replay-атак (64-пакетное скользящее окно) и случайный DPI-паддинг размеров пакетов.
   - **Обход жёсткого DPI и блокировки UDP (Вариант 3)**: режим `auto` пробует быстрый UDP (`:51820`), а если провайдер режет или дросселирует UDP — прозрачно переключает туннель внутрь **TCP / TLS 1.3** (`:8443` / `:443`, ALPN `h2`/`http/1.1`).

2. **Автоматизация продаж: Telegram-бот, Вебхуки и QR-коды (`cmd/telegram-bot`, `internal/api/billing_qr.go`) (Вариант 1)**:
   - Демон бота `cmd/telegram-bot` (меню тарифов, выдача **бесплатного теста на 3 дня** 1 раз на Telegram ID, личный кабинет и кнопка скачивания `.apk`).
   - Выставление счетов и HMAC-защищённые вебхуки `POST /api/billing/v1/webhook/{yookassa|cryptobot|tg_stars}` с автоматическим суммированием оплаченных дней.
   - Генерация PNG QR-кодов подписок (`GET /api/peers/{id}/qr.png`).

3. **Продвинутый Android-клиент (`apps/android-client` + `pkg/mobilecore` + `cmd/vpn-client-gui`) (Вариант 4)**:
   - **Per-App Split Tunneling** (`VpnService.Builder.addDisallowedApplication`) — выбор банковских приложений, Госуслуг и такси, работающих напрямую мимо VPN.
   - **Сканер QR-кодов** (`GmsBarcodeScanning`) для мгновенного входа без ручного копирования ключа.
   - **Kill Switch** и **автоматический реконнект** при смене Wi-Fi ↔ LTE через `ConnectivityManager.NetworkCallback`.
   - Кросс-компиляция `pkg/mobilecore` под `GOOS=android GOARCH=arm64` проходит полностью на чистом Go (`CGO_ENABLED=0`).

4. **Production-хранилище SQLite WAL и деплой в 1 команду (`internal/store/sqlite.go`, `scripts/install-vps.sh`, `deploy/`) (Вариант 5)**:
   - Транзакционная БД **SQLite WAL** (`data/astravpn.db`) для клиентов, кластера нод и истории заказов.
   - Скрипт `sudo ./scripts/install-vps.sh <домен> <пароль> [tg_bot_token]` для Ubuntu 22.04+ / Debian 12+: собирает бинарники, поднимает IPv4 NAT (`iptables`), `systemd`-юниты и автоматический Let's Encrypt HTTPS через **Caddy**.

---

## Быстрый старт и команды

```bash
# Прогон всех unit + E2E тестов (UDP, TLS 1.3 Auto-Fallback, Multi-Node, SQLite Billing)
go test -v -race ./...

# Сборка всех сервисов
mkdir -p bin
CGO_ENABLED=1 go build -o bin/vpn-server ./cmd/vpn-server
CGO_ENABLED=1 go build -o bin/vpn-node ./cmd/vpn-node
CGO_ENABLED=0 go build -o bin/telegram-bot ./cmd/telegram-bot
CGO_ENABLED=0 go build -o bin/vpn-client-gui ./cmd/vpn-client-gui
CGO_ENABLED=0 go build -o bin/vpn-client ./cmd/vpn-client

# Боевой деплой на чистый Ubuntu / Debian VPS одной командой:
sudo ./scripts/install-vps.sh vpn.yourdomain.com MyStrongPass123 123456:ABC-DEF_YourTelegramBotToken
```
