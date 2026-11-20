#!/usr/bin/env bash
# LIVE SIGTERM DRILL: accepted requests settle, or stay durably recoverable, across a graceful shutdown.
#
# The unit and context tests prove the settlement executor stops after Boot's web-server drain and stop; this drill
# proves the property on a running gateway with the shapes a shutdown meets:
#   long streams   N_LONG   SSE streams longer than the drain (STREAM_MS), ended BY THE SERVER at the stop -> their
#                           doFinally settles while the context is closing (recorded cancelled=yes, ended_by=gateway);
#   cancels        N_CANCEL SSE streams the CLIENT abandons during the drain (ended_by=client);
#   short streams  N_SHORT  SSE streams that finish inside the drain (ended_by=done);
#   slow syncs     N_SLOW   synchronous calls whose provider answers after the drain (SYNC_DELAY_MS) - the settlement
#                           runs on the request thread after the connector closed, the shape most likely to be lost.
# Sequence: warm the tenant, baseline, launch the clients, SIGTERM the gateway (compose stop), capture the stores
# quiescent (stage A), restart the gateway so boot recovery replays what the shutdown left, stop it idle, capture again
# (stage B), reconcile both with the shipped reconciler, and judge:
#   - the gateway log: no RejectedExecutionException, no settlement failure; the executor's own shutdown line present;
#   - every request the PROVIDER received has exactly one ledger row after replay (settled or INTERRUPTED);
#   - stage B reconciles (0 violations, 0 unexplained); no duplicate rows;
#   - the budget counter equals the ledger's cost for the key (no reservation left behind).
# Evidence contract as the journal drill: journal-drill-lib.sh (capture completeness gates teardown; one TERMINAL
# line, last). Usage: EVIDENCE=<empty dir> ./run-shutdown-drill.sh   (knobs: DRILL_* below)
set -Eeuo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/journal-records.sh"

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
HERE="$ROOT/load-test"
PROJECT="${DRILL_PROJECT:-pointsman-shutdown-drill}"
GATEWAY_PORT="${DRILL_GATEWAY_PORT:-28085}"; POSTGRES_PORT="${DRILL_POSTGRES_PORT:-25438}"
REDIS_PORT="${DRILL_REDIS_PORT:-26384}"; WIREMOCK_PORT="${DRILL_WIREMOCK_PORT:-28092}"
N_BASE="${DRILL_BASE_REQUESTS:-10}"; N_LONG="${DRILL_LONG_STREAMS:-10}"; N_CANCEL="${DRILL_CANCELLED_STREAMS:-10}"
N_SHORT="${DRILL_SHORT_STREAMS:-10}"; N_SLOW="${DRILL_SLOW_SYNCS:-10}"
STREAM_MS="${DRILL_STREAM_MS:-20000}"; SHORT_MS="${DRILL_SHORT_MS:-3000}"; SYNC_DELAY_MS="${DRILL_SYNC_DELAY_MS:-15000}"
DRAIN_TIMEOUT="${DRILL_DRAIN_TIMEOUT:-8s}"; export DRILL_DRAIN_TIMEOUT="$DRAIN_TIMEOUT"
CANCEL_AFTER_S="${DRILL_CANCEL_AFTER_S:-4}"
CALL_COST="0.000035"
EVIDENCE="${EVIDENCE:?set EVIDENCE to an empty evidence directory}"
ADMIN_USER=drilladmin; ADMIN_PASSWORD=drillpass123; AUTH_PEPPER=shutdown-drill-pepper-not-a-secret
MARKER="shutdown-drill-$(date -u +%Y%m%dT%H%M%SZ)-$$"
RUN_ID="sdd$(date -u +%s)"

for command in docker curl jq sha256sum python3 timeout; do
  command -v "$command" >/dev/null || { echo "missing required command: $command" >&2; exit 2; }
done
mkdir -p "$EVIDENCE"; chmod 700 "$EVIDENCE"
STATUS="$EVIDENCE/status"; : > "$STATUS"
stamp() { date -u +%FT%TZ; }
step() { echo "$1 $(stamp)" | tee -a "$STATUS"; }
fail() { echo "check failed: $1 $(stamp)" | tee -a "$STATUS"; drill_set_verdict FAIL 1 "$1"; exit 1; }

# DRILL_V1=true (Q08.06, 9 Oct 2026): the drill on the v1 release profile - the v1 overlay stacked AFTER the journal
# drill's overlay (so its manifest, applier, transaction-first, deny/enforce, tokenizer and MiniLM settings win over the
# journal drill's defaults) and BEFORE the shutdown overlay (whose drain knobs are the drill under test). The budget
# counter then lives in the separate counter Redis, and exact tokenizer mode needs the model's token encoding.
# Deviations from the profile that remain, by construction of this drill: no learner (only gateway + wiremock are
# started; journal-recovery.compose.yml sets POINTSMAN_BANDIT_ENABLED=false), journal max entries 1000 and the 250 ms
# replay/retry intervals of the drill overlays.
V1_OVERLAY=(); COUNTER_SERVICE=redis-stack; MODEL_CAPABILITIES='{}'
if [ "${DRILL_V1:-false}" = true ]; then
  V1_OVERLAY=(-f "$ROOT/docker/docker-compose.v1.yml"); COUNTER_SERVICE=redis-counter
  MODEL_CAPABILITIES='{"token_encoding":"cl100k_base"}'
fi
# DRILL_SIGNAL=KILL (Q08.07, 9 Oct 2026): the same in-flight shapes, but the gateway is SIGKILLed (compose kill) instead
# of stopped: no drain, no executor shutdown, so the graceful-shutdown log assertions do not apply and are not judged;
# the gateway must die with 137, restart on its OWN journal volume, and boot replay must leave every accepted request
# with exactly one ledger row, no duplicates, a reconciled stage B and the budget counter equal to the ledger. This is
# 40 requests in flight at the kill, not a sustained-rate generator.
SIGNAL="${DRILL_SIGNAL:-TERM}"
[[ "$SIGNAL" = TERM || "$SIGNAL" = KILL ]] || { echo "DRILL_SIGNAL must be TERM or KILL" >&2; exit 2; }
# DRILL_SUBNET (as RESTORE_SUBNET): an explicit project subnet, chosen free of the host's routes and networks.
SUBNET_OVERLAY=()
if [ -n "${DRILL_SUBNET:-}" ]; then
  printf 'networks:\n  default:\n    ipam:\n      config:\n        - subnet: %s\n' "$DRILL_SUBNET" > "$EVIDENCE/subnet.compose.yml"
  SUBNET_OVERLAY=(-f "$EVIDENCE/subnet.compose.yml")
fi
compose() {
  JOURNAL_GATEWAY_PORT="$GATEWAY_PORT" JOURNAL_POSTGRES_PORT="$POSTGRES_PORT" JOURNAL_REDIS_PORT="$REDIS_PORT" \
  JOURNAL_WIREMOCK_PORT="$WIREMOCK_PORT" JOURNAL_WIREMOCK_DIR="$HERE/wiremock" \
  POINTSMAN_AUTH_PEPPER="$AUTH_PEPPER" POINTSMAN_KEY_ENVIRONMENT=test POSTGRES_PASSWORD=postgres \
  POINTSMAN_ADMIN_USERNAME="$ADMIN_USER" POINTSMAN_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  docker compose -p "$PROJECT" -f "$ROOT/docker/docker-compose.yml" -f "$HERE/journal-recovery.compose.yml" \
    "${V1_OVERLAY[@]}" -f "$HERE/shutdown-drill.compose.yml" "${SUBNET_OVERLAY[@]}" "$@"
}
# shellcheck disable=SC1091
. "$HERE/evidence-capture.sh"
# shellcheck disable=SC1091
. "$HERE/journal-drill-lib.sh"
psql_db() { compose exec -T postgres psql -U postgres -d pointsman -qAt -v ON_ERROR_STOP=1 "$@"; }
trap 'drill_finish; exit "$verdict_rc"' EXIT

wait_ready() {
  for _ in $(seq 1 150); do
    curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/health/readiness" 2>/dev/null | grep -q '"status":"UP"' && return 0
    sleep 2
  done
  return 1
}
wait_pg() { for _ in $(seq 1 60); do psql_db -c 'select 1' >/dev/null 2>&1 && return 0; sleep 1; done; return 1; }
post_admin() { curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' --data "$2" "http://127.0.0.1:$GATEWAY_PORT$1"; }
provider_count() {   # provider_count <marker fragment>
  curl -fsS -H 'Content-Type: application/json' --data "$(jq -nc --arg m "$1" '{method:"POST",urlPath:"/v1/chat/completions",bodyPatterns:[{contains:$m}]}')" \
    "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" | jq -er '.count'
}
journal_records() { journal_scan "$JOURNAL" count --selector pending; }

OUTCOME_HEADER="client_request_id,cohort,phase,replica,started_at_ms,latency_ms,http_status,error_code,id_echoed,cache_header,stream_chunks,stream_done,cancelled,prompt_chars,ended_by"
# One client. <kind> sync|stream; <cohort> the reconciler's cohort code; <kill after s> 0 = never.
fire() {   # fire <kind> <cohort> <phase> <n> <content> <kill after s>
  set +e +o pipefail   # a client's bookkeeping must never die before its outcome row is written (the first run lost 30 of 40 rows to a failed grep)
  local kind=$1 cohort=$2 phase=$3 n=$4 content=$5 killafter=$6
  local id="lts-$RUN_ID-$cohort-A-$n" dir="$EVIDENCE/clients" started status rc code echoed chunks done cancelled ended body
  started=$(date +%s%3N)
  if [ "$kind" = stream ]; then body="$(jq -nc --arg c "$content" '{model:"gpt-load",temperature:0,stream:true,messages:[{role:"user",content:$c}]}')"
  else body="$(jq -nc --arg c "$content" '{model:"gpt-load",temperature:0,messages:[{role:"user",content:$c}]}')"; fi
  local -a pre=(); [ "$killafter" != 0 ] && pre=(timeout -s KILL "$killafter")
  status=$("${pre[@]}" curl -sN --max-time 90 -o "$dir/$id.body" -D "$dir/$id.headers" -w '%{http_code}' \
    -H "Authorization: Bearer $API_KEY" -H 'Content-Type: application/json' -H 'X-Cache-Control: no-cache' \
    -H "X-Request-ID: $id" --data "$body" "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" 2>/dev/null) && rc=0 || rc=$?
  cancelled=no; [ "$rc" = 137 ] && cancelled=yes
  [ -z "$status" ] || [ "$status" = 000 ] && status=-1
  chunks=$(grep -c '^data:' "$dir/$id.body" 2>/dev/null || true); chunks=${chunks:-0}
  done=no; grep -Eq '^data: ?\[DONE\]' "$dir/$id.body" 2>/dev/null && done=yes   # the gateway writes data:[DONE], no space
  if [ "$kind" = stream ]; then
    if [ "$done" = yes ]; then ended=done
    elif [ "$cancelled" = yes ]; then ended=client
    elif [ "$status" = 200 ]; then ended=gateway; cancelled=yes   # the server ended it: judged by the stream-cancel rule (ESTIMATED charge)
    else ended=refused; fi
  else ended=$([ "$status" = 200 ] && echo done || echo none); fi
  code=$(jq -r '.error.code // "(none)"' "$dir/$id.body" 2>/dev/null || echo "(none)")
  echoed=$(grep -i '^x-request-id:' "$dir/$id.headers" 2>/dev/null | tr -d '\r' | awk '{print $2}')
  echo "$id,$cohort,$phase,A,$started,$(( $(date +%s%3N) - started )),$status,${code:-"(none)"},$([ "$echoed" = "$id" ] && echo yes || echo no),$(grep -i '^x-cache:' "$dir/$id.headers" 2>/dev/null | tr -d '\r' | awk '{print $2}'),$chunks,$done,$cancelled,${#content},$ended" > "$dir/$id.outcome"
}
write_client_outcomes() { { echo "$OUTCOME_HEADER"; cat "$EVIDENCE"/clients/*.outcome; } > "$1/client-outcomes.csv"; }
reconcile_stage() {   # reconcile_stage <stage dir> -> RECON_RC
  cp "$EVIDENCE/facts.txt" "$1/facts.txt"
  RECON_RC=0
  RECONCILE_REQUIRE_RECEIPTS=0 RECONCILE_REQUIRE_CAPTURE=1 FIXTURE_JOURNAL_ENTRIES=0 RECONCILE_SINCE="" \
  RECONCILE_EXPECTED_CALL_COST="$CALL_COST" "$HERE/reconcile.sh" "$1" > "$1/reconcile.log" 2>&1 || RECON_RC=$?
}
count_of() { awk -v c="$2" '$1==c && $2 ~ /^[0-9]+$/ {print $2; exit}' "$1/reconciliation.txt"; }
budget_rule_id() {   # the key's monthly COST rule, discovered as the soak does rather than re-deriving the gateway's UUID
  psql_db -c "select id from limit_rules where amount = 'COST' and action = 'BLOCK' and applies_when::jsonb ->> 'credential' = '$KEY_ID' and count_by::jsonb = '[\"credential\"]'::jsonb and window_kind = 'CALENDAR' and window_unit = 'MONTH' and window_count = 1 and anchor_zone = 'UTC'"
}
budget_counter_micros() {   # the key's budget counter(s) in Redis, summed, as the soak's store-agreement gate reads them
  local keys sum=0 v rule
  rule="$(budget_rule_id | head -1)"; [ -n "$rule" ] || { echo "no-rule"; return; }
  # The manifest's settlement dedupe sets (:applied:<hour>) and reservation records (:rsv:) share the prefix and are not
  # counters (as run-journal-replay-drill.sh); anything else that is not an integer is reported, never summed or skipped.
  keys="$(compose exec -T "$COUNTER_SERVICE" redis-cli --scan --pattern "*:limitrule:$rule:credential=$KEY_ID:*" 2>/dev/null | tr -d '\r' | grep -v ':applied:' | grep -v ':rsv:' || true)"
  for k in $keys; do
    v="$(compose exec -T "$COUNTER_SERVICE" redis-cli get "$k" 2>/dev/null | tr -d '\r')"
    case "$v" in ''|*[!0-9-]*) echo "non-integer:$k"; return ;; esac
    sum=$(( sum + v ))
  done
  echo "$sum"
}
ledger_micros() {   # ledger cost for the key from a capture, in micro-dollars
  python3 - "$1/capture/usage_events.csv" "$KEY_ID" <<'PY'
import csv, sys
from decimal import Decimal
rows = list(csv.DictReader(open(sys.argv[1], newline="")))
key = sys.argv[2]
col = next((c for c in ("api_key_id", "key_id", "credential_id") if rows and c in rows[0]), None)
mine = [r for r in rows if col is None or r[col] == key]
print(int(sum(Decimal(r["cost_usd"] or "0") for r in mine) * 1_000_000), len(mine), col or "(all rows)")
PY
}
gateway_log() { compose logs --no-color --timestamps gateway 2>/dev/null; }

# ---------------------------------------------------------------------------------------------------------- setup
step SETUP
{ echo "started=$(stamp)"
  echo "source=$(cat "$ROOT/source-commit.txt" 2>/dev/null || git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"
  echo "drill: base=$N_BASE long=$N_LONG cancel=$N_CANCEL short=$N_SHORT slow=$N_SLOW; stream ${STREAM_MS}ms short ${SHORT_MS}ms sync delay ${SYNC_DELAY_MS}ms; drain timeout $DRAIN_TIMEOUT; cancel after ${CANCEL_AFTER_S}s; v1=${DRILL_V1:-false} counter=$COUNTER_SERVICE subnet=${DRILL_SUBNET:-docker-assigned}"
} > "$EVIDENCE/facts.txt"
compose down --volumes --remove-orphans > "$EVIDENCE/precleanup.log" 2>&1 || true
compose up --detach --build gateway wiremock > "$EVIDENCE/compose-up.log" 2>&1 || fail "stack did not start"
wait_ready || fail "gateway never ready"
GATEWAY_ID="$(compose ps -q gateway)"
JOURNAL="$(docker inspect --format '{{range .Mounts}}{{if eq .Destination "/data/usage"}}{{.Source}}{{end}}{{end}}' "$GATEWAY_ID")"
[ -n "$JOURNAL" ] || fail "usage journal not mounted"
echo "gateway image $(docker inspect -f '{{.Image}}' "$GATEWAY_ID"); journal $JOURNAL" >> "$EVIDENCE/facts.txt"
org_id="$(post_admin /admin/organizations "$(jq -nc --arg n "shutdown-drill-$MARKER" '{name:$n,max_budget:10000}')" | jq -er .id)"
key="$(post_admin "/admin/organizations/$org_id/keys" '{"label":"shutdown-drill","kind":"service","budget_usd":5000,"rate_limit_rpm":1000000,"rate_limit_tpm":1000000000}')"
API_KEY="$(jq -er .key <<<"$key")"; KEY_ID="$(jq -er .id <<<"$key")"
post_admin /admin/registry/models "$(jq -nc --argjson caps "$MODEL_CAPABILITIES" '{provider_name:"openai",model_id:"gpt-load",input_per1k:0.0002,output_per1k:0.0006,context_window:128000,capabilities:$caps,enabled:true}')" > "$EVIDENCE/registry-model.json"
# SSE bodies are built in a variable with printf -v: a $(...) substitution strips trailing newlines, and the first run's
# stub fused every event into one line - the gateway saw a single event, no usage, and the long streams no first byte.
stream_body() {   # stream_body <words> -> STREAM_BODY
  local i chunk; STREAM_BODY=""
  for i in $(seq 1 "$1"); do
    printf -v chunk 'data: {"id":"chatcmpl-sd","object":"chat.completion.chunk","created":1700000000,"model":"gpt-load","choices":[{"index":0,"delta":{"content":"w%s "},"finish_reason":null}]}\n\n' "$i"
    STREAM_BODY="$STREAM_BODY$chunk"
  done
  printf -v chunk 'data: {"id":"chatcmpl-sd","object":"chat.completion.chunk","created":1700000000,"model":"gpt-load","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":25,"completion_tokens":50,"total_tokens":75}}\n\ndata: [DONE]\n\n'
  STREAM_BODY="$STREAM_BODY$chunk"
}
add_stream_stub() {   # add_stream_stub <marker fragment> <chunks> <total ms>
  stream_body $(( $2 - 2 ))
  curl -fsS -H 'Content-Type: application/json' "http://127.0.0.1:$WIREMOCK_PORT/__admin/mappings" --data "$(jq -nc --arg m "$1" --arg b "$STREAM_BODY" --argjson n "$2" --argjson d "$3" '
    {priority:1, request:{method:"POST",urlPath:"/v1/chat/completions",bodyPatterns:[{contains:$m},{matchesJsonPath:"$[?(@.stream == true)]"}]},
     response:{status:200,headers:{"Content-Type":"text/event-stream","Cache-Control":"no-cache"},body:$b,chunkedDribbleDelay:{numberOfChunks:$n,totalDuration:$d}}}')" > /dev/null
}
add_stream_stub "$MARKER-long" 20 "$STREAM_MS"
add_stream_stub "$MARKER-short" 7 "$SHORT_MS"
curl -fsS -H 'Content-Type: application/json' "http://127.0.0.1:$WIREMOCK_PORT/__admin/mappings" --data "$(jq -nc --arg m "$MARKER-slow" --argjson d "$SYNC_DELAY_MS" '
  {priority:1, request:{method:"POST",urlPath:"/v1/chat/completions",bodyPatterns:[{contains:$m}]},
   response:{status:200,headers:{"Content-Type":"application/json"},fixedDelayMilliseconds:$d,
     jsonBody:{id:"chatcmpl-sd",object:"chat.completion",created:1700000000,model:"gpt-load",
       choices:[{index:0,message:{role:"assistant",content:"answered after the drain"},finish_reason:"stop"}],
       usage:{prompt_tokens:25,completion_tokens:50,total_tokens:75}}}}')" > /dev/null
mkdir -p "$EVIDENCE/clients"
echo "key $KEY_ID" >> "$EVIDENCE/facts.txt"

# ------------------------------------------------------------------------------------------------------- 1 baseline
step WARM
for n in $(seq 1 20); do
  ( fire sync syn WARM "$n" "warm $n" 0 )   # in a subshell: fire relaxes errexit for its own bookkeeping
  [ "$(cut -d, -f7 "$EVIDENCE/clients/lts-$RUN_ID-syn-A-$n.outcome")" = 200 ] && break
  sleep 1
done
grep -q ',200,' "$EVIDENCE"/clients/*.outcome || fail "the tenant's budget never activated"
step BASELINE
for n in $(seq 101 $(( 100 + N_BASE ))); do fire sync syn BASE "$n" "baseline $n" 0 & done; wait
base_ok=$(cat "$EVIDENCE"/clients/lts-$RUN_ID-syn-A-1[0-9][0-9].outcome | awk -F, '$7==200' | wc -l)
[ "$base_ok" = "$N_BASE" ] || fail "baseline: $base_ok of $N_BASE answered 200"
for _ in $(seq 1 80); do [ "$(journal_records)" = 0 ] && break; sleep 0.25; done
[ "$(journal_records)" = 0 ] || fail "baseline did not drain from the journal"

# ------------------------------------------------------------------------------------------------ 2 load + SIGTERM
step CLIENTS
t0=$(date +%s%3N)
# First the shapes that must still be open when the server stops: streams longer than the drain and syncs whose
# provider answers after it. The provider's count of THESE is the premise (their responses are dribbling there).
for n in $(seq 1 "$N_LONG");   do fire stream ssc LONG   "$n" "$MARKER-long stream $n" 0 & done
for n in $(seq 1 "$N_SLOW");   do fire sync   syn SLOW   "$(( 200 + n ))" "$MARKER-slow sync $n" 0 & done
for _ in $(seq 1 40); do [ "$(( $(provider_count "$MARKER-long") + $(provider_count "$MARKER-slow") ))" -ge $(( N_LONG + N_SLOW )) ] && break; sleep 0.1; done
open_now=$(( $(provider_count "$MARKER-long") + $(provider_count "$MARKER-slow") ))
[ "$open_now" = $(( N_LONG + N_SLOW )) ] || fail "premise: the provider holds $open_now of $(( N_LONG + N_SLOW )) long requests before the signal"
# Then the shapes that end INSIDE the drain: clients that abandon their stream CANCEL_AFTER_S after starting (about a
# second into the drain) and short streams that complete there. The signal follows one second later.
for n in $(seq 1 "$N_CANCEL"); do fire stream ssc CANCEL "$(( 100 + n ))" "$MARKER-long cancelled $n" "$CANCEL_AFTER_S" & done
for n in $(seq 1 "$N_SHORT");  do fire stream sse SHORT  "$n" "$MARKER-short stream $n" 0 & done
sleep 1
expected_sends=$(( N_LONG + N_CANCEL + N_SLOW + N_SHORT ))
received="$(provider_count "$MARKER")"
[ "$received" = "$expected_sends" ] || fail "premise: the provider received $received of $expected_sends requests before the signal"
step SIGTERM
sig_at=$(date +%s%3N)
if [ "$SIGNAL" = KILL ]; then
  compose kill -s KILL gateway > "$EVIDENCE/compose-kill.log" 2>&1 || fail "compose kill failed"
  for _ in $(seq 1 100); do [ "$(docker inspect --format '{{.State.Running}}' "$GATEWAY_ID")" = false ] && break; sleep 0.1; done
else
  compose stop --timeout 120 gateway > "$EVIDENCE/compose-stop.log" 2>&1 || fail "compose stop failed"
fi
stopped_at=$(date +%s%3N)
wait   # every client has returned (the stop ended their streams or their timeouts did)
exit_code="$(docker inspect --format '{{.State.ExitCode}}' "$GATEWAY_ID")"
echo "SIG$SIGNAL at $(( sig_at - t0 )) ms after the first client; gateway stopped after $(( stopped_at - sig_at )) ms with exit code $exit_code $(stamp)" | tee -a "$EVIDENCE/facts.txt"
gateway_log > "$EVIDENCE/gateway-log-after-sigterm.txt"
rejected=$(grep -c 'RejectedExecutionException' "$EVIDENCE/gateway-log-after-sigterm.txt" || true)
settlement_failed=$(grep -c 'stream settlement failed\|settlement FAILED\|settlement failed' "$EVIDENCE/gateway-log-after-sigterm.txt" || true)
late=$(grep -c 'submitted after the settlement executor closed' "$EVIDENCE/gateway-log-after-sigterm.txt" || true)
shutdown_line="$(grep -m1 'StreamSettlementExecutor - shutdown: ' "$EVIDENCE/gateway-log-after-sigterm.txt" | sed -E 's/^.*(shutdown:)/\1/' || true)"
abandoned=$(grep -c 'StreamSettlementExecutor - shutdown: .* still open and' "$EVIDENCE/gateway-log-after-sigterm.txt" || true)
{ echo "gateway log after SIGTERM: rejected=$rejected settlement_failed=$settlement_failed late=$late abandoned_lines=$abandoned"
  echo "  executor: ${shutdown_line:-(no shutdown line from the settlement executor)}"
  echo "  client outcomes by ended_by: $(cat "$EVIDENCE"/clients/*.outcome | awk -F, '$3!="WARM" && $3!="BASE" {print $15}' | sort | uniq -c | awk '{printf "%s=%s ", $2, $1}')"
} | tee -a "$EVIDENCE/facts.txt"

# ------------------------------------------------------------------------------------------ 3 stage A: as it stopped
step CAPTURE_A
SA="$EVIDENCE/A-after-sigterm"; mkdir -p "$SA"
write_client_outcomes "$SA"
drill_capture_quiescent "$SA" "gateway stopped by SIGTERM (exit $exit_code), postgres running with no client" || fail "stage A capture incomplete"
reconcile_stage "$SA"
pendA=$(count_of "$SA" journal_pending_settlements); intA=$(count_of "$SA" journal_intents)
echo "stage A: reconcile rc=$RECON_RC $(grep -m1 '^VERDICT' "$SA/reconciliation.txt"); journal pending settlements=$pendA intents=$intA; journal files=$(journal_records)" | tee -a "$EVIDENCE/facts.txt"

# ------------------------------------------------------------------------------------ 4 restart, replay, stop idle
step REPLAY
compose start gateway > "$EVIDENCE/gateway-restart.log" 2>&1 || fail "gateway did not restart"
wait_ready || fail "restarted gateway never ready"
for _ in $(seq 1 240); do [ "$(journal_records)" = 0 ] && break; sleep 0.25; done
echo "journal after replay: $(journal_records) file(s) $(stamp)" | tee -a "$EVIDENCE/facts.txt"
[ "$(journal_records)" = 0 ] || fail "the journal did not drain after restart"
compose stop --timeout 60 gateway > "$EVIDENCE/compose-stop-2.log" 2>&1 || fail "second compose stop failed"
gateway_log > "$EVIDENCE/gateway-log-after-replay.txt"

# --------------------------------------------------------------------------------------- 5 stage B: after replay
step CAPTURE_B
SB="$EVIDENCE/B-after-replay"; mkdir -p "$SB"
write_client_outcomes "$SB"
drill_capture_quiescent "$SB" "gateway stopped idle after boot replay" || fail "stage B capture incomplete"
reconcile_stage "$SB"
echo "stage B: reconcile rc=$RECON_RC $(grep -m1 '^VERDICT' "$SB/reconciliation.txt")" | tee -a "$EVIDENCE/facts.txt"
python3 - "$SB/capture/usage_events.csv" "$EVIDENCE/clients" "$RUN_ID" > "$SB/accepted-work.txt" <<'PY'
import csv, glob, os, sys
rows = list(csv.DictReader(open(sys.argv[1], newline="")))
by_client = {}
for r in rows: by_client.setdefault(r["client_request_id"], []).append(r)
problems = []
outcomes = [open(f).read().strip().split(",") for f in glob.glob(os.path.join(sys.argv[2], "*.outcome"))]
sent = [o for o in outcomes if o[2] not in ("WARM", "BASE")]
for o in sent:
    cid, phase, status, ended = o[0], o[2], o[6], o[14]
    mine = by_client.get(cid, [])
    if len(mine) != 1:
        problems.append(f"{cid} ({phase}, status {status}, ended_by {ended}): {len(mine)} ledger rows, expected exactly 1")
        continue
    r = mine[0]
    print(f"{cid} {phase} client_status={status} ended_by={ended} -> row status={r.get('status')} origin={r.get('origin')} provenance={r.get('usage_provenance')} cost={r.get('cost_usd')}")
print(f"accepted requests: {len(sent)}; with exactly one row: {len(sent) - len(problems)}")
print("problems:", len(problems)); [print("  ", p) for p in problems]
sys.exit(1 if problems else 0)
PY
accepted_rc=$?
read -r ledger_micros_b ledger_rows_b key_col <<<"$(ledger_micros "$SB")"
budget_b="$(budget_counter_micros)"
echo "store agreement after replay: ledger ${ledger_micros_b}µ$ over $ledger_rows_b rows (key column $key_col) vs budget counter ${budget_b}µ$ (rule $(budget_rule_id | head -1))" | tee -a "$EVIDENCE/facts.txt"
dups=$(count_of "$SB" duplicate_ledger_row_for_one_client_request); dupset=$(count_of "$SB" duplicate_settlement)
echo "accepted-work check rc=$accepted_rc; duplicates=${dups:-0} duplicate_settlements=${dupset:-0}; $(tail -2 "$SB/accepted-work.txt" | head -1)" | tee -a "$EVIDENCE/facts.txt"

# ------------------------------------------------------------------------------------------------------- verdict
if [ "$SIGNAL" = KILL ]; then
  [ "$exit_code" = 137 ] || fail "the gateway did not die by SIGKILL (exit $exit_code)"
  [ "$RECON_RC" = 0 ] || fail "stage B did not reconcile (rc=$RECON_RC)"
  [ "$accepted_rc" = 0 ] || fail "accepted work without exactly one ledger row after replay (see B-after-replay/accepted-work.txt)"
  [ "${dups:-0}" = 0 ] && [ "${dupset:-0}" = 0 ] || fail "duplicate rows after replay"
  [ "$budget_b" = "$ledger_micros_b" ] || fail "budget counter ${budget_b}µ\$ != ledger ${ledger_micros_b}µ\$ after SIGKILL and replay"
  drill_set_verdict PASS 0 "accepted work recovered across SIGKILL (exit 137): boot replay on its own journal, one row per request, no duplicates, stage B reconciled, budget equals ledger"
  exit 0
fi
[ "$rejected" = 0 ] || fail "settlements were rejected by the executor ($rejected RejectedExecutionException lines)"
[ "$settlement_failed" = 0 ] || fail "$settle_failed settlement failure line(s) in the gateway log"
[ -n "$shutdown_line" ] || fail "the settlement executor published no shutdown line"
[ "$abandoned" = 0 ] || fail "the settlement executor gave up on accepted work at shutdown: $shutdown_line"
[ "$RECON_RC" = 0 ] || fail "stage B did not reconcile (rc=$RECON_RC)"
[ "$accepted_rc" = 0 ] || fail "accepted work without exactly one ledger row after replay (see B-after-replay/accepted-work.txt)"
[ "${dups:-0}" = 0 ] && [ "${dupset:-0}" = 0 ] || fail "duplicate rows after replay"
[ "$budget_b" = "$ledger_micros_b" ] || fail "budget counter ${budget_b}µ\$ != ledger ${ledger_micros_b}µ\$ (a reservation was left behind or a charge was lost)"
drill_set_verdict PASS 0 "accepted work settled or replayed across SIGTERM: no rejected settlement, one row per request, budget equals ledger (abandoned_at_shutdown_lines=$abandoned late=$late)"
exit 0
