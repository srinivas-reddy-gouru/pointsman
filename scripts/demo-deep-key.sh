#!/usr/bin/env bash
# demo-deep-key.sh - a key issued at a deep authored scope, and a budget there that BINDS.
#
# The key-door slice's proof, end to end against a running stack:
#   1. creates an organization (the tree mirrors it as a TENANT scope automatically)
#   2. authors a deeper scope under it through /admin/scopes - a row, not a release
#   3. issues a key HOMED at that scope (scope_id on the issue body; the response
#      discloses the home, so it is never a guess)
#   4. authors a tiny requests budget AT that scope through the scope rule door
#   5. restarts the gateway with the data-path flag ON (the migration-window shape;
#      restored afterwards) and sends requests with the key: the first pass, then the
#      deep budget refuses - a rule authored at a scope the fixed four levels cannot
#      express, binding on live traffic through the credential's stored path
#
# This is the demonstration ScopePathShadow could not give when Arc A closed: back
# then the tree was authorable but no credential could LIVE anywhere authored.
#
# Requires: the stack up (docker compose -f docker/docker-compose.yml), jq, and the
# admin credentials in ADMIN_USER / ADMIN_PASS (or the defaults below).
# The gateway restart uses docker-compose; run from the repo root or scripts/.

set -uo pipefail
cd "$(dirname "$0")/.."

GATEWAY_URL=${GATEWAY_URL:-http://localhost:8080}
ADMIN_USER=${ADMIN_USER:-admin}
ADMIN_PASS=${ADMIN_PASS:-change-me-now}
AUTH="-u ${ADMIN_USER}:${ADMIN_PASS}"
COMPOSE="docker-compose -f docker/docker-compose.yml"
command -v docker-compose >/dev/null || COMPOSE="docker compose -f docker/docker-compose.yml"

say()  { printf '\n=== %s ===\n' "$1"; }
get()  { curl -s $AUTH "$GATEWAY_URL$1"; }
post() { curl -s $AUTH -X POST "$GATEWAY_URL$1" -H 'Content-Type: application/json' -d "$2"; }

wait_ready() {
  until curl -sf -o /dev/null "$GATEWAY_URL/actuator/health/readiness"; do sleep 3; done
}

command -v jq >/dev/null || { echo "jq is required"; exit 1; }
wait_ready

STAMP=$(date +%s)

say "1. an organization - the tree mirrors it on its own"
ORG_JSON=$(post /admin/organizations "{\"name\":\"deep-key-demo-$STAMP\"}")
ORG=$(echo "$ORG_JSON" | jq -r .id)
[ -n "$ORG" ] && [ "$ORG" != "null" ] || { echo "org creation failed: $ORG_JSON"; exit 1; }
echo "org: $ORG"

ROOT=$(get /admin/scopes/root | jq -r .id)
TENANT=$(get "/admin/scopes/$ROOT/tree" | jq -r --arg name "deep-key-demo-$STAMP" \
  '.children[] | select(.name==$name) | .id')
[ -n "$TENANT" ] && [ "$TENANT" != "null" ] || { echo "the org's tenant scope did not appear in the tree"; exit 1; }
echo "its TENANT scope, mirrored without being asked: $TENANT"

say "2. a deeper scope, authored - a row, not a release"
DEEP=$(post /admin/scopes "{\"parent_id\":\"$TENANT\",\"name\":\"ml-team\",\"slug\":\"ml-team-$STAMP\"}" | jq -r .id)
[ -n "$DEEP" ] && [ "$DEEP" != "null" ] || { echo "scope authoring failed"; exit 1; }
echo "authored GROUP scope: $DEEP"

say "3. a key HOMED at the authored scope (scope_id at issuance)"
MINT=$(post "/admin/organizations/$ORG/keys" \
  "{\"label\":\"deep-homed\",\"kind\":\"service\",\"scope_id\":\"$DEEP\"}")
KEY=$(echo "$MINT" | jq -r .key)
HOME_SCOPE=$(echo "$MINT" | jq -r .scope_id)
echo "issued; the response DISCLOSES the home: scope_id=$HOME_SCOPE"
[ "$HOME_SCOPE" = "$DEEP" ] || { echo "home mismatch - expected $DEEP"; exit 1; }

say "3b. the refusals are real too (run, not asserted)"
echo "- platform root as home:"
post "/admin/organizations/$ORG/keys" \
  "{\"label\":\"x\",\"kind\":\"service\",\"scope_id\":\"$ROOT\"}" | jq -r .error.message
echo "- a made-up scope:"
post "/admin/organizations/$ORG/keys" \
  "{\"label\":\"x\",\"kind\":\"service\",\"scope_id\":\"$(uuidgen | tr 'A-Z' 'a-z')\"}" | jq -r .error.message

say "4. a budget AT the authored scope: 3 requests per rolling minute, then block"
post "/admin/scopes/$DEEP/rules" '{
  "amount":"requests","budget":3,
  "window":{"kind":"rolling","count":1,"unit":"minute"},
  "action":"block"}' | jq '{id, amount, budget, action}'

say "5. the flag-on window - the stored path decides (restored afterwards)"
POINTSMAN_DATAPATH_TREE_ENABLED=true $COMPOSE up -d gateway >/dev/null 2>&1
wait_ready
# VERIFY, never trust: the first run of this demo executed its flag-on scene flag-off,
# because compose had no passthrough for the variable - the same trap Arc D's measurement
# harness fell into. A demo that cannot prove its own preconditions proves nothing.
if ! docker inspect pointsman-gateway-1 --format '{{range .Config.Env}}{{println .}}{{end}}' \
    | grep -q "POINTSMAN_DATAPATH_TREE_ENABLED=true"; then
  echo "REFUSING TO CONTINUE: the flag did not reach the container."
  echo "(is the POINTSMAN_DATAPATH_TREE_ENABLED passthrough present in docker-compose.yml?)"
  $COMPOSE up -d gateway >/dev/null 2>&1
  exit 1
fi
echo "gateway restarted; docker inspect confirms pointsman.datapath.tree.enabled=true"

say "requests through the deep-homed key (a stub model - no provider spend)"
for i in 1 2 3 4; do
  CODE=$(curl -s -o /tmp/deep-key-resp.json -w "%{http_code}" "$GATEWAY_URL/v1/chat/completions" \
    -H "Authorization: Bearer $KEY" -H 'X-Cache-Control: no-cache' \
    -H 'Content-Type: application/json' \
    -d "{\"model\":\"demo-model\",\"messages\":[{\"role\":\"user\",\"content\":\"deep probe $i\"}],\"max_tokens\":4}")
  if [ "$CODE" = "429" ]; then
    echo "request $i: $CODE  <- the DEEP budget refused:"
    jq -r .error.message /tmp/deep-key-resp.json | sed 's/^/    /'
  else
    echo "request $i: $CODE"
  fi
done

say "6. restore - the flag returns to its shipped default (off)"
$COMPOSE up -d gateway >/dev/null 2>&1
wait_ready
echo "restored. The rule, the scope, and the key remain - only the flag went back."

say "what this proved"
echo "A budget authored at a scope the fixed org/app/user/key chain cannot express"
echo "bound on live traffic, because the credential's stored home rode its bundle."
echo "With the flag off (the shipped default) the same rule binds in the preview"
echo "only - that seam, and what still gates the permanent flip, is recorded in"
echo "docs/auth-and-tenancy.md."
