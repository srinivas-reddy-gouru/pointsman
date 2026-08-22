#!/usr/bin/env bash
# demo-flip.sh - the request path believes the tree. The two scenes A and B's
# demos deferred here, live:
#
#   1. a /v1 request REFUSED by a policy authored through the TREE door - the
#      columns know nothing of it, the tree composes it, the flip makes it
#      decide, and enforced_on_request_path on the preview reads true
#   2. a /v1 request REFUSED by a budget authored through the TREE door at a
#      tree scope - the engine's counter exists because a scope the engine
#      cannot label still enforces (the levelOf fix)
#
# THE LIMIT OF THE CLAIM, stated as the previous demos stated theirs: both
# scenes play at the ORGANISATION'S PROJECTED SCOPE, because that is the scope
# a credential's stored path reaches today - a key gains a DEEPER home when the
# key door learns the tree (the next arc), and the engine is ready for it now
# at any depth (the rpm:scope pin). No scene here is staged by hand-editing a
# scope id; everything arrives through doors that exist.
#
# Requires: the stack up WITH THE FLIP ON, e.g.
#   SPRING_APPLICATION_JSON='{"pointsman":{"shadow":{"allow":{"enabled":true}},"datapath":{"tree":{"enabled":true}}}}'
# plus jq, POINTSMAN_ADMIN_USERNAME / POINTSMAN_ADMIN_PASSWORD.

set -euo pipefail
cd "$(dirname "$0")/.."

GATEWAY_URL=${GATEWAY_URL:-http://localhost:8080}
ADMIN_USER=${POINTSMAN_ADMIN_USERNAME:?"export POINTSMAN_ADMIN_USERNAME"}
ADMIN_PASS=${POINTSMAN_ADMIN_PASSWORD:?"export POINTSMAN_ADMIN_PASSWORD"}
ADMIN="-u $ADMIN_USER:$ADMIN_PASS"

say() { printf '%s\n' "$*"; }
hr()  { printf '%s\n' "----------------------------------------------------------------------"; }
fail_with_body() { say "FAILED: $1"; say "  server said: $2"; exit 1; }
post() { curl -s -w '\n%{http_code}' $ADMIN -X POST "$GATEWAY_URL$1" -H 'Content-Type: application/json' -d "$2"; }
get()  { curl -s $ADMIN "$GATEWAY_URL$1"; }

hr
say "THE REQUEST PATH BELIEVES THE TREE (Arc D demo)"
hr

# -- an org, a key, and the org's PROJECTED scope found through the tree --------
ORG=$(get /admin/organizations | jq -r '(.items? // .)[] | select(.name=="flip-demo-org") | .id' | head -1)
if [ -z "$ORG" ]; then
  ORG=$(post /admin/organizations '{"name":"flip-demo-org"}' | head -1 | jq -r .id)
fi
KEY=$(post "/admin/organizations/$ORG/keys" '{"label":"flip-demo","kind":"service"}' | head -1 | jq -r .key)
ROOT=$(get /admin/scopes/root | jq -r .id)
ORG_SCOPE=$(get "/admin/scopes/$ROOT/tree" | jq -r --arg org "flip-demo-org" \
  '.children[] | select(.name==$org) | .id')
[ -n "$ORG_SCOPE" ] && [ "$ORG_SCOPE" != "null" ] \
  || { say "the org's projected scope is not in the tree - is projection live?"; exit 1; }
say "org $ORG, its projected TENANT scope $ORG_SCOPE, one service key"
say "(the key's columns say INHERIT everywhere - unrestricted, as issued)"

# The model the tree will EXCLUDE must be REGISTERED: an unknown model falls back to an
# allowed one by resolution policy (a 200), which would stage the wrong scene entirely.
API="$GATEWAY_URL/admin/registry"
ALT_PAYLOAD='{"name":"flip-alt-model","adapter_type":"openai_compatible",
  "base_url":"http://demo-arms:8080/overhead","credential_ref":"env:OPENAI_API_KEY",
  "quirks":{},"timeout_ms":10000,"enabled":true}'
if ! curl -sf $ADMIN -X POST "$API/providers" -H 'Content-Type: application/json' -d "$ALT_PAYLOAD" >/dev/null; then
  AID=$(curl -sf $ADMIN "$API/providers" | jq -r '(.items? // .)[] | select(.name=="flip-alt-model") | .id')
  curl -sf $ADMIN -X PUT "$API/providers/$AID" -H 'Content-Type: application/json' -d "$ALT_PAYLOAD" >/dev/null
fi
curl -sf $ADMIN -X POST "$API/models" -H 'Content-Type: application/json' -d '{
  "provider_name":"flip-alt-model","model_id":"flip-alt-model",
  "input_per1k":0.001,"output_per1k":0.001,"enabled":true}' >/dev/null || true

say ""
say "1) A policy authored through the TREE door - the columns never hear of it:"
out=$(post "/admin/scopes/$ORG_SCOPE/policy" '{"subject_kind":"SCOPE","key":"allowed_models","value":["overhead-stub"]}')
status=${out##*$'\n'}
case "$status" in
  201) say "  tree policy at the tenant scope: allowed_models = [overhead-stub]" ;;
  409) say "  tree policy: already set (re-run), keeping it" ;;
  *)   fail_with_body "authoring the tree policy" "${out%$'\n'*}" ;;
esac
say "  the preview's honesty field, read FROM THE WIRE:"
say "    enforced_on_request_path = $(get "/admin/scopes/$ORG_SCOPE/policy/preview" | jq -r .enforced_on_request_path)"

say ""
say "2) The live refusal. The key asks for a model its COLUMNS would allow"
say "   (they allow everything) and the TREE policy excludes. The model is"
say "   REGISTERED and serviceable - only the tree stands in the way:"
out=$(curl -s -w '\n%{http_code}' -X POST "$GATEWAY_URL/v1/chat/completions" \
  -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -H 'X-Routing-Mode: strict' \
  -d '{"model":"flip-alt-model","messages":[{"role":"user","content":"hello"}]}')
status=${out##*$'\n'}; body=${out%$'\n'*}
if [ "$status" = "403" ]; then
  say "  REFUSED (403), the server's own words:"
  say "    $(jq -r '.error.message // .' <<<"$body" | head -c 300)"
else
  fail_with_body "expected the tree policy to refuse, got HTTP $status" "$body"
fi
say "  and the model the tree allows still serves:"
out=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$GATEWAY_URL/v1/chat/completions" \
  -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -d '{"model":"overhead-stub","messages":[{"role":"user","content":"hello"}]}')
[ "$out" = "200" ] && say "  200 for overhead-stub - the tree narrows, it does not break" \
  || { say "  FAILED: the allowed model returned HTTP $out"; exit 1; }

say ""
say "3) A budget authored through the TREE door refuses live traffic. Two"
say "   requests fit under a budget of two per minute; the third does not:"
out=$(post "/admin/scopes/$ORG_SCOPE/rules" '{"amount":"requests","budget":2,"action":"block","window":{"kind":"rolling","count":1,"unit":"minute"}}')
status=${out##*$'\n'}
case "$status" in
  201) say "  tree rule at the tenant scope: 2 requests per rolling minute" ;;
  409) say "  tree rule: already set (re-run), keeping it" ;;
  *)   fail_with_body "authoring the tree budget" "${out%$'\n'*}" ;;
esac
REFUSED=""
for i in 1 2 3 4; do
  code=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$GATEWAY_URL/v1/chat/completions" \
    -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' -H 'X-Cache-Control: no-cache' \
    -d "{\"model\":\"overhead-stub\",\"messages\":[{\"role\":\"user\",\"content\":\"probe $i\"}]}")
  say "  request $i: HTTP $code"
  [ "$code" = "429" ] && { REFUSED=yes; break; }
done
[ "$REFUSED" = "yes" ] || { say "  FAILED: no request was refused by the tree budget"; exit 1; }

say ""
say "4) The limit of the claim, and where the engine already is: both scenes"
say "   played at the org's PROJECTED scope, the scope a credential's stored"
say "   path reaches today. A key gains a DEEPER home when the key door learns"
say "   the tree; the engine enforces at ANY depth already (a scope it cannot"
say "   label still counts - the rpm:scope pin), so that arc inherits no"
say "   engine work, only a door."

say ""
say "5) The proof, as always: Java files changed to do everything above:"
if git diff --stat --exit-code -- gateway/src/main >/dev/null 2>&1; then
  say "   ZERO. git diff --stat over gateway/src/main is empty."
else
  say "   git diff reports changes - this run does NOT prove the claim:"
  git diff --stat -- gateway/src/main | sed 's/^/   /'
fi
hr
say "The tree decides, the wire says so, and a policy at any depth is a row."
