#!/usr/bin/env bash
# SAME-HOST LOOPBACK TLS INGRESS (Step 4, G08: Q08.01-.04) on the v1 release profile, one replica.
#
# WHAT THIS IS NOT. nginx terminates TLS on 127.0.0.1 and the generator runs on the same host: this is NOT
# independent-machine or public-network ingress evidence (run-ingress.sh is that, and needs a firewall change this
# probe never makes). No iptables, no public listener: the TLS port is published on 127.0.0.1 only, the stores have
# no host port beyond the journal drill's loopback ones. Self-signed certificate; the client skips verification.
#
#   1. stack: base + journal-recovery + v1 overlays; the fake provider answers in PROVIDER_MS (sync fixed delay, SSE
#      dribbled over the same time) so that max-in-flight (256) is actually crossed in the overload step.
#   2. traffic: ingress-generator.py through TLS - warmup, measured, overload (x OVERLOAD_MULTIPLE), recovery - with
#      its seven cohorts (slow SSE reader, client disconnect mid-stream, sync abort, large prompts, cache hits);
#      ingress-verdict.py judges the client side (Q08.01 handshakes/reuse/request-id, Q08.02 stepped load, Q08.04).
#   3. bodies (Q08.03): a legal body uploaded slowly, the largest legal body the guardrails allow, and an over-limit
#      body - each through TLS, each status recorded, the over-limit one must reach no provider and no ledger row.
#   4. idle connection (Q08.04): one TLS connection held idle for IDLE_S, then reused or cleanly reopened.
#   5. accounting: the stores captured quiescent and judged by the shipped reconciler (0 violations); every client
#      request with exactly one ledger row is the reconciler's rule; no reservation is left (counter == ledger).
# Usage: EVIDENCE=<empty dir> [PROBE_SUBNET=..] [PROBE_PROJECT=..] ./run-loopback-ingress.sh  (S4_RUN_DIR: requests-actual)
set -Eeuo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; HERE="$ROOT/load-test"
PROJECT="${PROBE_PROJECT:-pointsman-loopback-ingress}"
GATEWAY_PORT="${PROBE_GATEWAY_PORT:-28088}"; POSTGRES_PORT="${PROBE_POSTGRES_PORT:-25441}"
REDIS_PORT="${PROBE_REDIS_PORT:-26387}"; WIREMOCK_PORT="${PROBE_WIREMOCK_PORT:-28095}"; TLS_PORT="${PROBE_TLS_PORT:-28443}"
# rate x latency x the share that really holds a provider call (about 0.8: 15 % cache hits answer at once, 5 % abort at
# 100 ms) stays under max-in-flight (256) in the measured step and crosses it in the overload step: 8/s x 5 s x 0.8 = 32;
# x9 = 72/s x 5 s x 0.8 = 288. Run ingress-2 used x7 and peaked near 226, so nothing was shed. About 2,400 requests.
RATE="${PROBE_RATE:-8}"; WARMUP="${PROBE_WARMUP_S:-20}"; MEASURED="${PROBE_MEASURED_S:-60}"; OVERLOAD="${PROBE_OVERLOAD_S:-20}"
OVERLOAD_MULTIPLE="${PROBE_OVERLOAD_MULTIPLE:-9}"; RECOVERY="${PROBE_RECOVERY_S:-40}"; PROVIDER_MS="${PROBE_PROVIDER_MS:-5000}"
# latency bounds RELATIVE TO THE FIXTURE (provider latency + 3 s; the slow reader + 10 s), not a release objective
P99_MS="${PROBE_P99_MS:-$(( PROVIDER_MS + 3000 ))}"; SLOW_P99_MS="${PROBE_SLOW_P99_MS:-$(( PROVIDER_MS + 10000 ))}"
IDLE_S="${PROBE_IDLE_S:-90}"
CALL_COST="0.000035"
EVIDENCE="${EVIDENCE:?set EVIDENCE to an empty evidence directory}"
ADMIN_USER=ingressadmin; ADMIN_PASSWORD=ingresspass123; AUTH_PEPPER=loopback-ingress-pepper-not-a-secret
for c in docker curl jq python3 openssl; do command -v "$c" >/dev/null || { echo "missing $c" >&2; exit 2; }; done
[ ! -d "$EVIDENCE" ] || [ -z "$(ls -A "$EVIDENCE")" ] || { echo "evidence directory must be empty" >&2; exit 2; }
[ -z "$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT")" ] || { echo "project $PROJECT is occupied" >&2; exit 2; }
mkdir -p "$EVIDENCE"; chmod 700 "$EVIDENCE"; STATUS="$EVIDENCE/status"; : > "$STATUS"
V="$EVIDENCE/verdicts.tsv"; : > "$V"; FAILED=0; PROBE_REQUESTS=0
stamp() { date -u +%FT%TZ; }
step() { echo "$1 $(stamp)" | tee -a "$STATUS"; }
check() { local r=FAIL; [ "$2" = "$3" ] && r=PASS; [ $r = PASS ] || FAILED=$((FAILED + 1)); printf '%s\t%s\texpected=%s\tactual=%s\n' "$r" "$1" "$2" "$3" | tee -a "$V"; }
observed() { printf 'OBSERVED\t%s\t%s\n' "$1" "$2" | tee -a "$V"; }
fail() { echo "check failed: $1 $(stamp)" | tee -a "$STATUS"; FAILED=$((FAILED + 1)); exit 1; }
SUBNET_OVERLAY=()
if [ -n "${PROBE_SUBNET:-}" ]; then
  printf 'networks:\n  default:\n    ipam:\n      config:\n        - subnet: %s\n' "$PROBE_SUBNET" > "$EVIDENCE/subnet.compose.yml"
  SUBNET_OVERLAY=(-f "$EVIDENCE/subnet.compose.yml")
fi
# Run ingress-1 (9 Oct) inherited two journal-drill fixture settings that are not the v1 profile and distorted it: the
# journal overlay's POINTSMAN_USAGE_JOURNAL_MAX_ENTRIES=100 (most requests refused 503 accounting_unavailable at 80 in
# flight) and WireMock's default thread pool (requests queued at the fixture, UNKNOWN dispatches, the breaker open).
# This overlay restores the shipped default (10000, docker-compose.yml) and sizes the fixture as the shutdown drill does.
printf 'services:\n  gateway:\n    environment:\n      POINTSMAN_USAGE_JOURNAL_MAX_ENTRIES: "10000"\n  wiremock:\n    command: ["--container-threads", "600", "--async-response-enabled", "true", "--async-response-threads", "400"]\n' > "$EVIDENCE/probe.compose.yml"
compose() {
  JOURNAL_GATEWAY_PORT="$GATEWAY_PORT" JOURNAL_POSTGRES_PORT="$POSTGRES_PORT" JOURNAL_REDIS_PORT="$REDIS_PORT" \
  JOURNAL_WIREMOCK_PORT="$WIREMOCK_PORT" JOURNAL_WIREMOCK_DIR="$HERE/wiremock" DRILL_MANIFEST=true \
  POINTSMAN_AUTH_PEPPER="$AUTH_PEPPER" POINTSMAN_KEY_ENVIRONMENT=test POSTGRES_PASSWORD=postgres \
  POINTSMAN_ADMIN_USERNAME="$ADMIN_USER" POINTSMAN_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  docker compose -p "$PROJECT" -f "$ROOT/docker/docker-compose.yml" -f "$HERE/journal-recovery.compose.yml" \
    -f "$ROOT/docker/docker-compose.v1.yml" -f "$EVIDENCE/probe.compose.yml" "${SUBNET_OVERLAY[@]}" "$@"
}
# shellcheck disable=SC1091
. "$HERE/journal-records.sh"
# shellcheck disable=SC1091
. "$HERE/evidence-capture.sh"
# shellcheck disable=SC1091
. "$HERE/journal-drill-lib.sh"
# Until the stores are captured, teardown is forbidden: a failure before capture keeps the fixture (batch rule).
capture_problem="stores not captured yet"
psql_db() { compose exec -T postgres psql -U postgres -d pointsman -qAt -v ON_ERROR_STOP=1 "$@"; }
NGINX_NAME="$PROJECT-tls"
finish_extra() {
  local n=0
  [ -f "$EVIDENCE/gen/client-outcomes.csv" ] && n=$(( $(wc -l < "$EVIDENCE/gen/client-outcomes.csv") - 1 ))
  n=$(( n + PROBE_REQUESTS ))
  [ -n "${S4_RUN_DIR:-}" ] && echo "$n" > "$S4_RUN_DIR/requests-actual"
  echo "requests sent: $n (generator + $PROBE_REQUESTS probe requests)" >> "$EVIDENCE/facts.txt"
  docker logs "$NGINX_NAME" > "$EVIDENCE/nginx-access.log" 2>&1 || true
  docker rm -f "$NGINX_NAME" > /dev/null 2>&1 || true
}
trap 'finish_extra; drill_finish; exit "$verdict_rc"' EXIT
wait_ready() { for _ in $(seq 1 150); do curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/health/readiness" 2>/dev/null | grep -q '"status":"UP"' && return 0; sleep 2; done; return 1; }
post_admin() { curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' --data "$2" "http://127.0.0.1:$GATEWAY_PORT$1"; }
provider_count() { curl -fsS -H 'Content-Type: application/json' --data "$(jq -nc --arg m "$1" '{method:"POST",urlPath:"/v1/chat/completions",bodyPatterns:[{contains:$m}]}')" "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" | jq -er .count; }
PROBE_OUT="$EVIDENCE/probe-outcomes.csv"; : > "$PROBE_OUT"
probe_row() {   # probe_row <id> <started ms> <latency ms> <status> <prompt chars>: the reconciler's columns, so every
  # probe request is a client request it can account for (a ledger row nobody asked for would break its rule)
  echo "$1,syn,WARMUP,A,$2,$3,$4,,yes,,0,no,no,$5" >> "$PROBE_OUT"
}
tls_chat() {   # tls_chat <out prefix> <body file> [extra curl args...] -> "status seconds"; records a probe row
  local out="$1" body="$2" id s r st tt; shift 2; id="lb-$(basename "$out")-$$"
  PROBE_REQUESTS=$((PROBE_REQUESTS + 1)); s=$(date +%s%3N)
  r="$(curl -sS -k -o "$out.body" -D "$out.headers" -w '%{http_code} %{time_total}' -m 120 "$@" \
    -H "Authorization: Bearer $API_KEY" -H 'Content-Type: application/json' -H 'X-Cache-Control: no-cache' \
    -H "X-Request-ID: $id" --data-binary "@$body" "https://127.0.0.1:$TLS_PORT/v1/chat/completions" 2>"$out.err" || true)"
  read -r st tt <<<"${r:-000 0}"
  probe_row "$id" "$s" "$(( $(date +%s%3N) - s ))" "${st:-000}" "$(wc -c < "$body" | tr -d ' ')"
  echo "${st:-000} ${tt:-0}"
}
reconcile_stage() {
  RECON_RC=0
  RECONCILE_REQUIRE_RECEIPTS=0 RECONCILE_REQUIRE_CAPTURE=1 FIXTURE_JOURNAL_ENTRIES=0 RECONCILE_SINCE="" \
  RECONCILE_EXPECTED_CALL_COST="$CALL_COST" "$HERE/reconcile.sh" "$1" > "$1/reconcile.log" 2>&1 || RECON_RC=$?
}

# ---------------------------------------------------------------------------------------------------------- setup
step SETUP
{ echo "started=$(stamp)"; echo "source=$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"
  echo "latency bounds p99 ${P99_MS}ms slow ${SLOW_P99_MS}ms (fixture-relative); journal max entries 10000 (shipped default)"
  echo "rate $RATE/s; warmup ${WARMUP}s measured ${MEASURED}s overload ${OVERLOAD}s x$OVERLOAD_MULTIPLE recovery ${RECOVERY}s; provider ${PROVIDER_MS}ms; idle ${IDLE_S}s; TLS 127.0.0.1:$TLS_PORT; subnet ${PROBE_SUBNET:-docker-assigned}"
  echo "label: same-host loopback TLS; NOT independent-machine or public-network ingress"; } > "$EVIDENCE/facts.txt"
compose up --detach --build gateway wiremock > "$EVIDENCE/compose-up.log" 2>&1 || fail "stack did not start"
wait_ready || fail "gateway never ready"
GATEWAY_ID="$(compose ps -q gateway)"
JOURNAL="$(docker inspect --format '{{range .Mounts}}{{if eq .Destination "/data/usage"}}{{.Source}}{{end}}{{end}}' "$GATEWAY_ID")"
docker inspect -f '{{.Name}} {{.Image}} {{.Config.Image}}' $(compose ps -q) > "$EVIDENCE/container-images.txt"
org_id="$(post_admin /admin/organizations '{"name":"loopback-ingress","max_budget":10000}' | jq -er .id)"
key="$(post_admin "/admin/organizations/$org_id/keys" '{"label":"loopback-ingress","kind":"service","budget_usd":5000,"rate_limit_rpm":1000000,"rate_limit_tpm":1000000000}')"
API_KEY="$(jq -er .key <<<"$key")"; KEY_ID="$(jq -er .id <<<"$key")"; echo "key $KEY_ID" >> "$EVIDENCE/facts.txt"
post_admin /admin/registry/models '{"provider_name":"openai","model_id":"gpt-load","input_per1k":0.0002,"output_per1k":0.0006,"context_window":128000,"capabilities":{"token_encoding":"cl100k_base"},"enabled":true}' > "$EVIDENCE/registry-model.json"
# slow provider: the shipped mappings' bodies, re-registered later (equal priority: the newest wins) with PROVIDER_MS
for m in chat-completions chat-completions-stream; do
  jq --argjson d "$PROVIDER_MS" '.priority = 1 | del(.id, .uuid)
    | if .response.chunkedDribbleDelay then .response.chunkedDribbleDelay.totalDuration = $d
      else .response.fixedDelayMilliseconds = $d | del(.response.delayDistribution) end' "$HERE/wiremock/mappings/$m.json" > "$EVIDENCE/stub-$m.json"
  curl -fsS -H 'Content-Type: application/json' --data "@$EVIDENCE/stub-$m.json" "http://127.0.0.1:$WIREMOCK_PORT/__admin/mappings" > /dev/null
done

step TLS
T="$EVIDENCE/tls"; mkdir -p "$T"
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -keyout "$T/key.pem" -out "$T/cert.pem" -subj "/CN=127.0.0.1" \
  -addext "subjectAltName=IP:127.0.0.1" > "$T/cert.log" 2>&1 || fail "certificate generation failed"
# The proxy block is run-ingress.sh's (keepalive upstream, proxy_buffering off for SSE, X-Forwarded-Proto); only the
# listener differs: it listens inside the project network and Docker publishes it on 127.0.0.1 alone.
cat > "$T/nginx.conf" <<'NGINX'
worker_processes 2;
events { worker_connections 4096; }
http {
  log_format qualification escape=json '{"request_id":"$http_x_request_id","status":$status,"upstream_status":"$upstream_status","request_time":$request_time,"connection":$connection,"connection_requests":$connection_requests}';
  access_log /dev/stdout qualification;
  upstream gw { server gateway:8080; keepalive 256; }
  server {
    listen 8443 ssl; http2 on;
    ssl_certificate /tls/cert.pem; ssl_certificate_key /tls/key.pem;
    ssl_protocols TLSv1.2 TLSv1.3;
    location / { proxy_pass http://gw; proxy_http_version 1.1; proxy_set_header Connection "";
                 proxy_buffering off; proxy_read_timeout 300s;
                 proxy_set_header X-Forwarded-Proto https; proxy_set_header Host $host; }
  }
}
NGINX
NET="$(docker inspect -f '{{range $k, $v := .NetworkSettings.Networks}}{{$k}}{{end}}' "$GATEWAY_ID")"
docker run -d --name "$NGINX_NAME" --label "com.docker.compose.project=$PROJECT" --network "$NET" -p "127.0.0.1:$TLS_PORT:8443" \
  -v "$T/nginx.conf:/etc/nginx/nginx.conf:ro" -v "$T:/tls:ro" nginx:1.27-alpine > "$EVIDENCE/nginx.id" 2>&1 || fail "nginx did not start"
docker inspect -f '{{.Image}} {{.Config.Image}} {{json .HostConfig.PortBindings}}' "$NGINX_NAME" >> "$EVIDENCE/container-images.txt"
check tls.published_on_loopback_only '127.0.0.1' "$(docker inspect -f '{{range $p, $b := .HostConfig.PortBindings}}{{range $b}}{{.HostIp}}{{end}}{{end}}' "$NGINX_NAME")"
for _ in $(seq 1 30); do curl -fsS -k -m 5 "https://127.0.0.1:$TLS_PORT/actuator/health" -o "$EVIDENCE/tls-health.json" 2>/dev/null && break; sleep 1; done
check tls.endpoint_healthy UP "$(jq -r .status "$EVIDENCE/tls-health.json" 2>/dev/null || echo none)"
printf 'INGRESS_A=https://127.0.0.1:%s\nINGRESS_B=https://127.0.0.1:%s\nINGRESS_KEY=%s\nINGRESS_MODEL=gpt-load\n' "$TLS_PORT" "$TLS_PORT" "$API_KEY" > "$T/ingress.env"
chmod 600 "$T/ingress.env"

# ---------------------------------------------------------------------------------------------------------- traffic
step TRAFFIC
GEN_RC=0
python3 "$HERE/ingress-generator.py" --evidence "$EVIDENCE/gen" --env-file "$T/ingress.env" --rate "$RATE" \
  --warmup "$WARMUP" --measured "$MEASURED" --overload "$OVERLOAD" --overload-multiple "$OVERLOAD_MULTIPLE" \
  --recovery "$RECOVERY" --p99-ms "$P99_MS" --slow-p99-ms "$SLOW_P99_MS" > "$EVIDENCE/generator.out" 2>&1 || GEN_RC=$?
rm -f "$T/ingress.env" "$T/key.pem"
check traffic.ingress_verdict_exit 0 "$GEN_RC"
python3 - "$EVIDENCE/gen" > "$EVIDENCE/traffic-facts.txt" <<'PY'
import csv, json, os, sys
from collections import Counter
g = sys.argv[1]
rows = list(csv.DictReader(open(os.path.join(g, "ingress-phases.csv"))))
out = list(csv.DictReader(open(os.path.join(g, "client-outcomes.csv"))))
s = json.load(open(os.path.join(g, "ingress-summary.json")))
by = Counter((r["phase"], r["http_status"], r["error_code"]) for r in rows)
print("handshakes", s["tls_handshakes"], "requests", len(rows))
print("status_by_phase", ";".join("%s/%s/%s=%d" % (k + (v,)) for k, v in sorted(by.items())))
ok = [r for r in out if r["http_status"] == "200"]
print("id_echoed_on_200", sum(1 for r in ok if r["id_echoed"].lower() in ("1", "true", "yes")), "of", len(ok))
print("overload_503_overloaded", sum(1 for r in rows if r["phase"] == "overload" and r["http_status"] == "503" and r["error_code"] == "overloaded"))
rec = [r for r in rows if r["phase"] == "recovery" and r["error_code"] != "client_abort"]   # the syc cohort aborts by design
print("recovery_non200", sum(1 for r in rec if r["http_status"] != "200"), "of", len(rec))
PY
cat "$EVIDENCE/traffic-facts.txt" | tee -a "$EVIDENCE/facts.txt"
read -r _ hs _ nreq < <(grep '^handshakes' "$EVIDENCE/traffic-facts.txt")
check q08_01.connections_reused_handshakes_below_requests yes "$([ "${hs:-0}" -gt 0 ] && [ "$hs" -lt "${nreq:-0}" ] && echo yes || echo no)"
read -r _ echoed _ served < <(grep '^id_echoed_on_200' "$EVIDENCE/traffic-facts.txt")
check q08_01.request_id_echoed_on_every_200 "$served" "$echoed"
observed q08_02.status_by_phase "$(grep '^status_by_phase' "$EVIDENCE/traffic-facts.txt" | cut -d' ' -f2-)"
check q08_02.overload_step_shed_some_load yes "$(awk '/^overload_503_overloaded/ {print ($2 > 0) ? "yes" : "no"}' "$EVIDENCE/traffic-facts.txt")"
check q08_02.recovery_all_served 0 "$(awk '/^recovery_non200/ {print $2}' "$EVIDENCE/traffic-facts.txt")"

# ---------------------------------------------------------------------------------------------------------- bodies
step BODIES
B="$EVIDENCE/bodies"; mkdir -p "$B"
python3 - "$B" <<'PY'
import json, os, sys
b = sys.argv[1]
def body(name, chars):
    words = ("slow upload body " * (chars // 17 + 1))[:chars]
    json.dump({"model": "gpt-load", "max_tokens": 16, "messages": [{"role": "user", "content": name + " " + words}]}, open(os.path.join(b, name + ".json"), "w"))
body("slowup", 60000)          # a legal body, uploaded at 8 KiB/s (about 7 s)
body("large", 400000)          # large, within the context window
body("overlimit", 12000000)    # far above the context window and any sane intake bound
PY
read -r st_slow t_slow < <(tls_chat "$B/slowup" "$B/slowup.json" --limit-rate 8k)
observed q08_03.slow_upload "status $st_slow in ${t_slow}s ($(wc -c < "$B/slowup.json") bytes at 8 KiB/s)"
check q08_03.slow_upload_served 200 "$st_slow"
read -r st_large t_large < <(tls_chat "$B/large" "$B/large.json")
observed q08_03.large_body "status $st_large in ${t_large}s ($(wc -c < "$B/large.json") bytes); error $(jq -c '.error.code? // .error? // empty' "$B/large.body" 2>/dev/null | head -c 120)"
before="$(provider_count overlimit)"
read -r st_over t_over < <(tls_chat "$B/overlimit" "$B/overlimit.json")
observed q08_03.over_limit_body "status $st_over in ${t_over}s ($(wc -c < "$B/overlimit.json") bytes); error $(jq -c '.error.code? // .error? // empty' "$B/overlimit.body" 2>/dev/null | head -c 120)"
check q08_03.over_limit_refused_4xx yes "$(case "$st_over" in (4??) echo yes;; (*) echo "no-$st_over";; esac)"
check q08_03.over_limit_reached_no_provider 0 "$(( $(provider_count overlimit) - before ))"

# ---------------------------------------------------------------------------------------------------------- idle
step IDLE
python3 - "$TLS_PORT" "$API_KEY" "$IDLE_S" "$PROBE_OUT" "$$" > "$EVIDENCE/idle.txt" 2>&1 <<'PY' || true
import http.client, json, ssl, sys, time
port, key, idle, rows, pid = int(sys.argv[1]), sys.argv[2], int(sys.argv[3]), sys.argv[4], sys.argv[5]
def send(conn, n):
    cid = "lb-idle-%s-%s" % (n, pid); s = int(time.time() * 1000)
    try:
        conn.request("POST", "/v1/chat/completions", body, dict(h, **{"X-Request-ID": cid})); r = conn.getresponse(); r.read(); st = r.status
    except Exception:
        st = 0
    with open(rows, "a") as f:
        f.write("%s,syn,WARMUP,A,%d,%d,%d,,yes,,0,no,no,%d\n" % (cid, s, int(time.time() * 1000) - s, st, len(body)))
    if st == 0: raise ConnectionError("closed")
    return st
ctx = ssl.create_default_context(); ctx.check_hostname = False; ctx.verify_mode = ssl.CERT_NONE
c = http.client.HTTPSConnection("127.0.0.1", port, context=ctx, timeout=60)
body = json.dumps({"model": "gpt-load", "max_tokens": 16, "messages": [{"role": "user", "content": "idle probe"}]})
h = {"Authorization": "Bearer " + key, "Content-Type": "application/json", "X-Cache-Control": "no-cache"}
print("first", send(c, 1))
time.sleep(idle)
try:
    print("after_idle_same_connection", send(c, 2))
except Exception as e:
    print("after_idle_same_connection closed:", type(e).__name__)
    c2 = http.client.HTTPSConnection("127.0.0.1", port, context=ctx, timeout=60)
    print("after_idle_new_connection", send(c2, 3))
PY
observed q08_04.idle_connection "$(tr '\n' ';' < "$EVIDENCE/idle.txt")"
check q08_04.served_after_idle yes "$(grep -Eq '^after_idle_(same|new)_connection 200$' "$EVIDENCE/idle.txt" && echo yes || echo no)"

# ---------------------------------------------------------------------------------------------------------- accounting
step ACCOUNTING
sleep 10
compose stop -t 60 gateway > "$EVIDENCE/gateway-stop.log" 2>&1 || fail "gateway stop failed"
S="$EVIDENCE/accounting"; mkdir -p "$S"
# probe requests that never reached admission have, correctly, no ledger row: the 413 body refusal and a transport
# failure (status 0). They are judged here, not handed to the reconciler as requests it must settle (run ingress-2)
awk -F, '$7 != 413 && $7 != 0' "$PROBE_OUT" > "$EVIDENCE/probe-outcomes.admitted.csv"
cat "$EVIDENCE/gen/client-outcomes.csv" "$EVIDENCE/probe-outcomes.admitted.csv" > "$S/client-outcomes.csv"
PROBE_REQUESTS=$(wc -l < "$PROBE_OUT" | tr -d ' ')
capture_problem=""
drill_capture_quiescent "$S" "gateway stopped after traffic; postgres running with no client" || fail "capture incomplete"
reconcile_stage "$S"
check accounting.reconcile_rc 0 "$RECON_RC"
observed accounting.verdict "$(grep -m1 '^VERDICT' "$S/reconciliation.txt" 2>/dev/null || echo none)"
check accounting.journal_drained 0 "$(journal_scan "$JOURNAL" count --selector pending 2>/dev/null || echo unknown)"
compose start gateway > /dev/null 2>&1; wait_ready || fail "gateway did not restart for the counter read"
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
if [ "$FAILED" = 0 ]; then
  drill_set_verdict PASS 0 "loopback TLS ingress: $(grep -c ^PASS "$V") checks passed, $(grep -c ^OBSERVED "$V") observations (same-host, not independent ingress)"
else
  drill_set_verdict FAIL 1 "$FAILED check(s) failed (verdicts.tsv)"
fi
exit "$verdict_rc"
