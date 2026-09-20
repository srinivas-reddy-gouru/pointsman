#!/usr/bin/env bash
# REAL INGRESS: the soak's stack behind TLS termination, driven by an INDEPENDENT generator on another machine.
#
# Everything the same-host soaks measured came from a generator sharing the gateway's kernel, loopback and CPU
# budget. That is the right rig for gateway cost and the wrong one for DEPLOYMENT CAPACITY: it exercises neither a
# TLS terminator, nor a real network's latency and loss, nor a client whose disconnects arrive as real resets.
# This driver changes exactly two things and holds everything else identical to run-soak.sh - the same compose
# files, the same fixture, the same gateway flags, the same stores - so a difference is attributable to the ingress
# path rather than to a different deployment:
#
#   1. nginx terminates TLS on :8443 (both replicas by default) and proxies to the gateways on loopback;
#   2. the load comes from INGRESS_ALLOW_IP, over the public internet, and nothing else may reach those ports.
#
# THE PORT IS FIREWALLED TO ONE ADDRESS. The host's INPUT policy is ACCEPT and it runs no firewall, so publishing a
# gateway would publish it to the internet. `up` inserts an ACCEPT for INGRESS_ALLOW_IP above a DROP for everyone
# else, and `down` removes both and verifies they are gone. A self-signed certificate is generated per run; it
# exercises TLS termination and NOT certificate validation, which the client is told to skip - stated, not implied.
#
# USAGE (the generator runs BETWEEN the two calls, from the other machine):
#   EVIDENCE=<dir> INGRESS_ALLOW_IP=<a.b.c.d> ./run-ingress.sh up      # prints $EVIDENCE/ingress.env
#   ... run ingress-generator.py from the other machine, copy its client-outcomes.csv into $EVIDENCE ...
#   EVIDENCE=<dir> ./run-ingress.sh down                               # capture, reconcile, tear down, verdict
#
# CONTRACT: $EVIDENCE/status carries progress and exactly one terminal line, published last by `down`:
#   TERMINAL <PASS|FAIL|ERROR> rc=<n> <reason>;  0 only for PASS, 22 = evidence incomplete (stores preserved).
set -uo pipefail
cd "$(dirname "$0")"
MODE="${1:?up|down}"
: "${EVIDENCE:?set EVIDENCE to the evidence directory for this run}"
PROJECT="${PROJECT:-ingress}"
JOURNAL="${JOURNAL:-on}"; OTEL_ENABLED="${OTEL_ENABLED:-false}"
CPUS_COUNTER_REDIS="${CPUS_COUNTER_REDIS:-3}"; CPUS_PG="${CPUS_PG:-12-13}"; CPUS_REDIS="${CPUS_REDIS:-14}"; CPUS_WIREMOCK="${CPUS_WIREMOCK:-15}"
CPUS_A="${CPUS_A:-4-7}"; CPUS_B="${CPUS_B:-8-11}"
CACHE_MAX_DOCUMENTS="${CACHE_MAX_DOCUMENTS:-200000}"; CACHE_REDIS_MAXMEMORY="${CACHE_REDIS_MAXMEMORY:-2gb}"
FIXTURE_OVERRIDE="${FIXTURE_OVERRIDE:-soak-fixture.compose.yml}"
STORES_OVERRIDE="${STORES_OVERRIDE:-soak-stores.compose.yml}"
TLS_PORT_A="${TLS_PORT_A:-8443}"; TLS_PORT_B="${TLS_PORT_B:-8444}"
# balanced: ONE TLS port with both replicas behind it, which is what a real deployment looks like and what a
# cloud firewall admitting a single port allows. split: a port per replica, for the forwarded-port path that
# was the only way in before the firewall was opened. The reconciler reads each replica's journal from the
# host either way, so per-replica accounting does not depend on the client knowing which one served it.
INGRESS_UPSTREAM_MODE="${INGRESS_UPSTREAM_MODE:-balanced}"
LOCK=/var/lock/pointsman-fault.lock
umask 077
mkdir -p "$EVIDENCE"; EVIDENCE="$(cd "$EVIDENCE" && pwd)"; STATUS="$EVIDENCE/status"
STATE="$EVIDENCE/ingress-state.json"
stamp() { date -u +%FT%TZ; }
step() { echo "$1 $(stamp)" | tee -a "$STATUS"; }
say()  { echo "$(stamp) $*" >> "$STATUS"; }

compose_files=(-f docker-compose.yml -f "$FIXTURE_OVERRIDE" -f "$STORES_OVERRIDE")
compose() { CACHE_REDIS_MAXMEMORY="$CACHE_REDIS_MAXMEMORY" docker compose -p "$PROJECT" "${compose_files[@]}" "$@"; }
STORE_ENV=(COUNTER_REDIS_PORT=6381 BUDGET_STORE_CHECKS=enforce CACHE_STORE_CHECKS=enforce CACHE_MAX_DOCUMENTS="$CACHE_MAX_DOCUMENTS")

# Down must use the original run's settings, not a new shell's defaults or guessed iptables text.
if [ "$MODE" = down ]; then
  [ -s "$STATE" ] || { echo "missing ingress-state.json; refusing guessed cleanup" >&2; exit 2; }
  read -r PROJECT TLS_PORT_A TLS_PORT_B INGRESS_UPSTREAM_MODE INGRESS_ALLOW_IP JOURNAL CACHE_REDIS_MAXMEMORY RULE_TAG < <(
    python3 - "$STATE" <<'PY_STATE'
import json,sys
s=json.load(open(sys.argv[1]))
print(*(s[k] for k in ('project','port_a','port_b','mode','allow_ip','journal','cache_memory','rule_tag')))
PY_STATE
  ) || exit 2
fi
CERT_DIR="$EVIDENCE/tls"; NGINX_NAME="$PROJECT-tls"
RULE_TAG="${RULE_TAG:-pointsman-ingress-$(date +%s)-$$}"
ports_in_use() { if [ "$INGRESS_UPSTREAM_MODE" = balanced ]; then echo "$TLS_PORT_A"; else echo "$TLS_PORT_A $TLS_PORT_B"; fi; }
firewall_rules() {   # firewall_rules <-I|-D> ; ACCEPT for the one address, DROP for everyone else
  local op="$1" port
  for port in $(ports_in_use); do
    if [ "$op" = "-I" ]; then
      # Order matters and loopback is not exempt: this host has a bare ACCEPT policy and no rules, so traffic to
      # 127.0.0.1 traverses INPUT like any other. Without the loopback ACCEPT first, the DROP below also blocks the
      # host's own health check - which is exactly how the first attempt failed.
      iptables -I INPUT 1 -p tcp --dport "$port" -m comment --comment "$RULE_TAG" -j DROP || return
      iptables -I INPUT 1 -p tcp --dport "$port" -s "$INGRESS_ALLOW_IP" -m comment --comment "$RULE_TAG" -j ACCEPT || return
      iptables -I INPUT 1 -i lo -p tcp --dport "$port" -m comment --comment "$RULE_TAG" -j ACCEPT || return
    else
      iptables -D INPUT -i lo -p tcp --dport "$port" -m comment --comment "$RULE_TAG" -j ACCEPT 2>/dev/null
      iptables -D INPUT -p tcp --dport "$port" -s "$INGRESS_ALLOW_IP" -m comment --comment "$RULE_TAG" -j ACCEPT 2>/dev/null
      iptables -D INPUT -p tcp --dport "$port" -m comment --comment "$RULE_TAG" -j DROP 2>/dev/null
    fi
  done
}
firewall_state() { iptables -S INPUT | grep -F -- "$RULE_TAG" | tr '\n' ';'; }

# Provenance before traffic: a run from an unidentifiable tree is not evidence (see
# provenance-guard.sh). This refuses rather than warns, and writes what it verified into the run.
. "$(dirname "$0")/provenance-guard.sh"

if [ "$MODE" = up ]; then
  : "${INGRESS_ALLOW_IP:?set INGRESS_ALLOW_IP to the ONE address allowed to reach the TLS ports}"
  [ ! -e "$STATE" ] || { echo "run state already exists; choose a fresh evidence directory" >&2; exit 2; }
  provenance_guard "$(cd .. && pwd)" "$EVIDENCE" || exit 2
  python3 - "$INGRESS_ALLOW_IP" "$PROJECT" "$TLS_PORT_A" "$TLS_PORT_B" "$INGRESS_UPSTREAM_MODE" <<'PY_VALIDATE'
import ipaddress,re,sys
ipaddress.IPv4Address(sys.argv[1])
assert re.fullmatch(r'[a-z0-9][a-z0-9_-]*',sys.argv[2]), 'invalid project'
assert all(1024 <= int(p) <= 65535 for p in sys.argv[3:5]), 'invalid port'
assert sys.argv[5] in ('balanced','split'), 'invalid upstream mode'
PY_VALIDATE
  [ "$?" = 0 ] || exit 2
  : > "$STATUS"
  python3 - "$STATE" "$PROJECT" "$TLS_PORT_A" "$TLS_PORT_B" "$INGRESS_UPSTREAM_MODE" "$INGRESS_ALLOW_IP" "$JOURNAL" "$CACHE_REDIS_MAXMEMORY" "$RULE_TAG" <<'PY_SAVE'
import json,sys
json.dump(dict(zip(('project','port_a','port_b','mode','allow_ip','journal','cache_memory','rule_tag'),sys.argv[2:])),open(sys.argv[1],'w'))
PY_SAVE
  [ "$?" = 0 ] || exit 2
  flock -n "$LOCK" true || { echo "TERMINAL ERROR rc=2 the host lock is held $(stamp)" | tee -a "$STATUS"; exit 2; }
  [ "$(docker ps --format '{{.Names}}' | grep -vcE '^corpus-')" = 0 ] || { echo "TERMINAL ERROR rc=2 containers are running $(stamp)" | tee -a "$STATUS"; exit 2; }
  say "INGRESS up: project $PROJECT, TLS :$TLS_PORT_A/:$TLS_PORT_B open to $INGRESS_ALLOW_IP only"
  say "candidate: $(cat ../source-commit.txt 2>/dev/null || echo unrecorded)"

  step INFRA
  compose up -d > "$EVIDENCE/infra-up.log" 2>&1 || { say "infra did not start"; exit 10; }
  for _ in $(seq 1 90); do
    docker exec "$PROJECT-postgres-1" pg_isready -U postgres > /dev/null 2>&1 \
      && docker exec "$PROJECT-redis-counter-1" redis-cli ping 2>/dev/null | grep -q PONG && break
    sleep 1
  done
  docker update --cpuset-cpus "$CPUS_PG" "$PROJECT-postgres-1" > /dev/null 2>&1
  docker update --cpuset-cpus "$CPUS_REDIS" "$PROJECT-redis-1" > /dev/null 2>&1
  docker update --cpuset-cpus "$CPUS_COUNTER_REDIS" "$PROJECT-redis-counter-1" > /dev/null 2>&1
  docker update --cpuset-cpus "$CPUS_WIREMOCK" "$PROJECT-wiremock-1" > /dev/null 2>&1

  step GATEWAYS
  env "${STORE_ENV[@]}" JOURNAL="$JOURNAL" OTEL_ENABLED="$OTEL_ENABLED" CPUS_A="$CPUS_A" CPUS_B="$CPUS_B" \
    ./run-gateways.sh > "$EVIDENCE/run-gateways.log" 2>&1 || { say "gateways did not start"; exit 12; }

  step SEED
  # Exactly the three admin calls SoakScenario makes, so the identity and registry are the soak's shape.
  admin=(-u loadadmin:loadpass123 -sS -H 'Content-Type: application/json')
  org=$(curl "${admin[@]}" -X POST http://localhost:8080/admin/organizations \
        -d "{\"name\":\"ingress-org-$(date +%s)\",\"max_budget\":10000}" | python3 -c 'import sys,json; print(json.load(sys.stdin)["id"])') \
    || { say "org creation failed"; exit 13; }
  keyjson=$(curl "${admin[@]}" -X POST "http://localhost:8080/admin/organizations/$org/keys" \
        -d '{"label":"ingress","kind":"service","budget_usd":5000,"rate_limit_rpm":1000000,"rate_limit_tpm":1000000000}')
  apikey=$(printf '%s' "$keyjson" | python3 -c 'import sys,json; print(json.load(sys.stdin)["key"])') \
    || { say "key issuance failed"; exit 13; }
  curl "${admin[@]}" -o /dev/null -w '%{http_code}\n' -X POST http://localhost:8080/admin/registry/models \
    -d '{"provider_name":"openai","model_id":"gpt-load","input_per1k":0.0002,"output_per1k":0.0006,"context_window":128000,"capabilities":{},"enabled":true}' \
    >> "$EVIDENCE/seed.log" 2>&1
  say "seeded org $org and one service key; model gpt-load registered"

  step TLS
  mkdir -p "$CERT_DIR"
  host_ip="$(curl -sS -m 10 https://api.ipify.org 2>/dev/null || hostname -I | awk '{print $1}')"
  openssl req -x509 -newkey rsa:2048 -nodes -days 2 \
    -keyout "$CERT_DIR/key.pem" -out "$CERT_DIR/cert.pem" -subj "/CN=$host_ip" \
    -addext "subjectAltName=IP:$host_ip" > "$EVIDENCE/tls-cert.log" 2>&1 || { say "certificate generation failed"; exit 14; }
  proxy_body() {
    echo "    location / { proxy_pass http://$1; proxy_http_version 1.1; proxy_set_header Connection \"\";"
    echo "                 proxy_buffering off; proxy_read_timeout 300s;"
    echo "                 proxy_set_header X-Forwarded-Proto https; proxy_set_header Host \$host; }"
  }
  tls_server() {  # tls_server <port> <upstream>
    echo "  server {"
    echo "    listen $host_ip:$1 ssl; http2 on;"
    echo "    ssl_certificate /tls/cert.pem; ssl_certificate_key /tls/key.pem;"
    echo "    ssl_protocols TLSv1.2 TLSv1.3;"
    proxy_body "$2"
    echo "  }"
  }
  if [ "$INGRESS_UPSTREAM_MODE" = balanced ]; then
    SERVER_BLOCKS="$(tls_server "$TLS_PORT_A" gw_both)"
  else
    SERVER_BLOCKS="$(tls_server "$TLS_PORT_A" gw_a)
$(tls_server "$TLS_PORT_B" gw_b)"
  fi
  cat > "$CERT_DIR/nginx.conf" <<NGINX
worker_processes auto;
events { worker_connections 4096; }
http {
  # Correlate failed transport with the selected replica without logging keys or bodies.
  log_format qualification escape=json '{"request_id":"\$http_x_request_id","status":\$status,"upstream":"\$upstream_addr","upstream_status":"\$upstream_status","request_time":\$request_time}';
  access_log /dev/stdout qualification;
  upstream gw_a { server 127.0.0.1:8080; keepalive 128; }
  upstream gw_b { server 127.0.0.1:8081; keepalive 128; }
  # Both replicas behind one listener, round-robin. keepalive is per-upstream, so this keeps the
  # same pooled-connection behaviour the split mode had, with one door instead of two.
  upstream gw_both { server 127.0.0.1:8080; server 127.0.0.1:8081; keepalive 256; }
  # Streaming must not be buffered: an SSE response held by the proxy would hide the gateway's own pacing and make
  # a slow reader look fast. proxy_buffering off is what an operator terminating TLS in front of SSE must set.
$SERVER_BLOCKS
}
NGINX
  # Install the allowlist BEFORE opening an IPv4 listener. No IPv6 wildcard listener.
  step FIREWALL
  firewall_rules -I || { say "firewall installation failed; no TLS listener started"; firewall_rules -D; exit 14; }
  say "firewall: $(firewall_state)"
  cleanup_failed_setup() {
    local rc=$?
    [ "$rc" -ne 0 ] || return 0
    if docker rm -f "$NGINX_NAME" > /dev/null 2>&1; then
      firewall_rules -D
      say "TERMINAL ERROR rc=$rc setup failed; stores retained"
    else
      # A failed stop does not establish that the listener is gone. Keep protection,
      # including when Docker itself is unavailable; the operator can inspect safely.
      say "TERMINAL ERROR rc=$rc setup failed; listener stop unconfirmed, firewall and stores retained"
    fi
  }
  trap cleanup_failed_setup EXIT
  docker rm -f "$NGINX_NAME" > /dev/null 2>&1
  docker run -d --name "$NGINX_NAME" --network host --cpuset-cpus "${CPUS_TLS:-0-2}" \
    -v "$CERT_DIR/nginx.conf:/etc/nginx/nginx.conf:ro" -v "$CERT_DIR:/tls:ro" \
    nginx:1.27-alpine > "$EVIDENCE/tls-nginx.log" 2>&1 || { say "nginx did not start"; exit 14; }
  sleep 2
  docker ps --format '{{.Names}}' | grep -qx "$NGINX_NAME" || { say "nginx exited: $(docker logs "$NGINX_NAME" 2>&1 | tail -3)"; exit 14; }

  curl --fail -sS -k -m 10 "https://$host_ip:$TLS_PORT_A/actuator/health" -o "$EVIDENCE/tls-health.json" \
    || { say "the TLS endpoint did not answer locally"; exit 14; }
  say "TLS endpoint healthy: $(head -c 120 "$EVIDENCE/tls-health.json")"

  cat > "$EVIDENCE/ingress.env" <<ENV
INGRESS_A=https://$host_ip:$TLS_PORT_A
INGRESS_B=$([ "$INGRESS_UPSTREAM_MODE" = balanced ] && echo "https://$host_ip:$TLS_PORT_A" || echo "https://$host_ip:$TLS_PORT_B")
INGRESS_UPSTREAM_MODE=$INGRESS_UPSTREAM_MODE
INGRESS_KEY=$apikey
INGRESS_MODEL=gpt-load
ENV
  step READY
  say "generator target written to $EVIDENCE/ingress.env"
  chmod 600 "$EVIDENCE/ingress.env"
  say "ingress.env contains a service key; transfer privately, do not publish"
  exit 0
fi

if [ "$MODE" = down ]; then
  say "INGRESS down"
  verdict_word=""; verdict_rc=""; verdict_reason=""
  set_verdict() { [ -n "$verdict_word" ] || { verdict_word="$1"; verdict_rc="$2"; verdict_reason="$3"; }; }
  if ! provenance_verify "$(cd .. && pwd)" "$EVIDENCE" > "$EVIDENCE/provenance-end.log" 2>&1; then
    set_verdict FAIL 21 "source provenance changed; cleanup and capture still required"
  fi
  # Stop the listener while its allowlist still protects it, THEN remove our tagged rules.
  # Retain runtime evidence before docker rm removes it. A capture failure cannot skip cleanup.
  docker logs "$NGINX_NAME" > "$EVIDENCE/tls-runtime.log" 2>&1 \
    || set_verdict ERROR 17 "TLS runtime log capture failed"
  if ! docker rm -f "$NGINX_NAME" > /dev/null 2>&1; then
    echo "TERMINAL ERROR rc=16 TLS listener could not be removed; firewall retained" | tee -a "$STATUS"
    exit 16
  fi
  if ! python3 ./ingress-verdict.py "$EVIDENCE" > "$EVIDENCE/traffic-verdict.log" 2>&1; then
    set_verdict FAIL 20 "ingress traffic gates failed or client evidence missing"
  fi
  [ -n "${INGRESS_ALLOW_IP:-}" ] && firewall_rules -D
  left="$(firewall_state)"
  say "firewall after removal: ${left:-none}"
  [ -z "$left" ] || set_verdict ERROR 16 "firewall rules remain: $left"
  # The gateways and the stores, then the evidence the reconciler reads - the same capture the soak takes.
  ./stop-gateways.sh >> "$EVIDENCE/run-gateways.log" 2>&1
  CAPTURE_RECEIPTS=off
  CAPTURE_JOURNALS="$([ "$JOURNAL" = on ] && echo required || echo off)"
  CAPTURE_COUNTER_KEYS=required
  export RECONCILE_EXPECTED_CALL_COST="${RECONCILE_EXPECTED_CALL_COST:-0.000035}"
  export RECONCILE_HEAP="${RECONCILE_HEAP:-4g}"
  # shellcheck disable=SC1091
  . ./evidence-capture.sh
  capture_evidence
  reconcile_evidence
  compose logs --no-color > "$EVIDENCE/infra.log" 2>&1 || true
  cp -a out "$EVIDENCE/out" 2>/dev/null || true
  problem=""
  if teardown_allowed; then
    compose down > "$EVIDENCE/infra-down.log" 2>&1 || problem="compose down failed;"
  else
    preserve_stores
  fi
  apply_evidence_verdict
  set_verdict PASS 0 "ingress run captured and reconciled"
  [ -z "$problem" ] || { verdict_word=ERROR; verdict_rc=15; verdict_reason="cleanup: $problem"; }
  echo "TERMINAL $verdict_word rc=$verdict_rc $verdict_reason $(stamp)" | tee -a "$STATUS"
  exit "$verdict_rc"
fi
echo "unknown mode $MODE" >&2; exit 2
