#!/usr/bin/env bash
# THE ADVERTISED COMPATIBILITY MATRIX, RUN AGAINST REAL VENDORS UNDER A GATEWAY-ACCOUNTED SPEND CEILING.
#
# docs/reference/compatibility.md promises which Chat Completions controls are supported, refused and
# tolerated, and README/launch-status name the vendors. Every other harness here runs against WireMock,
# which can only ever confirm that we talk to ourselves consistently. This one calls the real thing.
#
# COST. Refusal cases should not dispatch; accepted controls, onboarding probes and live/SDK cases can spend.
# The main matrix has two phases:
#   CONTRACT  documented refusals plus four accepted-control provider calls.
#   LIVE      per vendor: non-streaming, streaming to [DONE], cancellation mid-stream, tools, an
#             omitted output cap. Explicit caps use LIVE_MAX_TOKENS (default 64); the omitted-cap
#             case exercises the gateway default. The driver reads OUR OWN LEDGER between cases.
# Token limits, the ledger meter and the gateway budget bound gateway-accounted usage. Probe calls,
# asynchronous accounting and configured prices mean this is NOT a provider-invoice spending cap.
# Use provider-account controls as well; final ledger/export errors fail the qualification.
#
# SECRETS. Provider keys are read from SECRETS_FILE (default /srv/pointsman-testing/secrets/providers.env,
# mode 600) into the GATEWAY's environment only. Rows carry an `env:NAME` reference, so no key is written to
# the database (invariant 5). This script never echoes a key: no `set -x`, no printing of the env, and the
# onboarding payloads carry references rather than values.
set -euo pipefail
cd "$(dirname "$0")"

LOCK=/var/lock/pointsman-fault.lock
STAMP=$(date -u +%Y%m%dT%H%M%SZ)
EVIDENCE=${EVIDENCE_DIR:-/srv/pointsman-testing/evidence/live-matrix-$STAMP}
SECRETS_FILE=${SECRETS_FILE:-/srv/pointsman-testing/secrets/providers.env}
CEILING=${CEILING_USD:-5.00}
LIVE_MAX_TOKENS=${LIVE_MAX_TOKENS:-64}
# The tool cases are budgeted and asked separately, and both values are recorded with the run.
# 64 tokens is too few for a reasoning model to emit a tool call, and tool_choice "required" is
# refused outright by vendors with thinking enabled, so a tool result is only meaningful beside
# the profile that produced it.
TOOL_MAX_TOKENS=${TOOL_MAX_TOKENS:-256}
TOOL_CHOICE=${TOOL_CHOICE:-auto}
PORT=8080
ADMIN_USER=liveadmin
ADMIN_PASS=livepass123
API="http://localhost:$PORT/admin/registry"
ADMIN=(-u "$ADMIN_USER:$ADMIN_PASS")

mkdir -p "$EVIDENCE"
say() { echo "$(date -u +%FT%TZ) $*" | tee -a "$EVIDENCE/status"; }
fail() { say "TERMINAL FAIL $*"; exit 1; }

# ---- refusals, before anything is started -----------------------------------------------------
[ -f "$SECRETS_FILE" ] || fail "no secrets file at $SECRETS_FILE (mode 600, KEY=value per line)"
PERM=$(stat -c %a "$SECRETS_FILE")
[ "$PERM" = "600" ] || fail "secrets file $SECRETS_FILE is mode $PERM; refusing to read it unless it is 600"
# A port still held right after the previous phase tore down is a teardown finishing, not a
# competing run. In an unattended sequence an instant refusal here throws away the whole window for
# a few seconds of docker cleanup, so wait briefly first and then refuse exactly as before.
wait_for_free() {  # wait_for_free <port>...
  local port waited
  for port in "$@"; do
    waited=0
    while ss -ltn "sport = :$port" 2>/dev/null | grep -q LISTEN; do
      [ "$waited" -ge 90 ] && return 1
      [ "$waited" = 0 ] && say "  port $port is still held; waiting up to 90s for a teardown to finish"
      sleep 5; waited=$((waited + 5))
    done
    [ "$waited" -gt 0 ] && say "  port $port free after ${waited}s"
  done
  return 0
}
wait_for_free 8080 5434 6380 6381 \
  || fail "a port is still in use after 90s - another run is live. Load runs are sequential on this host."
exec 9>"$LOCK"
flock -n 9 || fail "the host lock $LOCK is held by another run"

# ---- the vendor table -------------------------------------------------------------------------
# quirks are the MEASURED profiles from scripts/onboard-providers.sh and onboard-grok-kimi.sh, not guesses.
# Models are overridable, because a vendor renaming a model should surface as a loud probe failure that an
# operator can correct in one variable, not as a silent skip.
# Verified against each vendor's own /models listing on 20 September, not recalled: three of the five
# names a first draft used had already been retired (deepseek-chat, grok-3, claude-3-5-haiku-latest).
# A vendor renaming a model should surface as a loud probe failure an operator corrects in one
# variable, never as a silent skip, so these stay overridable and the probe stays mandatory.
OPENAI_MODEL=${OPENAI_MODEL:-gpt-4o-mini}
ANTHROPIC_MODEL=${ANTHROPIC_MODEL:-claude-haiku-4-5-20251001}
DEEPSEEK_MODEL=${DEEPSEEK_MODEL:-deepseek-flash}
KIMI_MODEL=${KIMI_MODEL:-kimi-k2.6}
GROK_MODEL=${GROK_MODEL:-grok-4.5}

# PRICES ARE DELIBERATELY ROUNDED UP where the published rate is not known to this harness, because
# the ceiling is computed FROM our ledger: overestimating stops the run early, underestimating would
# let it run past the intended ceiling. A guessed price is NOT a proved upper bound. Review these
# rows before running; the available vendor-balance observations are diagnostic, not a complete
# invoice reconciliation. A discrepancy remains a finding, not a certified billing result.

# ---- stores -----------------------------------------------------------------------------------
# Provenance before traffic: a run from an unidentifiable tree is not evidence (see
# provenance-guard.sh). This refuses rather than warns, and writes what it verified into the run.
. "$(dirname "$0")/provenance-guard.sh"
provenance_guard "$(cd "$(dirname "$0")/.." && pwd)" "$EVIDENCE" || exit 2

say "STORES"
docker compose -f docker-compose.yml -f soak-stores.compose.yml up -d postgres redis redis-counter \
  > "$EVIDENCE/infra-up.log" 2>&1 || fail "stores did not come up (see infra-up.log)"

cleanup() {
  say "TEARDOWN"
  if [ -f .live-matrix-pid ]; then kill "$(cat .live-matrix-pid)" 2>/dev/null || true; sleep 5; fi
  cp out/gateway-$PORT.log "$EVIDENCE/gateway.log" 2>/dev/null || true
  docker compose -f docker-compose.yml -f soak-stores.compose.yml down -v \
    >> "$EVIDENCE/infra-down.log" 2>&1 || true
  rm -f .live-matrix-pid
}
trap cleanup EXIT

# ---- build ------------------------------------------------------------------------------------
say "BUILD"
(cd ../gateway && JAVA_HOME="${JAVA_HOME:-$(dirname "$(dirname "$(command -v java)")")}" \
  ./mvnw -q -DskipTests -Djar.forceCreation=true clean package) > "$EVIDENCE/build.log" 2>&1 \
  || fail "gateway build failed (see build.log)"
JAR=$(ls ../gateway/target/gateway-*.jar | grep -v sources | head -1)
# Provenance: from git when the tree has it, else from the PROVENANCE file an rsync'd tree carries.
SRC=$(git -C .. rev-parse --short HEAD 2>/dev/null || sed -n 1p ../PROVENANCE.txt 2>/dev/null || echo unknown)
say "jar $JAR  source $SRC"

# ---- one gateway, real vendors ----------------------------------------------------------------
# Note what is NOT overridden: no OPENAI_BASE_URL, no SPRING_AI_ANTHROPIC_BASE_URL. The other harnesses
# point those at WireMock; here the shipped defaults must stand, or the run would prove nothing.
say "GATEWAY"
mkdir -p out
set -a; . "$SECRETS_FILE"; set +a
env POSTGRES_PORT=5434 REDIS_CACHE_PORT=6380 REDIS_COUNTER_PORT=6381 \
    POINTSMAN_ADMIN_USERNAME="$ADMIN_USER" POINTSMAN_ADMIN_PASSWORD="$ADMIN_PASS" \
    POINTSMAN_AUTH_PEPPER=live-matrix-pepper-not-a-secret \
    POINTSMAN_KEY_ENVIRONMENT=livematrix \
    POINTSMAN_CACHE_EMBEDDER=hashing \
    POINTSMAN_CACHE_ENABLED=false \
    SERVER_PORT=$PORT \
    "${JAVA_HOME:-$(dirname "$(dirname "$(command -v java)")")}/bin/java" \
      -Xmx1g -Xms512m -jar "$JAR" > out/gateway-$PORT.log 2>&1 &
echo $! > .live-matrix-pid
GW_PID=$(cat .live-matrix-pid)
for i in $(seq 1 90); do
  curl -sf "http://localhost:$PORT/actuator/health" 2>/dev/null | grep -q UP && break
  # Fail FAST when the JVM has already exited. Polling a dead process for three minutes and then
  # reporting a timeout describes the symptom and hides the cause; a refused boot says why in its
  # log within seconds, so say that instead.
  if ! kill -0 "$GW_PID" 2>/dev/null; then
    cp out/gateway-$PORT.log "$EVIDENCE/gateway.log" 2>/dev/null || true
    say "the gateway exited during startup. What it said:"
    grep -iE "IllegalState|IllegalArgument|Caused by|REFUSED|must be" out/gateway-$PORT.log \
      | tail -4 | sed 's/^/    /' | tee -a "$EVIDENCE/status"
    fail "gateway refused to start (see gateway.log)"
  fi
  [ "$i" = 90 ] && fail "gateway did not become healthy within 180s (see gateway.log)"
  sleep 2
done
say "gateway UP on :$PORT"

# ---- tenancy: one org, one budget large enough not to interfere, one virtual key ---------------
say "SEED"
# Exactly the two admin calls SoakScenario and run-ingress.sh make, so identity has the harness's shape.
# THE BUDGET IS THE CEILING. The org's max_budget and the key's budget_usd are both set to $CEILING, so
# the gateway's own budget enforcement refuses the spend that would cross it. That is a backstop the
# driver's arithmetic cannot defeat: if the ledger-derived meter, the per-call token cap and the
# pre-flight check were all wrong together, the request still gets a 402 instead of a bill.
SEED=(-u "$ADMIN_USER:$ADMIN_PASS" -sS -H 'Content-Type: application/json')
ORG=$(curl "${SEED[@]}" -X POST "http://localhost:$PORT/admin/organizations" \
      -d "{\"name\":\"live-matrix-$STAMP\",\"max_budget\":$CEILING}" \
      | python3 -c 'import sys,json; print(json.load(sys.stdin)["id"])') || fail "org creation failed"
KEY=$(curl "${SEED[@]}" -X POST "http://localhost:$PORT/admin/organizations/$ORG/keys" \
      -d "{\"label\":\"live-matrix\",\"kind\":\"service\",\"budget_usd\":$CEILING,\"rate_limit_rpm\":600,\"rate_limit_tpm\":200000}" \
      | python3 -c 'import sys,json; print(json.load(sys.stdin)["key"])') || fail "key issuance failed"
[ -n "$KEY" ] && [ "$KEY" != "null" ] || fail "no virtual key returned"
say "org $ORG, one service key, budget capped at \$$CEILING (the gateway's own backstop)"

# ---- onboard the five vendors -----------------------------------------------------------------
# create DISABLED -> bind model -> probe -> enable, the flow scripts/onboard-providers.sh established.
# All five named providers are required for this profile. A failed applicable probe keeps
# that provider disabled AND makes the matrix incomplete. Code-backed adapters have no admin
# probe: their required live cases establish reachability. A smaller subset is not a pass.
ONBOARDED=""
onboard() { # name create_payload enable_payload model_payload model_id
  local name=$1 id status model_row adapter
  # V7 seeds the code-backed providers; model migrations also seed launch models.
  # Update those rows explicitly instead of treating their expected 409 as an unavailable vendor.
  id=$(curl -sf "$API/providers" "${ADMIN[@]}" | jq -r --arg name "$name" \
       '[.[] | select(.name == $name)][0].id // empty') \
    || { say "  $name: catalogue read FAILED"; return 0; }
  if [ -n "$id" ]; then
    curl -sf -X PUT "$API/providers/$id" "${ADMIN[@]}" -H 'Content-Type: application/json' -d "$2" > /dev/null \
      || { say "  $name: configure existing provider FAILED"; return 0; }
  else
    id=$(curl -sf -X POST "$API/providers" "${ADMIN[@]}" -H 'Content-Type: application/json' -d "$2" | jq -er .id) \
      || { say "  $name: create FAILED"; return 0; }
  fi
  model_row=$(curl -sf "$API/models" "${ADMIN[@]}" | jq -r --arg provider "$name" --arg model "$5" \
       '[.[] | select(.provider_name == $provider and .model_id == $model)][0].id // empty') \
    || { say "  $name: model catalogue read FAILED"; return 0; }
  if [ -n "$model_row" ]; then
    curl -sf -X PUT "$API/models/$model_row" "${ADMIN[@]}" -H 'Content-Type: application/json' -d "$4" > /dev/null \
      || { say "  $name: configure existing model FAILED"; return 0; }
  else
    curl -sf -X POST "$API/models" "${ADMIN[@]}" -H 'Content-Type: application/json' -d "$4" > /dev/null \
      || { say "  $name: model bind FAILED"; return 0; }
  fi
  adapter=$(printf '%s' "$2" | jq -er .adapter_type) || { say "  $name: missing adapter type"; return 0; }
  if [ "$adapter" = openai_compatible ]; then
    # The admin probe only implements openai_compatible. Probe the declared matrix
    # model, not an arbitrary older enabled seed row.
    status=$(curl -sf -X POST "$API/providers/$id/probe?model=$(jq -nr --arg model "$5" '$model|@uri')" "${ADMIN[@]}" | jq -r .probe_status 2>/dev/null || echo error)
    if [ "$status" != "ok" ] && [ "$status" != "OK" ]; then
      say "  $name: probe $status - NOT enabled, excluded from the live phase"
      return 0
    fi
  elif [ "$adapter" = openai ] || [ "$adapter" = anthropic ]; then
    status=not_applicable
    say "  $name: code-backed adapter has no admin probe; required live cases will verify it"
  else
    say "  $name: unsupported matrix adapter $adapter"
    return 0
  fi
  curl -sf -X PUT "$API/providers/$id" "${ADMIN[@]}" -H 'Content-Type: application/json' -d "$3" > /dev/null \
    || { say "  $name: enable FAILED"; return 0; }
  say "  $name: probe=$status, enabled, model $5"
  ONBOARDED="$ONBOARDED$name=$5,"
}

say "ONBOARD"
onboard openai \
  "{\"name\":\"openai\",\"adapter_type\":\"openai\",\"timeout_ms\":60000,\"enabled\":false}" \
  "{\"name\":\"openai\",\"adapter_type\":\"openai\",\"timeout_ms\":60000,\"enabled\":true}" \
  "{\"provider_name\":\"openai\",\"model_id\":\"$OPENAI_MODEL\",\"context_window\":128000,\"input_per1k\":0.00015,\"output_per1k\":0.0006,\"enabled\":true,\"capabilities\":{\"features\":[\"TOOLS\"]}}" \
  "$OPENAI_MODEL"

onboard anthropic \
  "{\"name\":\"anthropic\",\"adapter_type\":\"anthropic\",\"timeout_ms\":60000,\"enabled\":false}" \
  "{\"name\":\"anthropic\",\"adapter_type\":\"anthropic\",\"timeout_ms\":60000,\"enabled\":true}" \
  "{\"provider_name\":\"anthropic\",\"model_id\":\"$ANTHROPIC_MODEL\",\"context_window\":200000,\"input_per1k\":0.001,\"output_per1k\":0.005,\"enabled\":true}" \
  "$ANTHROPIC_MODEL"

onboard deepseek \
  '{"name":"deepseek","adapter_type":"openai_compatible","base_url":"https://api.deepseek.com","credential_ref":"env:DEEPSEEK_API_KEY","quirks":{"reasoningField":"reasoning_content"},"timeout_ms":60000,"enabled":false}' \
  '{"name":"deepseek","adapter_type":"openai_compatible","base_url":"https://api.deepseek.com","credential_ref":"env:DEEPSEEK_API_KEY","quirks":{"reasoningField":"reasoning_content"},"timeout_ms":60000,"enabled":true}' \
  "{\"provider_name\":\"deepseek\",\"model_id\":\"$DEEPSEEK_MODEL\",\"context_window\":128000,\"input_per1k\":0.0003,\"output_per1k\":0.0012,\"enabled\":true,\"capabilities\":{\"features\":[\"TOOLS\"]}}" \
  "$DEEPSEEK_MODEL"

onboard kimi \
  '{"name":"kimi","adapter_type":"openai_compatible","base_url":"https://api.moonshot.ai","credential_ref":"env:MOONSHOT_API_KEY","quirks":{"reasoningField":"reasoning_content","streamUsage":"stream_options","temperatureClamp":[1.0,1.0]},"timeout_ms":60000,"enabled":false}' \
  '{"name":"kimi","adapter_type":"openai_compatible","base_url":"https://api.moonshot.ai","credential_ref":"env:MOONSHOT_API_KEY","quirks":{"reasoningField":"reasoning_content","streamUsage":"stream_options","temperatureClamp":[1.0,1.0]},"timeout_ms":60000,"enabled":true}' \
  "{\"provider_name\":\"kimi\",\"model_id\":\"$KIMI_MODEL\",\"context_window\":200000,\"input_per1k\":0.0006,\"output_per1k\":0.0025,\"cache_read_per1k\":0.00015,\"enabled\":true,\"capabilities\":{\"features\":[\"TOOLS\"]}}" \
  "$KIMI_MODEL"

onboard grok \
  '{"name":"grok","adapter_type":"openai_compatible","base_url":"https://api.x.ai","credential_ref":"env:XAI_API_KEY","quirks":{"reasoningTokens":"excluded_from_completion","streamUsage":"stream_options"},"timeout_ms":60000,"enabled":false}' \
  '{"name":"grok","adapter_type":"openai_compatible","base_url":"https://api.x.ai","credential_ref":"env:XAI_API_KEY","quirks":{"reasoningTokens":"excluded_from_completion","streamUsage":"stream_options"},"timeout_ms":60000,"enabled":true}' \
  "{\"provider_name\":\"grok\",\"model_id\":\"$GROK_MODEL\",\"context_window\":256000,\"input_per1k\":0.003,\"output_per1k\":0.015,\"enabled\":true,\"capabilities\":{\"features\":[\"TOOLS\"]}}" \
  "$GROK_MODEL"

curl -s "$API/providers" "${ADMIN[@]}" | jq '[.[] | {name, enabled, probe_status}]' > "$EVIDENCE/catalogue.json"
for required_provider in openai anthropic deepseek kimi grok; do
  case ",$ONBOARDED" in
    *",$required_provider="*) ;;
    *) fail "required provider $required_provider did not onboard; the five-provider matrix is incomplete (see catalogue.json)" ;;
  esac
done

# ---- the ledger-derived spend meter ------------------------------------------------------------
# OUR figure, from usage_events, refreshed by a background loop the driver reads between vendors.
SPEND_FILE="$EVIDENCE/spend-usd"
pg() { docker compose -f docker-compose.yml -f soak-stores.compose.yml exec -T postgres \
         psql -U postgres -d pointsman -qAt -v ON_ERROR_STOP=1 -c "$1" 2>/dev/null; }

PRE=$(pg "select coalesce(sum(cost_usd),0) from usage_events") || fail "preflight spend is unavailable"
awk -v p="${PRE:-0}" -v c="$CEILING" 'BEGIN{ if (p+0 >= c+0) exit 1 }' \
  || fail "the ledger already holds \$$PRE, at or above the \$$CEILING ceiling, before the live phase"
printf "%s\n" "$PRE" > "$SPEND_FILE"
( while true; do pg "select coalesce(sum(cost_usd),0) from usage_events" > "$SPEND_FILE.tmp" 2>/dev/null \
    && mv "$SPEND_FILE.tmp" "$SPEND_FILE"; sleep 5; done ) &
METER=$!
trap 'kill $METER 2>/dev/null || true; cleanup' EXIT

# ---- run ---------------------------------------------------------------------------------------
# ---- vendor-side balance, where a vendor exposes one to an inference key --------------------------
# The reviewer's ask was to reconcile a bounded live cohort against the PROVIDER's records, not only
# against ours. Most inference keys cannot read billing; two of these five expose a balance endpoint
# that an inference key may read. Best effort by design: an endpoint that is absent or forbidden is
# recorded as unavailable, never as zero, because a missing number that reads as agreement is worse
# than an admitted gap.
balance() { # vendor -> prints a number, or nothing
  case "$1" in
    deepseek) curl -sf -m 15 https://api.deepseek.com/user/balance \
                -H "Authorization: Bearer ${DEEPSEEK_API_KEY:-}" 2>/dev/null \
              | python3 -c 'import sys,json; d=json.load(sys.stdin); print(d["balance_infos"][0]["total_balance"])' 2>/dev/null ;;
    kimi)     curl -sf -m 15 https://api.moonshot.ai/v1/users/me/balance \
                -H "Authorization: Bearer ${MOONSHOT_API_KEY:-}" 2>/dev/null \
              | python3 -c 'import sys,json; print(json.load(sys.stdin)["data"]["available_balance"])' 2>/dev/null ;;
  esac
}
: > "$EVIDENCE/vendor-balance.txt"
cat >> "$EVIDENCE/vendor-balance.txt" <<'NOTE'
# A vendor balance falls for EVERY call on that account, not only this run's. The difference below is
# our ledger measured against the account's movement, and it is only a reconciliation of this run if
# nothing else used these keys while it ran. Read it as an upper bound on our spend, not as proof of
# agreement to the cent; vendors also round and settle on their own schedule.
NOTE
for v in deepseek kimi; do
  case "$ONBOARDED" in *"$v="*) ;; *) continue ;; esac
  b=$(balance "$v" || true)
  if [ -n "$b" ]; then echo "$v before $b" >> "$EVIDENCE/vendor-balance.txt"; say "  $v balance before: $b"
  else echo "$v before unavailable" >> "$EVIDENCE/vendor-balance.txt"; say "  $v balance: not readable with an inference key"; fi
done

FIRST=${ONBOARDED%%,*}; CONTRACT_MODEL=${FIRST#*=}
# Independently specified authorization fixture: only the contract model is granted.
RESTRICTED_KEY=$(curl "${SEED[@]}" -X POST "http://localhost:$PORT/admin/organizations/$ORG/keys" \
  -d "$(jq -nc --arg model "$CONTRACT_MODEL" --argjson ceiling "$CEILING" \
      '{label:"restricted-matrix",kind:"service",allowed_models:[$model],budget_usd:$ceiling,rate_limit_rpm:600,rate_limit_tpm:200000}')" \
  | python3 -c 'import sys,json; print(json.load(sys.stdin)["key"])') || fail "restricted key issuance failed"
[ -n "$RESTRICTED_KEY" ] && [ "$RESTRICTED_KEY" != null ] || fail "no restricted key returned"
export RESTRICTED_KEY
jq -n --arg allowed "$CONTRACT_MODEL" --arg denied "$DEEPSEEK_MODEL" \
  '{allowed:[$allowed],denied_existing_model:$denied}' > "$EVIDENCE/authorization-profile.json"
say "MATRIX ceiling=\$$CEILING max_tokens=$LIVE_MAX_TOKENS tool_choice=$TOOL_CHOICE tool_max_tokens=$TOOL_MAX_TOKENS vendors=${ONBOARDED%,}"
set +e
python3 live-matrix.py \
  --gateway "http://localhost:$PORT" --key "$KEY" --evidence "$EVIDENCE" \
  --ceiling-usd "$CEILING" --max-tokens "$LIVE_MAX_TOKENS" \
  --tool-max-tokens "$TOOL_MAX_TOKENS" --tool-choice "$TOOL_CHOICE" \
  --contract-model "$CONTRACT_MODEL" --restricted-allowed "$CONTRACT_MODEL" --restricted-denied "$DEEPSEEK_MODEL" \
  --live "${ONBOARDED%,}" --spend "$SPEND_FILE" 2>&1 | tee "$EVIDENCE/matrix.log"
RC=${PIPESTATUS[0]}
set -e
kill $METER 2>/dev/null || true

# ---- capture and reconcile ----------------------------------------------------------------------
# ---- the official SDK, in a pinned container -----------------------------------------------------
# A real client sends fields no hand-built request sends and PARSES what we return, so a response
# field in the wrong shape fails here even when the JSON looked fine. Pinned image and a recorded SDK
# version, because "works with the OpenAI SDK" is a claim about a version, not about a library.
say "SDK"
if [ "$RC" != 0 ]; then
  say "SDK not run: matrix incomplete or failed"
  SDK_RC=1
else
set +e
docker run --rm --network host -e GATEWAY_URL="http://localhost:$PORT" -e POINTSMAN_KEY="$KEY" \
  -e RESTRICTED_KEY -e RESTRICTED_ALLOWED="$CONTRACT_MODEL" -e RESTRICTED_DENIED="$DEEPSEEK_MODEL" \
  -e MODEL="$CONTRACT_MODEL" -e MAX_TOKENS="$LIVE_MAX_TOKENS" \
  -e TOOL_MAX_TOKENS="$TOOL_MAX_TOKENS" -e TOOL_CHOICE="$TOOL_CHOICE" \
  -v "$(pwd)/live-matrix-sdk.py:/work/live-matrix-sdk.py:ro" \
  -v "$(pwd)/live-matrix.py:/work/live-matrix.py:ro" -w /work \
  python:3.12-slim sh -c 'pip install --quiet --disable-pip-version-check openai && python3 live-matrix-sdk.py' \
  2>&1 | tee "$EVIDENCE/sdk.log"
SDK_RC=${PIPESTATUS[0]}
set -e
fi
[ "$SDK_RC" = 0 ] || say "  SDK phase reported failures (see sdk.log)"

say "BALANCE AFTER"
for v in deepseek kimi; do
  grep -q "^$v before [0-9]" "$EVIDENCE/vendor-balance.txt" 2>/dev/null || continue
  b=$(balance "$v" || true)
  before=$(awk -v v="$v" '$1==v && $2=="before" {print $3}' "$EVIDENCE/vendor-balance.txt")
  if [ -n "$b" ]; then
    echo "$v after $b" >> "$EVIDENCE/vendor-balance.txt"
    ours=$(pg "select coalesce(sum(cost_usd),0) from usage_events where provider = '$v'") || {
      echo "$v ledger unavailable" >> "$EVIDENCE/vendor-balance.txt"
      say "  $v: ledger unavailable; no balance comparison claimed"
      continue
    }
    awk -v b="$before" -v a="$b" -v o="${ours:-0}" -v n="$v" \
      'BEGIN{ d=b-a; printf "%s vendor_delta %.6f our_ledger %.6f difference %.6f\n", n, d, o, d-o }' \
      >> "$EVIDENCE/vendor-balance.txt"
    say "  $v: vendor balance fell $(awk -v b="$before" -v a="$b" 'BEGIN{printf "%.6f", b-a}'), our ledger charged $ours"
  else
    echo "$v after unavailable" >> "$EVIDENCE/vendor-balance.txt"
  fi
done

say "CAPTURE"
pg "copy (select event_id, client_request_id, request_id, model, provider, prompt_tokens, completion_tokens,
                 total_tokens, cost_usd, status, error_type, cache_hit, latency_ms, created_at
          from usage_events order by created_at) to stdout with csv header" \
  > "$EVIDENCE/usage-events.csv" || fail "ledger capture failed; no accounting verdict"
SPENT=$(pg "select coalesce(sum(cost_usd),0) from usage_events") || fail "final spend unavailable"
say "LEDGER SPEND \$$SPENT of the \$$CEILING ceiling, $(wc -l < "$EVIDENCE/usage-events.csv") ledger lines"
awk -v s="${SPENT:-0}" -v c="$CEILING" 'BEGIN{ if (s+0 > c+0) exit 1 }' \
  || fail "the run ended above its gateway-accounted ceiling (\$$SPENT > \$$CEILING)"

if [ "$RC" = 0 ] && [ "${SDK_RC:-0}" = 0 ]; then
  say "TERMINAL PASS wire contract, live and SDK cases held; ledger export retained, invoice agreement NOT established"
else
  say "TERMINAL FAIL matrix rc=$RC sdk rc=${SDK_RC:-0} (see matrix.log, sdk.log)"
fi
[ "$RC" = 0 ] || exit "$RC"
exit "${SDK_RC:-0}"
