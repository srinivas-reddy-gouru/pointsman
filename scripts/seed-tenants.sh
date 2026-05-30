#!/usr/bin/env bash
# Seed two test tenants with virtual keys for local development.
# Run after the gateway is up: docker compose up && ./scripts/seed-tenants.sh

set -euo pipefail
GATEWAY_URL=${GATEWAY_URL:-http://localhost:8080}

echo "Seeding tenants at $GATEWAY_URL ..."

# Tenant: demo-team-a (budget $10)
curl -s -X POST "$GATEWAY_URL/admin/tenants" \
  -H "Content-Type: application/json" \
  -d '{"name":"demo-team-a","budget_usd":10.0}' | jq .

# Tenant: demo-team-b (budget $5)
curl -s -X POST "$GATEWAY_URL/admin/tenants" \
  -H "Content-Type: application/json" \
  -d '{"name":"demo-team-b","budget_usd":5.0}' | jq .

echo "Done. Use returned virtual keys in the Authorization: Bearer header."
