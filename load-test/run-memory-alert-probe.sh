#!/usr/bin/env bash
# GATEWAY MEMORY ALERT, FIRED AND RESOLVED ON A REAL CGROUP (Step 4, Q10.14 memory pressure; batch 55, Phase D).
#
# The v1 stack (gateway limit 2.5 GiB) with the drill-local Prometheus + Alertmanager + recording sink evaluating the
# SHIPPED docker/grafana/alert-rules.yml. The gateway's own CgroupMemoryMetrics reads its cgroup v2 files; nothing here
# fakes a metric. Pressure is created INSIDE the gateway container's cgroup by a separate, bounded process - `head` of N
# zero bytes into `tail`, which holds an unterminated line in memory - never by the JVM and never on the host:
#   * N is computed from the measured baseline so the working set reaches ~86 % of the limit (the alert's 80 % plus
#     margin), and is REFUSED if baseline + N would pass 92 % - the container is never pushed toward its OOM point;
#   * the holder releases itself after HOLD_S (480 s) - bounded, no kill needed, nothing left behind.
# FROZEN BEFORE THE RUN: threshold 0.80 for 5m (alert-policy.env, the resource policy's bound). Judged: readable, limit
# set, the gateway's limit equal to the container's; quiet at baseline; GatewayMemoryPressure FIRES AT THE SINK no earlier
# than 5 m after the threshold was crossed; GatewayMemoryUnobservable never fires; after the release the alert RESOLVES
# AT THE SINK; the gateway was never OOM-killed or restarted and served a request throughout.
# Usage: EVIDENCE=<empty dir> [PROBE_SUBNET=..] [PROBE_PROJECT=..] ./run-memory-alert-probe.sh  (S4_RUN_DIR: requests-actual)
set -Eeuo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; HERE="$ROOT/load-test"
PROJECT="${PROBE_PROJECT:-pointsman-memory-alert}"
GATEWAY_PORT="${PROBE_GATEWAY_PORT:-28108}"; POSTGRES_PORT="${PROBE_POSTGRES_PORT:-25450}"
REDIS_PORT="${PROBE_REDIS_PORT:-26396}"; WIREMOCK_PORT="${PROBE_WIREMOCK_PORT:-28109}"
TARGET=0.86; CEILING=0.92; HOLD_S=480
EVIDENCE="${EVIDENCE:?set EVIDENCE to an empty evidence directory}"
ADMIN_USER=memadmin; ADMIN_PASSWORD="mem-admin-$(head -c 12 /dev/urandom | od -An -tx1 | tr -d ' \n')"
for c in docker curl jq python3; do command -v "$c" >/dev/null || { echo "missing $c" >&2; exit 2; }; done
[ ! -d "$EVIDENCE" ] || [ -z "$(ls -A "$EVIDENCE")" ] || { echo "evidence directory must be empty" >&2; exit 2; }
[ -z "$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT")" ] || { echo "project $PROJECT is occupied" >&2; exit 2; }
mkdir -p "$EVIDENCE"; chmod 700 "$EVIDENCE"; V="$EVIDENCE/verdicts.tsv"; : > "$V"; STATUS="$EVIDENCE/status"; SENT=0
SUBNET_OVERLAY=()
if [ -n "${PROBE_SUBNET:-}" ]; then
  printf 'networks:\n  default:\n    ipam:\n      config:\n        - subnet: %s\n' "$PROBE_SUBNET" > "$EVIDENCE/subnet.compose.yml"
  SUBNET_OVERLAY=(-f "$EVIDENCE/subnet.compose.yml")
fi
compose() {
  JOURNAL_GATEWAY_PORT="$GATEWAY_PORT" JOURNAL_POSTGRES_PORT="$POSTGRES_PORT" JOURNAL_REDIS_PORT="$REDIS_PORT" \
  JOURNAL_WIREMOCK_PORT="$WIREMOCK_PORT" JOURNAL_WIREMOCK_DIR="$HERE/wiremock" DRILL_MANIFEST=true \
  POINTSMAN_AUTH_PEPPER="mem-pepper-not-a-secret-$PROJECT" POINTSMAN_KEY_ENVIRONMENT=test POSTGRES_PASSWORD=postgres \
  POINTSMAN_ADMIN_USERNAME="$ADMIN_USER" POINTSMAN_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  docker compose -p "$PROJECT" -f "$ROOT/docker/docker-compose.yml" -f "$HERE/journal-recovery.compose.yml" \
    -f "$ROOT/docker/docker-compose.v1.yml" -f "$HERE/v1-probe.compose.yml" -f "$HERE/recovery-alerts.compose.yml" \
    "${SUBNET_OVERLAY[@]}" "$@"
}
stamp() { date -u +%FT%TZ; }
step() { echo "$1 $(stamp)" | tee -a "$STATUS"; }
check() { local r=FAIL; [ "$2" = "$3" ] && r=PASS; printf '%s\t%s\texpected=%s\tactual=%s\n' "$r" "$1" "$2" "$3" | tee -a "$V"; }
observed() { printf 'OBSERVED\t%s\t%s\n' "$1" "$2" | tee -a "$V"; }
finish() {
  local rc=$? failed
  set +e +o pipefail
  [ -n "${S4_RUN_DIR:-}" ] && { echo "$SENT" > "$S4_RUN_DIR/requests-actual"; echo "$SENT" > "$S4_RUN_DIR/dispatches-actual"; }
  compose exec -T alert-sink cat /records/alerts.jsonl > "$EVIDENCE/sink-alerts.jsonl" 2>/dev/null
  compose logs --no-color --timestamps > "$EVIDENCE/compose-logs.txt" 2>&1
  failed="$(grep -c '^FAIL' "$V" 2>/dev/null)"; failed="${failed:-0}"
  if [ "$rc" = 0 ] && [ "$failed" = 0 ]; then echo "TERMINAL PASS $(grep -c '^PASS' "$V") checks $(stamp)" | tee -a "$STATUS"
  else echo "TERMINAL FAIL rc=$rc failed_checks=$failed $(stamp)" | tee -a "$STATUS"; [ "$rc" != 0 ] || rc=1; fi
  compose stop -t 30 > "$EVIDENCE/stop.log" 2>&1
  exit "$rc"
}
trap finish EXIT
sink() { compose exec -T alert-sink cat /records/alerts.jsonl 2>/dev/null || true; }
firing_at() {   # firing_at <alertname> <status> <after epoch> -> first received_at or empty
  sink | jq -s -r --arg a "$1" --arg s "$2" --argjson t "$3" '[.[] | select(.alertname == $a and .status == $s and .received_at >= $t) | .received_at] | min // empty' 2>/dev/null
}
metric() {   # one value from one scrape, scraped to a file first
  curl -fsS -m 5 "http://127.0.0.1:$GATEWAY_PORT/actuator/prometheus" > "$EVIDENCE/.scrape" 2>/dev/null || { echo NA; return; }
  awk -v m="$1" '$1 == m {v = $2} END {print (v == "" ? "NA" : v)}' "$EVIDENCE/.scrape"
}
num() { python3 -c "import sys; print(int(float(sys.argv[1])))" "$1" 2>/dev/null || echo NA; }
chat() {
  SENT=$((SENT + 1))
  curl -sS -o /dev/null -w '%{http_code}' -m 30 -H "Authorization: Bearer $API_KEY" -H 'Content-Type: application/json' \
    -H 'X-Cache-Control: no-cache' --data '{"model":"gpt-load","messages":[{"role":"user","content":"memory probe"}],"max_tokens":16}' \
    "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" 2>/dev/null || echo 000
}

step SETUP
{ echo "started=$(stamp)"; echo "source=$(git -C "$ROOT" rev-parse HEAD 2>/dev/null)"; echo "target $TARGET ceiling $CEILING hold ${HOLD_S}s"; } > "$EVIDENCE/facts.txt"
compose up --detach --build gateway wiremock prometheus alertmanager alert-sink > "$EVIDENCE/compose-up.log" 2>&1
ready=no; for _ in $(seq 1 150); do curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/health/readiness" 2>/dev/null | grep -q '"status":"UP"' && { ready=yes; break; }; sleep 2; done
check setup.gateway_ready yes "$ready"
GW="$(compose ps -q gateway)"
docker inspect -f '{{.Name}} {{.Image}} {{.Config.Image}}' $(compose ps -q) > "$EVIDENCE/container-images.txt"
curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' "http://127.0.0.1:$GATEWAY_PORT/admin/registry/models" \
  --data '{"provider_name":"openai","model_id":"gpt-load","input_per1k":0.0002,"output_per1k":0.0006,"context_window":128000,"capabilities":{"token_encoding":"cl100k_base"},"enabled":true}' > /dev/null
ORG="$(curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' --data '{"name":"memory","max_budget":100}' "http://127.0.0.1:$GATEWAY_PORT/admin/organizations" | jq -er .id)"
API_KEY="$(curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' --data '{"label":"m","kind":"service","budget_usd":10,"rate_limit_rpm":100000,"rate_limit_tpm":100000000}' "http://127.0.0.1:$GATEWAY_PORT/admin/organizations/$ORG/keys" | jq -er .key)"
check setup.served "200" "$(for i in $(seq 1 20); do s=$(chat); [ "$s" = 200 ] && { echo 200; break; }; sleep 2; done)"
check source.readable 1 "$(num "$(metric gateway_cgroup_memory_readable)")"
check source.limit_set 1 "$(num "$(metric gateway_cgroup_memory_limit_set)")"
LIMIT="$(num "$(metric gateway_cgroup_memory_limit_bytes)")"
check source.limit_equals_the_container_limit "$(docker inspect -f '{{.HostConfig.Memory}}' "$GW")" "$LIMIT"
check rules.shipped_ratio_and_duration "0.80 5m" "$(awk -F= '$1 == "GATEWAY_MEMORY_RATIO" {r = $2} $1 == "GATEWAY_MEMORY_FOR" {f = $2} END {print r, f}' "$ROOT/docker/grafana/alert-policy.env")"

step BASELINE
sleep 60
WS0="$(num "$(metric gateway_cgroup_memory_working_set_bytes)")"
observed baseline.working_set "$WS0 of $LIMIT"
N="$(python3 -c "import sys; l, w, t, c = int(sys.argv[1]), int(sys.argv[2]), float(sys.argv[3]), float(sys.argv[4]); n = int(t * l) - w; print(n if n > 0 and w + n <= c * l else -1)" "$LIMIT" "$WS0" "$TARGET" "$CEILING")"
check baseline.below_the_threshold yes "$(python3 -c "import sys; print('yes' if int(sys.argv[2]) < 0.8 * int(sys.argv[1]) else 'no')" "$LIMIT" "$WS0")"
check baseline.allocation_within_the_ceiling yes "$([ "$N" -gt 0 ] && echo yes || echo no)"
t_base="$(date +%s)"

step PRESSURE
[ "$N" -gt 0 ] || exit 1
# the holder: N zero bytes with no newline, held by tail until the sleep ends; same cgroup as the JVM, not the JVM
docker exec -d "$GW" sh -c "{ head -c $N /dev/zero; sleep $HOLD_S; } | tail > /dev/null"
t_press=""; : > "$EVIDENCE/samples.txt"
end=$(( $(date +%s) + HOLD_S + 240 ))
fired=""; resolved=""; released=""
while [ "$(date +%s)" -lt "$end" ]; do
  ws="$(num "$(metric gateway_cgroup_memory_working_set_bytes)")"
  echo "$(date +%s) $ws $(docker inspect -f '{{.State.OOMKilled}} {{.RestartCount}} {{.State.Running}}' "$GW")" >> "$EVIDENCE/samples.txt"
  if [ -z "$t_press" ] && [ "$ws" != NA ] && python3 -c "import sys; sys.exit(0 if int(sys.argv[1]) > 0.8 * int(sys.argv[2]) else 1)" "$ws" "$LIMIT"; then
    t_press="$(date +%s)"; observed pressure.crossed_at "$t_press ($ws bytes)"
  fi
  [ -n "$t_press" ] && [ -z "$fired" ] && fired="$(firing_at GatewayMemoryPressure firing "$t_base")"
  if [ -n "$t_press" ] && [ -z "$released" ] && [ "$ws" != NA ] && python3 -c "import sys; sys.exit(0 if int(sys.argv[1]) < 0.8 * int(sys.argv[2]) else 1)" "$ws" "$LIMIT"; then
    released="$(date +%s)"; observed release.below_at "$released ($ws bytes)"
  fi
  # resolution is judged from the sink's own record AFTER the firing one: d1-memory attempt 1 required it after this
  # loop's 10 s sample noticed the fall, and the sink had already received it 1.3 s earlier
  [ -n "$fired" ] && [ -n "$released" ] && resolved="$(firing_at GatewayMemoryPressure resolved "$fired")"
  [ -n "$resolved" ] && break
  sleep 10
done
check pressure.threshold_crossed yes "$([ -n "$t_press" ] && echo yes || echo no)"
check pressure.alert_fired_at_sink yes "$([ -n "$fired" ] && echo yes || echo no)"
observed pressure.fired_after_s "$([ -n "$fired" ] && [ -n "$t_press" ] && python3 -c "print(round($fired - $t_press, 1))" || echo none)"
check pressure.not_before_its_5m_duration yes "$([ -n "$fired" ] && [ -n "$t_press" ] && python3 -c "print('yes' if $fired - $t_press >= 290 else 'no')" || echo no)"
check release.working_set_fell yes "$([ -n "$released" ] && echo yes || echo no)"
check release.alert_resolved_at_sink yes "$([ -n "$resolved" ] && echo yes || echo no)"
check safety.never_oom_killed_or_restarted 0 "$(awk '$3 != "false" || $4 != 0 || $5 != "true"' "$EVIDENCE/samples.txt" | wc -l | tr -d ' ')"
check safety.peak_below_the_ceiling yes "$(awk -v l="$LIMIT" -v c="$CEILING" '$2 != "NA" && $2 + 0 > m {m = $2 + 0} END {print (m < c * l) ? "yes" : "no"}' "$EVIDENCE/samples.txt")"
check safety.served_after 200 "$(chat)"
check quiet.unobservable_never_fired "" "$(firing_at GatewayMemoryUnobservable firing "$t_base")"
step DONE
