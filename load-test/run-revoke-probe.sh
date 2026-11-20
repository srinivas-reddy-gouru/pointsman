#!/usr/bin/env bash
# REVOCATION AND POLICY CHANGE DURING TRAFFIC (Step 4, Q08.08) on the v1 release profile, one replica.
#
# Two keys under steady synchronous traffic (two workers each, a pause between requests). Midway:
#   revoke   DELETE /admin/keys/{A}. docs/multi-instance.md: a revoked key stops working without waiting for a TTL.
#            Judged strictly: every request of key A STARTED after the revoke call returned is refused 401, none 200.
#   policy   PUT /admin/keys/{B}/limits {rpm_limit: 1}: key B's requests must turn into rate-limit refusals. No
#            propagation bound is documented, so the delay to the first refusal is OBSERVED and the judged property is
#            convergence: no 200 for key B in the last CONVERGE_S seconds of traffic.
# Then accounting: every 200 has exactly one ledger row, nothing refused before dispatch reached the provider (the
# provider's count equals the 200s), and each key's budget counter in the counter Redis equals its ledger cost.
# Usage: EVIDENCE=<empty dir> [PROBE_SUBNET=..] [PROBE_PROJECT=..] ./run-revoke-probe.sh   (S4_RUN_DIR: requests-actual)
set -Eeuo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; HERE="$ROOT/load-test"
PROJECT="${PROBE_PROJECT:-pointsman-revoke-probe}"
GATEWAY_PORT="${PROBE_GATEWAY_PORT:-28087}"; POSTGRES_PORT="${PROBE_POSTGRES_PORT:-25440}"
REDIS_PORT="${PROBE_REDIS_PORT:-26386}"; WIREMOCK_PORT="${PROBE_WIREMOCK_PORT:-28094}"
TRAFFIC_S="${PROBE_TRAFFIC_S:-90}"; CHANGE_AT_S="${PROBE_CHANGE_AT_S:-30}"; CONVERGE_S="${PROBE_CONVERGE_S:-30}"; PAUSE="${PROBE_PAUSE_S:-0.2}"
EVIDENCE="${EVIDENCE:?set EVIDENCE to an empty evidence directory}"
ADMIN_USER=revokeadmin; ADMIN_PASSWORD=revokepass123; AUTH_PEPPER=revoke-probe-pepper-not-a-secret
for c in docker curl jq python3; do command -v "$c" >/dev/null || { echo "missing $c" >&2; exit 2; }; done
[ ! -d "$EVIDENCE" ] || [ -z "$(ls -A "$EVIDENCE")" ] || { echo "evidence directory must be empty" >&2; exit 2; }
[ -z "$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT")" ] || { echo "project $PROJECT is occupied" >&2; exit 2; }
mkdir -p "$EVIDENCE/clients"; chmod 700 "$EVIDENCE"
V="$EVIDENCE/verdicts.tsv"; : > "$V"; FAILED=0
stamp() { date -u +%FT%TZ; }
step() { echo "$1 $(stamp)" | tee -a "$EVIDENCE/status"; }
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
    -f "$ROOT/docker/docker-compose.v1.yml" "${SUBNET_OVERLAY[@]}" "$@"
}
finish() {
  local rc=$? n
  set +e +o pipefail   # the exit path must always publish its terminal line (run revoke-1 lost it to pipefail)
  n="$(cat "$EVIDENCE"/clients/*.csv 2>/dev/null | wc -l | tr -d ' ')"
  [ -n "${S4_RUN_DIR:-}" ] && echo "$n" > "$S4_RUN_DIR/requests-actual"
  echo "requests sent: $n" >> "$EVIDENCE/facts.txt"
  compose logs --no-color --timestamps > "$EVIDENCE/compose-logs.txt" 2>&1 || true
  if [ "$rc" = 0 ] && [ "$FAILED" = 0 ]; then echo "TERMINAL PASS $(grep -c ^PASS "$V") checks $(stamp)" | tee -a "$EVIDENCE/status"
  else echo "TERMINAL FAIL rc=$rc failed_checks=$FAILED $(stamp)" | tee -a "$EVIDENCE/status"; [ "$rc" != 0 ] || rc=1; fi
  compose stop -t 30 > "$EVIDENCE/stop.log" 2>&1 || true   # stopped, never removed: the caller removes after sealing
  exit "$rc"
}
trap finish EXIT
wait_ready() { for _ in $(seq 1 150); do curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/health/readiness" 2>/dev/null | grep -q '"status":"UP"' && return 0; sleep 2; done; return 1; }
admin() { curl -sS -o "$3" -w '%{http_code}' -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' -X "$1" ${4:+--data "$4"} "http://127.0.0.1:$GATEWAY_PORT$2"; }
psql_db() { compose exec -T postgres psql -U postgres -d pointsman -qAt -v ON_ERROR_STOP=1 "$@"; }
now_ms() { date +%s%3N; }
worker() {   # worker <key label> <api key> <n> -> clients/<label>-<n>.csv: start_ms,end_ms,status,client_request_id
  local end=$(( $(date +%s) + TRAFFIC_S )) i=0 s e st id
  while [ "$(date +%s)" -lt "$end" ]; do
    i=$((i + 1)); id="rv-$1-$3-$i"; s=$(now_ms)
    st="$(curl -sS -w '%{http_code}' -m 20 -H "Authorization: Bearer $2" -H 'Content-Type: application/json' \
      -H 'X-Cache-Control: no-cache' -H "X-Request-Id: $id" \
      -o "$EVIDENCE/clients/body-$1-$3" \
      --data "$(jq -nc --arg c "revoke probe $id" '{model:"gpt-load",messages:[{role:"user",content:$c}],max_tokens:16}')" \
      "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" 2>/dev/null || echo 000)"
    code="$(jq -r '.error.code // empty' "$EVIDENCE/clients/body-$1-$3" 2>/dev/null || true)"
    e=$(now_ms); echo "$s,$e,$st,$id,${code:-none}" >> "$EVIDENCE/clients/$1-$3.csv"; sleep "$PAUSE"
  done
}

step SETUP
{ echo "started=$(stamp)"; echo "source=$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"
  echo "traffic ${TRAFFIC_S}s, change at ${CHANGE_AT_S}s, converge window ${CONVERGE_S}s, pause ${PAUSE}s, subnet ${PROBE_SUBNET:-docker-assigned}"; } > "$EVIDENCE/facts.txt"
compose up --detach --build gateway wiremock > "$EVIDENCE/compose-up.log" 2>&1
wait_ready || { echo "gateway never ready" >&2; exit 3; }
docker inspect -f '{{.Name}} {{.Image}} {{.Config.Image}}' $(compose ps -q) > "$EVIDENCE/container-images.txt"
admin POST /admin/organizations "$EVIDENCE/org.json" '{"name":"revoke-probe","max_budget":10000}' > /dev/null
org="$(jq -er .id "$EVIDENCE/org.json")"
for k in a:revoke-a b:policy-b c:control-c; do
  admin POST "/admin/organizations/$org/keys" "$EVIDENCE/key-${k%%:*}.json" "{\"label\":\"${k#*:}\",\"kind\":\"service\",\"budget_usd\":5000}" > /dev/null
done
KA="$(jq -er .key "$EVIDENCE/key-a.json")"; KA_ID="$(jq -er .id "$EVIDENCE/key-a.json")"
KB="$(jq -er .key "$EVIDENCE/key-b.json")"; KB_ID="$(jq -er .id "$EVIDENCE/key-b.json")"
KC="$(jq -er .key "$EVIDENCE/key-c.json")"; KC_ID="$(jq -er .id "$EVIDENCE/key-c.json")"
for k in a b c; do jq 'del(.key)' "$EVIDENCE/key-$k.json" > "$EVIDENCE/key-$k.redacted.json"; rm -f "$EVIDENCE/key-$k.json"; done
admin POST /admin/registry/models "$EVIDENCE/model.json" '{"provider_name":"openai","model_id":"gpt-load","input_per1k":0.0002,"output_per1k":0.0006,"context_window":128000,"capabilities":{"token_encoding":"cl100k_base"},"enabled":true}' > /dev/null
{ echo "key A $KA_ID (revoked)"; echo "key B $KB_ID (limits tightened)"; echo "key C $KC_ID (control, untouched)"; } >> "$EVIDENCE/facts.txt"

# STARTUP (review 52, P2): the ONLY phase in which the documented transient 503 budget_recovering of a new budget tag is
# tolerated. Each key must be served once (bounded, 30 tries) before any measurement; every startup response is kept.
step STARTUP
for k in a b c; do
  case $k in a) key=$KA;; b) key=$KB;; c) key=$KC;; esac; ok=no
  for i in $(seq 1 30); do
    st="$(curl -sS -o "$EVIDENCE/clients/startup-$k.body" -w '%{http_code}' -m 20 -H "Authorization: Bearer $key" -H 'Content-Type: application/json' \
      -H 'X-Cache-Control: no-cache' -H "X-Request-Id: rv-startup-$k-$i" \
      --data "$(jq -nc --arg c "revoke probe startup $k $i" '{model:"gpt-load",messages:[{role:"user",content:$c}],max_tokens:16}')" \
      "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" 2>/dev/null || echo 000)"
    echo "$(now_ms),$(now_ms),$st,rv-startup-$k-$i,$(jq -r '.error.code // "none"' "$EVIDENCE/clients/startup-$k.body" 2>/dev/null || echo none)" >> "$EVIDENCE/clients/startup.csv"
    [ "$st" = 200 ] && { ok=yes; break; }; sleep 1
  done
  check "startup.key_${k}_served" yes "$ok"
done
cp "$EVIDENCE/clients/startup.csv" "$EVIDENCE/startup.csv"
curl -fsS -X DELETE "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests" > /dev/null   # provider counts below cover steady state only

step TRAFFIC
t0=$(date +%s)
worker a "$KA" 1 & worker a "$KA" 2 & worker b "$KB" 1 & worker b "$KB" 2 & worker c "$KC" 1 &
sleep "$CHANGE_AT_S"
step CHANGE
rs=$(now_ms); rcode="$(admin DELETE "/admin/keys/$KA_ID" "$EVIDENCE/revoke.json")"; re=$(now_ms)
ps=$(now_ms); # the limits PUT is a FIVE-FIELD REPLACE (admin-api.md): an omitted max_budget becomes uncapped, which removed key B's
# budget rule in run revoke-2 - so the change restates the key's budget and only tightens the rate
pcode="$(admin PUT "/admin/keys/$KB_ID/limits" "$EVIDENCE/policy.json" '{"rpm_limit":1,"max_budget":5000}')"; pe=$(now_ms)
echo "revoke call $rs-$re status $rcode; policy call $ps-$pe status $pcode" | tee -a "$EVIDENCE/facts.txt"
wait
step JUDGE
for k in a b c; do cat "$EVIDENCE"/clients/$k-*.csv | sort -n > "$EVIDENCE/$k.csv"; done
check revoke.call_status 2xx "$(case "$rcode" in (2??) echo 2xx;; (*) echo "$rcode";; esac)"
check policy.call_status 2xx "$(case "$pcode" in (2??) echo 2xx;; (*) echo "$pcode";; esac)"
# steady state: NO 5xx and no transport failure on any key - budget_recovering included (a startup-only allowance)
check steady.no_5xx_or_transport_failure 0 "$(cat "$EVIDENCE/a.csv" "$EVIDENCE/b.csv" "$EVIDENCE/c.csv" | awk -F, '$3 >= 500 || $3 == "000"' | wc -l | tr -d ' ')"
# revocation, strict
check revoke.key_a_served_before 1 "$(awk -F, -v t="$rs" '$2 < t && $3 == 200 {n++} END {print (n > 0) ? 1 : 0}' "$EVIDENCE/a.csv")"
check revoke.key_a_requests_after_revoke_seen 1 "$(awk -F, -v t="$re" '$1 > t {n++} END {print (n > 0) ? 1 : 0}' "$EVIDENCE/a.csv")"
check revoke.every_request_after_revoke_is_401 0 "$(awk -F, -v t="$re" '$1 > t && $3 != 401' "$EVIDENCE/a.csv" | wc -l | tr -d ' ')"
observed revoke.statuses_overlapping_the_call "$(awk -F, -v s="$rs" -v e="$re" '$2 >= s && $1 <= e {print $3}' "$EVIDENCE/a.csv" | sort | uniq -c | tr -s ' ' | tr '\n' ';')"
# limits change: real rate-limit refusals, not merely "no 200"
check policy.key_b_served_before 1 "$(awk -F, -v t="$ps" '$2 < t && $3 == 200 {n++} END {print (n > 0) ? 1 : 0}' "$EVIDENCE/b.csv")"
check policy.key_b_429_rate_limit_exceeded_after_change yes "$(awk -F, -v t="$pe" '$1 > t && $3 == 429 && $5 == "rate_limit_exceeded" {n++} END {print (n >= 20) ? "yes" : "no:" n+0}' "$EVIDENCE/b.csv")"
check policy.key_b_after_change_only_200_or_429_rate_limit 0 "$(awk -F, -v t="$pe" '$1 > t && !($3 == 200 || ($3 == 429 && $5 == "rate_limit_exceeded"))' "$EVIDENCE/b.csv" | wc -l | tr -d ' ')"
# rpm_limit 1: at most one admission per minute window touched after the change, +1 for a request in flight at the change
check policy.key_b_admissions_within_rpm yes "$(awk -F, -v t="$pe" '$1 > t && $3 == 200 {n++} $1 > t {m[int($1/60000)]=1} END {w=0; for (x in m) w++; print (n <= w + 1) ? "yes" : "no:" n "/" w}' "$EVIDENCE/b.csv")"
first_refusal="$(awk -F, -v t="$pe" '$1 > t && $3 == 429 {print $1; exit}' "$EVIDENCE/b.csv")"
observed policy.ms_from_change_returned_to_first_429_start "$([ -n "$first_refusal" ] && echo $(( first_refusal - pe )) || echo none)"
observed policy.key_b_statuses_after_change "$(awk -F, -v t="$pe" '$1 > t {print $3 "/" $5}' "$EVIDENCE/b.csv" | sort | uniq -c | tr -s ' ' | tr '\n' ';')"
# the unaffected control key is served throughout
check control.key_c_all_served 0 "$(awk -F, '$3 != 200' "$EVIDENCE/c.csv" | wc -l | tr -d ' ')"
check control.key_c_served_after_change yes "$(awk -F, -v t="$pe" '$1 > t && $3 == 200 {n++} END {print (n >= 10) ? "yes" : "no:" n+0}' "$EVIDENCE/c.csv")"

step ACCOUNTING
sleep 5
served="$(cat "$EVIDENCE/a.csv" "$EVIDENCE/b.csv" "$EVIDENCE/c.csv" | awk -F, '$3 == 200' | wc -l | tr -d ' ')"
curl -fsS "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests?limit=100000" > "$EVIDENCE/provider-requests.json"
check accounting.provider_requests_equal_steady_200s "$served" "$(jq '[.requests[] | select(.request.url == "/v1/chat/completions")] | length' "$EVIDENCE/provider-requests.json")"
psql_db -c "\\copy (select client_request_id, api_key_id, status, origin, cost_usd from usage_events where api_key_id in ('$KA_ID','$KB_ID','$KC_ID')) to stdout with csv header" > "$EVIDENCE/usage-events.csv"
python3 "$HERE/revoke-accounting.py" "$EVIDENCE" "$re" > "$EVIDENCE/rows.txt"
read -r n_bad n_extra n_late < "$EVIDENCE/rows.txt"
check accounting.every_steady_200_has_exactly_one_row 0 "$n_bad"
check accounting.no_charge_for_a_refused_request 0 "$n_extra"
check accounting.no_dispatch_for_key_a_after_revoke 0 "$n_late"
for k in "$KA_ID" "$KB_ID" "$KC_ID"; do
  ledger="$(psql_db -c "select coalesce(round(sum(cost_usd) * 1000000), 0)::bigint from usage_events where api_key_id = '$k'")"
  rule="$(psql_db -c "select id from limit_rules where amount = 'COST' and action = 'BLOCK' and applies_when::jsonb ->> 'credential' = '$k' and count_by::jsonb = '[\"credential\"]'::jsonb and window_kind = 'CALENDAR' and window_unit = 'MONTH'" | head -1)"
  check "accounting.budget_rule_present.$k" yes "$([ -n "$rule" ] && echo yes || echo no)"
  sum=0; bad=""
  for key in $(compose exec -T redis-counter redis-cli --scan --pattern "*:limitrule:$rule:credential=$k:*" 2>/dev/null | tr -d '\r' | grep -v ':applied:' | grep -v ':rsv:' || true); do
    v="$(compose exec -T redis-counter redis-cli get "$key" 2>/dev/null | tr -d '\r')"
    case "$v" in ''|*[!0-9-]*) bad="non-integer:$key";; *) sum=$(( sum + v ));; esac
  done
  check "accounting.counter_equals_ledger.$k" "$ledger" "${bad:-$sum}"
done
step DONE
