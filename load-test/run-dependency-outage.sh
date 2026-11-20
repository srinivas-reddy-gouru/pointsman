#!/usr/bin/env bash
# Dependency-outage drill (production-readiness step 2), PostgreSQL and journal cases.
#
# Each scenario injects one fault into a disposable Compose deployment, fires concurrent traffic
# at warm capped, warm uncapped and never-resolved (cold) keys, removes the fault, and checks:
#   - every client request completes inside the client cap (a curl timeout is an UNBOUNDED outcome);
#   - no never-resolved key is admitted while PostgreSQL cannot answer;
#   - service recovers without manual data changes;
#   - every 200 the clients received is recorded in the ledger exactly once.
# Scenarios: pg-stall (docker pause), pg-blackhole (packets dropped in the postgres netns),
# pg-lock-pool (api_keys locked with a pool of OUTAGE_POOL_SIZE), pg-and-counter (OUTAGE_V1 only: PostgreSQL and the
# counter Redis frozen together, recovered counter-first), journal-full, journal-unwritable, reset-not-retried (Phase B4: a reset after sending is never repeated on the provider),
# journal-missing-mount (OUTAGE_V1 only: a gateway without its journal volume must refuse to start).
# Redis reset/recovery is deliberately absent: it is an acceptance test of the budget-recovery design.
# Assertion failures are recorded in verdicts.tsv and the script exits 1 at the end.
set -Eeuo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/journal-records.sh"

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PROJECT="${OUTAGE_PROJECT:-pointsman-outage}"
GATEWAY_PORT="${OUTAGE_GATEWAY_PORT:-28283}"
WIREMOCK_PORT="${OUTAGE_WIREMOCK_PORT:-28290}"
EVIDENCE_DIR="${OUTAGE_EVIDENCE_DIR:-$ROOT/load-test/out/dependency-outage-$(date -u +%Y%m%dT%H%M%SZ)}"
KEEP_STACK="${OUTAGE_KEEP_STACK:-0}"
CLIENT_CAP_SECONDS="${OUTAGE_CLIENT_CAP_SECONDS:-30}"
FAULT_SECONDS="${OUTAGE_FAULT_SECONDS:-20}"
RECOVERY_SECONDS="${OUTAGE_RECOVERY_SECONDS:-240}"
POOL_SIZE="${OUTAGE_POOL_SIZE:-4}"
JOURNAL_LIMIT="${OUTAGE_JOURNAL_LIMIT:-5}"
PER_CLASS="${OUTAGE_REQUESTS_PER_CLASS:-4}"
ADMIN_USER=outageadmin
ADMIN_PASSWORD=outagepass123
AUTH_PEPPER=dependency-outage-pepper-not-a-secret
MARKER="dependency-outage-$(date -u +%Y%m%dT%H%M%SZ)-$$"
JOURNAL_MAX_ENTRIES=1000

for command in docker curl jq sha256sum awk nsenter iptables; do
  command -v "$command" >/dev/null || { echo "missing required command: $command" >&2; exit 2; }
done
mkdir -p "$EVIDENCE_DIR"
: >"$EVIDENCE_DIR/verdicts.tsv"
failures=0

# OUTAGE_V1=true (v1 qualification gate 4, 25 September 2026): the v1 release profile's overlay on top - separate counter
# Redis, reservation manifest + applier + transaction-first, deny/enforce, tokenizer, MiniLM - so each dependency fault is
# judged on the profile that ships. Its tokenizer mode needs the model row to declare its encoding.
V1_OVERLAY=()
MODEL_CAPABILITIES='{}'
if [ "${OUTAGE_V1:-false}" = true ]; then
  V1_OVERLAY=(-f "$ROOT/docker/docker-compose.v1.yml")
  MODEL_CAPABILITIES='{"token_encoding":"cl100k_base"}'
fi
# OUTAGE_SUBNET (v1 qualification gate 7, 26 September 2026): an explicit subnet for the project network. The
# qualification host's predefined Docker address pools are exhausted by retained projects; nothing is pruned, so a new
# project must declare its own. Unset keeps Docker's automatic choice.
SUBNET_OVERLAY=()
if [ -n "${OUTAGE_SUBNET:-}" ]; then
  printf 'networks:\n  default:\n    ipam:\n      config:\n        - subnet: %s\n' "$OUTAGE_SUBNET" >"$EVIDENCE_DIR/subnet.compose.yml"
  SUBNET_OVERLAY=(-f "$EVIDENCE_DIR/subnet.compose.yml")
fi
compose() {
  OUTAGE_JOURNAL_MAX_ENTRIES="$JOURNAL_MAX_ENTRIES" OUTAGE_POOL_SIZE="$POOL_SIZE" OUTAGE_WIREMOCK_PORT="$WIREMOCK_PORT" \
  POINTSMAN_GATEWAY_HOST_PORTS="127.0.0.1:$GATEWAY_PORT" \
  POINTSMAN_AUTH_PEPPER="$AUTH_PEPPER" POINTSMAN_KEY_ENVIRONMENT=test \
  POINTSMAN_ADMIN_USERNAME="$ADMIN_USER" POINTSMAN_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  docker compose -p "$PROJECT" -f "$ROOT/docker/docker-compose.yml" \
    -f "$ROOT/load-test/dependency-outage.compose.yml" "${V1_OVERLAY[@]}" "${SUBNET_OVERLAY[@]}" "$@"
}

BLACKHOLE_PID=""
remove_blackhole() {
  if [ -n "$BLACKHOLE_PID" ]; then
    nsenter -t "$BLACKHOLE_PID" -n iptables -D INPUT -p tcp --dport 5432 -j DROP 2>/dev/null || true
    nsenter -t "$BLACKHOLE_PID" -n iptables -D OUTPUT -p tcp --sport 5432 -j DROP 2>/dev/null || true
    BLACKHOLE_PID=""
  fi
}

cleanup() {
  remove_blackhole
  compose unpause postgres >/dev/null 2>&1 || true
  [ "${OUTAGE_V1:-false}" = true ] && { compose unpause redis-counter >/dev/null 2>&1 || true; }
  docker rm -f "$PROJECT-nomount" >/dev/null 2>&1 || true
  test -n "${JOURNAL_MODES:-}" && test -f "$JOURNAL_MODES" && restore_journal_modes || true
  compose ps -a >"$EVIDENCE_DIR/compose-ps-at-exit.txt" 2>&1 || true
  compose logs --no-color gateway postgres >"$EVIDENCE_DIR/compose-logs-at-exit.txt" 2>&1 || true
  if [ "$KEEP_STACK" != 1 ]; then
    compose down --volumes --remove-orphans >"$EVIDENCE_DIR/cleanup.log" 2>&1 || true
    docker volume ls -q --filter "label=com.docker.compose.project=$PROJECT" | xargs -r docker volume rm \
      >>"$EVIDENCE_DIR/cleanup.log" 2>&1 || true
  fi
}

check() {
  local name="$1" expected="$2" actual="$3" verdict=PASS
  if [ "$expected" != "$actual" ]; then verdict=FAIL; failures=$((failures + 1)); fi
  printf '%s\t%s\texpected=%s\tactual=%s\n' "$verdict" "$name" "$expected" "$actual" | tee -a "$EVIDENCE_DIR/verdicts.tsv"
}
record() { printf 'INFO\t%s\t%s\n' "$1" "$2" | tee -a "$EVIDENCE_DIR/verdicts.tsv"; }

# mark <scenario> <event>: "event iso-utc epoch-seconds" in the scenario's fault timeline. Runs 1-3
# removed faults a fixed time after the burst finished, so the recorded "20 s" faults lasted about 50 s;
# the timeline records what actually happened.
mark() {
  mkdir -p "$EVIDENCE_DIR/$1"
  printf '%s %s %s\n' "$2" "$(date -u +%Y-%m-%dT%H:%M:%S.%3NZ)" "$(date +%s.%N)" >>"$EVIDENCE_DIR/$1/fault-timeline.txt"
}

psql_q() { compose exec -T postgres psql -U pointsman -d pointsman -At -F '|' -v ON_ERROR_STOP=1 -c "$1"; }

post_admin() {
  curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' \
    --data "$2" "http://127.0.0.1:$GATEWAY_PORT$1"
}

wait_for_ready() {
  for _ in $(seq 1 "$RECOVERY_SECONDS"); do
    curl -fsS --max-time 3 "http://127.0.0.1:$GATEWAY_PORT/actuator/health/readiness" 2>/dev/null \
      | grep -q '"status":"UP"' && return
    sleep 1
  done
  echo "gateway did not become ready" >&2
  return 1
}

wait_for_postgres() {
  for _ in $(seq 1 120); do
    compose exec -T postgres pg_isready -h 127.0.0.1 -U pointsman -d pointsman >/dev/null 2>&1 && return
    sleep 0.5
  done
  echo "postgres did not become ready" >&2
  return 1
}

provider_count() {
  curl -fsS -H 'Content-Type: application/json' --data '{"method":"POST","urlPath":"/v1/chat/completions"}' \
    "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" | jq -er '.count'
}

# Provider requests whose body carries this scenario's marker (every request the drill sends does).
scenario_provider_count() {
  curl -fsS -H 'Content-Type: application/json' \
    --data "$(jq -nc --arg m "$MARKER-$1-" '{method:"POST",urlPath:"/v1/chat/completions",bodyPatterns:[{contains:$m}]}')" \
    "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" | jq -er '.count'
}

restore_journal_modes() {
  while IFS=' ' read -r mode path; do
    if [ -d "$path" ]; then chmod "$mode" "$path" || return 1; fi
  done < "$JOURNAL_MODES"
}
journal_pending() { journal_scan "$JOURNAL_DIR" count --selector pending; }

# fire <scenario> <class> <api-key>: one request; appends "class status seconds curl_exit" to the scenario's results.
fire() {
  local out="$EVIDENCE_DIR/$1" id status rc start
  id="$(date -u +%H%M%S%N)"
  start="$(date +%s.%N)"
  set +e
  status="$(curl -sS --max-time "$CLIENT_CAP_SECONDS" -o "$out/responses/$id-$2.json" -w '%{http_code} %{time_total}' \
    -H "Authorization: Bearer $3" -H 'Content-Type: application/json' -H 'X-Cache-Control: no-store' \
    --data "$(jq -nc --arg c "$MARKER-$1-$2-$id" '{model:"gpt-outage",temperature:0,max_tokens:50,messages:[{role:"user",content:$c}]}')" \
    "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" 2>>"$out/client.stderr")"
  rc=$?
  set -e
  printf '%s %s %s %s\n' "$2" "${status:-000 0}" "$rc" "$start" >>"$out/results.txt"
}

issue_key() {
  post_admin "/admin/organizations/$1/keys" "$(jq -nc --arg label "$2" \
    '{label:$label,kind:"service",allowed_models:["gpt-outage"],rate_limit_rpm:100000,rate_limit_tpm:100000000}')"
}

# prepare <scenario>: fresh keys for this scenario; warm keys are resolved once, cold keys never are.
prepare() {
  local scenario="$1" i issued
  mkdir -p "$EVIDENCE_DIR/$scenario/responses"
  : >"$EVIDENCE_DIR/$scenario/results.txt"
  : >"$EVIDENCE_DIR/$scenario/key-ids.txt"
  WARM_CAPPED=(); WARM_UNCAPPED=(); COLD=()
  for i in $(seq 1 "$PER_CLASS"); do
    issued="$(issue_key "$CAPPED_ORG" "$scenario-warm-capped-$i")"
    WARM_CAPPED+=("$(jq -er '.key' <<<"$issued")"); jq -er '.id' <<<"$issued" >>"$EVIDENCE_DIR/$scenario/key-ids.txt"
    issued="$(issue_key "$UNCAPPED_ORG" "$scenario-warm-uncapped-$i")"
    WARM_UNCAPPED+=("$(jq -er '.key' <<<"$issued")"); jq -er '.id' <<<"$issued" >>"$EVIDENCE_DIR/$scenario/key-ids.txt"
    issued="$(issue_key "$UNCAPPED_ORG" "$scenario-cold-$i")"
    COLD+=("$(jq -er '.key' <<<"$issued")"); jq -er '.id' <<<"$issued" >>"$EVIDENCE_DIR/$scenario/key-ids.txt"
  done
  for i in $(seq 0 $((PER_CLASS - 1))); do
    fire "$scenario" warmup-capped "${WARM_CAPPED[$i]}"
    fire "$scenario" warmup-uncapped "${WARM_UNCAPPED[$i]}"
  done
  check "$scenario.warmup_all_served" "$((PER_CLASS * 2))" "$(grep -c '^warmup-[a-z]* 200 ' "$EVIDENCE_DIR/$scenario/results.txt" || true)"
  # Start every fault from an empty journal. Run 2's journal-full phase stopped PostgreSQL while one
  # warm-up entry was still pending, so the limit filled after 4 requests instead of 5.
  for _ in $(seq 1 240); do test "$(journal_pending)" = 0 && break; sleep 0.25; done
  check "$scenario.journal_empty_before_fault" 0 "$(journal_pending)"
}

# burst <scenario>: every class concurrently, then wait for all clients.
burst() {
  local scenario="$1" i pids=()
  for i in $(seq 0 $((PER_CLASS - 1))); do
    fire "$scenario" warm-capped "${WARM_CAPPED[$i]}" & pids+=($!)
    fire "$scenario" warm-uncapped "${WARM_UNCAPPED[$i]}" & pids+=($!)
    fire "$scenario" cold "${COLD[$i]}" & pids+=($!)
  done
  wait "${pids[@]}" || true
}

# summarise_fault <scenario> <db-unavailable yes|no>: status counts per class, timeouts, the slowest
# completion, and the error contract. A lock is not an outage: cold keys legitimately authenticate once
# it clears, so the no-cold-admission check applies only when PostgreSQL cannot answer at all.
summarise_fault() {
  local scenario="$1" db_unavailable="$2" results="$EVIDENCE_DIR/$1/results.txt"
  record "$scenario.fault_seconds_actual" "$(awk '$1 == "fault_injected" { a = $3 } $1 == "fault_removed" { b = $3 } END { printf "%.3f", b - a }' "$EVIDENCE_DIR/$scenario/fault-timeline.txt")"
  for class in warm-capped warm-uncapped cold; do
    record "$scenario.$class.statuses" "$(awk -v c="$class" '$1 == c { n[$2]++ } END { s=""; for (k in n) s = s k ":" n[k] " "; print s }' "$results")"
    record "$scenario.$class.max_seconds" "$(awk -v c="$class" '$1 == c && $3 > m { m = $3 } END { printf "%.3f", m }' "$results")"
  done
  check "$scenario.fault_requests_bounded_by_client_cap" 0 \
    "$(awk '$1 !~ /^(warmup|recovery)/ && $4 == 28' "$results" | wc -l | tr -d ' ')"
  if [ "$db_unavailable" = yes ]; then
    # A cold request that STARTED during the fault may legitimately complete after removal: it
    # authenticated against a database that had come back. Only a 200 that completed BEFORE removal
    # is an admission PostgreSQL could not have authorised. Run 4 counted a late 200 as a failure.
    # results.txt fields: class status seconds curl_exit start_epoch.
    local removed
    removed="$(awk '$1 == "fault_removed" { print $3 }' "$EVIDENCE_DIR/$scenario/fault-timeline.txt")"
    check "$scenario.cold_keys_not_admitted_before_fault_removal" 0 \
      "$(awk -v removed="$removed" '$1 == "cold" && $2 == 200 && ($5 + $3) < removed' "$results" | wc -l | tr -d ' ')"
    record "$scenario.cold_admitted_after_fault_removal" \
      "$(awk -v removed="$removed" '$1 == "cold" && $2 == 200 && ($5 + $3) >= removed' "$results" | wc -l | tr -d ' ')"
  fi
  check "$scenario.no_database_failure_reported_as_provider_error" 0 \
    "$(grep -l '"provider_error"' "$EVIDENCE_DIR/$scenario"/responses/*.json 2>/dev/null | xargs -r grep -l -i 'jdbc' | wc -l | tr -d ' ')"
}

# recover_and_account <scenario>: service returns, then ledger rows equal client 200s exactly once.
recover_and_account() {
  local scenario="$1" results="$EVIDENCE_DIR/$1/results.txt" served=0 i ids
  wait_for_ready
  # Drain first: a journal still at its limit refuses new dispatch by design, which is not a recovery
  # failure. Run 1 sent recovery traffic mid-drain and counted one correct 503 as a failure.
  for _ in $(seq 1 240); do test "$(journal_pending)" = 0 && break; sleep 0.25; done
  for _ in $(seq 1 "$RECOVERY_SECONDS"); do
    : >"$EVIDENCE_DIR/$scenario/recovery-probe.txt"
    status="$(curl -sS --max-time 10 -o /dev/null -w '%{http_code}' -H "Authorization: Bearer ${COLD[0]}" \
      -H 'Content-Type: application/json' -H 'X-Cache-Control: no-store' \
      --data "$(jq -nc --arg c "$MARKER-$scenario-probe" '{model:"gpt-outage",max_tokens:50,messages:[{role:"user",content:$c}]}')" \
      "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" || true)"
    if [ "$status" = 200 ]; then printf 'recovery-probe 200 0 0\n' >>"$results"; break; fi
    sleep 1
  done
  for i in $(seq 0 $((PER_CLASS - 1))); do
    fire "$scenario" recovery-warm-capped "${WARM_CAPPED[$i]}"
    fire "$scenario" recovery-cold "${COLD[$i]}"
  done
  check "$scenario.recovery_all_served" "$((PER_CLASS * 2))" \
    "$(awk '$1 ~ /^recovery-(warm-capped|cold)$/ && $2 == 200' "$results" | wc -l | tr -d ' ')"
  for _ in $(seq 1 240); do test "$(journal_pending)" = 0 && break; sleep 0.25; done
  check "$scenario.journal_drained" 0 "$(journal_pending)"
  served="$(awk '$2 == 200' "$results" | wc -l | tr -d ' ')"
  ids="$(sed "s/.*/'&'/" "$EVIDENCE_DIR/$scenario/key-ids.txt" | paste -sd, -)"
  # V52: every physical send is a provider_dispatches row, retries included, so sends are compared with
  # dispatch rows rather than with status-200 request rows. The provider-side comparison is still an
  # AGGREGATE count against WireMock until Phase B joins each received request to its dispatch id by
  # header; the served-row join below is per request. A client that gives up does not stop a request
  # the gateway later completes, so client 200s are a floor.
  ledger_ok="$(psql_q "select count(*) from usage_events where api_key_id in ($ids) and status = 200")"
  dispatch_rows="$(psql_q "select count(*) from provider_dispatches where api_key_id in ($ids)")"
  record "$scenario.aggregate_dispatch_rows" "$dispatch_rows"
  record "$scenario.aggregate_provider_requests" "$(scenario_provider_count "$scenario")"
  dispatch_join "$scenario" "$ids"   # Phase B4: per send, not per count
  check "$scenario.no_duplicate_dispatch_ids" 0 \
    "$(psql_q "select count(*) - count(distinct dispatch_id) from provider_dispatches where api_key_id in ($ids)")"
  check "$scenario.served_rows_without_their_observed_dispatch" 0 \
    "$(psql_q "select count(*) from usage_events e where e.api_key_id in ($ids) and e.status = 200 and not exists (select 1 from provider_dispatches d where d.dispatch_id = e.attempt_id and d.request_id = e.request_id and d.outcome in ('OBSERVED','ESTIMATED'))")"
  record "$scenario.unknown_dispatches" "$(psql_q "select count(*) from provider_dispatches where api_key_id in ($ids) and outcome = 'UNKNOWN'")"
  check "$scenario.aggregate_ledger_success_rows_at_least_client_200s" yes "$([ "$ledger_ok" -ge "$served" ] && echo yes || echo no)"
  record "$scenario.completed_after_client_gave_up" "$((ledger_ok - served))"
  # Per-scenario logs: a later phase recreates the gateway container, which discards earlier logs.
  compose logs --no-color gateway >"$EVIDENCE_DIR/$scenario/gateway.log" 2>&1 || true
  check "$scenario.no_duplicate_event_ids" 0 \
    "$(psql_q "select count(*) - count(distinct event_id) from usage_events where api_key_id in ($ids)")"
}

# dispatch_join <scenario> <ids-sql-list>: Phase B4, the provider side joined per send. Every request WireMock
# received for this scenario must carry an X-Pointsman-Dispatch-Id naming exactly one provider_dispatches row, and
# every dispatch row must have reached WireMock (this drill's provider is always reachable, so no connect-class
# send is expected). WireMock serialises a single-valued header as a string and a repeated one as an array.
dispatch_join() {
  local scenario="$1" ids="$2" out="$EVIDENCE_DIR/$1"
  curl -fsS -H 'Content-Type: application/json' \
    --data "$(jq -nc --arg m "$MARKER-$scenario-" '{method:"POST",urlPath:"/v1/chat/completions",bodyPatterns:[{contains:$m}]}')" \
    "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/find" >"$out/provider-requests.json"
  jq -r '.requests[] | ([.headers // {} | to_entries[] | select(.key | ascii_downcase == "x-pointsman-dispatch-id")
          | .value | if type == "array" then .[0] else . end] | first // "<absent>")' \
    "$out/provider-requests.json" | sort >"$out/provider-dispatch-ids.txt"
  # NOT_SENT rows are excluded: a send proven not to have left (a typed connect failure) legitimately has a dispatch
  # record and no provider receipt. The two-way join holds only for sends that reached a reachable provider.
  psql_q "select dispatch_id from provider_dispatches where api_key_id in ($ids) and outcome <> 'NOT_SENT' order by 1" | sort >"$out/ledger-dispatch-ids.txt"
  check "$scenario.provider_requests_without_dispatch_header" 0 "$(grep -c '^<absent>$' "$out/provider-dispatch-ids.txt" || true)"
  check "$scenario.duplicate_dispatch_ids_at_provider" 0 "$(grep -v '^<absent>$' "$out/provider-dispatch-ids.txt" | uniq -d | wc -l | tr -d ' ')"
  check "$scenario.provider_requests_without_dispatch_row" 0 \
    "$(comm -23 "$out/provider-dispatch-ids.txt" "$out/ledger-dispatch-ids.txt" | grep -vc '^<absent>$' || true)"
  check "$scenario.dispatch_rows_never_received_by_provider" 0 \
    "$(comm -13 "$out/provider-dispatch-ids.txt" "$out/ledger-dispatch-ids.txt" | wc -l | tr -d ' ')"
}

trap cleanup EXIT
printf 'RUNNING\n' >"$EVIDENCE_DIR/status"
{ git -C "$ROOT" rev-parse HEAD 2>/dev/null || cat "$ROOT/../source-commit.txt" 2>/dev/null; } >"$EVIDENCE_DIR/source-commit.txt" || true
sha256sum "$0" "$ROOT/load-test/dependency-outage.compose.yml" >"$EVIDENCE_DIR/script-sha256.txt"
compose config >"$EVIDENCE_DIR/effective-compose.yml"
compose down --volumes --remove-orphans >"$EVIDENCE_DIR/pre-clean.log" 2>&1 || true

# Build the gateway from THIS tree and record what was built: `compose up` alone reuses any existing image of the
# project's name, the stale-image class run-backup-restore.sh closed after run 7.
compose build gateway >"$EVIDENCE_DIR/compose-build.log" 2>&1 || { echo "gateway image build failed" >&2; exit 1; }
docker image inspect --format '{{.Id}} created {{.Created}}' "$PROJECT-gateway" >"$EVIDENCE_DIR/gateway-image.txt" 2>&1 || true
record setup.gateway_image "$(cat "$EVIDENCE_DIR/gateway-image.txt")"
compose up --detach gateway wiremock >"$EVIDENCE_DIR/compose-up.log" 2>&1
wait_for_ready
JOURNAL_DIR="$(docker inspect --format '{{range .Mounts}}{{if eq .Destination "/data/usage"}}{{.Source}}{{end}}{{end}}' "$(compose ps -q gateway)")"
test -n "$JOURNAL_DIR" || { echo "usage journal is not mounted" >&2; exit 1; }
curl -fsS -H 'Content-Type: application/json' "http://127.0.0.1:$WIREMOCK_PORT/__admin/mappings" --data '
  {"priority":5,"request":{"method":"POST","urlPath":"/v1/chat/completions"},
   "response":{"status":200,"headers":{"Content-Type":"application/json"},
     "jsonBody":{"id":"chatcmpl-outage","object":"chat.completion","created":1700000000,"model":"gpt-outage",
       "choices":[{"index":0,"message":{"role":"assistant","content":"outage drill"},"finish_reason":"stop"}],
       "usage":{"prompt_tokens":25,"completion_tokens":50,"total_tokens":75}}}}' >/dev/null
post_admin /admin/registry/models \
  "{\"provider_name\":\"openai\",\"model_id\":\"gpt-outage\",\"input_per1k\":0.0002,\"output_per1k\":0.0006,\"context_window\":128000,\"capabilities\":$MODEL_CAPABILITIES,\"enabled\":true}" \
  >"$EVIDENCE_DIR/seed-model.json"
CAPPED_ORG="$(post_admin /admin/organizations "$(jq -nc --arg n "outage-capped-$MARKER" '{name:$n,max_budget:100}')" | jq -er '.id')"
UNCAPPED_ORG="$(post_admin /admin/organizations "$(jq -nc --arg n "outage-uncapped-$MARKER" '{name:$n}')" | jq -er '.id')"
record config.pool_size "$POOL_SIZE"
record config.client_cap_seconds "$CLIENT_CAP_SECONDS"
record config.fault_seconds "$FAULT_SECONDS"

# ---- pg-stall: the database process is frozen; TCP stays open and nothing answers ---------------
prepare pg-stall
compose pause postgres >"$EVIDENCE_DIR/pg-stall/fault.log" 2>&1
mark pg-stall fault_injected
( sleep "$FAULT_SECONDS"; compose unpause postgres >>"$EVIDENCE_DIR/pg-stall/fault.log" 2>&1; mark pg-stall fault_removed ) &
remover=$!
burst pg-stall
wait "$remover"
summarise_fault pg-stall yes
recover_and_account pg-stall

# ---- pg-blackhole: packets to and from 5432 are dropped, no RST ----------------------------------
prepare pg-blackhole
BLACKHOLE_PID="$(docker inspect -f '{{.State.Pid}}' "$(compose ps -q postgres)")"
nsenter -t "$BLACKHOLE_PID" -n iptables -I INPUT -p tcp --dport 5432 -j DROP
nsenter -t "$BLACKHOLE_PID" -n iptables -I OUTPUT -p tcp --sport 5432 -j DROP
mark pg-blackhole fault_injected
( sleep "$FAULT_SECONDS"; remove_blackhole; mark pg-blackhole fault_removed ) &
remover=$!
burst pg-blackhole
wait "$remover"
remove_blackhole   # the removal ran in a subshell; clear this shell's copy of the pid too
summarise_fault pg-blackhole yes
recover_and_account pg-blackhole

# ---- pg-lock-pool: api_keys locked; cold lookups queue on the lock and exhaust a small pool ------
prepare pg-lock-pool
( compose exec -T postgres psql -U pointsman -d pointsman -c \
    "begin; lock table api_keys in access exclusive mode; select pg_sleep($FAULT_SECONDS); commit;" \
    >"$EVIDENCE_DIR/pg-lock-pool/lock-holder.log" 2>&1
  mark pg-lock-pool fault_removed ) &
lock_pid=$!
for _ in $(seq 1 50); do
  test "$(psql_q "select count(*) from pg_locks l join pg_class c on c.oid = l.relation where c.relname = 'api_keys' and l.mode = 'AccessExclusiveLock' and l.granted")" -ge 1 && break
  sleep 0.1
done
mark pg-lock-pool fault_injected
burst pg-lock-pool
wait "$lock_pid" || true
summarise_fault pg-lock-pool no
recover_and_account pg-lock-pool

# ---- pg-and-counter (v1 only, Q04.16): PostgreSQL and the counter Redis frozen together, recovered in stages ------
# Stage 1: both frozen - no capped admission (the counter cannot reserve) and no cold admission (PostgreSQL cannot
# authenticate). Stage 2: the counter returns first while PostgreSQL stays frozen - still no cold admission. Then
# PostgreSQL returns and the standard accounting applies: journal drained, one ledger row per served request, every
# send a dispatch row. Warm uncapped outcomes are recorded, not asserted: the profile does not promise them.
if [ "${OUTAGE_V1:-false}" = true ]; then
  prepare pg-and-counter
  compose pause postgres redis-counter >"$EVIDENCE_DIR/pg-and-counter/fault.log" 2>&1
  mark pg-and-counter fault_injected
  ( sleep "$FAULT_SECONDS"; compose unpause redis-counter >>"$EVIDENCE_DIR/pg-and-counter/fault.log" 2>&1
    mark pg-and-counter counter_restored
    sleep "$FAULT_SECONDS"; compose unpause postgres >>"$EVIDENCE_DIR/pg-and-counter/fault.log" 2>&1
    mark pg-and-counter fault_removed ) &
  remover=$!
  burst pg-and-counter
  record pg-and-counter.journal_pending_both_down "$(journal_pending)"
  for _ in $(seq 1 $((FAULT_SECONDS * 4))); do
    grep -q '^counter_restored ' "$EVIDENCE_DIR/pg-and-counter/fault-timeline.txt" && break; sleep 0.5
  done
  pids=()
  for i in $(seq 0 $((PER_CLASS - 1))); do
    fire pg-and-counter s2-warm-capped "${WARM_CAPPED[$i]}" & pids+=($!)
    fire pg-and-counter s2-warm-uncapped "${WARM_UNCAPPED[$i]}" & pids+=($!)
    fire pg-and-counter s2-cold "${COLD[$i]}" & pids+=($!)
  done
  wait "${pids[@]}" || true
  record pg-and-counter.journal_pending_counter_back "$(journal_pending)"
  wait "$remover"
  summarise_fault pg-and-counter yes
  results="$EVIDENCE_DIR/pg-and-counter/results.txt"
  counter_back="$(awk '$1 == "counter_restored" { print $3 }' "$EVIDENCE_DIR/pg-and-counter/fault-timeline.txt")"
  db_back="$(awk '$1 == "fault_removed" { print $3 }' "$EVIDENCE_DIR/pg-and-counter/fault-timeline.txt")"
  for class in s2-warm-capped s2-warm-uncapped s2-cold; do
    record "pg-and-counter.$class.statuses" "$(awk -v c="$class" '$1 == c { n[$2]++ } END { s=""; for (k in n) s = s k ":" n[k] " "; print s }' "$results")"
  done
  check pg-and-counter.no_capped_admission_before_counter_restored 0 \
    "$(awk -v t="$counter_back" '$1 == "warm-capped" && $2 == 200 && ($5 + $3) < t' "$results" | wc -l | tr -d ' ')"
  check pg-and-counter.no_cold_admission_in_stage_two_before_db_restored 0 \
    "$(awk -v t="$db_back" '$1 == "s2-cold" && $2 == 200 && ($5 + $3) < t' "$results" | wc -l | tr -d ' ')"
  recover_and_account pg-and-counter
fi

# ---- journal-full: database down, a low journal limit fills, then the gateway refuses ------------
JOURNAL_MAX_ENTRIES="$JOURNAL_LIMIT"
compose up --detach --no-deps gateway >"$EVIDENCE_DIR/journal-full-gateway-recreate.log" 2>&1
wait_for_ready
prepare journal-full
compose stop --timeout 0 postgres >"$EVIDENCE_DIR/journal-full/fault.log" 2>&1
# v1 (gate 4, Q04.12): a CAPPED request cannot be admitted while PostgreSQL is down - its manifest rows are written
# before anything is reserved - so the journal's own capacity is exercised with an UNCAPPED key, and the capped refusal
# is checked on its own below. (Run 1 on the v1 profile filled with the capped key: 8 of 8 refused before the journal
# was reached, reported as "counter store unavailable" while the counter store was up - repaired in the engine.)
FILL_KEY="${WARM_CAPPED[0]}"
[ "${OUTAGE_V1:-false}" = true ] && FILL_KEY="${WARM_UNCAPPED[0]}"
if [ "${OUTAGE_V1:-false}" = true ]; then
  provider_before="$(provider_count)"
  fire journal-full manifest-capped "${WARM_CAPPED[1]}"
  check journal-full.v1_capped_refused_while_database_down 1 \
    "$(awk '$1 == "manifest-capped" && $2 == 503' "$EVIDENCE_DIR/journal-full/results.txt" | wc -l | tr -d ' ')"
  check journal-full.v1_capped_refusal_is_accounting_unavailable 1 \
    "$(grep -l '"accounting_unavailable"' "$EVIDENCE_DIR"/journal-full/responses/*-manifest-capped.json 2>/dev/null | wc -l | tr -d ' ')"
  check journal-full.v1_capped_refusal_never_dispatched 0 "$(( $(provider_count) - provider_before ))"
fi
# The room left in the journal, measured rather than assumed: a refusal is journaled too while PostgreSQL is down, so
# the v1 capped probe above holds a slot the fill cannot use.
ROOM=$((JOURNAL_LIMIT - $(journal_pending)))
record journal-full.room_before_fill "$ROOM"
provider_before="$(provider_count)"
for i in $(seq 1 $((ROOM + 3))); do fire journal-full full-capped "$FILL_KEY"; done
provider_after="$(provider_count)"
record journal-full.statuses "$(awk '$1 == "full-capped" { n[$2]++ } END { for (k in n) printf "%s:%s ", k, n[k] }' "$EVIDENCE_DIR/journal-full/results.txt")"
check journal-full.served_until_limit "$ROOM" "$(awk '$1 == "full-capped" && $2 == 200' "$EVIDENCE_DIR/journal-full/results.txt" | wc -l | tr -d ' ')"
# V52: capacity counts client requests; each held request also holds its sends' dispatch entries.
check journal-full.request_entries_at_limit "$JOURNAL_LIMIT" \
  "$(journal_scan "$JOURNAL_DIR" count --selector request)"
record journal-full.dispatch_entries_at_limit "$(journal_scan "$JOURNAL_DIR" count --selector dispatch)"
check journal-full.refusals_never_dispatched "$ROOM" "$((provider_after - provider_before))"
refused="$(awk '$1 == "full-capped" && $2 != 200' "$EVIDENCE_DIR/journal-full/results.txt" | wc -l | tr -d ' ')"
check journal-full.refusals 3 "$refused"
check journal-full.every_refusal_is_accounting_unavailable "$refused" \
  "$(grep -l '"accounting_unavailable"' "$EVIDENCE_DIR"/journal-full/responses/*-full-capped.json 2>/dev/null | wc -l | tr -d ' ')"
compose up --detach --no-deps postgres >>"$EVIDENCE_DIR/journal-full/fault.log" 2>&1
wait_for_postgres
recover_and_account journal-full

# ---- journal-unwritable: the journal directory refuses writes ------------------------------------
prepare journal-unwritable
original_mode="$(stat -c '%a' "$JOURNAL_DIR")"
record journal-unwritable.original_mode "$original_mode"
JOURNAL_MODES="$EVIDENCE_DIR/journal-unwritable/directory-modes.txt"
printf '%s %s\n' "$original_mode" "$JOURNAL_DIR" > "$JOURNAL_MODES"
# Close root creation first, then every existing epoch/quarantine directory.
chmod 0555 "$JOURNAL_DIR"
find "$JOURNAL_DIR" -mindepth 1 -maxdepth 1 -type d -printf '%m %p\n' >> "$JOURNAL_MODES"
while IFS=' ' read -r mode path; do chmod 0555 "$path"; done < "$JOURNAL_MODES"
provider_before="$(provider_count)"
for i in 1 2 3; do fire journal-unwritable unwritable-capped "${WARM_CAPPED[0]}"; done
provider_after="$(provider_count)"
restore_journal_modes
record journal-unwritable.statuses "$(awk '$1 == "unwritable-capped" { n[$2]++ } END { for (k in n) printf "%s:%s ", k, n[k] }' "$EVIDENCE_DIR/journal-unwritable/results.txt")"
check journal-unwritable.all_refused 3 "$(awk '$1 == "unwritable-capped" && $2 == 503' "$EVIDENCE_DIR/journal-unwritable/results.txt" | wc -l | tr -d ' ')"
check journal-unwritable.never_dispatched 0 "$((provider_after - provider_before))"
recover_and_account journal-unwritable

# ---- reset-not-retried: the provider resets the connection after the request is sent -------------
# Connect-only retry (decided 2026-09-14): a send that may have reached the provider is never repeated on it.
# This drill seeds one model on one provider, so there is no rung to fall back to: one send, UNKNOWN, client error.
mkdir -p "$EVIDENCE_DIR/reset-not-retried/responses"
: >"$EVIDENCE_DIR/reset-not-retried/results.txt"
reset_key_json="$(issue_key "$UNCAPPED_ORG" "reset-not-retried")"
reset_key="$(jq -er '.key' <<<"$reset_key_json")"
reset_key_id="$(jq -er '.id' <<<"$reset_key_json")"
curl -fsS -H 'Content-Type: application/json' "http://127.0.0.1:$WIREMOCK_PORT/__admin/mappings" \
  --data "$(jq -nc --arg m "$MARKER-reset-not-retried-reset-" \
    '{priority:1,request:{method:"POST",urlPath:"/v1/chat/completions",bodyPatterns:[{contains:$m}]},
      response:{fault:"CONNECTION_RESET_BY_PEER"}}')" >/dev/null
fire reset-not-retried reset "$reset_key"
for _ in $(seq 1 240); do test "$(journal_pending)" = 0 && break; sleep 0.25; done
check reset-not-retried.journal_drained 0 "$(journal_pending)"
record reset-not-retried.client_status "$(awk '$1 == "reset" { print $2 }' "$EVIDENCE_DIR/reset-not-retried/results.txt")"
check reset-not-retried.client_not_served yes \
  "$(awk '$1 == "reset" && $2 != 200' "$EVIDENCE_DIR/reset-not-retried/results.txt" | grep -q . && echo yes || echo no)"
check reset-not-retried.provider_requests 1 "$(scenario_provider_count reset-not-retried)"
check reset-not-retried.dispatch_rows_unknown_no_status 1 \
  "$(psql_q "select count(*) from provider_dispatches where api_key_id = '$reset_key_id' and outcome = 'UNKNOWN' and http_status is null")"
check reset-not-retried.dispatch_rows 1 "$(psql_q "select count(*) from provider_dispatches where api_key_id = '$reset_key_id'")"
check reset-not-retried.served_rows 0 "$(psql_q "select count(*) from usage_events where api_key_id = '$reset_key_id' and status = 200")"
dispatch_join reset-not-retried "'$reset_key_id'"

# ---- journal-missing-mount (v1 only, Q04.12): a gateway started WITHOUT its journal volume must refuse to start -------
# The image creates /data/usage itself, so a deployment that forgot the volume journaled into the container's writable
# layer and lost it with the container. A copy of this stack's gateway - same image, network and environment, no
# mounts - must exit, naming the journal volume. Its environment (drill values only) passes through a temporary file
# that is deleted at once and never copied into the evidence.
if [ "${OUTAGE_V1:-false}" = true ]; then
  mkdir -p "$EVIDENCE_DIR/journal-missing-mount"
  ref="$(compose ps -q gateway)"
  envf="$(mktemp)"
  docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$ref" | grep -v '^$' >"$envf"
  net="$(docker inspect -f '{{range $k, $v := .NetworkSettings.Networks}}{{$k}} {{end}}' "$ref" | awk '{print $1}')"
  img="$(docker inspect -f '{{.Image}}' "$ref")"
  nomount="$PROJECT-nomount"
  docker rm -f "$nomount" >/dev/null 2>&1 || true
  docker run -d --name "$nomount" --network "$net" --env-file "$envf" "$img" >/dev/null
  rm -f "$envf"
  state=running
  for _ in $(seq 1 150); do
    state="$(docker inspect -f '{{.State.Status}}' "$nomount")"
    [ "$state" = exited ] && break
    docker logs "$nomount" 2>&1 | grep -q 'Started GatewayApplication' && break
    sleep 1
  done
  docker logs "$nomount" >"$EVIDENCE_DIR/journal-missing-mount/gateway.log" 2>&1
  record journal-missing-mount.image "$img"
  record journal-missing-mount.state "$state exit=$(docker inspect -f '{{.State.ExitCode}}' "$nomount")"
  check journal-missing-mount.refused_to_start exited "$state"
  check journal-missing-mount.names_the_journal_volume yes \
    "$(grep -q 'is not on a persistent volume' "$EVIDENCE_DIR/journal-missing-mount/gateway.log" && echo yes || echo no)"
  docker rm -f "$nomount" >/dev/null 2>&1 || true
fi

jq -n --arg marker "$MARKER" --arg commit "$(cat "$EVIDENCE_DIR/source-commit.txt" 2>/dev/null)" \
  --argjson failures "$failures" --rawfile verdicts "$EVIDENCE_DIR/verdicts.tsv" \
  '{run:$marker, source_commit:$commit, failed_checks:$failures,
    verdicts:($verdicts | split("\n") | map(select(length > 0) | split("\t")))}' >"$EVIDENCE_DIR/summary.json"
if [ "$failures" = 0 ]; then printf 'PASS\n' >"$EVIDENCE_DIR/status"; else printf 'FAIL\n' >"$EVIDENCE_DIR/status"; fi
echo "dependency outage drill finished: $failures failed checks; evidence in $EVIDENCE_DIR"
test "$failures" = 0
