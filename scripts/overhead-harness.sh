#!/usr/bin/env bash
# overhead-harness.sh - the gate between Arc D steps 2 and 3, executable form.
#
# Measures the gateway's OWN cost on /v1/chat/completions: constant arrival
# rate (k6) against a ZERO-DELAY WireMock upstream, so what the percentiles
# move with is auth, resolution, guardrails, limits, routing and cache - and,
# once the shadow lands, the double composition whose delta this harness
# exists to expose.
#
# FOUR legs now, not one: direct (no gateway - the floor everything else is
# subtracted from), no-cache, cache miss, cache hit. So DURATION is PER LEG and
# a run takes 30s of warmup plus four times it. Each run appends one line
# carrying all three overhead deltas plus the raw distributions, and a sanity
# block; a line whose sanity rates are not ~1.0 measured something other than
# what it labelled and must not be compared with anything. A delta needs something to subtract from: run nights of
#   HARNESS_LABEL=no-shadow-baseline scripts/overhead-harness.sh
# BEFORE the shadow flag ever defaults on, then the same command against the
# shadowed build. Each run appends ONE line to the results file; the
# comparison is between labelled lines, not within a run.
#
# Dev-machine numbers answer the gate's question ("single-digit percent or
# double p99"), not the publishable figure - that wants a clean host and is
# the Week 12 asset (examples/load-test/overhead.js is shared by both).
#
# The gateway runs IN COMPOSE (like demo-learning.sh), deliberately: the
# harness must be runnable overnight beside daytime estate runs, and a
# containerized gateway shares no target/ with the host's maven.
#
# Requires: docker compose (or docker-compose), k6, jq.
# Env: HARNESS_LABEL (required - name the condition being measured),
#      RATE (default 50 rps), DURATION (default 300s PER LEG), ITERATIONS (1),
#      STUB_URL (default http://localhost:8089/overhead - the direct leg's target),
#      RESULTS (default scripts/../overhead-results.txt ... see below).

set -euo pipefail
cd "$(dirname "$0")/.."

LABEL=${HARNESS_LABEL:?"export HARNESS_LABEL - name the condition (e.g. no-shadow-baseline)"}
RATE=${RATE:-50}
DURATION=${DURATION:-300s}
ITERATIONS=${ITERATIONS:-1}
RESULTS=${RESULTS:-overhead-results.txt}
GATEWAY_URL=${GATEWAY_URL:-http://localhost:8080}
ADMIN_USER=${POINTSMAN_ADMIN_USERNAME:?"export POINTSMAN_ADMIN_USERNAME"}
ADMIN_PASS=${POINTSMAN_ADMIN_PASSWORD:?"export POINTSMAN_ADMIN_PASSWORD"}
ADMIN="-u $ADMIN_USER:$ADMIN_PASS"

if docker compose version >/dev/null 2>&1; then COMPOSE="docker compose -f docker/docker-compose.yml";
else COMPOSE="docker-compose -f docker/docker-compose.yml"; fi

say() { printf '%s\n' "$*"; }

say "bringing up postgres, redis, the zero-delay stub arm, and the gateway (in compose) ..."
$COMPOSE --profile demo up -d postgres redis-stack demo-arms gateway >/dev/null

# Bounded readiness: a gateway that cannot boot (wrong pepper, broken config) must fail THIS
# script loudly, not spin forever - the first proof run hung for hours on exactly that.
OKS=0; WAITED=0
until [ $OKS -ge 3 ]; do
  if curl -sf -o /dev/null "$GATEWAY_URL/actuator/health/readiness"; then OKS=$((OKS+1)); else OKS=0; fi
  sleep 2; WAITED=$((WAITED+2))
  if [ $WAITED -ge 300 ]; then
    say "FAILED: gateway not ready after ${WAITED}s - its last log lines:"
    $COMPOSE logs --tail 15 gateway | sed 's/^/  /'
    exit 1
  fi
done
say "gateway ready"

# -- seed (resumable): one provider row at the zero-delay path, one model, one key --
API="$GATEWAY_URL/admin/registry"
PAYLOAD='{"name":"overhead-stub","adapter_type":"openai_compatible",
  "base_url":"http://demo-arms:8080/overhead","credential_ref":"env:OPENAI_API_KEY",
  "quirks":{},"timeout_ms":10000,"enabled":true}'
if ! curl -sf $ADMIN -X POST "$API/providers" -H 'Content-Type: application/json' -d "$PAYLOAD" >/dev/null; then
  ID=$(curl -sf $ADMIN "$API/providers" | jq -r '(.items? // .)[] | select(.name=="overhead-stub") | .id')
  curl -sf $ADMIN -X PUT "$API/providers/$ID" -H 'Content-Type: application/json' -d "$PAYLOAD" >/dev/null
fi
curl -sf $ADMIN -X POST "$API/models" -H 'Content-Type: application/json' -d '{
  "provider_name":"overhead-stub","model_id":"overhead-stub",
  "input_per1k":0.001,"output_per1k":0.001,"enabled":true}' >/dev/null || true

# listings wrap in {items:[...]} on some surfaces and are bare arrays on others;
# .items? suppresses the array-indexing error so // falls through to either shape
ORG=$(curl -sf $ADMIN "$GATEWAY_URL/admin/organizations" \
      | jq -r '(.items? // .)[] | select(.name=="overhead-harness-org") | .id' | head -1)
if [ -z "$ORG" ]; then
  ORG=$(curl -sf $ADMIN -X POST "$GATEWAY_URL/admin/organizations" -H 'Content-Type: application/json' \
        -d '{"name":"overhead-harness-org"}' | jq -r .id)
fi
KEY=$(curl -sf $ADMIN -X POST "$GATEWAY_URL/admin/organizations/$ORG/keys" -H 'Content-Type: application/json' \
      -d '{"label":"overhead-harness","kind":"service","allowed_models":["overhead-stub"]}' | jq -r .key)
say "org $ORG, key ${KEY:0:14}..."

HEAD=$(git rev-parse --short HEAD)
mkdir -p "$(dirname "$RESULTS")" 2>/dev/null || true

for ((i=1; i<=ITERATIONS; i++)); do
  say "run $i/$ITERATIONS: rate=$RATE duration=$DURATION/leg label=$LABEL"
  SUMMARY=$(mktemp)
  LINE=$(GATEWAY_URL="$GATEWAY_URL" API_KEY="$KEY" RATE="$RATE" DURATION="$DURATION" \
         STUB_URL="${STUB_URL:-http://localhost:8089/overhead}" \
         SUMMARY_PATH="$SUMMARY" k6 run --quiet examples/load-test/overhead.js | tail -1)
  echo "$(date '+%F %T')  head=$HEAD  label=$LABEL  rate=$RATE  duration=$DURATION  $LINE" >> "$RESULTS"
  say "  $LINE"
  rm -f "$SUMMARY"
done

say "results appended to $RESULTS"
