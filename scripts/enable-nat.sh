#!/usr/bin/env bash
set -euo pipefail

# Настройка IPv4 Forwarding и NAT (MASQUERADE) на Linux VPS для выхода VPN-клиентов в интернет
VPN_SUBNET="${1:-10.8.0.0/24}"
WAN_IF="${2:-$(ip route show default | awk '/default/ {print $5; exit}')}"

if [[ -z "${WAN_IF}" ]]; then
  echo "Не удалось автоматически определить внешний интерфейс. Укажите его вторым аргументом: ./scripts/enable-nat.sh 10.8.0.0/24 eth0"
  exit 1
fi

echo "[+] Включение IPv4 forwarding..."
sysctl -w net.ipv4.ip_forward=1

# ---------------------------------------------------------------------------
# Буферы UDP-сокетов.
#
# Сервер просит у ядра 4 МБ на приём и отправку (engine/udpbuf.go), но ядро молча
# обрезает запрос до net.core.rmem_max / wmem_max. На Ubuntu по умолчанию это
# ~208 КБ, и всплеск трафика (видео, длинная страница, реаттач мобильной сети)
# переполняет очередь. Потерянный внутри TCP пакет стоит ретрансмита, а потерянный
# ответ на handshake или keepalive — целого переподключения.
#
# Файл пишем один раз и не перезаписываем, если владелец уже что-то подкрутил.
# ---------------------------------------------------------------------------
SYSCTL_FILE="/etc/sysctl.d/99-astravpn.conf"
if [[ ! -f "${SYSCTL_FILE}" ]]; then
  cat > "${SYSCTL_FILE}" <<'EOF'
# AstraVPN — большие буферы для UDP-сокета туннеля.
# Ядро удваивает значение, поэтому 8 МБ здесь = ~8 МБ эффективного sk_rcvbuf.
net.core.rmem_max = 8388608
net.core.wmem_max = 8388608
net.core.rmem_default = 1048576
net.core.wmem_default = 1048576
EOF
  echo "[+] Записан ${SYSCTL_FILE} (буферы сокетов 8 МБ)"
fi
sysctl -q -p "${SYSCTL_FILE}" 2>/dev/null || echo "    [!] sysctl -p ${SYSCTL_FILE} не применился"
echo "    rmem_max=$(sysctl -n net.core.rmem_max 2>/dev/null || echo '?') wmem_max=$(sysctl -n net.core.wmem_max 2>/dev/null || echo '?')"

echo "[+] Добавление правил iptables MASQUERADE для ${VPN_SUBNET} -> ${WAN_IF}..."
iptables -t nat -C POSTROUTING -s "${VPN_SUBNET}" -o "${WAN_IF}" -j MASQUERADE 2>/dev/null || \
  iptables -t nat -A POSTROUTING -s "${VPN_SUBNET}" -o "${WAN_IF}" -j MASQUERADE

iptables -C FORWARD -s "${VPN_SUBNET}" -j ACCEPT 2>/dev/null || \
  iptables -A FORWARD -s "${VPN_SUBNET}" -j ACCEPT

iptables -C FORWARD -d "${VPN_SUBNET}" -m state --state RELATED,ESTABLISHED -j ACCEPT 2>/dev/null || \
  iptables -A FORWARD -d "${VPN_SUBNET}" -m state --state RELATED,ESTABLISHED -j ACCEPT

# ---------------------------------------------------------------------------
# MSS clamping — без этого большие загрузки и стриминг молча рвутся.
#
# Клиент шлёт пакеты с MSS ~1460 (стандарт Ethernet), но внутри туннеля MTU 1380,
# а шифрование съедает ещё ~48 байт. Пакет не помещается и отбрасывается:
# короткие запросы проходят, а загрузка файлов/видео ломается.
# Правило подрезает MSS у проходящих TCP-соединений до размера, который влезает.
# ---------------------------------------------------------------------------
# Арифметика при MTU туннеля 1380 (значение по умолчанию в панели):
#   MSS + 40 байт заголовков IPv4/TCP = 1280 байт внутреннего пакета,
#   + 2 байта префикса длины + 16 байт тега GCM + 16 байт заголовка протокола = 1314,
#   + 28 байт внешних UDP/IP = 1342 байта в проводе — заметно ниже 1500 байт пути.
#   Теоретический максимум для MTU 1380 — MSS 1340, оставляем ~100 байт запаса
#   на PPPoE/CGNAT и вложенные туннели.
# Третий аргумент или ASTRAVPN_MSS позволяет подставить своё значение.
MSS_CLAMP="${3:-${ASTRAVPN_MSS:-1240}}"

echo "[+] Добавление MSS clamping (MSS ${MSS_CLAMP})..."
# TCPMSS-матч действует только на SYN; ставим правило в обе стороны, чтобы и клиент,
# и сайт узнали о маленьком MSS и не слали пакеты, которые не влезают в туннель.
iptables -t mangle -C FORWARD -s "${VPN_SUBNET}" -p tcp --tcp-flags SYN,RST SYN \
  -j TCPMSS --set-mss "${MSS_CLAMP}" 2>/dev/null || \
  iptables -t mangle -A FORWARD -s "${VPN_SUBNET}" -p tcp --tcp-flags SYN,RST SYN \
  -j TCPMSS --set-mss "${MSS_CLAMP}"

iptables -t mangle -C FORWARD -d "${VPN_SUBNET}" -p tcp --tcp-flags SYN,RST SYN \
  -j TCPMSS --set-mss "${MSS_CLAMP}" 2>/dev/null || \
  iptables -t mangle -A FORWARD -d "${VPN_SUBNET}" -p tcp --tcp-flags SYN,RST SYN \
  -j TCPMSS --set-mss "${MSS_CLAMP}"

# Проверяем, что правила действительно встали, а не молча отказали: без clamping
# крупные загрузки и видео ломаются не сразу, а на первом большом пакете.
if iptables -t mangle -C FORWARD -s "${VPN_SUBNET}" -p tcp --tcp-flags SYN,RST SYN \
     -j TCPMSS --set-mss "${MSS_CLAMP}" 2>/dev/null &&
   iptables -t mangle -C FORWARD -d "${VPN_SUBNET}" -p tcp --tcp-flags SYN,RST SYN \
     -j TCPMSS --set-mss "${MSS_CLAMP}" 2>/dev/null; then
  echo "[✓] NAT и MSS clamping (${MSS_CLAMP}) настроены."
else
  echo "[✗] правила MSS не встали — крупные пакеты будут теряться."
  echo "    Проверьте наличие модуля: modprobe xt_TCPMSS && iptables -t mangle -L -n"
  exit 1
fi
