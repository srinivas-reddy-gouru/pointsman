#!/usr/bin/env bash
# PROVIDER CREDENTIAL DELETED MID-FLIGHT (Step 4, Q04.13-.15 sub-check) on the v1 release profile, one replica.
#
# The OUTBOUND provider credential (a pool member, docs/explanation/provider-credential-pools.md), not a virtual key.
# Code-backed providers cannot hold a pool (RegistryProviderCredentialAdminService.requirePoolable), so the pool lives on
# a probe-owned openai_compatible provider row `credpool` pointing at the same WireMock. Its PRIMARY reference names an
# env var that is never set (env:PROBE_POOL_PRIMARY_UNSET), so the only live members are the two siblings the probe
# creates: A (env:PROBE_POOL_KEY_A) and B (env:PROBE_POOL_KEY_B), random per run, injected by a probe-owned compose
# overlay written into the evidence directory. WireMock journals the Authorization header; the probe compares a 12-hex
# sha256 prefix of it, never the value, and stores only a redacted projection of the journal.
#
# Two keys: POOL (allowed_models [gpt-pool], so no fallback rung can leave the pool provider) and CONTROL (allowed_models
# [gpt-load] on the code-backed openai provider, an unaffected positive control that runs in every phase).
#   before   20 pool requests: round-robin over A and B, both must be seen (the hash detection's positive control).
#   during   two slow requests (WireMock fixedDelay 8000 ms) dispatched back to back with no other pool traffic between
#            their selections, so one is on A and one on B (round-robin cursor per deployment); while both are in flight
#            A is DELETEd. The in-flight request on A must finish 200 (the client drains, as rotation documents) with
#            exactly one ledger row and one dispatch attributed to A. Then 10 pool requests: none may reach A.
#   after    20 pool requests: all on B, all 200.
#   cool     (batch 55, review 54 F3) one marked request is answered 429 Retry-After 20 by WireMock on B, the only live
#            key, so B cools; then N_COOL requests inside the window: the pool has NO usable key, and none may reach the
#            provider (no default or cooling key substituted), each gets 503 all_allowed_models_unavailable with no
#            dispatch row and no charge, and the router counts each refusal (gateway_routing_credential_pool_unavailable).
#            After the window B serves again. This probe's primary never resolves, so an adapter fallback would refuse
#            too; the discriminating facts are the absent NOT_SENT dispatch rows and the router's own counter.
#   refuse   DELETE B while the provider is enabled: 409 (refuseIfItEmptiesThePool), B keeps serving (3 requests).
#            Then the operator path the refusal names: disable the provider, delete B (204), re-enable it. The pool now
#            has no live member, the attempt's client cannot be built (the primary's env var is unset) and the ladder has
#            no other model in the key's allow set: 503 all_allowed_models_unavailable
#            (AllModelsUnavailableException.exhausted), nothing reaches WireMock, nothing is charged.
# Accounting: WireMock's own count equals the dispatch rows that claim a send and the client 200s; per credential, the
# journal's A/B counts equal the dispatch rows attributed to A/B; every 200 has one ledger row at 0.000035; each key's
# budget counter in the counter Redis equals its ledger cost (run-shutdown-drill.sh budget_counter_micros).
# Usage: EVIDENCE=<empty dir> [PROBE_SUBNET=..] [PROBE_PROJECT=..] ./run-credential-lifecycle-probe.sh
#        (S4_RUN_DIR: requests-actual)
set -Eeuo pipefail
umask 077   # evidence and transient files are private to the operator
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; HERE="$ROOT/load-test"
PROJECT="${PROBE_PROJECT:-pointsman-credential-probe}"
GATEWAY_PORT="${PROBE_GATEWAY_PORT:-28100}"; POSTGRES_PORT="${PROBE_POSTGRES_PORT:-25446}"
REDIS_PORT="${PROBE_REDIS_PORT:-26392}"; WIREMOCK_PORT="${PROBE_WIREMOCK_PORT:-28101}"
N_BEFORE=20; N_DURING=10; N_AFTER=20; N_POST409=3; N_REFUSED=5; N_CTL=5; SLOW_MS=8000; N_COOL=5; N_COOLED=3; COOL_S=20
EVIDENCE="${EVIDENCE:?set EVIDENCE to an empty evidence directory}"
for c in docker curl jq python3 sha256sum; do command -v "$c" >/dev/null || { echo "missing $c" >&2; exit 2; }; done
[ ! -d "$EVIDENCE" ] || [ -z "$(ls -A "$EVIDENCE")" ] || { echo "evidence directory must be empty" >&2; exit 2; }
[ -z "$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT")" ] || { echo "project $PROJECT is occupied" >&2; exit 2; }
mkdir -p "$EVIDENCE/clients"; chmod 700 "$EVIDENCE"
SECRETS_DIR="$(mktemp -d)"; chmod 700 "$SECRETS_DIR"   # issue responses carry the virtual keys: never in the evidence
rand() { head -c 12 /dev/urandom | od -An -tx1 | tr -d ' \n'; }
ADMIN_USER=credadmin; ADMIN_PASSWORD="cred-admin-$(rand)"
export PROBE_POOL_KEY_A="probe-pool-a-$(rand)" PROBE_POOL_KEY_B="probe-pool-b-$(rand)"
CTL_SECRET=sk-journal-recovery-dummy   # OPENAI_API_KEY of journal-recovery.compose.yml: the control's outbound key
RUN="cp$(date -u +%s)"; SLOWMARK="SLOWMARK-$RUN"; COOLMARK="COOLMARK-$RUN"; CALL_COST="0.000035"
V="$EVIDENCE/verdicts.tsv"; : > "$V"
stamp() { date -u +%FT%TZ; }
step() { echo "$1 $(stamp)" | tee -a "$EVIDENCE/status"; }
check() { local r=FAIL; [ "$2" = "$3" ] && r=PASS; printf '%s\t%s\texpected=%s\tactual=%s\n' "$r" "$1" "$2" "$3" | tee -a "$V"; }
observed() { printf 'OBSERVED\t%s\t%s\n' "$1" "$2" | tee -a "$V"; }
hash12() { printf '%s' "Bearer $1" | sha256sum | cut -c1-12; }
SUBNET_OVERLAY=()
if [ -n "${PROBE_SUBNET:-}" ]; then
  printf 'networks:\n  default:\n    ipam:\n      config:\n        - subnet: %s\n' "$PROBE_SUBNET" > "$EVIDENCE/subnet.compose.yml"
  SUBNET_OVERLAY=(-f "$EVIDENCE/subnet.compose.yml")
fi
# The two sibling credentials' env vars. The file names them; the VALUES come from this shell at `compose up` and are
# never written to disk. PROBE_POOL_PRIMARY_UNSET is deliberately absent.
printf 'services:\n  gateway:\n    environment:\n      PROBE_POOL_KEY_A: ${PROBE_POOL_KEY_A:?}\n      PROBE_POOL_KEY_B: ${PROBE_POOL_KEY_B:?}\n' \
  > "$EVIDENCE/credentials.compose.yml"
compose() {
  JOURNAL_GATEWAY_PORT="$GATEWAY_PORT" JOURNAL_POSTGRES_PORT="$POSTGRES_PORT" JOURNAL_REDIS_PORT="$REDIS_PORT" \
  JOURNAL_WIREMOCK_PORT="$WIREMOCK_PORT" JOURNAL_WIREMOCK_DIR="$HERE/wiremock" DRILL_MANIFEST=true \
  POINTSMAN_AUTH_PEPPER="cred-pepper-not-a-secret-$PROJECT" POINTSMAN_KEY_ENVIRONMENT=test POSTGRES_PASSWORD=postgres \
  POINTSMAN_ADMIN_USERNAME="$ADMIN_USER" POINTSMAN_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  docker compose -p "$PROJECT" -f "$ROOT/docker/docker-compose.yml" -f "$HERE/journal-recovery.compose.yml" \
    -f "$ROOT/docker/docker-compose.v1.yml" -f "$HERE/v1-probe.compose.yml" -f "$EVIDENCE/credentials.compose.yml" \
    "${SUBNET_OVERLAY[@]}" "$@"
}
finish() {
  local rc=$? n failed
  set +e +o pipefail   # the exit path must always publish its terminal line (run revoke-1 lost it to pipefail)
  rm -rf "$SECRETS_DIR"
  n="$(cat "$EVIDENCE"/clients/*.csv 2>/dev/null | wc -l | tr -d ' ')"
  [ -n "${S4_RUN_DIR:-}" ] && echo "$n" > "$S4_RUN_DIR/requests-actual"
  echo "client requests sent: $n" >> "$EVIDENCE/facts.txt"
  compose logs --no-color --timestamps > "$EVIDENCE/compose-logs.txt" 2>&1
  # nothing secret may stay in evidence: the virtual keys are deleted at issue, the pool values never written
  grep -rlF -e "$PROBE_POOL_KEY_A" -e "$PROBE_POOL_KEY_B" -e "$ADMIN_PASSWORD" -e "${KP:-unset-key}" -e "${KC:-unset-key}" "$EVIDENCE" > "$EVIDENCE/secret-scan.txt" 2>/dev/null
  if [ -s "$EVIDENCE/secret-scan.txt" ]; then printf 'FAIL\tevidence.no_secret_in_evidence\texpected=0\tactual=%s\n' \
    "$(wc -l < "$EVIDENCE/secret-scan.txt" | tr -d ' ')" >> "$V"; fi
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
now_ms() { date +%s%3N; }
wm() { curl -fsS -H 'Content-Type: application/json' "$@"; }
LAST_STATUS=000
req() {   # req <stream> <phase> <key> <model> <client id> [marker] -> one line in clients/<stream>.csv
  local stream="$1" phase="$2" key="$3" model="$4" id="$5" marker="${6:-}" s e st code gid hdr body
  hdr="$EVIDENCE/clients/hdr-$id"; body="$EVIDENCE/clients/body-$id"
  s=$(now_ms)
  st="$(curl -sS -m 40 -w '%{http_code}' -D "$hdr" -o "$body" -H "Authorization: Bearer $key" \
    -H 'Content-Type: application/json' -H 'X-Cache-Control: no-cache' -H "X-Request-ID: $id" \
    --data "$(jq -nc --arg m "$model" --arg c "credential probe $id $marker" '{model:$m,messages:[{role:"user",content:$c}],max_tokens:16}')" \
    "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" 2>/dev/null)" || true
  case "$st" in [0-9][0-9][0-9]) ;; *) st=000;; esac
  e=$(now_ms)
  code="$(jq -r '.error.code // empty' "$body" 2>/dev/null || true)"
  gid="$({ tr -d '\r' < "$hdr" 2>/dev/null || true; } | awk -F': ' 'tolower($1) == "x-pointsman-request-id" {v = $2} END {print v}')"
  echo "$phase,$id,$model,$s,$e,$st,${code:-none},${gid:-none}" >> "$EVIDENCE/clients/$stream.csv"
  rm -f "$hdr"; [ "$st" != 200 ] || rm -f "$body"
  LAST_STATUS="$st"
}
warm() {   # the first request on a new budget tag may get the documented transient 503 budget_recovering (D3-4)
  local i; for i in $(seq 1 10); do req "warm-$1" warm "$2" "$3" "cp-warm-$1-$i"; [ "$LAST_STATUS" = 200 ] && return 0; sleep 1; done
}
ctl() { local i; for i in $(seq 1 "$N_CTL"); do req ctl "$1" "$KC" gpt-load "cp-ctl-$1-$i"; done; }
pool() { local i; for i in $(seq 1 "$2"); do req pool "$1" "$KP" gpt-pool "cp-$1-$i"; done; }
slow_seen() {   # WireMock journals a request when it arrives, before a fixedDelay answer is sent
  local body n; body="$(jq -nc --arg c "$1 " '{method:"POST",urlPath:"/v1/chat/completions",bodyPatterns:[{contains:$c}]}')"
  n="$(wm --data "$body" "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" 2>/dev/null | jq -r '.count // 0' 2>/dev/null)" || n=0
  [ "${n:-0}" -ge 1 ] 2>/dev/null
}
wait_slow() { local i; for i in $(seq 1 25); do slow_seen "$1" && { echo seen; return 0; }; sleep 0.2; done; echo not-seen; }
provider_body() { jq -nc --arg n credpool --argjson en "$1" \
  '{name:$n,adapter_type:"openai_compatible",base_url:"http://wiremock:8080",credential_ref:"env:PROBE_POOL_PRIMARY_UNSET",timeout_ms:30000,enabled:$en}'; }

step SETUP
{ echo "started=$(stamp)"; echo "source=$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"; echo "run=$RUN"
  echo "phases: before $N_BEFORE, slow 2 x ${SLOW_MS}ms, during $N_DURING, after $N_AFTER, post-409 $N_POST409, refused $N_REFUSED; control $N_CTL per phase x4; subnet ${PROBE_SUBNET:-docker-assigned}"
  echo "auth hash prefixes (sha256 of the Authorization header, 12 hex): A=$(hash12 "$PROBE_POOL_KEY_A") B=$(hash12 "$PROBE_POOL_KEY_B") control=$(hash12 "$CTL_SECRET")"; } > "$EVIDENCE/facts.txt"
compose up --detach --build gateway wiremock > "$EVIDENCE/compose-up.log" 2>&1
wait_ready || { echo "gateway never ready" >&2; exit 3; }
docker inspect -f '{{.Name}} {{.Image}} {{.Config.Image}}' $(compose ps -q) > "$EVIDENCE/container-images.txt"

st="$(admin POST /admin/registry/providers "$EVIDENCE/provider.json" "$(provider_body true)")"
check setup.pool_provider_created 2xx "$(two "$st")"
PID="$(jq -er .id "$EVIDENCE/provider.json")"
check setup.primary_reference_does_not_resolve false "$(jq -r .credential_resolves "$EVIDENCE/provider.json")"
st="$(admin POST "/admin/registry/providers/$PID/credentials" "$EVIDENCE/credential-a.json" '{"label":"key-a","credential_ref":"env:PROBE_POOL_KEY_A"}')"
check setup.credential_a_created 201 "$st"
st="$(admin POST "/admin/registry/providers/$PID/credentials" "$EVIDENCE/credential-b.json" '{"label":"key-b","credential_ref":"env:PROBE_POOL_KEY_B"}')"
check setup.credential_b_created 201 "$st"
A_ID="$(jq -er .id "$EVIDENCE/credential-a.json")"; B_ID="$(jq -er .id "$EVIDENCE/credential-b.json")"
check setup.credential_a_resolves true "$(jq -r .credential_resolves "$EVIDENCE/credential-a.json")"
check setup.credential_b_resolves true "$(jq -r .credential_resolves "$EVIDENCE/credential-b.json")"
for m in "credpool gpt-pool" "openai gpt-load"; do
  set -- $m
  st="$(admin POST /admin/registry/models "$EVIDENCE/model-$2.json" "$(jq -nc --arg p "$1" --arg m "$2" \
    '{provider_name:$p,model_id:$m,input_per1k:0.0002,output_per1k:0.0006,context_window:128000,capabilities:{token_encoding:"cl100k_base"},enabled:true}')")"
  check "setup.model_$2_created" 2xx "$(two "$st")"
done
admin POST /admin/organizations "$EVIDENCE/org.json" "{\"name\":\"credential-probe-$RUN\",\"max_budget\":100}" > /dev/null
ORG="$(jq -er .id "$EVIDENCE/org.json")"
admin POST "/admin/organizations/$ORG/keys" "$SECRETS_DIR/key-pool.json" \
  '{"label":"pool","kind":"service","budget_usd":50,"rate_limit_rpm":100000,"rate_limit_tpm":100000000,"allowed_models":["gpt-pool"]}' > /dev/null
admin POST "/admin/organizations/$ORG/keys" "$SECRETS_DIR/key-control.json" \
  '{"label":"control","kind":"service","budget_usd":50,"rate_limit_rpm":100000,"rate_limit_tpm":100000000,"allowed_models":["gpt-load"]}' > /dev/null
KP="$(jq -er .key "$SECRETS_DIR/key-pool.json")"; KP_ID="$(jq -er .id "$SECRETS_DIR/key-pool.json")"
KC="$(jq -er .key "$SECRETS_DIR/key-control.json")"; KC_ID="$(jq -er .id "$SECRETS_DIR/key-control.json")"
for k in pool control; do jq 'del(.key)' "$SECRETS_DIR/key-$k.json" > "$EVIDENCE/key-$k.redacted.json"; done
rm -rf "$SECRETS_DIR"
{ echo "provider $PID credential A $A_ID credential B $B_ID"; echo "pool key $KP_ID control key $KC_ID"; } >> "$EVIDENCE/facts.txt"
# the slow answer: same body and usage as the shipped stub, delayed, matched by this run's marker only
wm --data "$(jq -nc --arg mk "$SLOWMARK" --argjson d "$SLOW_MS" '{priority:1,request:{method:"POST",urlPath:"/v1/chat/completions",
  bodyPatterns:[{contains:$mk}]},response:{status:200,headers:{"Content-Type":"application/json"},fixedDelayMilliseconds:$d,
  jsonBody:{id:"chatcmpl-slow",object:"chat.completion",created:1700000000,model:"gpt-load",
  choices:[{index:0,message:{role:"assistant",content:"A slow answer."},finish_reason:"stop"}],
  usage:{prompt_tokens:25,completion_tokens:50,total_tokens:75}}}}')" "http://127.0.0.1:$WIREMOCK_PORT/__admin/mappings" > "$EVIDENCE/slow-stub.json"
curl -fsS -X DELETE "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests" > /dev/null   # WireMock 3: DELETE resets the journal

step WARM
warm pool "$KP" gpt-pool; warm control "$KC" gpt-load
step BEFORE
pool before "$N_BEFORE"; ctl before
step DURING
req slow during "$KP" gpt-pool cp-slow-1 "$SLOWMARK" &
SLOW1=$!; seen1="$(wait_slow cp-slow-1)"; [ "$seen1" = seen ] || sleep 1.5
req slow during "$KP" gpt-pool cp-slow-2 "$SLOWMARK" &
SLOW2=$!; seen2="$(wait_slow cp-slow-2)"; [ "$seen2" = seen ] || sleep 1.5
sleep 0.5
rs=$(now_ms); dcode="$(admin DELETE "/admin/registry/providers/$PID/credentials/$A_ID" "$EVIDENCE/delete-a.json")"; re=$(now_ms)
pool during "$N_DURING"; ctl during
wait "$SLOW1" "$SLOW2" || true
step AFTER
pool after "$N_AFTER"; ctl after
step COOL
pool_unavailable_total() {   # the router's refusal counter, scraped to a file first (never curl | awk under pipefail)
  curl -fsS -m 5 "http://127.0.0.1:$GATEWAY_PORT/actuator/prometheus" > "$EVIDENCE/prom-$1.txt" 2>/dev/null || { echo null; return; }
  awk '/^gateway_routing_credential_pool_unavailable_total/{v += $NF} END {print v + 0}' "$EVIDENCE/prom-$1.txt"
}
wm --data "$(jq -nc --arg mk "$COOLMARK" --argjson ra "$COOL_S" '{priority:1,request:{method:"POST",urlPath:"/v1/chat/completions",
  bodyPatterns:[{contains:$mk}]},response:{status:429,headers:{"Content-Type":"application/json","Retry-After":($ra|tostring)},
  jsonBody:{error:{message:"probe rate limit",type:"rate_limit_error",code:"rate_limit_exceeded"}}}}')" \
  "http://127.0.0.1:$WIREMOCK_PORT/__admin/mappings" > "$EVIDENCE/cool-stub.json"
pu0="$(pool_unavailable_total before-cool)"
req pool cooltrigger "$KP" gpt-pool cp-cooltrigger-1 "$COOLMARK"; cts="$LAST_STATUS"; cool_at=$(now_ms)
pool cooling "$N_COOL"; ctl cooling
pu1="$(pool_unavailable_total after-cool)"
sleep $(( COOL_S + 3 ))
pool cooled "$N_COOLED"
echo "cool: trigger status $cts at $cool_at; refusal counter $pu0 -> $pu1" | tee -a "$EVIDENCE/facts.txt"
observed cool.trigger_status "$cts"
check cool.router_counted_each_pool_refusal "$N_COOL" "$( [ "$pu0" != null ] && [ "$pu1" != null ] && echo $(( ${pu1%.*} - ${pu0%.*} )) || echo unscraped)"
step REFUSE
b1s=$(now_ms); bcode="$(admin DELETE "/admin/registry/providers/$PID/credentials/$B_ID" "$EVIDENCE/delete-b-enabled.json")"; b1e=$(now_ms)
admin GET "/admin/registry/providers/$PID/credentials" "$EVIDENCE/credentials-after-409.json" > /dev/null
pool post409 "$N_POST409"
dis="$(admin PUT "/admin/registry/providers/$PID" "$EVIDENCE/provider-disabled.json" "$(provider_body false)")"
db="$(admin DELETE "/admin/registry/providers/$PID/credentials/$B_ID" "$EVIDENCE/delete-b-disabled.json")"
ena="$(admin PUT "/admin/registry/providers/$PID" "$EVIDENCE/provider-reenabled.json" "$(provider_body true)")"
admin GET "/admin/registry/providers/$PID/credentials" "$EVIDENCE/credentials-final.json" > /dev/null
rfs=$(now_ms); pool refused "$N_REFUSED"; ctl refused
{ echo "delete A $rs-$re status $dcode (slow-1 journal $seen1, slow-2 journal $seen2)"
  echo "delete B while enabled $b1s-$b1e status $bcode; disable $dis, delete B $db, re-enable $ena; refused phase from $rfs"; } | tee -a "$EVIDENCE/facts.txt"
check during.delete_a_status 204 "$dcode"
check refuse.delete_last_live_key_while_enabled 409 "$bcode"
check refuse.b_still_listed_after_409 1 "$(jq -r --arg b "$B_ID" '[.[] | select(.id == $b)] | length' "$EVIDENCE/credentials-after-409.json" 2>/dev/null)"
check refuse.disable_provider 2xx "$(two "$dis")"
check refuse.delete_b_with_provider_disabled 204 "$db"
check refuse.reenable_provider 2xx "$(two "$ena")"
check refuse.no_sibling_left 0 "$(jq -r 'length' "$EVIDENCE/credentials-final.json" 2>/dev/null)"

step ACCOUNTING
sleep 5   # settlement and the journal applier are asynchronous to the response
# WireMock's own journal, projected: the raw journal carries the Authorization header and never touches the disk
wm "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests?limit=100000" | python3 -c '
import hashlib, json, re, sys
rows = json.load(sys.stdin).get("requests", [])
print("logged_ms,url,client_id,auth_hash,dispatch_id,slow")
for r in rows:
    q = r.get("request", {})
    h = {k.lower(): (v[0] if isinstance(v, list) else v) for k, v in (q.get("headers") or {}).items()}
    auth = h.get("authorization")
    m = re.search(r"credential probe (cp-[a-z0-9-]+) ", q.get("body") or "")
    print("%s,%s,%s,%s,%s,%s" % (q.get("loggedDate", ""), q.get("url", ""), m.group(1) if m else "none",
          hashlib.sha256(auth.encode()).hexdigest()[:12] if auth else "none", h.get("x-pointsman-dispatch-id", "none"),
          "1" if "SLOWMARK" in (q.get("body") or "") else "0"))
' > "$EVIDENCE/provider-journal.csv"
wm --data '{"method":"POST","urlPath":"/v1/chat/completions"}' "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" \
  | jq -er .count > "$EVIDENCE/provider-count.txt"
psql_db -c "\copy (select client_request_id, request_id, api_key_id, status, origin, cost_usd, provider_credential_id, prompt_tokens, completion_tokens from usage_events where api_key_id in ('$KP_ID','$KC_ID')) to stdout with csv header" > "$EVIDENCE/usage-events.csv"
psql_db -c "\copy (select dispatch_id, request_id, api_key_id, provider, model, provider_credential_id, outcome, http_status, error_class from provider_dispatches where api_key_id in ('$KP_ID','$KC_ID')) to stdout with csv header" > "$EVIDENCE/provider-dispatches.csv"
compose logs --no-color gateway 2>/dev/null | grep -F '[provider-credential]' > "$EVIDENCE/pool-log-lines.txt" || true

python3 - "$EVIDENCE" "$(hash12 "$PROBE_POOL_KEY_A")" "$(hash12 "$PROBE_POOL_KEY_B")" "$(hash12 "$CTL_SECRET")" \
  "$A_ID" "$B_ID" "$rs" "$re" "$CALL_COST" <<'PY' | tee -a "$V"
import csv, glob, os, sys
from decimal import Decimal
ev, HA, HB, HC, A_ID, B_ID, rs, re_, cost = sys.argv[1:10]
rs, re_, COST = int(rs), int(re_), Decimal(cost)
def out(kind, name, exp, act):
    print("%s\t%s\texpected=%s\tactual=%s" % (kind, name, exp, act))
def check(name, exp, act):
    out("PASS" if str(exp) == str(act) else "FAIL", name, exp, act)
def observed(name, val):
    print("OBSERVED\t%s\t%s" % (name, val))
cols = ["phase", "id", "model", "start", "end", "status", "code", "gid"]
clients = []
for f in sorted(glob.glob(os.path.join(ev, "clients", "*.csv"))):
    clients += [dict(zip(cols, l.strip().split(","))) for l in open(f) if l.strip()]
journal = list(csv.DictReader(open(os.path.join(ev, "provider-journal.csv"))))
usage = list(csv.DictReader(open(os.path.join(ev, "usage-events.csv"))))
disp = list(csv.DictReader(open(os.path.join(ev, "provider-dispatches.csv"))))
by_id = {}
for j in journal: by_id.setdefault(j["client_id"], []).append(j)
u_by = {}
for u in usage: u_by.setdefault(u["client_request_id"], []).append(u)
d_by = {}
for d in disp: d_by.setdefault(d["request_id"], []).append(d)
pool = [c for c in clients if c["model"] == "gpt-pool"]
ctl = [c for c in clients if c["model"] == "gpt-load"]
def phase(p, rows=pool): return [c for c in rows if c["phase"] == p]
def hashes(rows): return [j["auth_hash"] for c in rows for j in by_id.get(c["id"], [])]

# the detection's positive controls: both pool members and the control key are distinguishable on the wire
hb = hashes(phase("before") + phase("warm"))
check("before.member_a_seen_on_the_wire", 1, int(HA in hb))
check("before.member_b_seen_on_the_wire", 1, int(HB in hb))
observed("before.split_a_b", "%d/%d" % (hb.count(HA), hb.count(HB)))
check("before.all_200", 0, sum(c["status"] != "200" for c in phase("before")))
check("wire.pool_requests_only_carry_a_or_b", 0, sum(h not in (HA, HB) for h in hashes(pool)))
check("wire.control_requests_only_carry_the_control_key", 0, sum(h != HC for h in hashes(ctl)))
check("wire.no_unattributable_provider_request", 0, sum(j["client_id"] == "none" for j in journal))

# during: the two slow requests, one per member
slow = [c for c in pool if c["id"].startswith("cp-slow-")]
on_a = [c for c in slow if HA in hashes([c])]
check("during.exactly_one_inflight_request_on_a", 1, len(on_a))
for c in on_a:
    j = by_id[c["id"]][0]
    check("during.inflight_on_a_reached_provider_before_delete", 1, int(int(j["logged_ms"] or 0) < rs))
    check("during.inflight_on_a_outlived_the_delete_call", 1, int(int(c["end"]) > re_))
    check("during.inflight_on_a_completed_200", 200, c["status"])
    rows = u_by.get(c["id"], [])
    check("during.inflight_on_a_one_ledger_row", 1, len(rows))
    check("during.inflight_on_a_ledger_attributed_to_a", A_ID, rows[0]["provider_credential_id"] if len(rows) == 1 else "n/a")
    ds = d_by.get(rows[0]["request_id"], []) if len(rows) == 1 else []
    check("during.inflight_on_a_one_dispatch_on_a", "1:%s:OBSERVED" % A_ID,
          "%d:%s:%s" % (len(ds), ds[0]["provider_credential_id"] if ds else "-", ds[0]["outcome"] if ds else "-"))
observed("during.slow_statuses", ";".join("%s=%s" % (c["id"], c["status"]) for c in slow))

# after the delete returned: nothing on A, everything on B, all served
post = [c for c in pool if int(c["start"]) > re_ and c["phase"] in ("during", "after", "post409")]
check("after_delete.pool_requests_seen", 1, int(len(post) > 0))
check("after_delete.no_provider_request_on_a", 0, hashes(post).count(HA))
check("after_delete.every_request_exactly_one_provider_request_on_b", 0,
      sum(hashes([c]) != [HB] for c in post))
check("after_delete.all_200", 0, sum(c["status"] != "200" for c in post))
check("after_delete.ledger_attributes_every_row_to_b", 0,
      sum(len(u_by.get(c["id"], [])) != 1 or u_by[c["id"]][0]["provider_credential_id"] != B_ID for c in post))

# cool (review 54 F3): the only live key cooling. Nothing may be sent with any key, and nothing may be recorded as sent.
cooling = phase("cooling")
check("cool.trigger_reached_the_provider_on_b", 1, int(hashes(phase("cooltrigger")) == [HB]))
check("cool.pool_status_503", 0, sum(c["status"] != "503" for c in cooling))
check("cool.pool_code_all_allowed_models_unavailable", 0, sum(c["code"] != "all_allowed_models_unavailable" for c in cooling))
check("cool.no_provider_request_with_any_key", 0, len(hashes(cooling)))
check("cool.one_ledger_row_each", 0, sum(len(u_by.get(c["id"], [])) != 1 for c in cooling))
check("cool.no_charge", 0, int(sum(Decimal(u["cost_usd"] or "0") for c in cooling for u in u_by.get(c["id"], [])) != 0))
check("cool.every_refusal_names_its_gateway_request", 0, sum(c["gid"] in ("", "none") for c in cooling))
check("cool.no_dispatch_row_at_all", 0, sum(len(d_by.get(c["gid"], [])) for c in cooling))
check("cool.positive_control_served", 0, sum(c["status"] != "200" for c in phase("cooling", ctl)))
check("cool.b_serves_again_after_the_window", 0, sum(c["status"] != "200" or hashes([c]) != [HB] for c in phase("cooled")))

# refused: no live member, the provider re-enabled
ref = phase("refused")
check("refused.pool_status_503", 0, sum(c["status"] != "503" for c in ref))
check("refused.pool_code_all_allowed_models_unavailable", 0, sum(c["code"] != "all_allowed_models_unavailable" for c in ref))
check("refused.pool_reached_no_provider", 0, len(hashes(ref)))
check("refused.no_charge", 0, int(sum(Decimal(u["cost_usd"] or "0") for c in ref for u in u_by.get(c["id"], [])) != 0))
ref_disp = [d for c in ref for d in d_by.get(c["gid"], [])]
observed("refused.dispatch_rows", ";".join(sorted("%s/%s" % (d["outcome"], d["http_status"] or "-") for d in ref_disp)) or "none")
# V53: a send proven not to have left the gateway is NOT_SENT; no row may claim a provider answer or possible billing
check("refused.no_dispatch_row_claims_a_send", 0, sum(d["outcome"] != "NOT_SENT" for d in ref_disp))
check("refused.positive_control_served", 0, sum(c["status"] != "200" for c in phase("refused", ctl)))

# the control key kept serving in every phase
check("control.all_200", 0, sum(c["status"] != "200" for c in ctl if c["phase"] != "warm"))
# no 5xx anywhere outside the refused phase and the documented first-use budget_recovering
check("traffic.no_unexpected_5xx_or_transport_failure", 0, sum(
    (int(c["status"]) >= 500 or c["status"] == "000") and c["phase"] not in ("refused", "cooling", "cooltrigger")
    and not (c["phase"] == "warm" and c["code"] == "budget_recovering") for c in clients))

# accounting
provider = int(open(os.path.join(ev, "provider-count.txt")).read().strip())
served = [c for c in clients if c["status"] == "200"]
claims = [d for d in disp if d["outcome"] != "NOT_SENT"]
check("accounting.provider_count_equals_journal_projection", provider, len(journal))
trig = phase("cooltrigger")   # the one deliberate 429: it reached the provider and was not served
check("accounting.provider_count_equals_200s_plus_the_cool_trigger", len(served) + len(trig), provider)
check("accounting.provider_count_equals_dispatch_rows_claiming_a_send", provider, len(claims))
for name, h, cid in (("a", HA, A_ID), ("b", HB, B_ID)):
    check("accounting.member_%s_journal_equals_its_dispatch_rows" % name, sum(j["auth_hash"] == h for j in journal),
          sum(d["provider_credential_id"] == cid for d in claims))
check("accounting.every_200_exactly_one_ledger_row", 0, sum(len(u_by.get(c["id"], [])) != 1 for c in served))
check("accounting.every_200_costs_one_call", 0, sum(Decimal(u_by[c["id"]][0]["cost_usd"] or "0") != COST
                                                   for c in served if len(u_by.get(c["id"], [])) == 1))
ok_ids = {c["id"] for c in served}
check("accounting.no_charge_for_a_request_not_served", 0,
      sum(Decimal(u["cost_usd"] or "0") != 0 for u in usage if u["client_request_id"] not in ok_ids))
observed("population", "client=%d served=%d provider=%d" % (len(clients), len(served), provider))
PY

# the last-member WARN fires once per transition to one live key (provider-credential-pools.md): A's delete, and B's
# return from the COOL window (B cooling took the pool to zero live keys, which re-arms it)
check pool.last_member_warning_per_transition 2 "$(grep -c 'is down to its LAST live key' "$EVIDENCE/pool-log-lines.txt" || true)"
observed pool.log_lines "$(cut -c1-240 "$EVIDENCE/pool-log-lines.txt" | tr '\n' '|')"
for k in "$KP_ID" "$KC_ID"; do
  ledger="$(python3 - "$EVIDENCE/usage-events.csv" "$k" <<'PY'
import csv, sys
from decimal import Decimal
rows = [r for r in csv.DictReader(open(sys.argv[1])) if r["api_key_id"] == sys.argv[2]]
print(int(sum(Decimal(r["cost_usd"] or "0") for r in rows) * 1000000))
PY
)"
  rule="$(psql_db -c "select id from limit_rules where amount = 'COST' and action = 'BLOCK' and applies_when::jsonb ->> 'credential' = '$k' and count_by::jsonb = '[\"credential\"]'::jsonb and window_kind = 'CALENDAR' and window_unit = 'MONTH' and window_count = 1 and anchor_zone = 'UTC'" | head -1)"
  sum=0; bad=""; [ -n "$rule" ] || bad="no-rule"
  # :applied: dedupe sets and :rsv: reservation records share the prefix and are not counters (run-shutdown-drill.sh)
  for key in $(compose exec -T redis-counter redis-cli --scan --pattern "*:limitrule:$rule:credential=$k:*" 2>/dev/null | tr -d '\r' | grep -v ':applied:' | grep -v ':rsv:' || true); do
    v="$(compose exec -T redis-counter redis-cli get "$key" 2>/dev/null | tr -d '\r')"
    case "$v" in ''|*[!0-9-]*) bad="non-integer:$key";; *) sum=$(( sum + v ));; esac
  done
  check "accounting.counter_equals_ledger_micros.$k" "$ledger" "${bad:-$sum}"
done
step DONE
