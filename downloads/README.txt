Положите сюда два подписанных файла коммерческой сборки:
  AstraVPN.apk        — клиент для пользователей   (applicationId com.astravpn.pro)
  AstraVPN-Admin.apk  — пульт владельца            (applicationId com.astravpn.pro.admin)

Клиенты получают ссылки автоматически:
  GET https://<домен>/download/AstraVPN.apk
  GET https://<домен>/download/AstraVPN-Admin.apk

Каталог можно переопределить переменной окружения ASTRAVPN_DOWNLOAD_DIR.
