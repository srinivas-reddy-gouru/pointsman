#!/usr/bin/env bash
# SEMANTIC-TIER TENANT ISOLATION (Step 4, Q10.04; batch 55, review 54 recommendation 1) on a disposable v1-profile stack
# (MiniLM embedder, L2 TTL 1 h, semantic tier required) with the journal drill's fake provider. semantic-isolation-probe.py
# drives the ordered sequence and judges the client side; this driver mints the per-dispatch answer canary, captures the
# ledger and dispatch rows while the stack runs, and judges billing: tenant B's first paraphrase is ONE charged ledger
# row with ONE dispatch, every cache hit is a zero-cost row with no dispatch.
# Loopback ports only. Stopped, never removed, at the end: the caller removes it after sealing.
# Usage: EVIDENCE=<empty dir> [PROBE_SUBNET=..] [PROBE_PROJECT=..] ./run-semantic-isolation-probe.sh  (S4_RUN_DIR: requests-actual)
set -Eeuo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; HERE="$ROOT/load-test"
PROJECT="${PROBE_PROJECT:-pointsman-semantic-isolation}"
GATEWAY_PORT="${PROBE_GATEWAY_PORT:-28102}"; POSTGRES_PORT="${PROBE_POSTGRES_PORT:-25447}"
REDIS_PORT="${PROBE_REDIS_PORT:-26393}"; WIREMOCK_PORT="${PROBE_WIREMOCK_PORT:-28103}"
EVIDENCE="${EVIDENCE:?set EVIDENCE to an empty evidence directory}"
ADMIN_USER=siadmin; ADMIN_PASSWORD="si-admin-$(head -c 12 /dev/urandom | od -An -tx1 | tr -d ' \n')"
RUN="si$(date -u +%s)"; CALL_COST="0.000035"
for c in docker curl jq python3; do command -v "$c" >/dev/null || { echo "missing $c" >&2; exit 2; }; done
[ ! -d "$EVIDENCE" ] || [ -z "$(ls -A "$EVIDENCE")" ] || { echo "evidence directory must be empty" >&2; exit 2; }
[ -z "$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT")" ] || { echo "project $PROJECT is occupied" >&2; exit 2; }
mkdir -p "$EVIDENCE"; chmod 700 "$EVIDENCE"; V="$EVIDENCE/verdicts.tsv"; : > "$V"
SUBNET_OVERLAY=()
if [ -n "${PROBE_SUBNET:-}" ]; then
  printf 'networks:\n  default:\n    ipam:\n      config:\n        - subnet: %s\n' "$PROBE_SUBNET" > "$EVIDENCE/subnet.compose.yml"
  SUBNET_OVERLAY=(-f "$EVIDENCE/subnet.compose.yml")
fi
compose() {
  JOURNAL_GATEWAY_PORT="$GATEWAY_PORT" JOURNAL_POSTGRES_PORT="$POSTGRES_PORT" JOURNAL_REDIS_PORT="$REDIS_PORT" \
  JOURNAL_WIREMOCK_PORT="$WIREMOCK_PORT" JOURNAL_WIREMOCK_DIR="$HERE/wiremock" DRILL_MANIFEST=true \
  POINTSMAN_AUTH_PEPPER="si-pepper-not-a-secret-$PROJECT" POINTSMAN_KEY_ENVIRONMENT=test POSTGRES_PASSWORD=postgres \
  POINTSMAN_ADMIN_USERNAME="$ADMIN_USER" POINTSMAN_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  docker compose -p "$PROJECT" -f "$ROOT/docker/docker-compose.yml" -f "$HERE/journal-recovery.compose.yml" \
    -f "$ROOT/docker/docker-compose.v1.yml" -f "$HERE/v1-probe.compose.yml" "${SUBNET_OVERLAY[@]}" "$@"
}
check() { local r=FAIL; [ "$2" = "$3" ] && r=PASS; printf '%s\t%s\texpected=%s\tactual=%s\n' "$r" "$1" "$2" "$3" | tee -a "$V"; }
finish() {
  local rc=$? failed
  set +e +o pipefail
  [ -n "${S4_RUN_DIR:-}" ] && cat "$EVIDENCE/requests-sent" > "$S4_RUN_DIR/requests-actual" 2>/dev/null
  compose logs --no-color --timestamps > "$EVIDENCE/compose-logs.txt" 2>&1
  failed="$(grep -c '^FAIL' "$V" 2>/dev/null)"; failed="${failed:-0}"
  if [ "$rc" = 0 ] && [ "$failed" = 0 ]; then echo "TERMINAL PASS $(grep -c '^PASS' "$V") checks $(date -u +%FT%TZ)" >> "$EVIDENCE/status"
  else echo "TERMINAL FAIL rc=$rc failed_checks=$failed $(date -u +%FT%TZ)" >> "$EVIDENCE/status"; [ "$rc" != 0 ] || rc=1; fi
  compose stop -t 30 > "$EVIDENCE/stop.log" 2>&1
  exit "$rc"
}
trap finish EXIT
psql_db() { compose exec -T postgres psql -U postgres -d pointsman -qAt -v ON_ERROR_STOP=1 "$@"; }
echo "SETUP $(date -u +%FT%TZ) source=$(git -C "$ROOT" rev-parse HEAD) run=$RUN" >> "$EVIDENCE/status"
compose up --detach --build gateway wiremock > "$EVIDENCE/compose-up.log" 2>&1
ready=no; for _ in $(seq 1 150); do curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/health/readiness" 2>/dev/null | grep -q '"status":"UP"' && { ready=yes; break; }; sleep 2; done
check setup.gateway_ready yes "$ready"
docker inspect -f '{{.Name}} {{.Image}} {{.Config.Image}}' $(compose ps -q) > "$EVIDENCE/container-images.txt"
docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$(compose ps -q gateway)" | grep -E '^POINTSMAN_CACHE' | sort > "$EVIDENCE/cache-env.txt"
check config.embedder_minilm minilm "$(awk -F= '$1 == "POINTSMAN_CACHE_EMBEDDER" {print $2}' "$EVIDENCE/cache-env.txt")"
check config.semantic_required true "$(awk -F= '$1 == "POINTSMAN_CACHE_REQUIRE_SEMANTIC" {print $2}' "$EVIDENCE/cache-env.txt")"
curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' "http://127.0.0.1:$GATEWAY_PORT/admin/registry/models" \
  --data '{"provider_name":"openai","model_id":"gpt-load","input_per1k":0.0002,"output_per1k":0.0006,"context_window":128000,"capabilities":{"token_encoding":"cl100k_base"},"enabled":true}' > "$EVIDENCE/model.json"
# the per-dispatch answer canary: ANSWER-<16 random alphanumerics>, the fixture's usage (25/50) unchanged
python3 - "SEMISO-$RUN" > "$EVIDENCE/canary-stub.json" <<'PYS'
import json, sys
answer = {"id": "chatcmpl-si", "object": "chat.completion", "created": 1700000000, "model": "gpt-load",
          "choices": [{"index": 0, "message": {"role": "assistant",
                       "content": "ANSWER-{{randomValue length=16 type='ALPHANUMERIC'}} boiling point answer"},
                       "finish_reason": "stop"}],
          "usage": {"prompt_tokens": 25, "completion_tokens": 50, "total_tokens": 75}}
print(json.dumps({"priority": 1, "request": {"method": "POST", "urlPath": "/v1/chat/completions",
                                             "bodyPatterns": [{"contains": sys.argv[1]}]},
                  "response": {"status": 200, "headers": {"Content-Type": "application/json"},
                               "transformers": ["response-template"], "body": json.dumps(answer)}}))
PYS
curl -fsS -H 'Content-Type: application/json' --data "@$EVIDENCE/canary-stub.json" "http://127.0.0.1:$WIREMOCK_PORT/__admin/mappings" > /dev/null
# the stub's positive control: two direct calls mint two different canaries
c1="$(curl -fsS -H 'Content-Type: application/json' --data "{\"messages\":[{\"role\":\"user\",\"content\":\"SEMISO-$RUN control\"}]}" "http://127.0.0.1:$WIREMOCK_PORT/v1/chat/completions" | jq -r '.choices[0].message.content')"
c2="$(curl -fsS -H 'Content-Type: application/json' --data "{\"messages\":[{\"role\":\"user\",\"content\":\"SEMISO-$RUN control\"}]}" "http://127.0.0.1:$WIREMOCK_PORT/v1/chat/completions" | jq -r '.choices[0].message.content')"
check fixture.canary_minted_per_dispatch yes "$(case "$c1" in ANSWER-????????????????*) [ "$c1" != "$c2" ] && echo yes || echo no;; *) echo "no:$c1";; esac)"
curl -fsS -X DELETE "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests" > /dev/null
echo "PROBE $(date -u +%FT%TZ)" >> "$EVIDENCE/status"
rc=0
python3 "$HERE/semantic-isolation-probe.py" "http://127.0.0.1:$GATEWAY_PORT" "http://127.0.0.1:$WIREMOCK_PORT" "$EVIDENCE" \
  "$ADMIN_USER" "$ADMIN_PASSWORD" "$RUN" -- docker exec "$(compose ps -q redis-stack)" redis-cli > "$EVIDENCE/probe.out" 2>&1 || rc=$?
check probe.client_side_exit 0 "$rc"
sleep 5   # settlement is asynchronous to the response
KA_ID="$(jq -r .key_a_id "$EVIDENCE/fixture.json")"; KB_ID="$(jq -r .key_b_id "$EVIDENCE/fixture.json")"
psql_db -c "\copy (select client_request_id, request_id, api_key_id, status, cache_hit, cost_usd, attempt_id from usage_events where api_key_id in ('$KA_ID','$KB_ID')) to stdout with csv header" > "$EVIDENCE/usage-events.csv"
psql_db -c "\copy (select d.dispatch_id, d.request_id, d.outcome from provider_dispatches d join usage_events u on u.request_id = d.request_id where u.api_key_id in ('$KA_ID','$KB_ID')) to stdout with csv header" > "$EVIDENCE/provider-dispatches.csv"
curl -fsS "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests?limit=1000" > "$EVIDENCE/provider-receipts.json"
python3 - "$EVIDENCE" "$CALL_COST" <<'PY' | tee -a "$V"
import csv, json, sys
from decimal import Decimal
ev, cost = sys.argv[1], Decimal(sys.argv[2])
clients = [json.loads(l) for l in open(ev + "/client-requests.jsonl")]
usage = {}
for u in csv.DictReader(open(ev + "/usage-events.csv")):
    usage.setdefault(u["client_request_id"], []).append(u)
disp = {}
for d in csv.DictReader(open(ev + "/provider-dispatches.csv")):
    disp.setdefault(d["request_id"], []).append(d)
def check(name, exp, act):
    print("%s\t%s\texpected=%s\tactual=%s" % ("PASS" if exp == act else "FAIL", name, exp, act))
check("billing.one_ledger_row_per_client_request", 0, sum(len(usage.get(c["id"], [])) != 1 for c in clients))
for c in clients:
    rows = usage.get(c["id"], [])
    if len(rows) != 1:
        continue
    r = rows[0]
    ds = disp.get(r["request_id"], [])
    charged = Decimal(r["cost_usd"] or "0")
    if c["x_cache"] == "MISS":
        check("billing.%s_miss_charged_one_call_with_one_dispatch" % c["label"], ["one_call", 1, "f"],
              ["one_call" if charged == cost else str(charged), len(ds), r["cache_hit"]])
    else:
        check("billing.%s_hit_free_and_not_dispatched" % c["label"], ["free", 0, "t"],
              ["free" if charged == 0 else str(charged), len(ds), r["cache_hit"]])
receipts = json.load(open(ev + "/provider-receipts.json"))
check("billing.provider_receipts_equal_misses", sum(c["x_cache"] == "MISS" for c in clients), len(receipts.get("requests", [])))
PY
exit "$rc"
