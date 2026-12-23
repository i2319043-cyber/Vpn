# AstraVPN — Custom Commercial VPN Platform (Go + Android + Multi-Node + Telegram Billing)

Полный стек собственного коммерческого VPN-сервиса на Go с кастомным протоколом шифрования **AstraVPN v1**, Android-клиентом (Jetpack Compose + `gomobile` SDK), горизонтальным кластером VPS-узлов, продажами через Telegram-бота и автодеплоем на сервер.

---

## Что реализовано

1. **Собственный Dual-Transport протокол `AstraVPN v1` (`internal/crypto`, `internal/protocol`, `internal/engine`)**:
   - Взаимная аутентификация **X25519 + PSK + HKDF-SHA256**, шифрование **AES-256-GCM**, защита от replay-атак (64-пакетное скользящее окно) и случайный DPI-паддинг размеров пакетов.
   - **Обход жёсткого DPI и блокировки UDP (Вариант 3)**: режим `auto` пробует быстрый UDP (`:51820`), а если провайдер режет или дросселирует UDP — прозрачно переключает туннель внутрь **TCP / TLS 1.3** (`:8443` / `:443`, ALPN `h2`/`http/1.1`).

2. **Автоматизация продаж: Telegram-бот, Вебхуки и QR-коды (`cmd/telegram-bot`, `internal/api/billing_qr.go`) (Вариант 1)**:
   - Демон бота `cmd/telegram-bot` (меню тарифов, выдача **бесплатного теста на 3 дня** 1 раз на Telegram ID, личный кабинет и кнопка скачивания `.apk`).
   - Проверка подписи Crypto Pay `crypto-pay-api-signature` и обработка только подтверждённых `invoice_paid` USDT-счетов; повторные вебхуки не начисляют дни повторно.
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

## Демо-стенд: как обновить и перезапустить

Демо-стенд — это job `Temporary Live Cloud Demo Server` в GitHub Actions. Он поднимает
настоящий сервер (kernel TUN + NAT + SQLite) на раннере GitHub и открывает публичный
HTTPS/WSS-туннель. **Ничего на своём компьютере или VPS запускать не нужно.**

### Что перезапускает стенд

| Действие | Результат |
|---|---|
| `git push` | обновляет код/APK, но **не запускает** live-demo |
| Кнопка Live Demo в Lab | приложение запускает `live-demo.yml` на `main`; предыдущая сессия отменяется |
| Прошло 105 минут после публикации активного адреса | endpoint становится неактивным, стенд завершает работу |

У job есть предохранительный лимит 119 минут на запуск, активную сессию и штатное завершение.

### Обновить стенд после правок в коде

Приложение запускает workflow на ветке `main`: правки из другой ветки начнут использоваться
только после их слияния в `main`. Сам `git push` live-demo не запускает.

1. Слить проверенные изменения в `main`.
2. В Lab нажать **«🌐 Живой облачный демо-сервер»** — приложение отправит `workflow_dispatch`.
3. Проверить запуск workflow **Launch Lab Demo Server** в GitHub Actions.

Когда сессия активна, endpoint содержит `"active": true` и адрес туннеля. Через 105 минут
после его публикации workflow обновит endpoint на `"active": false` и выключит временный стенд.

### Перезапустить стенд, ничего не меняя

В Lab повторно нажать **«🌐 Живой облачный демо-сервер»**. Это запустит новую сессию;
предыдущая сессия для той же ветки будет отменена. Не запускайте параллельный run без нужды:
во время переключения новый endpoint публикуется только после проверки туннеля.

### Что нужно делать в приложении (Lab)

1. Открыть **AstraVPN Lab** (`com.astravpn.client`) или **AstraVPN Admin Lab**.
2. Нажать **«🌐 Живой облачный демо-сервер»**.
3. Приложение само скачает `live-demo-endpoint.json`, переберёт зеркала, выберет живые
   и подключится. Адрес руками вводить не нужно.

Если стенд перезапустили, пока приложение было открыто, — достаточно нажать кнопку ещё раз.
При следующем запуске приложение само заметит, что старый адрес мёртв, и найдёт новый
(это работает **только в Lab**; коммерческие сборки демо-стенд не видят вообще).

### Когда стенд «не работает» — что проверить

| Симптом | Причина | Что делать |
|---|---|---|
| `"active": false` в JSON | стенд не поднялся или 105-минутная сессия завершилась | проверить лог job'а; для новой сессии нажать кнопку в Lab |
| Сессия завершилась раньше 105 минут | запуск/туннель оборвался или job достиг hard timeout | проверить conclusion и логи в Actions; не считать VPN рабочим без проверки на телефоне |
| Job длится около 119 минут | сработал предохранительный `timeout-minutes: 119` | изучить, почему долгий запуск/cleanup; активный адрес не должен оставаться опубликованным |
| Job зелёный, но адрес старый | кэш приложения или endpoint не обновился | повторно нажать кнопку в Lab и проверить release endpoint |
| `HTTP 503` при входе | стенд ещё стартует | подождать 2-3 минуты |
| Приложение показывает ошибку демо | все зеркала недоступны из вашей сети | проверить причину в логах до повторного запуска |

### Демо-стенд vs свой VPS

Демо-стенд — **временный** и общий (в нём демо-подписка и пароль `admin` в открытом JSON).
Для реальных клиентов он не годится: используйте свой VPS (раздел ниже), там адрес
постоянный, а данные — только ваши.

---

## Свой сервер: как поднять и как управлять

Демо-стенд в GitHub Actions — временный (до 105 минут активной работы, запускается из Lab).
Постоянный сервис ставится на обычный VPS за один шаг.

### 1. Установка (один раз)

Нужен чистый VPS с **Ubuntu 22.04+/Debian 12**, root-доступ и белый IP.
Минимум: 1 CPU, 1 ГБ RAM, 10 ГБ диска. Откройте в firewall (или в панели провайдера)
**UDP 51820**, **TCP 8443**, **TCP 80** и **TCP 443**.

```bash
# на сервере
apt-get update && apt-get install -y git
git clone https://github.com/i2319043-cyber/Vpn.git
cd Vpn
sudo ./scripts/install-vps.sh vpn.вашдомен.ru 'МойПароль123' '123456:ABC-DEF_токен_бота'
```

Аргументы: `домен` (можно оставить пустым — тогда будет IP), `пароль админки`, `токен бота` (необязательно).
Домен должен уже указывать A-записью на IP сервера — Caddy сам получит Let's Encrypt сертификат.

Скрипт делает всё сам: ставит Go/Caddy, собирает бинарники, включает NAT, поднимает
systemd-сервисы, настраивает HTTPS и **прописывает публичные адреса узла** в панели.

### 2. Проверка

```bash
systemctl status astravpn-server     # должно быть active (running)
curl -s http://127.0.0.1:8080/api/auth/status
```

В панели (`https://вашдомен`) в настройках должно стоять:
`public_endpoint = вашдомен:51820`, `public_tls_endpoint = вашдомен:8443`.
Если там `127.0.0.1` — клиенты не смогут подключиться, задайте адреса вручную.

### YooKassa (RUB): проверка платежей через API

Укажите HTTPS webhook URL `https://вашдомен/api/billing/v1/webhook/yookassa` в настройках YooKassa. Уведомление само по себе не подтверждает оплату: Control Plane получает платёж по `object.id` через `GET /v3/payments/{id}` с Basic Auth и сверяет `paid`, `status`, сумму, валюту и `metadata.order_id`.

Добавьте `YOOKASSA_SHOP_ID` и `YOOKASSA_SECRET_KEY` в root-only `/opt/astravpn/.env`; этот файл загружают оба сервиса. Не храните их в Git и не отправляйте в чат. После изменения окружения перезапустите `astravpn-server` и `astravpn-bot`. Кнопки оплаты картой появляются в боте только при наличии обоих значений; Control Plane тоже откажет в создании заказа, если его ключи не загружены. Проверка не выполняет платежей: она только запрашивает статус payment ID в YooKassa по входящему notification.

### Crypto Pay (USDT): безопасная настройка (необязательно)

Для реальных USDT-счетов создайте Crypto Pay app в `@CryptoBot` → **Crypto Pay → My Apps** и включите Webhooks. Укажите HTTPS URL:
`https://вашдомен/api/billing/v1/webhook/cryptobot`.

В `/etc/astravpn/cryptopay.env` задайте API token этого Crypto Pay app (тот же токен, которым бот вызывает `createInvoice`). Этот файл загружают сервер и Telegram-бот; он не хранится в базе настроек и не возвращается Admin API. Установщик создаёт файл с правами root-only; если настраиваете вручную:

```bash
sudo install -d -o root -g root -m 700 /etc/astravpn
sudo touch /etc/astravpn/cryptopay.env
sudo chown root:root /etc/astravpn/cryptopay.env
sudo chmod 600 /etc/astravpn/cryptopay.env
sudoedit /etc/astravpn/cryptopay.env
```

В редактор добавьте одну строку, заменив значение локально и не отправляя токен в Git или чат:

```dotenv
CRYPTO_PAY_API_TOKEN=PASTE_YOUR_CRYPTOPAY_APP_TOKEN_HERE
```

После сохранения перезапустите сервер и, если установлен, бот:

```bash
sudo systemctl restart astravpn-server
sudo systemctl restart astravpn-bot
```

Crypto Pay подписывает **неразобранное тело HTTP-запроса** HMAC-SHA-256 с ключом `SHA256(CRYPTO_PAY_API_TOKEN)`; сервер проверяет заголовок `crypto-pay-api-signature`, тип `invoice_paid`, статус `paid`, crypto-деноминацию `USDT` и сумму счёта в сравнении с заказом. Повторная доставка безопасна и не начисляет дни дважды; неоплаченный/отменённый заказ, чужой provider, другая валюта или сумма не принимаются. Не заменяйте API token старым `WebhookSecret` из настроек: это разные ключи и форматы подписи. Если серверный токен не настроен, вебхук отклоняется; бот не сообщает о созданном Crypto Pay-счёте, если провайдер не вернул рабочую ссылку.

Для Docker Compose задайте обязательный сильный `ASTRAVPN_ADMIN_PASSWORD` в отдельном root-only env-файле (`chmod 600`); при отсутствии сервер и Compose откажутся запускаться с небезопасным паролем по умолчанию. В этот же файл можно поместить `CRYPTO_PAY_API_TOKEN`. Затем запустите:

```bash
docker compose --env-file /etc/astravpn/compose.env up -d --force-recreate astravpn
```

Compose публикует HTTP-панель только на loopback (`127.0.0.1:8080`), чтобы доступ к ней шёл через настроенный HTTPS reverse proxy. Не добавляйте секретный env-файл в Git.

Формат и правила подписи: [официальная документация Crypto Pay API](https://help.send.tg/en/articles/10279948-crypto-pay-api).

### Банковский перевод: только ручное подтверждение

В Admin Console откройте **TG-Бот и Оплаты → Банковский перевод с ручной проверкой**. Форма изначально выключена и не содержит страны, валюты, цен, реквизитов или QR по умолчанию. Чтобы включить способ оплаты, укажите фактическую страну и валюту своего счёта, точные цены тарифов и как минимум текстовые реквизиты либо проверенный QR-payload из своего банка. Получателя и название банка можно указать отдельно. После сохранения бот покажет этот способ рядом с другими вариантами оплаты.

Заказ сохраняет снимок реквизитов, показанный покупателю. Кнопка **«Я перевёл»** сразу выдаёт доступ на срок тарифа и переводит заказ в `awaiting_review`, но не подтверждает оплату. Администратор должен лично сверить поступление по выписке и нажать **«Подтвердить поступление»**; повторного продления не будет. Если деньги не поступили, нажмите **«Заблокировать аккаунт»** в истории заказов. Блокировка выполняется вручную и действует до ручной разблокировки в админке. До завершения проверки клиент не может получить доступ по другому неподтверждённому банковскому заказу. API банков и автоматическое подтверждение для этого сценария не подключаются. Если авторизация администраторов отключена, подтверждение банковских переводов запрещено.

### 3. Обслуживание и ручной резервный запуск

```bash
# безопасно обновить серверный код; Android-релиз без готовых APK автоматически отложится
sudo /opt/astravpn/scripts/auto-update.sh

# сертификат Let's Encrypt для TLS-фолбэка туннеля (порт 8443)
sudo /opt/astravpn/scripts/tls-cert.sh вашдомен.duckdns.org

# логи
journalctl -u astravpn-server -f
journalctl -u astravpn-bot -f

# перезапуск / остановка
systemctl restart astravpn-server
systemctl stop astravpn-server

# резервная копия базы (SQLite WAL)
cp /opt/astravpn/data/astravpn.db /root/backup-$(date +%F).db
```

Сервер поднимается автоматически при загрузке VPS (`systemctl enable`) и перезапускается
при падении (`Restart=always`). Руками его запускать не нужно — только после правок кода.

### 4. Обновление сервера и APK на выбранной ветке

`astravpn-autoupdate.timer` проверяет ветку из `ASTRAVPN_BRANCH` или текущую ветку checkout раз в сутки
(04:30 по локальному времени VPS, со случайной задержкой до 45 минут; после пропущенного запуска проверит при загрузке).
Он автоматически собирает и устанавливает серверный код с вершины только этой ветки. Если изменились
`apps/android-client` или `internal/store/store.go`, обновление откладывается до передачи соответствующих APK.

GitHub Actions после успешной сборки публикует Commercial APK в prerelease `branch-build`; это **не запускает
деплой на VPS**. На текущей ветке APK берутся серверным `/root/update-from-branch.sh`: он сверяет SHA сборки с
вершиной ветки, скачивает клиентский и Admin APK и вызывает `auto-update.sh` с `--require-apk`, `--expected-commit`
и `--apk-dir`. Это ручной шаг для релизов Android/версии.

При обычном обновлении только серверного кода APK не передаются, и `auto-update.sh` оставляет уже опубликованные
файлы без изменений. Не запускайте на этом VPS `publish-apk.sh` без аргументов: этот режим берёт файлы из
официального `latest-apk`, который может отставать от `branch-build`. Для явной ручной публикации используйте
проверенную пару Commercial APK как `publish-apk.sh --files <client.apk> <admin.apk>`.

Ручной запуск обновления с подготовленными файлами должен содержать точный SHA и абсолютный каталог, например:

```bash
sudo /opt/astravpn/scripts/auto-update.sh --force --require-apk \
  --branch arena/1b3f5b23-vpn --expected-commit <полный-SHA> --apk-dir /tmp/release
```

Скрипт проверяет здоровье Control Plane и ссылки загрузки; если обязательная публикация APK не проходит,
он откатывает серверный бинарник, systemd unit и APK. Остановленную службу он автоматически не поднимает.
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
их невозможно перепутать с рабочими приложениями. Иконки — векторные adaptive icons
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

### Настройка цен подписки

В актуальном AstraVPN Admin: **«Касса» → «Тарифы»**. Укажите месячную базу отдельно для RUB, Telegram Stars и USDT, затем задайте скидку для 3 месяцев и 1 года. Итоговые суммы для сроков 3 и 12 месяцев рассчитываются автоматически; RUB и Stars округляются до целого, USDT — до центов. Настройка хранится в серверной базе, а бот подтягивает обновлённые цены из `/api/billing/v1/plans`. Уже созданные счета сохраняют свою сумму; новые счета используют новые цены.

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
