#!/bin/sh
# Usage: BASE_URL=https://... ADMIN_KEY=... scripts/ingest.sh
# Safe to run again: a second run creates and updates nothing.
set -eu
cd "$(dirname "$0")/../data"
send() {
  curl -fsS --retry 5 --retry-all-errors --max-time 120 -X POST "$BASE_URL/v1/ingest/$1" \
    -H "X-API-Key: $ADMIN_KEY" -H "Content-Type: application/json" --data-binary "@$2"
  echo
}
for p in 1 2 3; do send members "members_page_$p.json"; done
send claims recent_claims.json
send members members_v2_delta.json
