#!/usr/bin/env bash
# demo-learning.sh - watch the bandit learn, on the stack the quickstart just started.
#
# Three stub providers (WireMock, --profile demo) with deliberately designed profiles:
#   arm-a fast/good . arm-b slow/good . arm-c fast/poor (wrong answers)
# The driver sends real requests through the real pipeline, rates every answer via
# POST /v1/feedback, and prints the posterior means separating - read from the gateway's
# own belief surface (GET /admin/bandit/state), not a scoreboard of this script's.
#
# The demo RESTARTS the gateway container with three tuned knobs (declared in
# scripts/demo/arms.json, disclosed in the output, restored on exit unless --keep):
#   latency target 200ms (default 2000 - at the default, 120ms and 500ms both score
#   perfect and fast/good never separates from slow/good), params poll 2s (default 10s),
#   feedback limit 1000/min (default 5 - the anti-poisoning floor; the demo rates
#   every answer).
#
# Requires: the quickstart's stack up (docker compose -f docker/docker-compose.yml),
# jq, and the same ILLG_* env the quickstart exported.

set -euo pipefail
cd "$(dirname "$0")/.."

GATEWAY_URL=${GATEWAY_URL:-http://localhost:8080}
COMPOSE="docker compose -f docker/docker-compose.yml"
ADMIN_USER=${ILLG_ADMIN_USERNAME:?"export ILLG_ADMIN_USERNAME - the quickstart admin user"}
ADMIN_PASS=${ILLG_ADMIN_PASSWORD:?"export ILLG_ADMIN_PASSWORD"}
ADMIN="-u $ADMIN_USER:$ADMIN_PASS"
N=${N:-300}
REPORT_EVERY=${REPORT_EVERY:-50}
KEEP=${1:-}

ARMS_JSON=scripts/demo/arms.json
QUESTION=$(jq -r .question $ARMS_JSON)
EXPECTED=$(jq -r .expected_answer $ARMS_JSON)

say() { printf '%s\n' "$*"; }

# -- preflight ---------------------------------------------------------------------
command -v jq >/dev/null || { say "jq is required"; exit 1; }
curl -sf -o /dev/null "$GATEWAY_URL/actuator/health/readiness" \
  || { say "gateway not ready at $GATEWAY_URL - run the quickstart first"; exit 1; }

say "starting the stub arms (WireMock, --profile demo) ..."
$COMPOSE --profile demo up -d demo-arms >/dev/null

say "restarting the gateway with the demo's tuned knobs (disclosed below, restored after) ..."
ILLG_BANDIT_REWARD_LATENCY_TARGET_MS=$(jq -r '.tuned_knobs.ILLG_BANDIT_REWARD_LATENCY_TARGET_MS.demo' $ARMS_JSON) \
ILLG_BANDIT_PARAMS_POLL_MS=$(jq -r '.tuned_knobs.ILLG_BANDIT_PARAMS_POLL_MS.demo' $ARMS_JSON) \
ILLG_BANDIT_FEEDBACK_RPM_LIMIT=$(jq -r '.tuned_knobs.ILLG_BANDIT_FEEDBACK_RPM_LIMIT.demo' $ARMS_JSON) \
  $COMPOSE up -d gateway >/dev/null
until curl -sf -o /dev/null "$GATEWAY_URL/actuator/health/readiness"; do sleep 2; done

# -- seed: three provider rows, three equal-priced models, one org + service key ---
API="$GATEWAY_URL/admin/registry"
say "seeding the three arms as provider rows ..."
for arm in $(jq -c '.arms[]' $ARMS_JSON); do
  model=$(jq -r .model <<<"$arm"); path=$(jq -r .path <<<"$arm")
  curl -sf $ADMIN -X POST "$API/providers" -H "Content-Type: application/json" -d "{
    \"name\": \"$model\", \"adapter_type\": \"openai_compatible\",
    \"base_url\": \"http://demo-arms:8080$path/v1\",
    \"credential_ref\": \"env:OPENAI_API_KEY\", \"quirks\": {},
    \"timeout_ms\": 10000, \"enabled\": true}" | jq -r '"  provider " + .name'
  curl -sf $ADMIN -X POST "$API/models" -H "Content-Type: application/json" -d "{
    \"provider_name\": \"$model\", \"model_id\": \"$model\",
    \"input_per1k\": 0.001, \"output_per1k\": 0.001, \"enabled\": true}" >/dev/null
done

ORG=$(curl -sf $ADMIN -X POST "$GATEWAY_URL/admin/organizations" -H "Content-Type: application/json" \
  -d '{"name":"demo-learning-org"}' | jq -r .id)
KEY=$(curl -sf $ADMIN -X POST "$GATEWAY_URL/admin/organizations/$ORG/keys" -H "Content-Type: application/json" \
  -d '{"label":"demo-learning","kind":"service","allowed_models":["demo-arm-a","demo-arm-b","demo-arm-c"]}' \
  | jq -r .key)
say "org $ORG, key ${KEY:0:14}..."

# -- the loop ----------------------------------------------------------------------
jq -r '"\n" + .disclosure + "\n"' $ARMS_JSON
jq -r '.tuned_knobs | to_entries[] | "  tuned: " + .key + "=" + (.value.demo|tostring) + "  (default " + (.value.default|tostring) + ") - " + .value.why' $ARMS_JSON
say ""
printf '%-10s %-19s %-19s %-19s %s\n' "requests" "arm-a (fast/good)" "arm-b (slow/good)" "arm-c (fast/poor)" "provenance (last $REPORT_EVERY)"

for ((i=1; i<=N; i++)); do
  RESP_HDRS=$(mktemp); RESP_BODY=$(mktemp)
  curl -s -D "$RESP_HDRS" -o "$RESP_BODY" -X POST "$GATEWAY_URL/v1/chat/completions" \
    -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
    -d "{\"model\":\"\",\"messages\":[{\"role\":\"user\",\"content\":\"$QUESTION\"}]}"
  ANSWER=$(jq -r '.choices[0].message.content // ""' "$RESP_BODY" 2>/dev/null | tr -dc '0-9')
  [ "$ANSWER" = "$EXPECTED" ] && RATING=1 || RATING=-1

  # decision_id: the newest decision for this org - sequential driving makes it this request's.
  # (A data-plane caller has no header for this today; the driver uses the operator feed.)
  DECISION=$(curl -sf $ADMIN "$GATEWAY_URL/admin/ops/decisions?size=1" | jq -r '.items[0].decision_id // empty')
  if [ -n "$DECISION" ]; then
    curl -sf -o /dev/null -X POST "$GATEWAY_URL/v1/feedback" \
      -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
      -d "{\"decision_id\":\"$DECISION\",\"rating\":$RATING}" || true
  fi
  rm -f "$RESP_HDRS" "$RESP_BODY"

  if (( i % REPORT_EVERY == 0 )); then
    STATE=$(curl -sf $ADMIN "$GATEWAY_URL/admin/bandit/state")
    MA=$(jq -r '[.workloads[].arms[] | select(.arm|test("demo-arm-a"))][0].mean // 0.5' <<<"$STATE")
    MB=$(jq -r '[.workloads[].arms[] | select(.arm|test("demo-arm-b"))][0].mean // 0.5' <<<"$STATE")
    MC=$(jq -r '[.workloads[].arms[] | select(.arm|test("demo-arm-c"))][0].mean // 0.5' <<<"$STATE")
    PROV=$(curl -sf $ADMIN "$GATEWAY_URL/admin/ops/decisions?size=$REPORT_EVERY" \
      | jq -r '[.items[].provenance] | group_by(.) | map({(.[0]): length}) | add // {} | to_entries | map(.key + " " + ((.value*100/'"$REPORT_EVERY"')|floor|tostring) + "%") | join(", ")')
    printf '%-10s %-19s %-19s %-19s %s\n' "$((i-REPORT_EVERY+1))-$i" \
      "$(printf '%.2f' "$MA")" "$(printf '%.2f' "$MB")" "$(printf '%.2f' "$MC")" "$PROV"
  fi
done

# -- verdict, by the belief surface's own math (>=2 sigma between best and worst) --
STATE=$(curl -sf $ADMIN "$GATEWAY_URL/admin/bandit/state")
jq -r '
  def var(a; b): (a*b) / (((a+b)*(a+b)) * (a+b+1));
  [.workloads[].arms[] | select(.arm|test("demo-arm"))] | sort_by(-.mean) |
  if length < 2 then "verdict: not enough arms observed"
  else (.[0]) as $best | (.[-1]) as $worst |
    (($best.mean - $worst.mean) / ((var($best.alpha; $best.beta) + var($worst.alpha; $worst.beta)) | sqrt)) as $sigmas |
    "verdict: " + (if $sigmas >= 2 then "SEPARATED" else "not yet separated" end)
      + " - " + $best.arm + " over " + $worst.arm
      + " by " + ($sigmas*100|floor/100|tostring) + " sigma (the belief surface'\''s own >=2-sigma rule)"
  end' <<<"$STATE"

# -- teardown ----------------------------------------------------------------------
if [ "$KEEP" != "--keep" ]; then
  say "restoring the gateway's product knobs and disabling the demo arms (--keep to skip) ..."
  for m in demo-arm-a demo-arm-b demo-arm-c; do
    ID=$(curl -sf $ADMIN "$API/providers" | jq -r ".[] | select(.name==\"$m\") | .id" 2>/dev/null || true)
    [ -n "${ID:-}" ] && curl -sf $ADMIN -X PUT "$API/providers/$ID" -H "Content-Type: application/json" \
      -d "{\"name\":\"$m\",\"adapter_type\":\"openai_compatible\",\"base_url\":\"http://demo-arms:8080/x\",\"credential_ref\":\"env:OPENAI_API_KEY\",\"quirks\":{},\"timeout_ms\":10000,\"enabled\":false}" >/dev/null || true
  done
  $COMPOSE up -d gateway >/dev/null
  $COMPOSE --profile demo stop demo-arms >/dev/null
else
  say "kept: the demo rows, the tuned gateway, and the WireMock arms (see the dashboard's belief page)"
fi
say "done."
