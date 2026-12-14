#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TEST_DIR="$(mktemp -d)"
trap 'rm -rf "$TEST_DIR"' EXIT

mkdir -p "$TEST_DIR/bin" "$TEST_DIR/install/internal/store" "$TEST_DIR/downloads"
cat > "$TEST_DIR/install/internal/store/store.go" <<'EOF'
package store

const (
    CurrentAndroidVersionCode = 58
    CurrentAdminVersionCode = 8
)
EOF

make_test_apk() {
  local file="$1" fill="$2"
  printf 'PK' > "$file"
  head -c 1100000 /dev/zero | tr '\000' "$fill" >> "$file"
}

make_test_apk "$TEST_DIR/client-old.apk" O
make_test_apk "$TEST_DIR/admin-old.apk" o
make_test_apk "$TEST_DIR/client-new.apk" N
make_test_apk "$TEST_DIR/admin-new.apk" n
cp "$TEST_DIR/client-old.apk" "$TEST_DIR/downloads/AstraVPN.apk"
cp "$TEST_DIR/admin-old.apk" "$TEST_DIR/downloads/AstraVPN-Admin.apk"

cat > "$TEST_DIR/bin/curl" <<'MOCK'
#!/usr/bin/env bash
set -euo pipefail
url=""
output=""
args=("$@")
for ((i = 0; i < ${#args[@]}; i++)); do
  if [[ "${args[$i]}" == http://* || "${args[$i]}" == https://* ]]; then
    url="${args[$i]}"
  fi
  if [[ "${args[$i]}" == "-o" && $((i + 1)) -lt ${#args[@]} ]]; then
    output="${args[$((i + 1))]}"
  fi
done
case "$url" in
  */api/auth/status)
    printf '{"authenticated":false,"auth_disabled":false}\n'
    ;;
  */api/client/v1/app-update)
    printf '{"latest_version_code":%s}\n' "${FAKE_API_CODE:-58}"
    ;;
  */api/admin/v1/app-update)
    printf '{"latest_version_code":%s}\n' "${FAKE_ADMIN_API_CODE:-8}"
    ;;
  */download/*)
    name="${url##*/}"
    size="$(wc -c < "${FAKE_DOWNLOAD_DIR}/${name}" | tr -d '[:space:]')"
    printf 'HTTP/1.1 200 OK\r\nContent-Length: %s\r\nContent-Type: application/vnd.android.package-archive\r\n\r\n' \
      "$size" > "$output"
    ;;
  *)
    echo "unexpected mocked curl URL: ${url}" >&2
    exit 22
    ;;
esac
MOCK
chmod +x "$TEST_DIR/bin/curl"

common_env=(
  "PATH=${TEST_DIR}/bin:${PATH}"
  "ASTRAVPN_DIR=${TEST_DIR}/install"
  "ASTRAVPN_DOWNLOAD_DIR=${TEST_DIR}/downloads"
  "ASTRAVPN_HEALTH_URL=http://health.test"
  "FAKE_DOWNLOAD_DIR=${TEST_DIR}/downloads"
)

env "${common_env[@]}" "${ROOT}/scripts/publish-apk.sh" --files \
  "$TEST_DIR/client-new.apk" "$TEST_DIR/admin-new.apk" >/dev/null
cmp -s "$TEST_DIR/client-new.apk" "$TEST_DIR/downloads/AstraVPN.apk"
cmp -s "$TEST_DIR/admin-new.apk" "$TEST_DIR/downloads/AstraVPN-Admin.apk"

if env "${common_env[@]}" FAKE_API_CODE=57 "${ROOT}/scripts/publish-apk.sh" --files \
    "$TEST_DIR/client-old.apk" "$TEST_DIR/admin-old.apk" >/dev/null 2>&1; then
  echo "expected a version health-check failure" >&2
  exit 1
fi
cmp -s "$TEST_DIR/client-new.apk" "$TEST_DIR/downloads/AstraVPN.apk"
cmp -s "$TEST_DIR/admin-new.apk" "$TEST_DIR/downloads/AstraVPN-Admin.apk"

if env "${common_env[@]}" FAKE_ADMIN_API_CODE=7 "${ROOT}/scripts/publish-apk.sh" --files \
    "$TEST_DIR/client-old.apk" "$TEST_DIR/admin-old.apk" >/dev/null 2>&1; then
  echo "expected an admin version health-check failure" >&2
  exit 1
fi
cmp -s "$TEST_DIR/client-new.apk" "$TEST_DIR/downloads/AstraVPN.apk"
cmp -s "$TEST_DIR/admin-new.apk" "$TEST_DIR/downloads/AstraVPN-Admin.apk"
if find "$TEST_DIR/downloads" -maxdepth 1 -type d -name '.apk-publish.*' -print -quit | grep -q .; then
  echo "temporary publish staging directory was not cleaned" >&2
  exit 1
fi

echo "APK publication transaction and rollback tests passed"
