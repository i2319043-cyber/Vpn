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

---

## Две редакции APK: Commercial и Demo Lab

Обе редакции собираются из одного кода с Gradle-флейворами и **устанавливаются на один смартфон одновременно**
(разные `applicationId` и разные `FileProvider` authorities).

| Файл релиза | Package ID | Название | Для кого |
|---|---|---|---|
| `AstraVPN-Commercial.apk` | `com.astravpn.pro` | **AstraVPN** | Клиенты. Ноль демо-кнопок, обновления только со своего сервера |
| `AstraVPN-Admin-Commercial.apk` | `com.astravpn.pro.admin` | **AstraVPN Admin** | Владелец. Прод-пульт без демо-стендов |
| `AstraVPN-Android.apk` | `com.astravpn.client` | **AstraVPN Lab** | Владелец. Живой облачный демо-сервер |
| `AstraVPN-Admin.apk` | `com.astravpn.admin` | **AstraVPN Admin Lab** | Владелец. Live Cloud Demo + офлайн-стенд на телефоне |

![Иконки AstraVPN и AstraVPN Lab на рабочем столе](docs/launcher-icons.png)

Лабораторные сборки используют отдельную фиолетовую иконку с плашкой **LAB**, поэтому на домашнем экране
их невозможно перепутать с рабочими приложениями. Иконки — векто��ные adaptive icons
(`app/src/demo/res`, `admin/src/demo/res`), масштабируются без потерь на любом экране.

### Что нового в коммерческой редакции (v2.4.0)

- **Вход одним ключом из бота**: поле «Ключ доступа» + «📋 Вставить» из буфера, QR-сканер, ручной ввод сервера — и
  автоподстановка по ссылкам `astravpn://connect?server=…&token=…`, `https://<домен>/connect/sub_…`, `astra-sub://…`.
- **Пресет РФ в один тап** в раздельном туннелировании: Сбер, Т-Банк, ВТБ, Альфа, ГПБ, Госуслуги/налоги,
  Яндекс Go/Карты/Маркет, Ozon, Wildberries, VK, Авито, МТС/МегаФон/Билайн/Т2.
- **Реальный пинг со смартфона**: TCP/HTTPS-замер с вашего LTE/Wi-Fi до каждой ноды (не серверная оценка),
  пересчёт при обновлении подписки и по кнопке «Пинг».
- **Жизненный цикл подписки**: дата окончания, «осталось N дней», карточки «Подписка истекла» с кнопками
  **«Продлить в Telegram»** и **«Поддержка»**.
- **Android 13+**: запрос разрешения на уведомления при первом запуске (иначе статус VPN скрыт).
- **Документы**: политика конфиденциальности и публичная оферта прямо в приложении.
- **Без переносов текста** в шапке, метриках канала и переключателях транспорта.

### Ссылки «Продлить» и «Поддержка»

Задаются на сервере и раздаются всем клиентам в манифесте подписки
(`bot_renew_url`, `support_url`, `privacy_url`):

```bash
# из мобильного Admin APK: вкладка «Опции» → «Ссылки для клиентов»
# или напрямую:
curl -X PUT https://vpn.example.com/api/settings \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"bot_renew_url":"https://t.me/your_bot","support_url":"https://t.me/your_support","privacy_url":"https://vpn.example.com/privacy"}'
```

### Самообновление APK без сторонних магазинов

Сервер раздаёт подписанные APK сам (`GET /download/AstraVPN.apk`, `GET /download/AstraVPN-Admin.apk`)
из каталога `downloads/` (переопределяется `ASTRAVPN_DOWNLOAD_DIR`). Клиент и Admin берут URL обновления из
`/api/client/v1/app-update` и `/api/admin/v1/app-update`, поэтому GitHub в коммерческой сборке не используется.

```bash
cp AstraVPN-Commercial.apk        /opt/astravpn/downloads/AstraVPN.apk
cp AstraVPN-Admin-Commercial.apk  /opt/astravpn/downloads/AstraVPN-Admin.apk
```

Чтобы «зашить» домен в APK заранее:

```bash
cd apps/android-client
gradle :app:assembleCommercialRelease -PastraControlPlaneUrl=https://vpn.example.com
```

### Один тап из Telegram-бота

Бот отдаёт кнопку **«🚀 Открыть AstraVPN»** на страницу `https://<домен>/connect/sub_…`
(флаг `--public-url` / переменная `ASTRAVPN_PUBLIC_URL`). Страница открывает приложение по deep link,
подставляет сервер и ключ, а если приложение не установлено — предлагает скачать APK с этого же сервера.
