#!/usr/bin/env bash
# JOURNAL BACKLOG / EPOCH PRESSURE (Step 4, Q10.14; batch 53).
#
# THE FAULT: a settlement-write stall, not an outage. One psql session takes LOCK TABLE usage_events IN SHARE ROW EXCLUSIVE
# MODE and holds it: INSERTs into the ledger wait (and hit the statement timeout) while every read - identity resolution,
# admission, the admin API - keeps working. Served requests therefore keep arriving while their settlements cannot be
# written, so they stay in the durable journal across the epoch ring's rotations (EPOCH_MAX_AGE_MS, shipped 60 s) - the
# real backlog the shipped JournalEpochPressure rule watches (`sum without(state)(gateway_usage_journal_epochs) >=
# retained_limit / 2` for 10m). Shipped settings throughout: the ring (32), its rotation age and the rule are not shortened.
# Phases: healthy; STALL (until the alert fires at the local sink, bounded by STALL_MAX_S); RELEASE (lock released:
# replay drains, epochs retire, the alert RESOLVES at the sink); accounting (capture, reconcile, counter == ledger).
# Typed refusals are allowed only as the journal's own (503 accounting_unavailable); any other non-200 fails.
# Usage: EVIDENCE=<empty dir> [PROBE_SUBNET=..] [PROBE_PROJECT=..] ./run-epoch-pressure-drill.sh
set -Eeuo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; HERE="$ROOT/load-test"
PROJECT="${PROBE_PROJECT:-pointsman-epoch-pressure}"
GATEWAY_PORT="${PROBE_GATEWAY_PORT:-28102}"; POSTGRES_PORT="${PROBE_POSTGRES_PORT:-25446}"
REDIS_PORT="${PROBE_REDIS_PORT:-26392}"; WIREMOCK_PORT="${PROBE_WIREMOCK_PORT:-28103}"
RPS_PAUSE="${EPOCH_PAUSE_S:-0.5}"; WORKERS="${EPOCH_WORKERS:-2}"; STALL_MAX_S="${EPOCH_STALL_MAX_S:-2100}"; CALL_COST="0.000035"
EVIDENCE="${EVIDENCE:?set EVIDENCE to an empty evidence directory}"
ADMIN_USER=epochadmin; ADMIN_PASSWORD=epochpass123; AUTH_PEPPER=epoch-pressure-pepper-not-a-secret
for c in docker curl jq python3; do command -v "$c" >/dev/null || { echo "missing $c" >&2; exit 2; }; done
[ ! -d "$EVIDENCE" ] || [ -z "$(ls -A "$EVIDENCE")" ] || { echo "evidence directory must be empty" >&2; exit 2; }
[ -z "$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT")" ] || { echo "project $PROJECT is occupied" >&2; exit 2; }
mkdir -p "$EVIDENCE/clients"; chmod 700 "$EVIDENCE"; STATUS="$EVIDENCE/status"; : > "$STATUS"
V="$EVIDENCE/verdicts.tsv"; : > "$V"; FAILED=0
stamp() { date -u +%FT%TZ; }
step() { echo "$1 $(stamp)" | tee -a "$STATUS"; }
check() { local r=FAIL; [ "$2" = "$3" ] && r=PASS; [ $r = PASS ] || FAILED=$((FAILED + 1)); printf '%s\t%s\texpected=%s\tactual=%s\n' "$r" "$1" "$2" "$3" | tee -a "$V"; }
observed() { printf 'OBSERVED\t%s\t%s\n' "$1" "$2" | tee -a "$V"; }
SUBNET_OVERLAY=()
if [ -n "${PROBE_SUBNET:-}" ]; then
  printf 'networks:\n  default:\n    ipam:\n      config:\n        - subnet: %s\n' "$PROBE_SUBNET" > "$EVIDENCE/subnet.compose.yml"
  SUBNET_OVERLAY=(-f "$EVIDENCE/subnet.compose.yml")
fi
compose() {
  JOURNAL_GATEWAY_PORT="$GATEWAY_PORT" JOURNAL_POSTGRES_PORT="$POSTGRES_PORT" JOURNAL_REDIS_PORT="$REDIS_PORT" \
  JOURNAL_WIREMOCK_PORT="$WIREMOCK_PORT" JOURNAL_WIREMOCK_DIR="$HERE/wiremock" DRILL_MANIFEST=true \
  POINTSMAN_AUTH_PEPPER="$AUTH_PEPPER" POINTSMAN_KEY_ENVIRONMENT=test POSTGRES_PASSWORD=postgres \
  POINTSMAN_ADMIN_USERNAME="$ADMIN_USER" POINTSMAN_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  docker compose -p "$PROJECT" -f "$ROOT/docker/docker-compose.yml" -f "$HERE/journal-recovery.compose.yml" \
    -f "$ROOT/docker/docker-compose.v1.yml" -f "$HERE/v1-probe.compose.yml" -f "$HERE/recovery-alerts.compose.yml" \
    "${SUBNET_OVERLAY[@]}" "$@"
}
# shellcheck disable=SC1091
. "$HERE/journal-records.sh"
# shellcheck disable=SC1091
. "$HERE/evidence-capture.sh"
# shellcheck disable=SC1091
. "$HERE/journal-drill-lib.sh"
capture_problem="stores not captured yet"
psql_db() { compose exec -T postgres psql -U postgres -d pointsman -qAt -v ON_ERROR_STOP=1 "$@"; }
LOCK_PID=""
finish() {
  local rc=$?
  set +e +o pipefail
  [ -n "$LOCK_PID" ] && kill "$LOCK_PID" 2>/dev/null
  touch "$EVIDENCE/stop-workers"; wait 2>/dev/null
  [ -n "${S4_RUN_DIR:-}" ] && cat "$EVIDENCE"/clients/*.csv 2>/dev/null | wc -l | tr -d ' ' > "$S4_RUN_DIR/requests-actual"
  compose exec -T alert-sink cat /records/alerts.jsonl > "$EVIDENCE/sink-alerts.jsonl" 2>/dev/null
  if [ "$rc" = 0 ] && [ "$FAILED" = 0 ] && [ -z "$capture_problem" ]; then
    drill_set_verdict PASS 0 "epoch pressure: $(grep -c ^PASS "$V") checks"; drill_finish
  else
    compose logs --no-color --timestamps > "$EVIDENCE/compose-logs-at-exit.txt" 2>&1; compose stop -t 30 > "$EVIDENCE/stop.log" 2>&1
    verdict_rc=1; echo "TERMINAL FAIL rc=1 rc=$rc failed_checks=$FAILED capture='$capture_problem' (stack stopped and retained) $(stamp)" | tee -a "$STATUS"
  fi
  exit "$verdict_rc"
}
trap finish EXIT
wait_ready() { for _ in $(seq 1 150); do curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/health/readiness" 2>/dev/null | grep -q '"status":"UP"' && return 0; sleep 2; done; return 1; }
post_admin() { curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' --data "$2" "http://127.0.0.1:$GATEWAY_PORT$1"; }
sink() { compose exec -T alert-sink cat /records/alerts.jsonl 2>/dev/null || true; }
wait_sink() { local i; for i in $(seq 1 "$4"); do
    sink | jq -e -s --arg a "$1" --arg s "$2" --argjson t "$3" 'map(select(.alertname == $a and .status == $s and .received_at >= $t)) | length > 0' >/dev/null 2>&1 && { echo yes; return; }
    sleep 1; done; echo no; }
epochs() { curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/prometheus" 2>/dev/null | awk '/^gateway_usage_journal_epochs[{ ]/ {s += $2} /^gateway_usage_journal_retained_limit[{ ]/ {l = $2} END {print s + 0, l + 0}'; }
worker() {   # worker <n>: steady traffic until stop-workers; one client row per attempt (reconciler columns)
  local i=0 id s st code
  while [ ! -e "$EVIDENCE/stop-workers" ]; do
    i=$((i + 1)); id="ep-$1-$i"; s=$(date +%s%3N)
    st="$(curl -sS -o "$EVIDENCE/clients/body-$1" -w '%{http_code}' -m 60 -H "Authorization: Bearer $API_KEY" -H 'Content-Type: application/json' \
      -H 'X-Cache-Control: no-cache' -H "X-Request-ID: $id" \
      --data "$(jq -nc --arg c "epoch pressure $id" '{model:"gpt-load",messages:[{role:"user",content:$c}],max_tokens:16}')" \
      "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" 2>/dev/null || echo 000)"
    code="$(jq -r '.error.code // "(none)"' "$EVIDENCE/clients/body-$1" 2>/dev/null || echo unparsed)"
    echo "$id,syn,WARMUP,A,$s,$(( $(date +%s%3N) - s )),$st,$code,yes,,0,no,no,30" >> "$EVIDENCE/clients/w$1.csv"
    sleep "$RPS_PAUSE"
  done
}

step SETUP
{ echo "started=$(stamp)"; echo "source=$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"; echo "workers $WORKERS pause ${RPS_PAUSE}s; stall max ${STALL_MAX_S}s"; } > "$EVIDENCE/facts.txt"
compose up --detach --build gateway wiremock prometheus alertmanager alert-sink > "$EVIDENCE/compose-up.log" 2>&1
wait_ready || { echo "gateway never ready" >&2; exit 3; }
GATEWAY_ID="$(compose ps -q gateway)"
JOURNAL="$(docker inspect --format '{{range .Mounts}}{{if eq .Destination "/data/usage"}}{{.Source}}{{end}}{{end}}' "$GATEWAY_ID")"
docker inspect -f '{{.Name}} {{.Image}} {{.Config.Image}}' $(compose ps -q) > "$EVIDENCE/container-images.txt"
docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$GATEWAY_ID" | grep -E '^POINTSMAN_USAGE_JOURNAL' | sort > "$EVIDENCE/journal-env.txt"
# the base compose file forwards these explicitly; judged against the shipped defaults (docs/operations/journal-epochs.md):
# EPOCH_IDENTITIES 1024, EPOCH_MAX_AGE_MS 60000, MAX_RETAINED_EPOCHS 32 (run c4-epoch expected them unset - wrong)
check config.ring_and_rotation_shipped "1024 60000 32" "$(for k in EPOCH_IDENTITIES EPOCH_MAX_AGE_MS MAX_RETAINED_EPOCHS; do awk -F= -v k="POINTSMAN_USAGE_JOURNAL_$k" '$1 == k {printf "%s ", $2}' "$EVIDENCE/journal-env.txt"; done | sed 's/ $//')"
org="$(post_admin /admin/organizations '{"name":"epoch-pressure","max_budget":10000}' | jq -er .id)"
key="$(post_admin "/admin/organizations/$org/keys" '{"label":"epoch","kind":"service","budget_usd":5000,"rate_limit_rpm":1000000,"rate_limit_tpm":1000000000}')"
API_KEY="$(jq -er .key <<<"$key")"; KEY_ID="$(jq -er .id <<<"$key")"
post_admin /admin/registry/models '{"provider_name":"openai","model_id":"gpt-load","input_per1k":0.0002,"output_per1k":0.0006,"context_window":128000,"capabilities":{"token_encoding":"cl100k_base"},"enabled":true}' > /dev/null
for i in $(seq 1 30); do st="$(curl -sS -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $API_KEY" -H 'Content-Type: application/json' -H 'X-Cache-Control: no-cache' -H "X-Request-ID: ep-startup-$i" --data '{"model":"gpt-load","messages":[{"role":"user","content":"startup"}],"max_tokens":16}' "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions")"; echo "ep-startup-$i,syn,WARMUP,A,0,0,$st,(none),yes,,0,no,no,7" >> "$EVIDENCE/clients/startup.csv"; [ "$st" = 200 ] && break; sleep 1; done
read -r e0 limit <<<"$(epochs)"; observed healthy.epochs_and_limit "$e0 / $limit"
check healthy.below_half yes "$(awk -v e="$e0" -v l="$limit" 'BEGIN {print (l > 0 && e < l / 2) ? "yes" : "no"}')"

step STALL
for w in $(seq 1 "$WORKERS"); do worker "$w" & done
sleep 30
( compose exec -T postgres psql -U postgres -d pointsman -v ON_ERROR_STOP=1 -c "begin; lock table usage_events in share row exclusive mode; select pg_sleep($STALL_MAX_S + 600); commit;" > "$EVIDENCE/lock-session.log" 2>&1 ) &
LOCK_PID=$!; sleep 3
check stall.lock_held yes "$(psql_db -c "select count(*) from pg_locks l join pg_class c on c.oid = l.relation where c.relname = 'usage_events' and l.mode = 'ShareRowExclusiveLock' and l.granted" | grep -q '^1$' && echo yes || echo no)"
t_stall="$(date +%s)"; : > "$EVIDENCE/epoch-samples.txt"; fired=no
while [ $(( $(date +%s) - t_stall )) -lt "$STALL_MAX_S" ]; do
  echo "$(date +%s) $(epochs)" >> "$EVIDENCE/epoch-samples.txt"
  if [ "$(wait_sink JournalEpochPressure firing "$t_stall" 1)" = yes ]; then fired=yes; break; fi
  sleep 15
done
check stall.epochs_reached_half_the_ring yes "$(awk '{if ($3 > 0 && $2 >= $3 / 2) s = 1} END {print s ? "yes" : "no"}' "$EVIDENCE/epoch-samples.txt")"
check stall.epoch_pressure_fired_at_sink yes "$fired"
observed stall.fired_after_s "$(sink | jq -s --argjson t "$t_stall" '[.[] | select(.alertname == "JournalEpochPressure" and .status == "firing" and .received_at >= $t) | .received_at] | min // empty' | xargs -I{} python3 -c "print(round({} - $t_stall, 1))" 2>/dev/null || echo none)"

step RELEASE
kill "$LOCK_PID" 2>/dev/null; wait "$LOCK_PID" 2>/dev/null || true; LOCK_PID=""   # the killed session's 143 must not end the drill (run c4-epoch)
psql_db -c "select pg_terminate_backend(pid) from pg_stat_activity where query like '%lock table usage_events%' and pid <> pg_backend_pid()" > /dev/null
t_rel="$(date +%s)"
check release.lock_gone 0 "$(psql_db -c "select count(*) from pg_locks l join pg_class c on c.oid = l.relation where c.relname = 'usage_events' and l.mode = 'ShareRowExclusiveLock'")"
check release.epoch_pressure_resolved_at_sink yes "$(wait_sink JournalEpochPressure resolved "$t_rel" 900)"
touch "$EVIDENCE/stop-workers"; wait 2>/dev/null || true
for _ in $(seq 1 240); do [ "$(journal_scan "$JOURNAL" count --selector pending 2>/dev/null || echo x)" = 0 ] && break; sleep 1; done
check release.journal_drained 0 "$(journal_scan "$JOURNAL" count --selector pending 2>/dev/null || echo unknown)"
cat "$EVIDENCE"/clients/*.csv > "$EVIDENCE/all-clients.csv"
observed traffic.statuses "$(awk -F, '{print $7 "/" $8}' "$EVIDENCE/all-clients.csv" | sort | uniq -c | tr -s ' ' | tr '\n' ';')"
check traffic.only_served_or_typed_journal_refusal 0 "$(awk -F, '!($7 == 200 || ($7 == 503 && $8 == "accounting_unavailable"))' "$EVIDENCE/all-clients.csv" | grep -v '^ep-startup' | wc -l | tr -d ' ')"

step ACCOUNTING
compose stop -t 60 gateway > "$EVIDENCE/gateway-stop.log" 2>&1
S="$EVIDENCE/accounting"; mkdir -p "$S"
{ echo "client_request_id,cohort,phase,replica,started_at_ms,latency_ms,http_status,error_code,id_echoed,cache_header,stream_chunks,stream_done,cancelled,prompt_chars"; cat "$EVIDENCE/all-clients.csv"; } > "$S/client-outcomes.csv"
capture_problem=""
drill_capture_quiescent "$S" "gateway stopped after release and drain" || { echo "capture incomplete" >&2; exit 4; }
RECON_RC=0
RECONCILE_REQUIRE_RECEIPTS=0 RECONCILE_REQUIRE_CAPTURE=1 FIXTURE_JOURNAL_ENTRIES=0 RECONCILE_SINCE="" \
  RECONCILE_EXPECTED_CALL_COST="$CALL_COST" "$HERE/reconcile.sh" "$S" > "$S/reconcile.log" 2>&1 || RECON_RC=$?
observed accounting.reconcile_rc_original "$RECON_RC"
check accounting.reconciler_violations_zero 0 "$(awk '/^VIOLATIONS/{v=1;next} /^[A-Z]/{v=0} v && $2 ~ /^[0-9]+$/ {s+=$2} END {print s+0}' "$S/reconciliation.txt")"
observed accounting.unexplained "$(sed -n '/^UNEXPLAINEDS/,/^NOTES/p' "$S/reconciliation.txt" | awk '$2 ~ /^[0-9]+$/ && $2 > 0' | tr -s ' ' | tr '\n' ';')"
compose start gateway > /dev/null 2>&1; wait_ready || true
ledger="$(psql_db -c "select coalesce(round(sum(cost_usd) * 1000000), 0)::bigint from usage_events where api_key_id = '$KEY_ID'")"
rule="$(psql_db -c "select id from limit_rules where amount = 'COST' and action = 'BLOCK' and applies_when::jsonb ->> 'credential' = '$KEY_ID' and count_by::jsonb = '[\"credential\"]'::jsonb and window_kind = 'CALENDAR' and window_unit = 'MONTH'" | head -1)"
sum=0; bad=""
for k in $(compose exec -T redis-counter redis-cli --scan --pattern "*:limitrule:$rule:credential=$KEY_ID:*" 2>/dev/null | tr -d '\r' | grep -v ':applied:' | grep -v ':rsv:' || true); do
  v="$(compose exec -T redis-counter redis-cli get "$k" 2>/dev/null | tr -d '\r')"
  case "$v" in ''|*[!0-9-]*) bad="non-integer:$k";; *) sum=$(( sum + v ));; esac
done
check accounting.counter_equals_ledger "$ledger" "${bad:-$sum}"
compose stop -t 60 gateway > /dev/null 2>&1 || true
step JUDGED
