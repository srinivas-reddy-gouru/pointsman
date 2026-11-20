#!/usr/bin/env bash
# demo-tree.sh - a new level is a row, not a release.
#
# The claim under test is the design's central argument: a table per level costs a
# migration, new endpoints, a new role name, and an edit to every authorization check
# the day a customer needs one more level - and one self-referencing tree makes it a
# row instead. This script proves it at the control plane:
#
#   1. builds a four-level tree: company > team > project > subproject
#   2. sets a budget at each level, tightening as it descends
#   3. exercises the delegation rule LIVE: an ADMIN attempting to grant OWNER is
#      refused, with the server's refusal printed verbatim
#   4. reads the effective-limits preview at the deepest scope: every level's rules
#      and WHICH level binds, named by the server
#   5. proves the claim: git diff --stat over the gateway's Java sources, run right
#      here, is empty - none of the above touched a line of code
#
# Run it again with --fifth and it adds a fifth level to the same tree against the
# same build. The first four prove it works; the fifth proves it generalises -
# otherwise a reader cannot tell whether four was hardcoded somewhere.
#
# CONFIG, disclosed rather than hidden: the depth POLICY defaults to 2 levels below
# a tenant. This demo needs 3 (and --fifth needs 4), so start the gateway with
#   POINTSMAN_SCOPES_MAX_DEPTH_BELOW_TENANT=3   (4 for --fifth)
# That is the point, not a workaround: depth is a number an operator raises, not a
# schema anyone migrates. Above 3 the gateway also WARNS - the advisory that deeper
# works but is harder to reason about - and --fifth shows that warning live.
#
# The data plane does not walk this tree yet: a request's path still derives from
# the org/app identifiers, and re-keying it is Arc D, behind its own shadow. This
# demo is the control plane's proof; Arc D's demo sends the request that gets
# refused by the deepest budget.
#
# Requires: the stack up, jq, POINTSMAN_ADMIN_USERNAME / POINTSMAN_ADMIN_PASSWORD.

set -euo pipefail
cd "$(dirname "$0")/.."

GATEWAY_URL=${GATEWAY_URL:-http://localhost:8080}
ADMIN_USER=${POINTSMAN_ADMIN_USERNAME:?"export POINTSMAN_ADMIN_USERNAME - the quickstart admin user"}
ADMIN_PASS=${POINTSMAN_ADMIN_PASSWORD:?"export POINTSMAN_ADMIN_PASSWORD"}
ADMIN="-u $ADMIN_USER:$ADMIN_PASS"
FIFTH=${1:-}

say()  { printf '%s\n' "$*"; }
hr()   { printf '%s\n' "----------------------------------------------------------------------"; }

fail_with_body() {
  say "FAILED: $1"
  say "  server said: $2"
  exit 1
}

# POST that tolerates an expected failure: prints status + body, caller decides.
post() { curl -s -w '\n%{http_code}' $ADMIN -X POST "$GATEWAY_URL$1" -H 'Content-Type: application/json' -d "$2"; }
get()  { curl -s $ADMIN "$GATEWAY_URL$1"; }

# Create a scope; a slug that already exists resumes it instead (so the demo is
# re-runnable and --fifth extends the first run's tree).
scope() { # parent_id name slug -> id
  local out status body
  out=$(post /admin/scopes "{\"parent_id\":\"$1\",\"name\":\"$2\",\"slug\":\"$3\"}")
  status=${out##*$'\n'}; body=${out%$'\n'*}
  if [ "$status" = "201" ]; then
    printf '%s' "$(jq -r .id <<<"$body")"
    WARN=$(jq -r '.warnings[0] // empty' <<<"$body")
    if [ -n "$WARN" ]; then say "  ADVISORY: $WARN" >&2; fi
  elif grep -q "already exists under this parent" <<<"$body"; then
    # resume: find it among the parent's children via the tree read
    get "/admin/scopes/$1/tree" | jq -r --arg slug "$3" '.children[] | select(.slug==$slug) | .id'
  else
    fail_with_body "creating scope '$2'" "$body" >&2
  fi
}

budget() { # scope_id amount label
  local out status body
  out=$(post "/admin/scopes/$1/rules" "{\"amount\":\"cost\",\"budget\":$2,\"action\":\"block\",\"window\":{\"kind\":\"calendar\",\"count\":1,\"unit\":\"month\",\"anchor_zone\":\"UTC\",\"anchor_reset_time\":\"00:00\",\"anchor_day\":1}}")
  status=${out##*$'\n'}; body=${out%$'\n'*}
  case "$status" in
    201) say "  budget at $3: \$$2 per month" ;;
    409) say "  budget at $3: already set (re-run), keeping the existing rule" ;;
    *)   fail_with_body "setting the budget at $3" "$body" ;;
  esac
}

hr
say "THE TREE BECOMES A ROW (Arc A demo)"
say "Everything below happens through the running gateway's admin API."
hr

ROOT=$(get /admin/scopes/root | jq -r .id)
[ -n "$ROOT" ] && [ "$ROOT" != "null" ] || { say "no platform root - is the stack up and migrated?"; exit 1; }

say ""
say "1) Four levels: company > team > project > subproject"
COMPANY=$(scope "$ROOT" "Apple" "apple");            say "  TENANT  Apple        $COMPANY"
TEAM=$(scope "$COMPANY" "Health" "health");          say "  GROUP   Health       $TEAM"
PROJECT=$(scope "$TEAM" "Summarizer" "summarizer");  say "  GROUP   Summarizer   $PROJECT"
SUB=$(scope "$PROJECT" "Ingest" "ingest");           say "  GROUP   Ingest       $SUB"
DEEPEST=$SUB

if [ "$FIFTH" = "--fifth" ]; then
  say ""
  say "1b) The fifth level - the run that proves it generalises. Expect the advisory:"
  FIVE=$(scope "$SUB" "Parser" "parser");            say "  GROUP   Parser       $FIVE"
  DEEPEST=$FIVE
fi

say ""
say "2) Budgets tightening as they descend (each level an independent monthly total;"
say "   enforcement checks every level and the smallest one refuses first)"
budget "$COMPANY" 1000 "Apple"
budget "$TEAM"     600 "Health"
budget "$PROJECT"  200 "Summarizer"
budget "$SUB"      100 "Ingest"
if [ "$FIFTH" = "--fifth" ]; then budget "$DEEPEST" 50 "Parser"; fi

say ""
say "3) The delegation rule, live. A colleague holding ADMIN tries to grant OWNER:"
COLLEAGUE_USER="tree-demo-admin"
COLLEAGUE_PASS="tree-demo-pw"
out=$(post /admin/users "{\"username\":\"$COLLEAGUE_USER\",\"password\":\"$COLLEAGUE_PASS\",\"role\":\"VIEWER\"}")
status=${out##*$'\n'}; body=${out%$'\n'*}
case "$status" in
  201) COLLEAGUE_ID=$(jq -r .id <<<"$body") ;;
  409) COLLEAGUE_ID=$(get /admin/users | jq -r --arg u "$COLLEAGUE_USER" '.[] | select(.username==$u) | .id') ;;
  *)   fail_with_body "creating the demo colleague account" "$body" ;;
esac
# the operator grants ADMIN at the root (re-run tolerant: a duplicate grant is a 409)
out=$(post "/admin/scopes/$ROOT/grants" "{\"principal_id\":\"$COLLEAGUE_ID\",\"role\":\"ADMIN\"}")
status=${out##*$'\n'}; body=${out%$'\n'*}
case "$status" in
  201) say "  operator granted ADMIN at the root to $COLLEAGUE_USER" ;;
  409) say "  operator's ADMIN grant to $COLLEAGUE_USER: already granted (re-run), keeping it" ;;
  *)   fail_with_body "granting ADMIN to the demo colleague" "$body" ;;
esac
# the colleague attempts an OWNER grant - the refusal is the hierarchy holding
out=$(curl -s -w '\n%{http_code}' -u "$COLLEAGUE_USER:$COLLEAGUE_PASS" -X POST \
  "$GATEWAY_URL/admin/scopes/$ROOT/grants" -H 'Content-Type: application/json' \
  -d "{\"principal_id\":\"$COLLEAGUE_ID\",\"role\":\"OWNER\"}")
status=${out##*$'\n'}; body=${out%$'\n'*}
if [ "$status" = "403" ]; then
  say "  REFUSED ($status), the server's own words:"
  say "    $(jq -r '.error.message // .message // .' <<<"$body" 2>/dev/null || printf '%s' "$body")"
else
  fail_with_body "expected the OWNER escalation to be refused, got HTTP $status" "$body"
fi

say ""
say "4) The effective-limits preview at the deepest scope - every level, and which binds:"
PREVIEW=$(get "/admin/scopes/$DEEPEST/limits/preview")
jq -r '.levels[] | "  " + (.name // .scope_id) + " (" + (.kind|ascii_downcase) + ")" + (if (.rules|length)==0 then ": no rules here" else (.rules[] | ": " + .amount + " " + .value + " per " + (.window // "always") + " - " + .action) end)' <<<"$PREVIEW"
say ""
jq -r '.binding[] | "  BINDS: " + .amount + " = " + .value + " at " + (.scope_name // .scope_id) + " (min wins - enforcement checks every level independently)"' <<<"$PREVIEW"

say ""
say "5) The proof. Everything above - four levels$([ "$FIFTH" = "--fifth" ] && printf ', then five'), budgets, grants, the refusal,"
say "   the preview - happened against a running gateway. Java files changed to do it:"
if git diff --stat --exit-code -- gateway/src/main >/dev/null 2>&1; then
  say "   ZERO. git diff --stat over gateway/src/main is empty."
else
  say "   git diff reports changes under gateway/src/main - which means this run does NOT"
  say "   prove the claim on this working tree. The diff:"
  git diff --stat -- gateway/src/main | sed 's/^/   /'
fi
hr
say "A new level was a row. Arc D's demo sends the request the deepest budget refuses."
