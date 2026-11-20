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
# jq, and the same POINTSMAN_* env the quickstart exported.

set -euo pipefail
cd "$(dirname "$0")/.."

GATEWAY_URL=${GATEWAY_URL:-http://localhost:8080}
# Plugin form when present, hyphenated binary otherwise - same stacks, older hosts.
if docker compose version >/dev/null 2>&1; then
  COMPOSE="docker compose --env-file docker/.env -f docker/docker-compose.yml"
else
  COMPOSE="docker-compose --env-file docker/.env -f docker/docker-compose.yml"
fi
ADMIN_USER=${POINTSMAN_ADMIN_USERNAME:?"export POINTSMAN_ADMIN_USERNAME - the quickstart admin user"}
ADMIN_PASS=${POINTSMAN_ADMIN_PASSWORD:?"export POINTSMAN_ADMIN_PASSWORD"}
ADMIN=(-u "$ADMIN_USER:$ADMIN_PASS")
N=${N:-300}
# Report where the learning HAPPENS, not on a fixed stride. With the tuned floor and weighted
# feedback the arms separate well inside the first fifty requests, so even-50 buckets printed
# six near-identical rows: a table captioned "watch it learn" in which nothing moved. Dense
# early, sparse late - the shape of the thing being shown.
CHECKPOINTS=${CHECKPOINTS:-"5 10 20 35 50 100 200 300"}
KEEP=${1:-}

ARMS_JSON=scripts/demo/arms.json
QUESTION=$(jq -r .question $ARMS_JSON)
EXPECTED=$(jq -r .expected_answer $ARMS_JSON)

say() { printf '%s\n' "$*"; }

# -- preflight ---------------------------------------------------------------------
command -v jq >/dev/null || { say "jq is required"; exit 1; }
# Bounded wait, not a one-shot: a previous run's restore-restart may still be settling.
TRIES=0
until curl -sf -o /dev/null "$GATEWAY_URL/actuator/health/readiness"; do
  TRIES=$((TRIES+1))
  [ $TRIES -ge 45 ] && { say "gateway not ready at $GATEWAY_URL - run the quickstart first"; exit 1; }
  sleep 4
done

say "starting the stub arms (WireMock, --profile demo) ..."
$COMPOSE --profile demo up -d demo-arms >/dev/null

say "restarting the gateway with the demo's tuned knobs and routing group (disclosed below, restored after) ..."
# The bandit routes GROUPS; requests name the group. Groups are boot config, so the demo's
# group arrives via SPRING_APPLICATION_JSON on this restart and leaves on the restore restart.
DEMO_GROUP=$(jq -c '{pointsman:{routing:{groups:{"demo-learning":{strategy:"bandit",
  candidates:[.arms[] | {provider:.model, model:.model, weight:1}]}}}}}' $ARMS_JSON)
SPRING_APPLICATION_JSON="$DEMO_GROUP" \
POINTSMAN_BANDIT_REWARD_LATENCY_TARGET_MS=$(jq -r '.tuned_knobs.POINTSMAN_BANDIT_REWARD_LATENCY_TARGET_MS.demo' $ARMS_JSON) \
POINTSMAN_BANDIT_PARAMS_POLL_MS=$(jq -r '.tuned_knobs.POINTSMAN_BANDIT_PARAMS_POLL_MS.demo' $ARMS_JSON) \
POINTSMAN_BANDIT_FEEDBACK_RPM_LIMIT=$(jq -r '.tuned_knobs.POINTSMAN_BANDIT_FEEDBACK_RPM_LIMIT.demo' $ARMS_JSON) \
POINTSMAN_BANDIT_EXPLORATION_FLOOR=$(jq -r '.tuned_knobs.POINTSMAN_BANDIT_EXPLORATION_FLOOR.demo' $ARMS_JSON) \
POINTSMAN_BANDIT_REWARD_QUALITY_PREFERENCE=$(jq -r '.tuned_knobs.POINTSMAN_BANDIT_REWARD_QUALITY_PREFERENCE.demo' $ARMS_JSON) \
  $COMPOSE up -d gateway >/dev/null
# Three consecutive OKs: a single probe can land on the boundary between the old
# container dying and the new one booting, and the next call gets an empty reply.
OKS=0
until [ $OKS -ge 3 ]; do
  if curl -sf -o /dev/null "$GATEWAY_URL/actuator/health/readiness"; then OKS=$((OKS+1)); else OKS=0; fi
  sleep 2
done

# -- seed: three provider rows, three equal-priced models, one org + service key ---
API="$GATEWAY_URL/admin/registry"
say "seeding the three arms as provider rows ..."
for arm in $(jq -c '.arms[]' $ARMS_JSON); do
  model=$(jq -r .model <<<"$arm"); path=$(jq -r .path <<<"$arm")
  PAYLOAD="{
    \"name\": \"$model\", \"adapter_type\": \"openai_compatible\",
    \"base_url\": \"http://demo-arms:8080$path\",
    \"credential_ref\": \"env:OPENAI_API_KEY\", \"quirks\": {},
    \"timeout_ms\": 10000, \"enabled\": true}"
  # UPSERT, not create-or-skip: a previous run (or its teardown) may have left the row
  # disabled or with a stale base_url, and "reusing" a broken row is a silent 503.
  if ! curl -sf --retry 3 --retry-all-errors --retry-delay 2 "${ADMIN[@]}" -X POST "$API/providers" -H "Content-Type: application/json" \
      -d "$PAYLOAD" | jq -r '"  provider " + .name'; then
    ID=$(curl -sf "${ADMIN[@]}" "$API/providers" | jq -r ".[] | select(.name==\"$model\") | .id")
    curl -sf "${ADMIN[@]}" -X PUT "$API/providers/$ID" -H "Content-Type: application/json" \
      -d "$PAYLOAD" | jq -r '"  provider " + .name + " (updated in place)"'
  fi
  curl -sf --retry 3 --retry-all-errors --retry-delay 2 "${ADMIN[@]}" -X POST "$API/models" -H "Content-Type: application/json" -d "{
    \"provider_name\": \"$model\", \"model_id\": \"$model\",
    \"input_per1k\": 0.001, \"output_per1k\": 0.001, \"enabled\": true}" >/dev/null \
    || true
done

ORG=$(curl -sf "${ADMIN[@]}" -X POST "$GATEWAY_URL/admin/organizations" -H "Content-Type: application/json" \
  -d '{"name":"demo-learning-org"}' | jq -r .id)
KEY=$(curl -sf "${ADMIN[@]}" -X POST "$GATEWAY_URL/admin/organizations/$ORG/keys" -H "Content-Type: application/json" \
  -d '{"label":"demo-learning","kind":"service","allowed_models":["demo-arm-a","demo-arm-b","demo-arm-c"]}' \
  | jq -r .key)
say "org $ORG, key ${KEY:0:14}..."

# -- the loop ----------------------------------------------------------------------
jq -r '"\n" + .disclosure + "\n"' $ARMS_JSON
jq -r '.tuned_knobs | to_entries[] | "  tuned: " + .key + "=" + (.value.demo|tostring) + "  (default " + (.value.default|tostring) + ") - " + .value.why' $ARMS_JSON
say ""
printf '%-10s %-19s %-19s %-19s %s\n' "requests" "arm-a (fast/good)" "arm-b (slow/good)" "arm-c (fast/poor)" "provenance (this bucket)"
PREV=0

for ((i=1; i<=N; i++)); do
  RESP_HDRS=$(mktemp); RESP_BODY=$(mktemp)
  # no-cache per request: the demo is about ROUTING, and the semantic tier would happily
  # serve request 37 from request 3's answer (cosine ~0.99) - a cache hit never routes,
  # and a request that never routes teaches the bandit nothing.
  curl -s -D "$RESP_HDRS" -o "$RESP_BODY" -X POST "$GATEWAY_URL/v1/chat/completions" \
    -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
    -H "X-Cache-Control: no-cache" \
    -d "{\"model\":\"demo-learning\",\"messages\":[{\"role\":\"user\",\"content\":\"$QUESTION (request $i)\"}]}"
  ANSWER=$(jq -r '.choices[0].message.content // ""' "$RESP_BODY" 2>/dev/null | tr -dc '0-9')
  [ "$ANSWER" = "$EXPECTED" ] && RATING=1 || RATING=-1

  # STRUCTURAL correlation: this response's own X-Decision-Id header - never the newest row of
  # the async decision feed, which is a race that silently lands a rating on the wrong arm.
  DECISION=$(grep -i '^X-Decision-Id:' "$RESP_HDRS" | tr -d '\r' | awk '{print $2}' || true)
  if [ -n "$DECISION" ]; then
    curl -sf -o /dev/null -X POST "$GATEWAY_URL/v1/feedback" \
      -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
      -d "{\"decision_id\":\"$DECISION\",\"rating\":$RATING}" || true
  fi
  rm -f "$RESP_HDRS" "$RESP_BODY"

  case " $CHECKPOINTS " in *" $i "*) REPORT=yes ;; *) REPORT=no ;; esac
  if [ "$REPORT" = yes ]; then
    BUCKET=$((i - PREV))
    STATE=$(curl -sf "${ADMIN[@]}" "$GATEWAY_URL/admin/bandit/state")
    MA=$(jq -r --arg org "$ORG" '[.workloads[] | select(.sampling_key|startswith($org)) | .arms[] | select(.arm|test("demo-arm-a"))][0].mean // 0.5' <<<"$STATE")
    MB=$(jq -r --arg org "$ORG" '[.workloads[] | select(.sampling_key|startswith($org)) | .arms[] | select(.arm|test("demo-arm-b"))][0].mean // 0.5' <<<"$STATE")
    MC=$(jq -r --arg org "$ORG" '[.workloads[] | select(.sampling_key|startswith($org)) | .arms[] | select(.arm|test("demo-arm-c"))][0].mean // 0.5' <<<"$STATE")
    PROV=$(curl -sf "${ADMIN[@]}" "$GATEWAY_URL/admin/ops/decisions?size=$BUCKET&org=$ORG" \
      | jq -r '[.items[].provenance // "none"] | group_by(.) | map({(.[0]): length}) | add // {} | to_entries | map(.key + " " + ((.value*100/'"$BUCKET"')|floor|tostring) + "%") | join(", ")')
    printf '%-10s %-19s %-19s %-19s %s\n' "$((PREV+1))-$i" \
      "$(printf '%.2f' "$MA")" "$(printf '%.2f' "$MB")" "$(printf '%.2f' "$MC")" "$PROV"
    PREV=$i
  fi
done

# -- verdict, by the belief surface's own math (>=2 sigma between best and worst) --
STATE=$(curl -sf "${ADMIN[@]}" "$GATEWAY_URL/admin/bandit/state")
jq -r --arg org "$ORG" '
  def var(a; b): (a*b) / (((a+b)*(a+b)) * (a+b+1));
  [.workloads[] | select(.sampling_key|startswith($org)) | .arms[] | select(.arm|test("demo-arm"))] | sort_by(-.mean) |
  if length < 2 then "verdict: not enough arms observed"
  else (.[0]) as $best | (.[-1]) as $worst |
    (($best.mean - $worst.mean) / ((var($best.alpha; $best.beta) + var($worst.alpha; $worst.beta)) | sqrt)) as $sigmas |
    "verdict: " + (if $sigmas >= 2 then "SEPARATED" else "not yet separated" end)
      + " - " + ($best.arm | split(":")[0]) + " over " + ($worst.arm | split(":")[0])
      + " by " + ($sigmas*100|floor/100|tostring) + " sigma (the belief surface'\''s own >=2-sigma rule)"
  end' <<<"$STATE"

# -- teardown ----------------------------------------------------------------------
if [ "$KEEP" != "--keep" ]; then
  say "restoring the gateway's product knobs and disabling the demo arms (--keep to skip) ..."
  for m in demo-arm-a demo-arm-b demo-arm-c; do
    ID=$(curl -sf "${ADMIN[@]}" "$API/providers" | jq -r ".[] | select(.name==\"$m\") | .id" 2>/dev/null || true)
    [ -n "${ID:-}" ] && curl -sf "${ADMIN[@]}" -X PUT "$API/providers/$ID" -H "Content-Type: application/json" \
      -d "{\"name\":\"$m\",\"adapter_type\":\"openai_compatible\",\"base_url\":\"http://demo-arms:8080/x\",\"credential_ref\":\"env:OPENAI_API_KEY\",\"quirks\":{},\"timeout_ms\":10000,\"enabled\":false}" >/dev/null || true
  done
  $COMPOSE up -d gateway >/dev/null
  $COMPOSE --profile demo stop demo-arms >/dev/null
else
  say "kept: the demo rows, the tuned gateway, and the WireMock arms (see the dashboard's belief page)"
fi
say "done."
