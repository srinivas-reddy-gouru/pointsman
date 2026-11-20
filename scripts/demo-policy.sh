#!/usr/bin/env bash
# demo-policy.sh - a policy composes down the tree, and says who narrowed it.
#
# Arc B's demo: allowed-models as a tree policy. It builds a three-level chain
# (tenant > team > project, inside the DEFAULT depth policy - no configuration
# needed), sets an allow-list at two levels, and then:
#
#   1. shows the write door refusing an entry the composition above already
#      excludes - the restrict-only clamp, with the server's words verbatim
#   2. reads the composed preview at the deepest scope: the effective set,
#      each level's own set, and what each level REMOVED - the only honest
#      provenance INTERSECT has (there is no single winner to name)
#   3. prints the proof line: git diff --stat over the gateway's Java sources
#      is empty - policy at any depth is rows, not code
#
# AND THE LIMIT OF THE CLAIM, said here because the demo must not claim a
# composition the request path does not honour: NOTHING ON THE LIVE PATH READS
# THIS YET. A request through /v1 is still decided by the four-level allow-list
# (org/app/user/key). The preview below is a pure function over stored rows -
# it can be right while the live path does something else, which is why the
# server itself sends enforced_on_request_path=false and this script prints
# that field FROM THE WIRE rather than asserting it. Arc D moves the data plane
# onto the tree behind its own shadow; its demo sends the request that gets
# refused because of a tree policy. This one proves the control plane.
#
# Requires: the stack up, jq, POINTSMAN_ADMIN_USERNAME / POINTSMAN_ADMIN_PASSWORD.
# Re-runnable: existing scopes are resumed by slug, existing policy rows kept.

set -euo pipefail
cd "$(dirname "$0")/.."

GATEWAY_URL=${GATEWAY_URL:-http://localhost:8080}
ADMIN_USER=${POINTSMAN_ADMIN_USERNAME:?"export POINTSMAN_ADMIN_USERNAME - the quickstart admin user"}
ADMIN_PASS=${POINTSMAN_ADMIN_PASSWORD:?"export POINTSMAN_ADMIN_PASSWORD"}
ADMIN="-u $ADMIN_USER:$ADMIN_PASS"

say() { printf '%s\n' "$*"; }
hr()  { printf '%s\n' "----------------------------------------------------------------------"; }

fail_with_body() {
  say "FAILED: $1"
  say "  server said: $2"
  exit 1
}

post() { curl -s -w '\n%{http_code}' $ADMIN -X POST "$GATEWAY_URL$1" -H 'Content-Type: application/json' -d "$2"; }
get()  { curl -s $ADMIN "$GATEWAY_URL$1"; }

scope() { # parent_id name slug -> id (resumes by slug on re-run)
  local out status body
  out=$(post /admin/scopes "{\"parent_id\":\"$1\",\"name\":\"$2\",\"slug\":\"$3\"}")
  status=${out##*$'\n'}; body=${out%$'\n'*}
  if [ "$status" = "201" ]; then
    printf '%s' "$(jq -r .id <<<"$body")"
  elif grep -q "already exists under this parent" <<<"$body"; then
    get "/admin/scopes/$1/tree" | jq -r --arg slug "$3" '.children[] | select(.slug==$slug) | .id'
  else
    fail_with_body "creating scope '$2'" "$body" >&2
  fi
}

allow() { # scope_id label models-json
  local out status body
  out=$(post "/admin/scopes/$1/policy" "{\"subject_kind\":\"SCOPE\",\"key\":\"allowed_models\",\"value\":$3}")
  status=${out##*$'\n'}; body=${out%$'\n'*}
  case "$status" in
    201) say "  $2 allows: $(jq -r 'join(", ")' <<<"$3")" ;;
    409) say "  $2 allows: already set (re-run), keeping the existing value" ;;
    *)   fail_with_body "setting the allow-list at $2" "$body" ;;
  esac
}

hr
say "A POLICY COMPOSES DOWN THE TREE (Arc B demo)"
say "Everything below happens through the running gateway's admin API."
hr

ROOT=$(get /admin/scopes/root | jq -r .id)
[ -n "$ROOT" ] && [ "$ROOT" != "null" ] || { say "no platform root - is the stack up and migrated?"; exit 1; }

say ""
say "1) Three levels, inside the DEFAULT depth policy - no configuration:"
TENANT=$(scope "$ROOT" "Acme" "acme");          say "  TENANT  Acme      $TENANT"
TEAM=$(scope "$TENANT" "Research" "research");  say "  GROUP   Research  $TEAM"
PROJECT=$(scope "$TEAM" "Digest" "digest");     say "  GROUP   Digest    $PROJECT"

say ""
say "2) Allow-lists, narrowing as they descend (INTERSECT: a level can only"
say "   narrow what arrives from above):"
allow "$TENANT" "Acme"     '["gpt-4o","claude-sonnet-4","llama3"]'
allow "$TEAM"   "Research" '["gpt-4o","claude-sonnet-4"]'

say ""
say "3) The restrict-only clamp, live. Digest tries to allow o3-pro, which no"
say "   level above ever admitted - stored, it would never be effective:"
out=$(post "/admin/scopes/$PROJECT/policy" '{"subject_kind":"SCOPE","key":"allowed_models","value":["gpt-4o","o3-pro"]}')
status=${out##*$'\n'}; body=${out%$'\n'*}
if [ "$status" = "400" ]; then
  say "  REFUSED ($status), the server's own words:"
  say "    $(jq -r '.error.message // .message // .' <<<"$body" 2>/dev/null || printf '%s' "$body")"
else
  fail_with_body "expected the inert entry to be refused, got HTTP $status" "$body"
fi
allow "$PROJECT" "Digest" '["gpt-4o"]'

say ""
say "4) The composed preview at the deepest scope - every level, what each removed:"
PREVIEW=$(get "/admin/scopes/$PROJECT/policy/preview")
jq -r '.levels[] | "  " + (.name // .scope_id) + " (" + ((.kind // "scope")|ascii_downcase) + "): " + (.value|join(", ")) + (if (.removed|length) > 0 then "   [removed here: " + (.removed|join(", ")) + "]" else "" end)' <<<"$PREVIEW"
say ""
say "  EFFECTIVE: $(jq -r '.value | join(", ")' <<<"$PREVIEW")"

say ""
say "5) The limit of the claim, read FROM THE WIRE, not asserted by this script:"
say "   enforced_on_request_path = $(jq -r .enforced_on_request_path <<<"$PREVIEW")"
say "   A /v1 request is still decided by the four-level allow-list. This"
say "   composition is what Arc D's shadow compares against before the data"
say "   plane moves onto the tree; Arc D's demo sends the request a tree"
say "   policy refuses. This demo proves the control plane only."

say ""
say "6) The proof. Tenant, team and project policy, the refusal, the preview -"
say "   all against a running gateway. Java files changed to do it:"
if git diff --stat --exit-code -- gateway/src/main >/dev/null 2>&1; then
  say "   ZERO. git diff --stat over gateway/src/main is empty."
else
  say "   git diff reports changes under gateway/src/main - which means this run"
  say "   does NOT prove the claim on this working tree. The diff:"
  git diff --stat -- gateway/src/main | sed 's/^/   /'
fi
hr
say "A policy at any depth is a row. Arc D makes the request path believe it."
