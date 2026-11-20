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
#   5. accounting: the stores captured quiescent (with the reservation manifest and the provider's request journal as
#      receipts) and judged twice: by the shipped reconciler (receipts MANDATORY) and by ingress-judge.py (batch 55,
#      review 54 F1), which is the gate. The judge reads one sealed observations manifest - client, ledger, dispatch,
#      receipt and proxy populations in both directions, collector exits, start/end sentinels bracketing the proxy
#      log, probe intents and transport bytes, gateway_intake_shed_total before/after - and every reconciler
#      UNEXPLAINED key must be individually proven. No reservation is left (counter == ledger).
# Usage: EVIDENCE=<empty dir> [PROBE_SUBNET=..] [PROBE_PROJECT=..] ./run-loopback-ingress.sh  (S4_RUN_DIR: requests-actual)
set -Eeuo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; HERE="$ROOT/load-test"
PROJECT="${PROBE_PROJECT:-pointsman-loopback-ingress}"
GATEWAY_PORT="${PROBE_GATEWAY_PORT:-28088}"; POSTGRES_PORT="${PROBE_POSTGRES_PORT:-25441}"
REDIS_PORT="${PROBE_REDIS_PORT:-26387}"; WIREMOCK_PORT="${PROBE_WIREMOCK_PORT:-28095}"; TLS_PORT="${PROBE_TLS_PORT:-28443}"
# Planning only (the verdict MEASURES occupancy from gateway_intake_in_flight and shedding from gateway_intake_shed_total,
# batch 53): rate x latency x the share holding a provider call (~0.8) is 8/s x 5 s x 0.8 = 32 in flight when measured and
# 96/s x 5 s x 0.8 = 384 in the overload step, well above max-in-flight 256 (ingress-2 planned 288 and peaked near 226).
# Offered: 8 x (30 + 120 + 90) + 96 x 60 = 7,680 client attempts; upstream dispatches at most that plus 300 fixture-control.
RATE="${PROBE_RATE:-8}"; WARMUP="${PROBE_WARMUP_S:-30}"; MEASURED="${PROBE_MEASURED_S:-120}"; OVERLOAD="${PROBE_OVERLOAD_S:-60}"
OVERLOAD_MULTIPLE="${PROBE_OVERLOAD_MULTIPLE:-12}"; RECOVERY="${PROBE_RECOVERY_S:-90}"; PROVIDER_MS="${PROBE_PROVIDER_MS:-5000}"
MAX_IN_FLIGHT="${PROBE_EXPECTED_MAX_IN_FLIGHT:-256}"   # the shipped pointsman.intake.max-in-flight; verified below, not assumed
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
export DRILL_MANIFEST=true   # drill_capture_quiescent exports counter_reservation/usage_charges only with this set
RUNTAG="$(date +%s)-$$"; SEAL_START="seal-start-$RUNTAG"; SEAL_END="seal-end-$RUNTAG"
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
printf 'services:\n  gateway:\n    environment:\n      POINTSMAN_USAGE_JOURNAL_MAX_ENTRIES: "10000"\n      POINTSMAN_BANDIT_ENABLED: "true"\n  wiremock:\n    command: ["--container-threads", "600", "--async-response-enabled", "true", "--async-response-threads", "400"]\n' > "$EVIDENCE/probe.compose.yml"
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
PROBE_INTENTS="$EVIDENCE/probe-intents.txt"; : > "$PROBE_INTENTS"     # written BEFORE each probe is sent
PROBE_TRANSPORT="$EVIDENCE/probe-transport.csv"; echo "client_request_id,bytes_sent" > "$PROBE_TRANSPORT"
probe_row() {   # probe_row <id> <started ms> <latency ms> <status> <prompt chars>: the reconciler's columns, so every
  # probe request is a client request it can account for (a ledger row nobody asked for would break its rule)
  echo "$1,syn,WARMUP,A,$2,$3,$4,,yes,,0,no,no,$5" >> "$PROBE_OUT"
}
tls_chat() {   # tls_chat <out prefix> <body file> [extra curl args...] -> "status seconds"; records a probe row
  local out="$1" body="$2" id s r st tt rq up; shift 2; id="lb-$(basename "$out")-$$"
  PROBE_REQUESTS=$((PROBE_REQUESTS + 1)); s=$(date +%s%3N); echo "$id" >> "$PROBE_INTENTS"
  r="$(curl -sS -k -o "$out.body" -D "$out.headers" -w '%{http_code} %{time_total} %{size_request} %{size_upload}' -m 120 "$@" \
    -H "Authorization: Bearer $API_KEY" -H 'Content-Type: application/json' -H 'X-Cache-Control: no-cache' \
    -H "X-Request-ID: $id" --data-binary "@$body" "https://127.0.0.1:$TLS_PORT/v1/chat/completions" 2>"$out.err" || true)"
  read -r st tt rq up <<<"${r:-000 0 unknown unknown}"
  probe_row "$id" "$s" "$(( $(date +%s%3N) - s ))" "${st:-000}" "$(wc -c < "$body" | tr -d ' ')"
  # bytes curl reports writing (request head + body); 0 is the only value that proves nothing was sent
  case "$rq$up" in (*[!0-9]*|'') echo "$id,unknown" >> "$PROBE_TRANSPORT";; (*) echo "$id,$(( rq + up ))" >> "$PROBE_TRANSPORT";; esac
  echo "${st:-000} ${tt:-0}"
}
reconcile_stage() {
  RECON_RC=0
  RECONCILE_REQUIRE_RECEIPTS=1 RECONCILE_REQUIRE_CAPTURE=1 FIXTURE_JOURNAL_ENTRIES=0 RECONCILE_SINCE="" \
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

step EFFECTIVE_CONFIG
docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$GATEWAY_ID" | grep -E '^(POINTSMAN_|REDIS_COUNTER_HOST)' \
  | grep -vE 'PEPPER|PASSWORD|SECRET|KEY=' | sort > "$EVIDENCE/gateway-env-effective.txt"
envv() { awk -F= -v k="$1" '$1 == k {print substr($0, length(k) + 2)}' "$EVIDENCE/gateway-env-effective.txt"; }
check config.journal_max_entries 10000 "$(envv POINTSMAN_USAGE_JOURNAL_MAX_ENTRIES)"
check config.learner_enabled true "$(envv POINTSMAN_BANDIT_ENABLED)"
check config.tokenizer_mode tokenizer "$(envv POINTSMAN_TOKENS_MODE)"
check config.io_admission_waiting 32 "$(envv POINTSMAN_USAGE_JOURNAL_IO_ADMISSION_WAITING)"
# no override in the profile -> the shipped default in application.yml at this commit is the ceiling under test
check config.max_in_flight_not_overridden "" "$(envv POINTSMAN_INTAKE_MAX_IN_FLIGHT)"
check config.max_in_flight_shipped_default "$MAX_IN_FLIGHT" "$(awk '/^  intake:/{i=1;next} i && /max-in-flight:/{print $2; exit}' "$ROOT/gateway/src/main/resources/application.yml")"
# the fake provider must hold 300 concurrent calls for PROVIDER_MS without queueing (ingress-1 queued at the fixture)
step FIXTURE_CONTROL
python3 - "$WIREMOCK_PORT" "$PROVIDER_MS" > "$EVIDENCE/fixture-control.json" <<'PYF' || true
import concurrent.futures, json, sys, time, urllib.request
port, delay = int(sys.argv[1]), int(sys.argv[2])
body = json.dumps({"model": "gpt-load", "messages": [{"role": "user", "content": "fixture capacity control"}]}).encode()
def one(i):
    t = time.time()
    try:
        r = urllib.request.urlopen(urllib.request.Request("http://127.0.0.1:%d/v1/chat/completions" % port, data=body,
                                   headers={"Content-Type": "application/json"}), timeout=60); r.read(); st = r.status
    except Exception as e:
        st = str(type(e).__name__)
    return st, int((time.time() - t) * 1000)
t0 = time.time()
with concurrent.futures.ThreadPoolExecutor(300) as ex:
    res = list(ex.map(one, range(300)))
print(json.dumps({"sent": 300, "ok": sum(1 for s, _ in res if s == 200), "max_ms": max(m for _, m in res),
                  "elapsed_ms": int((time.time() - t0) * 1000), "delay_ms": delay}))
PYF
echo 300 > "$EVIDENCE/fixture-control-dispatches"
check fixture.capacity_all_served 300 "$(jq -r .ok "$EVIDENCE/fixture-control.json" 2>/dev/null || echo none)"
check fixture.capacity_no_queueing yes "$(jq -r 'if .elapsed_ms < (.delay_ms * 2) then "yes" else "no" end' "$EVIDENCE/fixture-control.json" 2>/dev/null || echo none)"
curl -fsS -X DELETE "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests" > /dev/null   # later provider counts start at zero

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
# Coverage sentinel: every proxy access record the judge counts lies after this one and before seal-end.
check proxy.start_sentinel_sent 200 "$(curl -sS -k -o /dev/null -w '%{http_code}' -m 10 -H "X-Request-ID: $SEAL_START" "https://127.0.0.1:$TLS_PORT/actuator/health" 2>/dev/null || echo 000)"
shed_total() {   # gateway_intake_shed_total, scraped to a file first (never curl | awk under pipefail)
  curl -fsS -m 5 "http://127.0.0.1:$GATEWAY_PORT/actuator/prometheus" > "$EVIDENCE/$1.prom" 2>/dev/null || { echo null; return; }
  awk '/^gateway_intake_shed_total /{v=$2} END {print (v == "" ? "null" : v)}' "$EVIDENCE/$1.prom"
}
SHED_BEFORE="$(shed_total shed-before)"
printf 'INGRESS_A=https://127.0.0.1:%s\nINGRESS_B=https://127.0.0.1:%s\nINGRESS_KEY=%s\nINGRESS_MODEL=gpt-load\n' "$TLS_PORT" "$TLS_PORT" "$API_KEY" > "$T/ingress.env"
chmod 600 "$T/ingress.env"

# ---------------------------------------------------------------------------------------------------------- traffic
step TRAFFIC
# intake occupancy and shedding, sampled from the gateway itself every 0.5 s (bounded: stops with the generator)
( while [ ! -e "$EVIDENCE/sampler.stop" ]; do
    m="$(curl -fsS -m 2 "http://127.0.0.1:$GATEWAY_PORT/actuator/prometheus" 2>/dev/null \
         | awk '/^gateway_intake_in_flight /{f=$2} /^gateway_intake_shed_total /{s=$2} /^jvm_threads_live_threads /{t=$2} END {print f+0, s+0, t+0}')"
    echo "$(date +%s%3N) ${m:-NA NA NA}" >> "$EVIDENCE/intake-samples.txt"; sleep 0.5
  done ) &
SAMPLER=$!
GEN_RC=0
python3 "$HERE/ingress-generator.py" --evidence "$EVIDENCE/gen" --env-file "$T/ingress.env" --rate "$RATE" \
  --warmup "$WARMUP" --measured "$MEASURED" --overload "$OVERLOAD" --overload-multiple "$OVERLOAD_MULTIPLE" \
  --recovery "$RECOVERY" --p99-ms "$P99_MS" --slow-p99-ms "$SLOW_P99_MS" > "$EVIDENCE/generator.out" 2>&1 || GEN_RC=$?
touch "$EVIDENCE/sampler.stop"; wait "$SAMPLER" 2>/dev/null || true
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
python3 - "$EVIDENCE" "$MAX_IN_FLIGHT" > "$EVIDENCE/occupancy.json" <<'PYO' || true
import csv, json, os, sys
e, cap = sys.argv[1], int(sys.argv[2])
ph = list(csv.DictReader(open(os.path.join(e, "gen", "ingress-phases.csv"))))
win = {}
for r in ph:
    t = int(r["started_at_ms"]); a, b = win.get(r["phase"], (t, t)); win[r["phase"]] = (min(a, t), max(b, t))
samples = []
for line in open(os.path.join(e, "intake-samples.txt")):
    p = line.split()
    if len(p) == 4 and p[1] != "NA": samples.append((int(p[0]), float(p[1]), float(p[2]), float(p[3])))
def in_(ph):
    a, b = win.get(ph, (0, -1)); return [s for s in samples if a <= s[0] <= b + 1000]
res = {"samples": len(samples), "cap": cap}
for name in ("measured", "overload", "recovery"):
    w = in_(name)
    res[name] = {"n": len(w), "max_in_flight": max((s[1] for s in w), default=None),
                 "shed_delta": (w[-1][2] - w[0][2]) if len(w) > 1 else None, "max_threads": max((s[3] for s in w), default=None)}
print(json.dumps(res))
PYO
check q08_02.occupancy_sampled_in_every_phase yes "$(jq -r 'if (.measured.n > 10 and .overload.n > 10 and .recovery.n > 10) then "yes" else "no" end' "$EVIDENCE/occupancy.json" 2>/dev/null || echo none)"
check q08_02.measured_below_ceiling_and_not_shed yes "$(jq -r 'if (.measured.max_in_flight < .cap and .measured.shed_delta == 0) then "yes" else "no" end' "$EVIDENCE/occupancy.json" 2>/dev/null || echo none)"
check q08_02.overload_reached_the_ceiling yes "$(jq -r 'if (.overload.max_in_flight >= .cap) then "yes" else "no" end' "$EVIDENCE/occupancy.json" 2>/dev/null || echo none)"
check q08_02.gateway_shed_counter_rose_in_overload yes "$(jq -r 'if (.overload.shed_delta > 0) then "yes" else "no" end' "$EVIDENCE/occupancy.json" 2>/dev/null || echo none)"
observed q08_02.occupancy "$(cat "$EVIDENCE/occupancy.json" 2>/dev/null)"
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
python3 - "$TLS_PORT" "$API_KEY" "$IDLE_S" "$PROBE_OUT" "$$" "$PROBE_INTENTS" "$PROBE_TRANSPORT" > "$EVIDENCE/idle.txt" 2>&1 <<'PY' || true
import http.client, json, select, ssl, sys, time
port, key, idle, rows, pid, intents, transport = int(sys.argv[1]), sys.argv[2], int(sys.argv[3]), sys.argv[4], sys.argv[5], sys.argv[6], sys.argv[7]
def send(conn, n):
    cid = "lb-idle-%s-%s" % (n, pid); s = int(time.time() * 1000); sent = "unknown"
    open(intents, "a").write(cid + "\n")
    try:
        conn.request("POST", "/v1/chat/completions", body, dict(h, **{"X-Request-ID": cid}))
        sent = "all"      # request() returned: head and body were handed to the socket; never evidence of non-dispatch
        r = conn.getresponse(); r.read(); st = r.status
    except Exception:
        st = 0
    with open(rows, "a") as f:
        f.write("%s,syn,WARMUP,A,%d,%d,%d,,yes,,0,no,no,%d\n" % (cid, s, int(time.time() * 1000) - s, st, len(body)))
    open(transport, "a").write("%s,%s\n" % (cid, sent))
    if st == 0: raise ConnectionError("closed")
    return st
def closed_by_peer(conn):
    # An idle HTTP/1.1 connection has nothing to read; readable means the proxy closed it (EOF or TLS close_notify).
    # Detected BEFORE any byte is written, so a closed connection is replaced instead of producing a request whose
    # fate is unknown (batch 53: lb-idle-2 was written into a closed socket and could only be judged by absence).
    if conn.sock is None or not select.select([conn.sock], [], [], 0)[0]:
        return False
    try:
        return conn.sock.recv(1) == b""
    except (ssl.SSLError, OSError):
        return True
ctx = ssl.create_default_context(); ctx.check_hostname = False; ctx.verify_mode = ssl.CERT_NONE
c = http.client.HTTPSConnection("127.0.0.1", port, context=ctx, timeout=60)
body = json.dumps({"model": "gpt-load", "max_tokens": 16, "messages": [{"role": "user", "content": "idle probe %s" % pid}]})
h = {"Authorization": "Bearer " + key, "Content-Type": "application/json", "X-Cache-Control": "no-cache"}
print("first", send(c, 1))
time.sleep(idle)
if closed_by_peer(c):
    print("after_idle_peer_closed_before_write yes")
    c2 = http.client.HTTPSConnection("127.0.0.1", port, context=ctx, timeout=60)
    print("after_idle_new_connection", send(c2, 3))
else:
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
SHED_AFTER="$(shed_total shed-after)"
check proxy.end_sentinel_sent 200 "$(curl -sS -k -o /dev/null -w '%{http_code}' -m 10 -H "X-Request-ID: $SEAL_END" "https://127.0.0.1:$TLS_PORT/actuator/health" 2>/dev/null || echo 000)"
compose stop -t 60 gateway > "$EVIDENCE/gateway-stop.log" 2>&1 || fail "gateway stop failed"
S="$EVIDENCE/accounting"; mkdir -p "$S"
# THE FULL POPULATION (review 52, P1): every generator row and every probe row; nothing is filtered by status. A request
# without a ledger row is classified afterwards by ingress-adjudicate.py from request-specific evidence.
cat "$EVIDENCE/gen/client-outcomes.csv" "$PROBE_OUT" > "$S/client-outcomes.csv"
PROBE_REQUESTS=$(wc -l < "$PROBE_OUT" | tr -d ' ')
capture_problem=""
drill_capture_quiescent "$S" "gateway stopped after traffic; postgres running with no client" || fail "capture incomplete"
# provider receipts: the fake provider's own request journal (cleared after the fixture control), read once quiescent
RECEIPTS_RC=0
curl -fsS -m 120 "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests?limit=200000" > "$S/capture/provider-receipts.json" 2> "$S/capture/provider-receipts.err" || RECEIPTS_RC=$?
reconcile_stage "$S"
observed accounting.reconcile_rc_original "$RECON_RC"
check accounting.reconciler_violations_zero 0 "$(awk '/^VIOLATIONS/{v=1;next} /^[A-Z]/{v=0} v && $2 ~ /^[0-9]+$/ {s+=$2} END {print s+0}' "$S/reconciliation.txt")"
NGINX_STATE="$(docker inspect -f '{{.State.Running}} {{.RestartCount}}' "$NGINX_NAME" 2>/dev/null || echo "unknown unknown")"
NGINX_RC=0; docker logs "$NGINX_NAME" > "$EVIDENCE/nginx-access-at-adjudication.log" 2>&1 || NGINX_RC=$?
# the batch 53 adjudicator, kept only as an observation (review 54 F1: it can pass missing or contradictory evidence)
ADJ_RC=0; python3 "$HERE/ingress-adjudicate.py" "$S" "$EVIDENCE/nginx-access-at-adjudication.log" > "$EVIDENCE/adjudication.out" 2>&1 || ADJ_RC=$?
observed accounting.adjudication_batch53_rule "rc=$ADJ_RC $(head -c 400 "$EVIDENCE/adjudication.out")"
cp "$EVIDENCE/gen/client-outcomes.csv" "$S/gen-outcomes.csv"
{ head -1 "$EVIDENCE/gen/client-outcomes.csv"; cat "$PROBE_OUT"; } > "$S/probe-outcomes.csv"
cp "$PROBE_INTENTS" "$PROBE_TRANSPORT" "$EVIDENCE/gen/ingress-phases.csv" "$EVIDENCE/gen/ingress-diagnostics.jsonl" "$EVIDENCE/gen/ingress-summary.json" "$S/"
cp "$EVIDENCE/nginx-access-at-adjudication.log" "$S/proxy-access.log"
python3 - "$S" "$RUNTAG" "$(jq -r .run_id "$EVIDENCE/gen/ingress-summary.json" 2>/dev/null)" "$NGINX_RC" "$NGINX_STATE" \
  "$RECEIPTS_RC" "$RECON_RC" "$SHED_BEFORE" "$SHED_AFTER" "$SEAL_START" "$SEAL_END" <<'PYM' || fail "observations manifest not written"
import hashlib, json, os, sys
s, tag, gen_run, nginx_rc, nginx_state, rc_receipts, rc_recon, shed_b, shed_a, s0, s1 = sys.argv[1:12]
running, restarts = (nginx_state.split() + ["unknown", "unknown"])[:2]
num = lambda v: None if v in ("", "null") else float(v)
m = {"schema": "pointsman.ingress-observations/v1", "run_id": "loopback-ingress-" + tag, "generator_run_id": gen_run, "probe_tag": tag,
     "clients": {"generator_outcomes": "gen-outcomes.csv", "generator_phases": "ingress-phases.csv",
                 "generator_diagnostics": "ingress-diagnostics.jsonl", "generator_summary": "ingress-summary.json",
                 "probe_outcomes": "probe-outcomes.csv", "probe_intents": "probe-intents.txt", "probe_transport": "probe-transport.csv"},
     "ledger": {"capture_manifest": "capture/manifest.txt", "usage_events": "capture/usage_events.csv",
                "provider_dispatches": "capture/provider_dispatches.csv", "counter_reservation": "capture/counter_reservation.csv"},
     "receipts": {"path": "capture/provider-receipts.json", "collector_exit": int(rc_receipts)},
     "proxy": {"path": "proxy-access.log", "collector_exit": int(nginx_rc), "running_at_collection": running == "true",
               "restart_count": int(restarts) if restarts.isdigit() else None, "start_sentinel": s0, "end_sentinel": s1},
     "reconciler": {"report": "reconciliation.txt", "exit": int(rc_recon)},
     "shed_counter": {"before": num(shed_b), "after": num(shed_a)}}
named = [v for k in ("clients", "ledger") for v in m[k].values()] + [m["receipts"]["path"], m["proxy"]["path"], m["reconciler"]["report"]]
m["sealed"] = {r: hashlib.sha256(open(os.path.join(s, r), "rb").read()).hexdigest() for r in named if os.path.isfile(os.path.join(s, r))}
json.dump(m, open(os.path.join(s, "observations.json"), "w"), indent=1)
PYM
JUDGE_RC=0; python3 "$HERE/ingress-judge.py" "$S/observations.json" "$S/judgement.json" > "$EVIDENCE/judgement.out" 2>&1 || JUDGE_RC=$?
check accounting.ingress_judge_pass 0 "$JUDGE_RC"
observed accounting.judgement "$(head -c 800 "$EVIDENCE/judgement.out")"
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
