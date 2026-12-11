#!/usr/bin/env bash
# Best-effort shutdown cleanup for a temporary GitHub Actions demo run.
# Never let an older run deactivate an endpoint published by a newer run.
set -u

repo=${GITHUB_REPOSITORY:-i2319043-cyber/Vpn}
run_id=${GITHUB_RUN_ID:-}
release_tag=${LIVE_DEMO_RELEASE_TAG:-latest-apk}

if [[ -z "$run_id" ]]; then
  echo "::warning::GITHUB_RUN_ID is unavailable; leaving the demo endpoint unchanged."
  exit 0
fi

work_dir=$(mktemp -d "${TMPDIR:-/tmp}/astravpn-demo-offline.XXXXXX") || {
  echo "::warning::Could not create temporary cleanup directory; leaving endpoint unchanged."
  exit 0
}
trap 'rm -rf -- "$work_dir"' EXIT

download_dir="$work_dir/current"
upload_dir="$work_dir/offline"
mkdir -p "$download_dir" "$upload_dir"

# gh can expose a temporary signed asset URL in its error text; suppress it from Actions logs.
if ! gh release download "$release_tag" \
  --repo "$repo" \
  --pattern live-demo-endpoint.json \
  --dir "$download_dir" >/dev/null 2>&1; then
  echo "::warning::Could not read the published endpoint; leaving it unchanged."
  exit 0
fi

current_endpoint="$download_dir/live-demo-endpoint.json"
if [[ ! -s "$current_endpoint" ]] || \
  ! jq -e --arg run_id "$run_id" '.active == true and .run_id == $run_id' \
    "$current_endpoint" >/dev/null 2>&1; then
  echo "No active endpoint belongs to run $run_id; skipping shutdown publication."
  exit 0
fi

offline_endpoint="$upload_dir/live-demo-endpoint.json"
if ! jq --arg ended "$(date -u +%Y-%m-%dT%H:%M:%SZ)" '
  .active = false
  | .reason = "temporary GitHub demo session ended"
  | .live_url = ""
  | .pinggy_url = ""
  | .serveo_url = ""
  | .backup_url = ""
  | .mirror_urls = []
  | .wss_endpoint = ""
  | .demo_sub_token = ""
  | .admin_password = ""
  | .ended_at = $ended
' "$current_endpoint" > "$offline_endpoint"; then
  echo "::warning::Could not prepare the inactive endpoint; leaving it unchanged."
  exit 0
fi

for attempt in 1 2 3; do
  if gh release upload "$release_tag" "$offline_endpoint" \
    --repo "$repo" --clobber >/dev/null 2>&1; then
    echo "Published inactive demo endpoint after run $run_id ended."
    exit 0
  fi
  [[ $attempt -eq 3 ]] || sleep 2
done

echo "::warning::Could not publish the inactive demo endpoint after run $run_id ended."
exit 0
