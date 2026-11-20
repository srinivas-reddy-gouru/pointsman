#!/usr/bin/env bash
# CRASH-HELD RESERVATIONS: HELD, VISIBLE, ALERTED, RESOLVED (Step 4, Q08.07 as amended by owner instruction 53).
#
# The gateway (v1 profile, learner on, drill-local Prometheus + Alertmanager + recording sink) is SIGKILLed with
# N_INFLIGHT requests dispatched and unanswered, restarted on its own journal, and then:
#   held      every in-flight request has one 503 UNKNOWN row and one UNKNOWN dispatch; its reservations stay on the
#             counter (counter = settled + held, exact integers from the manifest); nothing is refunded while we wait;
#   visible   the unresolved-reservation gauge counts them and the evidence report lists each request id;
#   alerted   the SHIPPED BudgetReservationUnresolved (for: 15m) fires AT THE SINK - the drill waits the rule's own duration
#             plus scrape/evaluation/delivery allowance; it never shortens the rule;
#   resolved  the supported procedure: fence the tag, read the evidence report, an attestation BELOW the floor is refused
#             409 and changes nothing, an attestation AT the floor installs a new generation (no regrant below
#             settled + held), the gauge returns to 0, the alert RESOLVES AT THE SINK, a repeat of the old attestation is
#             409 and changes nothing, and a new request is served and charged once.
# Usage: EVIDENCE=<empty dir> [PROBE_SUBNET=..] [PROBE_PROJECT=..] ./run-crash-resolution-drill.sh
set -Eeuo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; HERE="$ROOT/load-test"
PROJECT="${PROBE_PROJECT:-pointsman-crash-resolution}"
GATEWAY_PORT="${PROBE_GATEWAY_PORT:-28100}"; POSTGRES_PORT="${PROBE_POSTGRES_PORT:-25445}"
REDIS_PORT="${PROBE_REDIS_PORT:-26391}"; WIREMOCK_PORT="${PROBE_WIREMOCK_PORT:-28101}"
N_INFLIGHT="${CRASH_INFLIGHT:-20}"; ALERT_WAIT_S="${CRASH_ALERT_WAIT_S:-1260}"   # 15 m rule + resolver delay/interval + scrape/eval/delivery
EVIDENCE="${EVIDENCE:?set EVIDENCE to an empty evidence directory}"
ADMIN_USER=crashadmin; ADMIN_PASSWORD=crashpass123; AUTH_PEPPER=crash-resolution-pepper-not-a-secret
for c in docker curl jq python3; do command -v "$c" >/dev/null || { echo "missing $c" >&2; exit 2; }; done
[ ! -d "$EVIDENCE" ] || [ -z "$(ls -A "$EVIDENCE")" ] || { echo "evidence directory must be empty" >&2; exit 2; }
[ -z "$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT")" ] || { echo "project $PROJECT is occupied" >&2; exit 2; }
mkdir -p "$EVIDENCE/clients"; chmod 700 "$EVIDENCE"; STATUS="$EVIDENCE/status"; : > "$STATUS"
V="$EVIDENCE/verdicts.tsv"; : > "$V"; FAILED=0; SENT="$EVIDENCE/requests-sent"; : > "$SENT"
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
finish() {
  local rc=$?
  set +e +o pipefail
  [ -n "${S4_RUN_DIR:-}" ] && wc -l < "$SENT" | tr -d ' ' > "$S4_RUN_DIR/requests-actual"
  compose exec -T alert-sink cat /records/alerts.jsonl > "$EVIDENCE/sink-alerts.jsonl" 2>/dev/null
  compose exec -T postgres pg_dump -U postgres -Fc pointsman > "$EVIDENCE/pointsman-at-exit.dump" 2>/dev/null && sha256sum "$EVIDENCE/pointsman-at-exit.dump" > "$EVIDENCE/pointsman-at-exit.dump.sha256"
  compose logs --no-color --timestamps > "$EVIDENCE/compose-logs.txt" 2>&1
  if [ "$rc" = 0 ] && [ "$FAILED" = 0 ]; then echo "TERMINAL PASS $(grep -c ^PASS "$V") checks $(stamp)" | tee -a "$STATUS"
  else echo "TERMINAL FAIL rc=$rc failed_checks=$FAILED $(stamp)" | tee -a "$STATUS"; [ "$rc" != 0 ] || rc=1; fi
  compose stop -t 30 > "$EVIDENCE/stop.log" 2>&1   # stopped, never removed: the caller removes a PASSED fixture after sealing
  exit "$rc"
}
trap finish EXIT
wait_ready() { for _ in $(seq 1 150); do curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/health/readiness" 2>/dev/null | grep -q '"status":"UP"' && return 0; sleep 2; done; return 1; }
admin() {   # admin <METHOD> <path> <out file> [body] -> HTTP status
  curl -sS -o "$3" -w '%{http_code}' -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' -X "$1" ${4:+--data "$4"} "http://127.0.0.1:$GATEWAY_PORT$2"; }
psql_db() { compose exec -T postgres psql -U postgres -d pointsman -qAt -v ON_ERROR_STOP=1 "$@"; }
sink() { compose exec -T alert-sink cat /records/alerts.jsonl 2>/dev/null || true; }
wait_sink() {   # wait_sink <alertname> <firing|resolved> <after epoch> <timeout s> -> yes|no
  local i; for i in $(seq 1 "$4"); do
    sink | jq -e -s --arg a "$1" --arg s "$2" --argjson t "$3" 'map(select(.alertname == $a and .status == $s and .received_at >= $t)) | length > 0' >/dev/null 2>&1 && { echo yes; return; }
    sleep 1; done; echo no; }
gauge() { curl -fsS -o "$EVIDENCE/.scrape" "http://127.0.0.1:$GATEWAY_PORT/actuator/prometheus" 2>/dev/null || return 0; awk -v m="$1" '$1 == m {print $2; exit}' "$EVIDENCE/.scrape"; }
chat() {   # chat <id> <content> [extra curl args] -> status
  echo x >> "$SENT"
  curl -sS -o "$EVIDENCE/clients/$1.body" -w '%{http_code}' -m 120 "${@:3}" -H "Authorization: Bearer $API_KEY" -H 'Content-Type: application/json' \
    -H 'X-Cache-Control: no-cache' -H "X-Request-ID: $1" \
    --data "$(jq -nc --arg c "$2" '{model:"gpt-load",messages:[{role:"user",content:$c}],max_tokens:16}')" \
    "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" 2>/dev/null || echo 000
}
counter_micros() {   # the key's COST counter in the counter Redis, summed; non-integer is reported
  local rule sum=0 v k
  rule="$(psql_db -c "select id from limit_rules where amount = 'COST' and action = 'BLOCK' and applies_when::jsonb ->> 'credential' = '$KEY_ID' and count_by::jsonb = '[\"credential\"]'::jsonb and window_kind = 'CALENDAR' and window_unit = 'MONTH'" | head -1)"
  [ -n "$rule" ] || { echo no-rule; return; }
  for k in $(compose exec -T redis-counter redis-cli --scan --pattern "*:limitrule:$rule:credential=$KEY_ID:*" 2>/dev/null | tr -d '\r' | grep -v ':applied:' | grep -v ':rsv:' || true); do
    v="$(compose exec -T redis-counter redis-cli get "$k" 2>/dev/null | tr -d '\r')"
    case "$v" in ''|*[!0-9-]*) echo "non-integer:$k"; return;; esac; sum=$(( sum + v ))
  done; echo "$sum"
}
manifest_split() {   # "<settled_net> <held> <admitted rows>" for the key's COST counter, exact integers from the manifest
  psql_db -c "select coalesce(sum(case when state = 'SETTLED' then reserved_micros + coalesce(apply_delta_micros, 0) else 0 end), 0)
                   || ' ' || coalesce(sum(case when state = 'ADMITTED' then reserved_micros else 0 end), 0)
                   || ' ' || count(*) filter (where state = 'ADMITTED')
              from counter_reservation where counter_key like '%credential=$KEY_ID:%'"
}

# ---------------------------------------------------------------------------------------------------------- setup
step SETUP
{ echo "started=$(stamp)"; echo "source=$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"; echo "in flight $N_INFLIGHT; alert wait ${ALERT_WAIT_S}s"; } > "$EVIDENCE/facts.txt"
compose up --detach --build gateway wiremock prometheus alertmanager alert-sink > "$EVIDENCE/compose-up.log" 2>&1
wait_ready || { echo "gateway never ready" >&2; exit 3; }
GATEWAY_ID="$(compose ps -q gateway)"
docker inspect -f '{{.Name}} {{.Image}} {{.Config.Image}}' $(compose ps -q) > "$EVIDENCE/container-images.txt"
admin POST /admin/organizations "$EVIDENCE/org.json" '{"name":"crash-resolution","max_budget":10000}' > /dev/null
ORG="$(jq -er .id "$EVIDENCE/org.json")"
admin POST "/admin/organizations/$ORG/keys" "$EVIDENCE/key.json" '{"label":"crash","kind":"service","budget_usd":5000,"rate_limit_rpm":1000000,"rate_limit_tpm":1000000000}' > /dev/null
API_KEY="$(jq -er .key "$EVIDENCE/key.json")"; KEY_ID="$(jq -er .id "$EVIDENCE/key.json")"; jq 'del(.key)' "$EVIDENCE/key.json" > "$EVIDENCE/key.redacted.json"; rm -f "$EVIDENCE/key.json"
admin POST /admin/registry/models "$EVIDENCE/model.json" '{"provider_name":"openai","model_id":"gpt-load","input_per1k":0.0002,"output_per1k":0.0006,"context_window":128000,"capabilities":{"token_encoding":"cl100k_base"},"enabled":true}' > /dev/null
echo "key $KEY_ID org $ORG" >> "$EVIDENCE/facts.txt"
ok=no; for i in $(seq 1 30); do [ "$(chat "cr-startup-$i" "startup $i")" = 200 ] && { ok=yes; break; }; sleep 1; done
check setup.key_served yes "$ok"
for i in $(seq 1 10); do chat "cr-base-$i" "baseline $i" > /dev/null; done
# the in-flight shape: the provider holds every marked call for 60 s, so all are dispatched and unanswered at the kill
curl -fsS -H 'Content-Type: application/json' "http://127.0.0.1:$WIREMOCK_PORT/__admin/mappings" --data '{"priority":1,"request":{"method":"POST","urlPath":"/v1/chat/completions","bodyPatterns":[{"contains":"crash-inflight"}]},"response":{"status":200,"fixedDelayMilliseconds":60000,"headers":{"Content-Type":"application/json"},"jsonBody":{"id":"x","object":"chat.completion","created":1,"model":"gpt-load","choices":[{"index":0,"message":{"role":"assistant","content":"late"},"finish_reason":"stop"}],"usage":{"prompt_tokens":25,"completion_tokens":50,"total_tokens":75}}}}' > /dev/null

# ---------------------------------------------------------------------------------------------------------- crash
step CRASH
for i in $(seq 1 "$N_INFLIGHT"); do ( chat "cr-inflight-$i" "crash-inflight $i" > "$EVIDENCE/clients/cr-inflight-$i.status" ) & done
for _ in $(seq 1 100); do
  n="$(curl -fsS -H 'Content-Type: application/json' --data '{"method":"POST","urlPath":"/v1/chat/completions","bodyPatterns":[{"contains":"crash-inflight"}]}' "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" | jq -r .count)"
  [ "$n" = "$N_INFLIGHT" ] && break; sleep 0.1; done
check crash.all_in_flight_dispatched_before_the_kill "$N_INFLIGHT" "$n"
compose kill -s KILL gateway > "$EVIDENCE/kill.log" 2>&1; wait
check crash.gateway_died_by_sigkill 137 "$(docker inspect -f '{{.State.ExitCode}}' "$GATEWAY_ID")"
compose start gateway > "$EVIDENCE/restart.log" 2>&1; wait_ready || { echo "gateway did not restart" >&2; exit 3; }
for _ in $(seq 1 120); do
  [ "$(psql_db -c "select count(*) from usage_events where client_request_id like 'cr-inflight-%'")" = "$N_INFLIGHT" ] && break; sleep 1; done
t_held="$(date +%s)"

# ---------------------------------------------------------------------------------------------------------- held
step HELD
check held.one_unknown_row_per_inflight_request "$N_INFLIGHT" "$(psql_db -c "select count(*) from usage_events where client_request_id like 'cr-inflight-%' and status = 503 and usage_provenance = 'UNKNOWN' and cost_usd = 0")"
check held.one_unknown_dispatch_per_inflight_request "$N_INFLIGHT" "$(psql_db -c "select count(*) from provider_dispatches d join usage_events u on u.request_id = d.request_id where u.client_request_id like 'cr-inflight-%' and d.outcome = 'UNKNOWN'")"
read -r settled0 held0 admitted0 <<<"$(manifest_split)"
check held.admitted_reservations_for_the_inflight_requests "$N_INFLIGHT" "$admitted0"
c0="$(counter_micros)"
check held.counter_is_settled_plus_held "$(( settled0 + held0 ))" "$c0"
echo "manifest at hold: settled_net=$settled0 held=$held0 admitted=$admitted0 counter=$c0" >> "$EVIDENCE/facts.txt"
# wait the SHIPPED rule's duration; sample the counter, so an automatic refund during the wait cannot go unseen
: > "$EVIDENCE/hold-samples.txt"; fired=no; end=$(( t_held + ALERT_WAIT_S ))
while [ "$(date +%s)" -lt "$end" ]; do
  echo "$(date +%s) counter=$(counter_micros) gauge=$(gauge pointsman_budget_reservation_unresolved)" >> "$EVIDENCE/hold-samples.txt"
  if [ "$(wait_sink BudgetReservationUnresolved firing "$t_held" 1)" = yes ]; then fired=yes; break; fi
  sleep 20
done
check held.counter_never_lowered_while_waiting yes "$(awk -v c="$c0" '{split($2, a, "="); if (a[2] + 0 < c + 0) bad = 1} END {print bad ? "no" : "yes"}' "$EVIDENCE/hold-samples.txt")"
check visible.gauge_counts_them yes "$(awk -v n="$N_INFLIGHT" '{split($3, a, "="); if (a[2] + 0 >= n) seen = 1} END {print seen ? "yes" : "no"}' "$EVIDENCE/hold-samples.txt")"
check alerted.unresolved_alert_fired_at_sink yes "$fired"
first="$(sink | jq -s --argjson t "$t_held" '[.[] | select(.alertname == "BudgetReservationUnresolved" and .status == "firing" and .received_at >= $t) | .received_at] | min // empty')"
observed alerted.received_after_s "$([ -n "$first" ] && python3 -c "print(round($first - $t_held, 1))" || echo none)"
check alerted.not_before_the_rule_duration yes "$([ -n "$first" ] && python3 -c "print('yes' if $first - $t_held >= 15 * 60 - 30 else 'no')" || echo no)"

# ---------------------------------------------------------------------------------------------------------- resolve
step RESOLVE
# (filled from the repaired candidate's API: see the RESOLVE section below)
. "$HERE/crash-resolution-procedure.sh"
step DONE
