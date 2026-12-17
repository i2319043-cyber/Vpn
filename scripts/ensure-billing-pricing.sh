#!/usr/bin/env bash
set -euo pipefail

# Apply the requested first-run price schedule through the local Control Plane API.
# After the first successful application, a marker preserves later intentional changes
# made in the Admin Panel. Pass --force to explicitly restore this target schedule.
INSTALL_DIR="${ASTRAVPN_DIR:-/opt/astravpn}"
API_BASE="${ASTRAVPN_CONTROL_URL:-http://127.0.0.1:8080}"
MARKER="${INSTALL_DIR}/data/billing-pricing-target-v1.applied"
MODE="apply"
COOKIE_JAR=""
cleanup() {
  if [[ -n "${COOKIE_JAR}" ]]; then
    curl -fsS --max-time 3 -b "${COOKIE_JAR}" -X POST "${API_BASE}/api/auth/logout" >/dev/null 2>&1 || true
    rm -f -- "${COOKIE_JAR}"
  fi
}
trap cleanup EXIT

while [[ $# -gt 0 ]]; do
  case "$1" in
    --check) MODE="check"; shift ;;
    --force) MODE="force"; shift ;;
    -h|--help)
      cat <<'EOF'
Использование: sudo ./scripts/ensure-billing-pricing.sh [--check|--force]

Проверяет публичный /api/billing/v1/plans. При первом запуске приводит сохранённые
цены к 190/456/1596 RUB, 100/240/840 Stars и 2.20/5.28/18.48 USDT с скидками
20% и 30%, затем сохраняет маркер, чтобы обычные обновления не затирали будущие
изменения из админ-панели. --check только проверяет; --force явно повторяет запись.
EOF
      exit 0
      ;;
    *) echo "Неизвестный аргумент: $1"; exit 2 ;;
  esac
done

command -v curl >/dev/null 2>&1 || { echo "Не найден curl" >&2; exit 2; }
command -v python3 >/dev/null 2>&1 || { echo "Не найден python3" >&2; exit 2; }

verify_target() {
  local plans_json
  plans_json="$(curl -fsS --max-time 8 "${API_BASE}/api/billing/v1/plans" 2>/dev/null)" || {
    echo "Не удалось получить тарифы с ${API_BASE}/api/billing/v1/plans" >&2
    return 2
  }
  printf '%s' "${plans_json}" | python3 -c '
import json, math, sys
try:
    payload = json.load(sys.stdin)
    plans = {plan.get("id"): plan for plan in payload.get("plans", [])}
except Exception as exc:
    print(f"Некорректный ответ тарифного API: {exc}", file=sys.stderr)
    sys.exit(2)
expected = {
    "pro_30d": (190, 100, 2.20),
    "pro_90d": (456, 240, 5.28),
    "pro_365d": (1596, 840, 18.48),
}
errors = []
for plan_id, values in expected.items():
    plan = plans.get(plan_id)
    if plan is None:
        errors.append(f"{plan_id}: отсутствует")
        continue
    rub, stars, usdt = values
    if plan.get("price_rub") != rub:
        errors.append("{}: RUB={}, ожидалось {}".format(plan_id, plan.get("price_rub"), rub))
    if plan.get("price_stars") != stars:
        errors.append("{}: Stars={}, ожидалось {}".format(plan_id, plan.get("price_stars"), stars))
    got_usdt = plan.get("price_usdt")
    if not isinstance(got_usdt, (int, float)) or not math.isclose(got_usdt, usdt, abs_tol=1e-9):
        errors.append(f"{plan_id}: USDT={got_usdt}, ожидалось {usdt:.2f}")
for plan_id, discount in (("pro_90d", "-20%"), ("pro_365d", "-30%")):
    if plan_id in plans and discount not in str(plans[plan_id].get("name", "")):
        errors.append(f"{plan_id}: в названии не отражена скидка {discount}")
if errors:
    print("Сохранённые тарифы не совпадают с целевой сеткой:", file=sys.stderr)
    for error in errors:
        print(f"  - {error}", file=sys.stderr)
    sys.exit(1)
print("Тарифный API подтверждён: 190/456/1596 RUB, 100/240/840 Stars, 2.20/5.28/18.48 USDT; скидки 20%/30%.")
'
}

write_target() {
  local password login_body pricing_payload
  password="${ASTRAVPN_ADMIN_PASSWORD:-}"
  if [[ -z "${password}" && -f "${INSTALL_DIR}/.env" ]]; then
    password="$(sed -nE 's/^ADMIN_PASSWORD=(.*)$/\1/p' "${INSTALL_DIR}/.env" | head -n1)"
  fi

  umask 077
  COOKIE_JAR="$(mktemp "${TMPDIR:-/tmp}/astravpn-pricing-cookie.XXXXXX")"

  if [[ -n "${password}" ]]; then
    login_body="$(printf '%s' "${password}" | python3 -c 'import json,sys; print(json.dumps({"password":sys.stdin.read()}))')"
    if ! printf '%s' "${login_body}" | curl -fsS --max-time 8 \
      -c "${COOKIE_JAR}" -X POST "${API_BASE}/api/auth/login" \
      -H 'Content-Type: application/json' --data-binary @- >/dev/null; then
      echo "Не удалось войти в Control Plane; проверьте ADMIN_PASSWORD в ${INSTALL_DIR}/.env" >&2
      return 1
    fi
  fi

  pricing_payload='{"monthly_price_rub":190,"monthly_price_stars":100,"monthly_price_usdt":2.2,"three_month_discount_percent":20,"annual_discount_percent":30}'
  if ! printf '%s' "${pricing_payload}" | curl -fsS --max-time 8 \
    -b "${COOKIE_JAR}" -X PUT "${API_BASE}/api/billing/pricing" \
    -H 'Content-Type: application/json' --data-binary @- >/dev/null; then
    echo "Не удалось записать тарифы через /api/billing/pricing" >&2
    return 1
  fi
  echo "Целевая сетка цен сохранена в серверном тарифном хранилище."
}

if [[ "${MODE}" == "check" ]]; then
  verify_target
  exit $?
fi

if [[ -f "${MARKER}" && "${MODE}" != "force" ]]; then
  if verify_target; then
    echo "Маркер первой настройки уже есть; значения в админ-панели не перезаписывались."
    exit 0
  else
    verify_status=$?
  fi
  if [[ "${verify_status}" == "2" ]]; then
    echo "Тарифы нельзя проверить: API недоступен." >&2
    exit 2
  fi
  echo "Маркер уже есть: возможные последующие изменения цен оставлены без перезаписи." >&2
  exit 10
fi

if [[ "${MODE}" == "force" ]] || ! verify_target; then
  write_target
fi
verify_target
mkdir -p "$(dirname "${MARKER}")"
printf 'applied_at=%s\n' "$(date -u +%FT%TZ)" > "${MARKER}.tmp"
chmod 600 "${MARKER}.tmp"
mv -f "${MARKER}.tmp" "${MARKER}"
