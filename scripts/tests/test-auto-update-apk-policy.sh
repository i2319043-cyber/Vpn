#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
UPDATER="${ROOT}/scripts/auto-update.sh"

# A deployment requiring APKs must be tied to an explicit staged pair. This guard runs
# before the root check, so it can be tested without touching systemd or a server.
set +e
output="$(bash "${UPDATER}" --force --require-apk 2>&1)"
status=$?
set -e
if [[ "${status}" -ne 2 ]] || ! grep -q -- "--require-apk требует --apk-dir" <<<"${output}"; then
  printf 'expected --require-apk without --apk-dir to fail safely; status=%s output=%s\n' "${status}" "${output}" >&2
  exit 1
fi

# Routine updates without a staged APK must preserve existing downloads instead of
# falling through to publish-apk.sh's latest-apk default source.
grep -q 'APK не переданы — сохраняю уже опубликованные файлы без изменений' "${UPDATER}"
if grep -q 'PUBLISH_ARGS=()' "${UPDATER}"; then
  echo "auto-update must not build an empty publish-apk.sh argument list" >&2
  exit 1
fi

echo "auto-update APK source policy checks passed"
