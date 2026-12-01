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

echo "[+] Добавление правил iptables MASQUERADE для ${VPN_SUBNET} -> ${WAN_IF}..."
iptables -t nat -C POSTROUTING -s "${VPN_SUBNET}" -o "${WAN_IF}" -j MASQUERADE 2>/dev/null || \
  iptables -t nat -A POSTROUTING -s "${VPN_SUBNET}" -o "${WAN_IF}" -j MASQUERADE

iptables -C FORWARD -s "${VPN_SUBNET}" -j ACCEPT 2>/dev/null || \
  iptables -A FORWARD -s "${VPN_SUBNET}" -j ACCEPT

iptables -C FORWARD -d "${VPN_SUBNET}" -m state --state RELATED,ESTABLISHED -j ACCEPT 2>/dev/null || \
  iptables -A FORWARD -d "${VPN_SUBNET}" -m state --state RELATED,ESTABLISHED -j ACCEPT

echo "[✓] NAT успешно настроен."
