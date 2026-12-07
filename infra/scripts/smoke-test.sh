#!/usr/bin/env bash
set -euo pipefail
: "${APP_SEED_ADMIN_PASSWORD:?}" "${APP_SEED_ADMIN_USERNAME:=admin}"
gateway="${1:?usage: smoke-test.sh <gateway-url>}"
tmp="$(mktemp)"
trap 'rm -f "$tmp"' EXIT
payload="$(jq -nc --arg username "$APP_SEED_ADMIN_USERNAME" --arg password "$APP_SEED_ADMIN_PASSWORD" '{username:$username,password:$password}')"
status="$(curl --silent --show-error --max-time 30 --output "$tmp" --write-out '%{http_code}' \
  --header 'Content-Type: application/json' --data "$payload" "$gateway/v1/auth/login")"
[[ "$status" == 200 ]] || { echo "OS login returned HTTP $status." >&2; exit 1; }
token="$(jq -er '.token | select(type == "string" and length > 0)' "$tmp")"
status="$(curl --silent --show-error --max-time 30 --output "$tmp" --write-out '%{http_code}' \
  --header "Authorization: Bearer $token" "$gateway/execution/queue")"
[[ "$status" == 200 ]] || { echo "Execution queue smoke returned HTTP $status." >&2; exit 1; }
echo 'Execution Gateway smoke passed: admin login and execution queue returned HTTP 200.'
