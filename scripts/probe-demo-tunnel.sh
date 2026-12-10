#!/usr/bin/env bash
# Run on the disposable demo runner, never on a user's VPS. Checks HTTPS through a
# public WebSocket VPN using a dedicated temporary peer and isolated client namespace.
# Requires ASTRA_PROBE_TOKEN (local panel bearer token), compiled vpn-client, iproute2,
# iptables, curl, jq and root. Results prove only this runner's path, not Android's.
set -euo pipefail
if [[ ${EUID} -ne 0 || $# -ne 2 || -z ${ASTRA_PROBE_TOKEN:-} ]]; then
  echo 'usage: root ASTRA_PROBE_TOKEN=... probe-demo-tunnel.sh https://mirror /path/to/vpn-client' >&2
  exit 2
fi
mirror=${1%/}; client=$2
[[ $mirror =~ ^https://[a-zA-Z0-9.-]+(:[0-9]+)?$ && -x $client ]] || { echo 'invalid mirror or client' >&2; exit 2; }
command -v ip >/dev/null; command -v iptables >/dev/null; command -v jq >/dev/null; command -v getent >/dev/null; command -v python3 >/dev/null
mirror_host=${mirror#https://}
mirror_name=${mirror_host%%:*}
if [[ $mirror_host == *:* ]]; then mirror_port=${mirror_host##*:}; else mirror_port=443; fi
work=$(mktemp -d); chmod 700 "$work"
ns="astraprobe$$"; hostif="aph$$_h"; nsif="apn$$_n"
peer_id=''; proc=''; nat=0; fw_out=0; fw_in=0; netns_created=0; link_created=0; nsdir_created=0; outif=''
cleanup() {
  set +e
  [[ -n $proc ]] && kill "$proc" 2>/dev/null
  [[ -n $proc ]] && wait "$proc" 2>/dev/null
  [[ $fw_in == 1 ]] && iptables -D FORWARD -i "$outif" -o "$hostif" -d 169.254.247.0/30 -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT 2>/dev/null
  [[ $fw_out == 1 ]] && iptables -D FORWARD -i "$hostif" -o "$outif" -s 169.254.247.0/30 -j ACCEPT 2>/dev/null
  [[ $nat == 1 ]] && iptables -t nat -D POSTROUTING -s 169.254.247.0/30 -o "$outif" -j MASQUERADE 2>/dev/null
  [[ $netns_created == 1 ]] && ip netns del "$ns" 2>/dev/null
  [[ $link_created == 1 ]] && ip link del "$hostif" 2>/dev/null
  [[ -n $peer_id ]] && curl -fsS --noproxy '*' --max-time 5 -X DELETE -H "Authorization: Bearer $ASTRA_PROBE_TOKEN" "http://127.0.0.1:8080/api/peers/$peer_id" >/dev/null 2>&1
  if [[ $nsdir_created == 1 ]]; then
    rm -f "/etc/netns/$ns/hosts"
    rmdir "/etc/netns/$ns" 2>/dev/null
  fi
  rm -rf "$work"
}
trap cleanup EXIT
report_client_diagnostics() {
  echo '--- probe client diagnostics ---' >&2
  if [[ -s "$work/client.log" ]]; then
    # The WSS URL contains a per-install secret path; keep it out of public Actions logs.
    sed -E 's#(wss?://[^/[:space:]]+/)[^[:space:]]+#\1<redacted>#g' "$work/client.log" | tail -n 40 >&2 || true
  else
    echo 'client log is empty' >&2
  fi
  if [[ $netns_created == 1 ]]; then
    ip -n "$ns" -o addr show >&2 || true
    ip -n "$ns" route show table all >&2 || true
    ip -n "$ns" -s link show dev astracheck >&2 || true
  fi
}
outif=$(ip route show default | awk 'NR==1 {print $5}')
[[ -n $outif ]] || { echo 'no default interface' >&2; exit 1; }
# Resolve the public mirror outside the isolated namespace, then pin only that hostname in
# the namespace's private /etc/hosts. This avoids depending on runner-local DNS stubs such as
# 127.0.0.53 while preserving TLS SNI and certificate validation for the real mirror hostname.
mirror_ip=$(getent ahostsv4 "$mirror_name" | awk 'NR==1 {print $1}')
[[ $mirror_ip =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo 'mirror DNS lookup failed' >&2; exit 1; }
[[ ! -e "/etc/netns/$ns" ]] || { echo 'diagnostic namespace name already exists' >&2; exit 1; }
# Do not print API responses: they contain subscription tokens and private keys.
curl -fsS --noproxy '*' --max-time 10 -X POST -H "Authorization: Bearer $ASTRA_PROBE_TOKEN" \
  -H 'Content-Type: application/json' -d '{"name":"temporary-connectivity-probe","expires_in_days":1}' \
  http://127.0.0.1:8080/api/peers >"$work/peer.json"
peer_id=$(jq -er '.peer.id | select(test("^[a-zA-Z0-9_-]+$"))' "$work/peer.json")
peer_sub_token=$(jq -er '.peer.subscription_token | select(type == "string" and length > 0)' "$work/peer.json")
encoded_sub_token=$(jq -nr --arg token "$peer_sub_token" '$token | @uri')
# Exercise the same public subscription endpoint the Android app uses, with Java's default
# Accept header (which can expose HTML interstitials hidden by an application/json probe).
curl -fsS --noproxy '*' --max-time 10 --resolve "$mirror_name:$mirror_port:$mirror_ip" \
  -H 'Accept: text/html, image/gif, image/jpeg, */*; q=0.2' \
  "$mirror/api/client/v1/subscription/$encoded_sub_token?device_id=astra-probe-runner&platform=android&device_name=AstraVPN%20Probe&app_version=ci-probe" \
  >"$work/manifest.json"
# Decode the exact AstraURI returned to the app. Pin the WSS endpoint advertised by the
# manifest so this probe follows the same URL and TLS SNI as Android's cached ws_endpoint.
python3 - "$work/manifest.json" "$work/config.json" "$mirror_host" <<'PY'
import base64
import json
import os
import sys
from urllib.parse import urlsplit

manifest_path, config_path, expected_authority = sys.argv[1:]
with open(manifest_path, encoding="utf-8") as source:
    manifest = json.load(source)
if not manifest.get("allowed"):
    raise SystemExit("temporary peer subscription is not allowed")
nodes = manifest.get("nodes") or []
if not nodes:
    raise SystemExit("public subscription returned no VPN nodes")
recommended = manifest.get("recommended_node_id")
node = next((entry for entry in nodes if entry.get("id") == recommended), nodes[0])
uri = node.get("astra_uri", "")
if not uri.startswith("astra://"):
    raise SystemExit("public subscription returned no AstraURI")
payload = uri[len("astra://"):].split("#", 1)[0]
raw = base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4))
profile = json.loads(raw)
wss = manifest.get("ws_endpoint") or profile.get("tls_endpoint", "")
expected = urlsplit("https://" + expected_authority)
actual = urlsplit(wss)
if actual.scheme != "wss" or actual.hostname != expected.hostname:
    raise SystemExit("subscription advertised WSS on a different host")
if (actual.port or 443) != (expected.port or 443):
    raise SystemExit("subscription advertised WSS on a different port")
if not actual.path.startswith("/ws/"):
    raise SystemExit("subscription omitted the per-install WSS path")
if not profile.get("server_endpoint", "").endswith(":9"):
    raise SystemExit("demo profile is not configured for WebSocket-only transport")
profile["tls_endpoint"] = wss
with open(config_path, "w", encoding="utf-8") as target:
    json.dump(profile, target)
os.chmod(config_path, 0o600)
PY
# Direct UDP is not used; this validates the exact mirror's WebSocket path.
ip netns add "$ns"; netns_created=1
mkdir -p /etc/netns
mkdir "/etc/netns/$ns"; nsdir_created=1
install -m 644 /etc/hosts "$work/hosts"
printf '%s %s\n' "$mirror_ip" "$mirror_name" >>"$work/hosts"
install -m 644 "$work/hosts" "/etc/netns/$ns/hosts"
ip link add "$hostif" type veth peer name "$nsif"; link_created=1
ip link set "$nsif" netns "$ns"
ip addr add 169.254.247.1/30 dev "$hostif"; ip link set "$hostif" up
ip -n "$ns" link set lo up; ip -n "$ns" addr add 169.254.247.2/30 dev "$nsif"; ip -n "$ns" link set "$nsif" up
ip -n "$ns" route add default via 169.254.247.1
iptables -t nat -A POSTROUTING -s 169.254.247.0/30 -o "$outif" -j MASQUERADE; nat=1
iptables -I FORWARD 1 -i "$hostif" -o "$outif" -s 169.254.247.0/30 -j ACCEPT; fw_out=1
iptables -I FORWARD 1 -i "$outif" -o "$hostif" -d 169.254.247.0/30 -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT; fw_in=1
ip netns exec "$ns" "$client" --config "$work/config.json" --tun astracheck >"$work/client.log" 2>&1 & proc=$!
for _ in $(seq 1 30); do
  if [[ -f "$work/client.log" ]] && grep -q 'Tunnel established in' "$work/client.log" && ip -n "$ns" link show astracheck >/dev/null 2>&1; then break; fi
  if ! kill -0 "$proc" 2>/dev/null; then
    echo 'VPN handshake failed' >&2
    report_client_diagnostics
    exit 1
  fi
  sleep 1
done
if ! grep -q 'Tunnel established in' "$work/client.log"; then
  echo 'VPN handshake timed out' >&2
  report_client_diagnostics
  exit 1
fi
if ! ip -n "$ns" link show astracheck >/dev/null 2>&1; then
  echo 'VPN interface did not start' >&2
  report_client_diagnostics
  exit 1
fi
# Pin one HTTPS destination to TUN; outer WSS traffic continues via the veth.
target_ip=$(getent ahostsv4 github.com | awk 'NR==1 {print $1}')
[[ $target_ip =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo 'DNS failed' >&2; exit 1; }
ip -n "$ns" route add "$target_ip/32" dev astracheck
if ! transfer_result=$(ip netns exec "$ns" curl -fsS --noproxy '*' --resolve "github.com:443:$target_ip" \
     --connect-timeout 10 --max-time 25 -o /dev/null -w '%{http_code} %{size_download}' https://github.com/); then
  echo 'FAIL: HTTPS request through isolated VPN tunnel did not complete' >&2
  [[ -z $transfer_result ]] || echo "partial transfer summary (HTTP status, bytes): $transfer_result" >&2
  report_client_diagnostics
  exit 1
fi
read -r http_status downloaded_bytes <<<"$transfer_result"
if [[ ! $http_status =~ ^[0-9]{3}$ || ! $downloaded_bytes =~ ^[0-9]+([.][0-9]+)?$ ]]; then
  echo "FAIL: HTTPS transfer returned malformed completion metrics: $transfer_result" >&2
  report_client_diagnostics
  exit 1
fi
if [[ $http_status != 200 ]] || ! awk -v bytes="$downloaded_bytes" 'BEGIN { exit !(bytes > 0) }'; then
  echo "FAIL: HTTPS request returned HTTP $http_status with $downloaded_bytes body bytes" >&2
  report_client_diagnostics
  exit 1
fi
echo "PASS: complete HTTPS GET through isolated VPN tunnel: HTTP $http_status, $downloaded_bytes body bytes"
