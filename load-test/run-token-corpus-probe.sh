#!/usr/bin/env bash
# TOKEN CORPUS (Step 4, Q09.09 code/JSON/non-Latin/long-history/near-window inputs; Q09.10 admission -> token counting
# -> window comparison) on the v1 exact-tokenizer profile, fixture provider only, one replica.
#
# token-corpus.py builds a deterministic corpus (code in five languages incl. tabs and minified JS, JSON pretty/minified/
# in-a-string/60 levels deep, CJK, Arabic, Devanagari, emoji ZWJ/flag/keycap sequences, combining marks, mixed script,
# a 60-turn history, a tool-call history with tool definitions, a near-window prompt, an over-window history). Its
# expected admission counts are FROZEN in token-corpus.expected.json, counted offline with jtokkit 1.1.0 (the gateway's
# own tokenizer library and version, TokenCorpusCount.java) through the gateway's formula (TokenEstimator.countWith);
# the probe refuses to start when the corpus no longer matches them. Nothing is downloaded.
#   measure   every under-window case once, WITHOUT max_tokens, to gpt-load-4k (window 4096) or gpt-load (8192): the
#             outbound cap is window - count (ContextFit.outputCap), so the gateway's own count is read from WireMock's
#             journal and compared EXACTLY with the frozen count. Also: 200, one provider request, text byte-identical at
#             the provider, one ledger row carrying the provider's (stub) usage and 0.000035.
#   boundary  built from the MEASURED count c of the near-window case, window 8192, rule prompt + max_tokens <= window:
#             max_tokens = 8192-c -> 200; 8192-c+1 -> 422 context_length_exceeded; 8192-c-1 -> 200; base + 5/6-token unit
#             messages to exactly 8191 capless -> 200 with derived cap 1; same with max_tokens 1 -> 200; max_tokens 2 ->
#             422; one more unit (8197, input alone over) -> 400 no_capable_model_allowed, X-Missing-Capability
#             context_window. The over-window history (10229) -> 400 no_capable_model_allowed.
#   refused   nothing reaches WireMock, no dispatch row, no charge, never a 5xx.
# Accounting: WireMock's count equals the 200s and the dispatch rows claiming a send; every 200 one ledger row; the key's
# budget counter in the counter Redis equals its ledger cost (run-shutdown-drill.sh budget_counter_micros).
# What this cannot establish: provider-exact counts (chat framing and the tool-definition term are the gateway's own
# estimates; the stub's usage is fixed at 25/50 and says nothing about the prompt).
# Usage: EVIDENCE=<empty dir> [PROBE_SUBNET=..] [PROBE_PROJECT=..] ./run-token-corpus-probe.sh   (S4_RUN_DIR: requests-actual)
set -Eeuo pipefail
umask 077   # evidence and transient files are private to the operator
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; HERE="$ROOT/load-test"
PROJECT="${PROBE_PROJECT:-pointsman-token-corpus}"
GATEWAY_PORT="${PROBE_GATEWAY_PORT:-28102}"; POSTGRES_PORT="${PROBE_POSTGRES_PORT:-25447}"
REDIS_PORT="${PROBE_REDIS_PORT:-26393}"; WIREMOCK_PORT="${PROBE_WIREMOCK_PORT:-28103}"
EVIDENCE="${EVIDENCE:?set EVIDENCE to an empty evidence directory}"
for c in docker curl jq python3; do command -v "$c" >/dev/null || { echo "missing $c" >&2; exit 2; }; done
[ ! -d "$EVIDENCE" ] || [ -z "$(ls -A "$EVIDENCE")" ] || { echo "evidence directory must be empty" >&2; exit 2; }
[ -z "$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT")" ] || { echo "project $PROJECT is occupied" >&2; exit 2; }
python3 "$HERE/token-corpus.py" verify-frozen >&2 || { echo "the corpus no longer matches token-corpus.expected.json - refreeze it (see TokenCorpusCount.java)" >&2; exit 2; }
mkdir -p "$EVIDENCE"; chmod 700 "$EVIDENCE"
ADMIN_USER=corpusadmin; ADMIN_PASSWORD="corpus-admin-$(head -c 12 /dev/urandom | od -An -tx1 | tr -d ' \n')"
V="$EVIDENCE/verdicts.tsv"; : > "$V"; KEYFILE="$(mktemp)"; chmod 600 "$KEYFILE"
stamp() { date -u +%FT%TZ; }
step() { echo "$1 $(stamp)" | tee -a "$EVIDENCE/status"; }
check() { local r=FAIL; [ "$2" = "$3" ] && r=PASS; printf '%s\t%s\texpected=%s\tactual=%s\n' "$r" "$1" "$2" "$3" | tee -a "$V"; }
SUBNET_OVERLAY=()
if [ -n "${PROBE_SUBNET:-}" ]; then
  printf 'networks:\n  default:\n    ipam:\n      config:\n        - subnet: %s\n' "$PROBE_SUBNET" > "$EVIDENCE/subnet.compose.yml"
  SUBNET_OVERLAY=(-f "$EVIDENCE/subnet.compose.yml")
fi
compose() {
  JOURNAL_GATEWAY_PORT="$GATEWAY_PORT" JOURNAL_POSTGRES_PORT="$POSTGRES_PORT" JOURNAL_REDIS_PORT="$REDIS_PORT" \
  JOURNAL_WIREMOCK_PORT="$WIREMOCK_PORT" JOURNAL_WIREMOCK_DIR="$HERE/wiremock" DRILL_MANIFEST=true \
  POINTSMAN_AUTH_PEPPER="corpus-pepper-not-a-secret-$PROJECT" POINTSMAN_KEY_ENVIRONMENT=test POSTGRES_PASSWORD=postgres \
  POINTSMAN_ADMIN_USERNAME="$ADMIN_USER" POINTSMAN_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  docker compose -p "$PROJECT" -f "$ROOT/docker/docker-compose.yml" -f "$HERE/journal-recovery.compose.yml" \
    -f "$ROOT/docker/docker-compose.v1.yml" -f "$HERE/v1-probe.compose.yml" "${SUBNET_OVERLAY[@]}" "$@"
}
finish() {
  local rc=$? n failed
  set +e +o pipefail   # the exit path must always publish its terminal line (run revoke-1 lost it to pipefail)
  compose logs --no-color --timestamps > "$EVIDENCE/compose-logs.txt" 2>&1
  local secret; secret="$(cat "$KEYFILE" 2>/dev/null)"
  grep -rlF -e "$ADMIN_PASSWORD" ${secret:+-e "$secret"} "$EVIDENCE" > "$EVIDENCE/secret-scan.txt" 2>/dev/null
  if [ -s "$EVIDENCE/secret-scan.txt" ]; then printf 'FAIL\tevidence.no_secret_in_evidence\texpected=0\tactual=%s\n' \
    "$(wc -l < "$EVIDENCE/secret-scan.txt" | tr -d ' ')" >> "$V"; fi
  rm -f "$KEYFILE" "$KEYFILE.json"
  n="$(cat "$EVIDENCE/clients.csv" 2>/dev/null | wc -l | tr -d ' ')"
  [ -n "${S4_RUN_DIR:-}" ] && echo "$n" > "$S4_RUN_DIR/requests-actual"
  echo "client requests sent: $n" >> "$EVIDENCE/facts.txt"
  failed="$(grep -c '^FAIL' "$V" 2>/dev/null)"; failed="${failed:-0}"
  if [ "$rc" = 0 ] && [ "$failed" = 0 ]; then echo "TERMINAL PASS $(grep -c '^PASS' "$V") checks $(stamp)" | tee -a "$EVIDENCE/status"
  else echo "TERMINAL FAIL rc=$rc failed_checks=$failed $(stamp)" | tee -a "$EVIDENCE/status"; [ "$rc" != 0 ] || rc=1; fi
  compose stop -t 30 > "$EVIDENCE/stop.log" 2>&1   # stopped, never removed: the caller removes after sealing
  exit "$rc"
}
trap finish EXIT
wait_ready() { for _ in $(seq 1 150); do curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/health/readiness" 2>/dev/null | grep -q '"status":"UP"' && return 0; sleep 2; done; return 1; }
admin() {   # admin METHOD PATH OUTFILE [BODY] -> prints the HTTP status
  local st; st="$(curl -sS -o "$3" -w '%{http_code}' -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' \
    -X "$1" ${4:+--data "$4"} "http://127.0.0.1:$GATEWAY_PORT$2" 2>/dev/null)" || true
  case "$st" in [0-9][0-9][0-9]) echo "$st";; *) echo 000;; esac
}
two() { case "$1" in 2??) echo 2xx;; *) echo "$1";; esac; }
psql_db() { compose exec -T postgres psql -U postgres -d pointsman -qAt -v ON_ERROR_STOP=1 "$@"; }

step SETUP
{ echo "started=$(stamp)"; echo "source=$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"
  echo "corpus sha256 of the frozen expectation: $(sha256sum "$HERE/token-corpus.expected.json" 2>/dev/null | cut -c1-64)"
  echo "subnet ${PROBE_SUBNET:-docker-assigned}"; } > "$EVIDENCE/facts.txt"
compose up --detach --build gateway wiremock > "$EVIDENCE/compose-up.log" 2>&1
wait_ready || { echo "gateway never ready" >&2; exit 3; }
docker inspect -f '{{.Name}} {{.Image}} {{.Config.Image}}' $(compose ps -q) > "$EVIDENCE/container-images.txt"
for m in "gpt-load 8192" "gpt-load-4k 4096"; do
  set -- $m
  st="$(admin POST /admin/registry/models "$EVIDENCE/model-$1.json" "$(jq -nc --arg m "$1" --argjson w "$2" \
    '{provider_name:"openai",model_id:$m,input_per1k:0.0002,output_per1k:0.0006,context_window:$w,capabilities:{token_encoding:"cl100k_base",features:["tools"]},enabled:true}')")"
  check "setup.model_$1_created" 2xx "$(two "$st")"
done
admin POST /admin/organizations "$EVIDENCE/org.json" "{\"name\":\"token-corpus-$(date -u +%s)\",\"max_budget\":100}" > /dev/null
ORG="$(jq -er .id "$EVIDENCE/org.json")"
admin POST "/admin/organizations/$ORG/keys" "$KEYFILE.json" \
  '{"label":"corpus","kind":"service","budget_usd":50,"rate_limit_rpm":100000,"rate_limit_tpm":100000000,"allowed_models":["gpt-load","gpt-load-4k"]}' > /dev/null
KEY_ID="$(jq -er .id "$KEYFILE.json")"   # the issue response holds the key: kept outside the evidence, removed at exit
jq -er .key "$KEYFILE.json" > "$KEYFILE"; jq 'del(.key)' "$KEYFILE.json" > "$EVIDENCE/key.redacted.json"; rm -f "$KEYFILE.json"
echo "key $KEY_ID" >> "$EVIDENCE/facts.txt"
curl -fsS -X DELETE "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests" > /dev/null   # WireMock 3: DELETE resets the journal

step CORPUS
python3 "$HERE/token-corpus.py" run "http://127.0.0.1:$GATEWAY_PORT" "http://127.0.0.1:$WIREMOCK_PORT" "$KEYFILE" "$EVIDENCE" \
  > "$EVIDENCE/run.out" 2>&1 || echo "run exited $?" >> "$EVIDENCE/run.out"
step ACCOUNTING
sleep 5   # settlement and the journal applier are asynchronous to the response
psql_db -c "\copy (select client_request_id, request_id, api_key_id, status, origin, usage_provenance, cost_usd, prompt_tokens, completion_tokens from usage_events where api_key_id = '$KEY_ID') to stdout with csv header" > "$EVIDENCE/usage-events.csv"
psql_db -c "\copy (select dispatch_id, request_id, api_key_id, model, outcome, http_status from provider_dispatches where api_key_id = '$KEY_ID') to stdout with csv header" > "$EVIDENCE/provider-dispatches.csv"
curl -fsS -H 'Content-Type: application/json' --data '{"method":"POST","urlPath":"/v1/chat/completions"}' \
  "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" | jq -er .count > "$EVIDENCE/provider-count.txt"
python3 "$HERE/token-corpus.py" judge "http://127.0.0.1:$WIREMOCK_PORT" "$EVIDENCE" | tee -a "$V"
check accounting.provider_count_equals_journal "$(cat "$EVIDENCE/provider-count.txt")" "$(( $(wc -l < "$EVIDENCE/provider-journal.csv") - 1 ))"
ledger="$(python3 - "$EVIDENCE/usage-events.csv" <<'PY'
import csv, sys
from decimal import Decimal
print(int(sum(Decimal(r["cost_usd"] or "0") for r in csv.DictReader(open(sys.argv[1]))) * 1000000))
PY
)"
rule="$(psql_db -c "select id from limit_rules where amount = 'COST' and action = 'BLOCK' and applies_when::jsonb ->> 'credential' = '$KEY_ID' and count_by::jsonb = '[\"credential\"]'::jsonb and window_kind = 'CALENDAR' and window_unit = 'MONTH' and window_count = 1 and anchor_zone = 'UTC'" | head -1)"
sum=0; bad=""; [ -n "$rule" ] || bad="no-rule"
# :applied: dedupe sets and :rsv: reservation records share the prefix and are not counters (run-shutdown-drill.sh)
for key in $(compose exec -T redis-counter redis-cli --scan --pattern "*:limitrule:$rule:credential=$KEY_ID:*" 2>/dev/null | tr -d '\r' | grep -v ':applied:' | grep -v ':rsv:' || true); do
  v="$(compose exec -T redis-counter redis-cli get "$key" 2>/dev/null | tr -d '\r')"
  case "$v" in ''|*[!0-9-]*) bad="non-integer:$key";; *) sum=$(( sum + v ));; esac
done
check accounting.counter_equals_ledger_micros "$ledger" "${bad:-$sum}"
step DONE
