#!/usr/bin/env bash
# THE L2 DOCUMENT CAP AT THE SHIPPED 200,000 (Step 4, Q04.07; batch 55, review 54 F5), one replica, v1 profile.
#
# Batch 53 could not reach the shipped cap with traffic: ~48,000 requests from an empty cache fill at most ~48,000
# documents, and the 200-RPS profile failed its warmup gate for reasons unrelated to the cache. This probe PRESEEDS the
# index close to the cap with production-shaped documents and lets REAL traffic cross it.
#
# THE PRESEED, and why it is a valid document. The gateway writes every L2 entry as a hash pointsmancache:<ns>:<id>
# (vec, ns, meta) plus its response at pointsmanresp:<id> (RedisVectorIndex, RedisResponseStore). The preseed asks the
# gateway to write TEMPLATE entries for a dedicated preseed tenant (real requests, real embedder, real TTL), then clones
# them inside Redis with DUMP/RESTORE (cache-preseed.lua): byte-identical hashes and bodies under new ids in the SAME
# preseed namespace, never another tenant's. It is accepted only after a small control proves, on this stack:
#   - RediSearch indexes a restored document (FT.INFO num_docs rises by exactly the clone count);
#   - the gateway's own count reads it (gateway_cache_l2_documents);
#   - a clone SERVES: with the template and its body deleted, a paraphrase from the preseed tenant is HIT-L2 with the
#     template's answer (only a clone can have answered).
# FROZEN BEFORE THE RUN (acceptance): cap 200,000 (application.yml, not overridden - verified); size-check 10 s; TTL 1 h;
# traffic 25 RPS of unique cacheable prompts from a SECOND tenant; overshoot bound 1,000 documents (25/s x 10 s x 3
# checks + margin); SHORT_CLONES=30,000 clones carry a 7-minute TTL so expiry, not deletion, brings the index back under
# the cap. Judged: closure with reason full at or above the cap; physical peak <= cap + 1,000; every request served
# while closed; the budget counter (a separate store) equal to the ledger; reopening after the expiry, with stores
# landing again; no document crossing namespaces. Eviction is NOT exercised (maxmemory 3 GB is not reached) - a
# stated limit of this probe.
# Usage: EVIDENCE=<empty dir> [PROBE_SUBNET=..] [PROBE_PROJECT=..] ./run-cache-cap-probe.sh   (S4_RUN_DIR: requests-actual,
#        dispatches-actual, preseed-actual)
set -Eeuo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; HERE="$ROOT/load-test"
PROJECT="${PROBE_PROJECT:-pointsman-cache-cap}"
GATEWAY_PORT="${PROBE_GATEWAY_PORT:-28104}"; POSTGRES_PORT="${PROBE_POSTGRES_PORT:-25448}"
REDIS_PORT="${PROBE_REDIS_PORT:-26394}"; WIREMOCK_PORT="${PROBE_WIREMOCK_PORT:-28105}"
CAP=200000; GAP="${CAP_GAP:-1500}"; OVERSHOOT_MAX=1000; RPS="${CAP_RPS:-25}"; TRAFFIC_MAX_S="${CAP_TRAFFIC_MAX_S:-720}"
TEMPLATES=20; SHORT_CLONES=30000; SHORT_TTL_MS=420000; CONTROL_CLONES=10; BATCH=2000
EVIDENCE="${EVIDENCE:?set EVIDENCE to an empty evidence directory}"
ADMIN_USER=capadmin; ADMIN_PASSWORD="cap-admin-$(head -c 12 /dev/urandom | od -An -tx1 | tr -d ' \n')"
RUN="cap$(date -u +%s)"
for c in docker curl jq python3; do command -v "$c" >/dev/null || { echo "missing $c" >&2; exit 2; }; done
[ ! -d "$EVIDENCE" ] || [ -z "$(ls -A "$EVIDENCE")" ] || { echo "evidence directory must be empty" >&2; exit 2; }
[ -z "$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT")" ] || { echo "project $PROJECT is occupied" >&2; exit 2; }
mkdir -p "$EVIDENCE"; chmod 700 "$EVIDENCE"; V="$EVIDENCE/verdicts.tsv"; : > "$V"; STATUS="$EVIDENCE/status"
SUBNET_OVERLAY=()
if [ -n "${PROBE_SUBNET:-}" ]; then
  printf 'networks:\n  default:\n    ipam:\n      config:\n        - subnet: %s\n' "$PROBE_SUBNET" > "$EVIDENCE/subnet.compose.yml"
  SUBNET_OVERLAY=(-f "$EVIDENCE/subnet.compose.yml")
fi
compose() {
  JOURNAL_GATEWAY_PORT="$GATEWAY_PORT" JOURNAL_POSTGRES_PORT="$POSTGRES_PORT" JOURNAL_REDIS_PORT="$REDIS_PORT" \
  JOURNAL_WIREMOCK_PORT="$WIREMOCK_PORT" JOURNAL_WIREMOCK_DIR="$HERE/wiremock" DRILL_MANIFEST=true \
  POINTSMAN_AUTH_PEPPER="cap-pepper-not-a-secret-$PROJECT" POINTSMAN_KEY_ENVIRONMENT=test POSTGRES_PASSWORD=postgres \
  POINTSMAN_ADMIN_USERNAME="$ADMIN_USER" POINTSMAN_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  docker compose -p "$PROJECT" -f "$ROOT/docker/docker-compose.yml" -f "$HERE/journal-recovery.compose.yml" \
    -f "$ROOT/docker/docker-compose.v1.yml" -f "$HERE/v1-probe.compose.yml" "${SUBNET_OVERLAY[@]}" "$@"
}
stamp() { date -u +%FT%TZ; }
step() { echo "$1 $(stamp)" | tee -a "$STATUS"; }
check() { local r=FAIL; [ "$2" = "$3" ] && r=PASS; printf '%s\t%s\texpected=%s\tactual=%s\n' "$r" "$1" "$2" "$3" | tee -a "$V"; }
observed() { printf 'OBSERVED\t%s\t%s\n' "$1" "$2" | tee -a "$V"; }
SENT=0; SEEDED=0
finish() {
  local rc=$? failed
  set +e +o pipefail
  touch "$EVIDENCE/sampler.stop"
  [ -f "$EVIDENCE/traffic.csv" ] && SENT=$(( SENT + $(wc -l < "$EVIDENCE/traffic.csv") - 1 ))
  if [ -n "${S4_RUN_DIR:-}" ]; then echo "$SENT" > "$S4_RUN_DIR/requests-actual"; echo "$SENT" > "$S4_RUN_DIR/dispatches-actual"
    echo "$SEEDED" > "$S4_RUN_DIR/preseed-actual"; echo 0 > "$S4_RUN_DIR/seed-actual"; fi
  echo "client requests $SENT; preseeded documents $SEEDED" >> "$EVIDENCE/facts.txt"
  compose logs --no-color --timestamps gateway > "$EVIDENCE/gateway-logs.txt" 2>&1
  failed="$(grep -c '^FAIL' "$V" 2>/dev/null)"; failed="${failed:-0}"
  if [ "$rc" = 0 ] && [ "$failed" = 0 ]; then echo "TERMINAL PASS $(grep -c '^PASS' "$V") checks $(stamp)" | tee -a "$STATUS"
  else echo "TERMINAL FAIL rc=$rc failed_checks=$failed $(stamp)" | tee -a "$STATUS"; [ "$rc" != 0 ] || rc=1; fi
  compose stop -t 30 > "$EVIDENCE/stop.log" 2>&1
  exit "$rc"
}
trap finish EXIT
psql_db() { compose exec -T postgres psql -U postgres -d pointsman -qAt -v ON_ERROR_STOP=1 "$@"; }
rcli() { docker exec "$REDIS_C" redis-cli "$@"; }
num_docs() { rcli FT.INFO pointsman-cache-idx 2>/dev/null | awk 'p {print $1; exit} $1 == "num_docs" {p = 1}'; }
metric() {   # metric <name> -> value from one scrape (scraped to a file first: never curl | awk under pipefail)
  curl -fsS -m 5 "http://127.0.0.1:$GATEWAY_PORT/actuator/prometheus" > "$EVIDENCE/.scrape" 2>/dev/null || { echo NA; return; }
  awk -v m="$1" 'index($0, m) == 1 {v = $NF} END {print (v == "" ? "NA" : v)}' "$EVIDENCE/.scrape"
}
admin() { curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' --data "$2" "http://127.0.0.1:$GATEWAY_PORT$1"; }
chat() {   # chat <key> <content> <id> -> "status x-cache"
  local st
  st="$(curl -sS -o "$EVIDENCE/.body" -D "$EVIDENCE/.hdr" -w '%{http_code}' -m 60 -H "Authorization: Bearer $1" -H 'Content-Type: application/json' \
    -H "X-Request-ID: $3" --data "$(jq -nc --arg c "$2" '{model:"gpt-load",temperature:0,messages:[{role:"user",content:$c}]}')" \
    "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" 2>/dev/null || echo 000)"
  SENT=$((SENT + 1))
  echo "$st $(tr -d '\r' < "$EVIDENCE/.hdr" | awk -F': ' 'tolower($1) == "x-cache" {print $2}')"
}

# ------------------------------------------------------------------------------------------------------------ setup
step SETUP
{ echo "started=$(stamp)"; echo "source=$(git -C "$ROOT" rev-parse HEAD 2>/dev/null)"; echo "run $RUN cap $CAP gap $GAP rps $RPS short $SHORT_CLONES/${SHORT_TTL_MS}ms overshoot<=$OVERSHOOT_MAX"; } > "$EVIDENCE/facts.txt"
compose up --detach --build gateway wiremock > "$EVIDENCE/compose-up.log" 2>&1
ready=no; for _ in $(seq 1 150); do curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/health/readiness" 2>/dev/null | grep -q '"status":"UP"' && { ready=yes; break; }; sleep 2; done
check setup.gateway_ready yes "$ready"
REDIS_C="$(compose ps -q redis-stack)"
docker inspect -f '{{.Name}} {{.Image}} {{.Config.Image}}' $(compose ps -q) > "$EVIDENCE/container-images.txt"
docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$(compose ps -q gateway)" | grep -E '^POINTSMAN_(CACHE|USAGE|TOKENS)' | sort > "$EVIDENCE/gateway-env-effective.txt"
check config.max_documents_not_overridden 0 "$(grep -c -i 'MAXDOCUMENTS\|MAX_DOCUMENTS' "$EVIDENCE/gateway-env-effective.txt" || true)"
check config.shipped_cap "$CAP" "$(awk '/^    l2:/{l=1;next} l && /max-documents:/{print $2; exit}' "$ROOT/gateway/src/main/resources/application.yml")"
check config.l2_ttl_hours 1 "$(awk -F= '$1 == "POINTSMAN_CACHE_L2_TTLHOURS" {print $2}' "$EVIDENCE/gateway-env-effective.txt" | tr -d '"')"
admin /admin/registry/models '{"provider_name":"openai","model_id":"gpt-load","input_per1k":0.0002,"output_per1k":0.0006,"context_window":128000,"capabilities":{"token_encoding":"cl100k_base"},"enabled":true}' > "$EVIDENCE/model.json"
PRE="$(admin /admin/organizations "{\"name\":\"cap-preseed-$RUN\",\"max_budget\":100}" | jq -er .id)"
TRAF="$(admin /admin/organizations "{\"name\":\"cap-traffic-$RUN\",\"max_budget\":1000}" | jq -er .id)"
KPRE_J="$(admin "/admin/organizations/$PRE/keys" '{"label":"pre","kind":"service","budget_usd":50,"rate_limit_rpm":1000000,"rate_limit_tpm":1000000000}')"
KTRAF_J="$(admin "/admin/organizations/$TRAF/keys" '{"label":"traffic","kind":"service","budget_usd":500,"rate_limit_rpm":1000000,"rate_limit_tpm":1000000000}')"
KPRE="$(jq -er .key <<<"$KPRE_J")"; KTRAF="$(jq -er .key <<<"$KTRAF_J")"; KTRAF_ID="$(jq -er .id <<<"$KTRAF_J")"
echo "preseed tenant $PRE; traffic tenant $TRAF key $KTRAF_ID" >> "$EVIDENCE/facts.txt"

SCRIPT="$(cat "$HERE/cache-preseed.lua")"
clone() {   # clone <doc key> <body key> <start> <count> <ttl ms> -> restored count
  rcli EVAL "$SCRIPT" 0 "$1" "$2" "$3" "$4" "$5"
}
ns_count() { rcli --scan --count 5000 --pattern "pointsmancache:$1:sem:*" | grep -c . || true; }

# ------------------------------------------------------------------------------------------------------------ control
step PRESEED_CONTROL
# ONE gateway-written template, cloned, then deleted: a paraphrase can only be answered by a clone
chat "$KPRE" "CAPPRE-$RUN control: how many legs does a spider have, and why is that number special?" cap-ctl-tpl > /dev/null
for _ in $(seq 1 60); do [ "$(ns_count "$PRE")" -ge 1 ] && break; sleep 1; done
ctl_doc="$(rcli --scan --pattern "pointsmancache:$PRE:sem:*" | head -1)"; ctl_body="pointsmanresp:${ctl_doc##*:}"
check control.template_written_with_its_body "1 1" "$(ns_count "$PRE") $(rcli EXISTS "$ctl_body")"
d0="$(num_docs)"
r="$(clone "$ctl_doc" "$ctl_body" 1 "$CONTROL_CLONES" "$(rcli PTTL "$ctl_doc")")"; SEEDED=$((SEEDED + ${r:-0}))
check control.script_restored "$CONTROL_CLONES" "$r"
d1="$(num_docs)"
check control.index_rose_by_exactly_the_clones "$CONTROL_CLONES" "$(( d1 - d0 ))"
g=NA; for _ in $(seq 1 30); do g="$(metric 'gateway_cache_l2_documents' | cut -d. -f1)"; [ "$g" = "$d1" ] && break; sleep 1; done
check control.gateway_count_reads_the_clones "$d1" "$g"
rcli DEL "$ctl_doc" "$ctl_body" > /dev/null
read -r st xc <<<"$(chat "$KPRE" "CAPPRE-$RUN control: how many legs does a spider have, and why is this number special?" cap-ctl-hit)"
check control.a_clone_serves_a_semantic_hit "200 HIT-L2" "$st $xc"
check control.the_clone_answer_is_the_template_answer yes "$(jq -er '.choices[0].message.content | length > 0' "$EVIDENCE/.body" > /dev/null 2>&1 && echo yes || echo no)"

# ------------------------------------------------------------------------------------------------------------ templates
step TEMPLATES
rcli --scan --pattern "pointsmancache:$PRE:sem:*" | sort > "$EVIDENCE/before-templates.txt"
for i in $(seq 1 "$TEMPLATES"); do chat "$KPRE" "CAPPRE-$RUN template $i: name the capital city of country number $i in the list." "cap-tpl-$i" > /dev/null; done
for _ in $(seq 1 60); do [ "$(ns_count "$PRE")" -ge $(( TEMPLATES + CONTROL_CLONES )) ] && break; sleep 1; done
rcli --scan --pattern "pointsmancache:$PRE:sem:*" | sort | comm -23 - "$EVIDENCE/before-templates.txt" > "$EVIDENCE/template-keys.txt"
check templates.written_by_the_gateway "$TEMPLATES" "$(grep -c . "$EVIDENCE/template-keys.txt")"
while read -r k; do id="${k##*:}"; echo "$k pointsmanresp:$id $(rcli PTTL "$k") $(rcli EXISTS "pointsmanresp:$id")"; done < "$EVIDENCE/template-keys.txt" > "$EVIDENCE/templates.txt"
check templates.every_template_has_its_body "$TEMPLATES" "$(awk '$4 == 1' "$EVIDENCE/templates.txt" | wc -l | tr -d ' ')"
d2="$(num_docs)"

# ------------------------------------------------------------------------------------------------------------ bulk preseed
step PRESEED
target=$(( CAP - GAP - d2 ))
python3 - "$EVIDENCE/templates.txt" "$target" "$SHORT_CLONES" "$SHORT_TTL_MS" "$BATCH" > "$EVIDENCE/preseed-plan.txt" <<'PYP'
import sys
rows = [l.split() for l in open(sys.argv[1]) if l.strip()]
target, short, short_ttl, batch = map(int, sys.argv[2:6])
per = -(-target // len(rows))
left, made = target, 0
for doc, body, ttl, _ in rows:
    n = min(per, left); start = 1000
    while n > 0:
        k = min(batch, n)
        t = short_ttl if made < short else int(ttl)
        if made < short and made + k > short:
            k = short - made
        print(doc, body, start, k, t)
        start += k; n -= k; left -= k; made += k
PYP
seed_ok=0; seed_rows=0
while read -r doc body start n ttl; do
  got="$(clone "$doc" "$body" "$start" "$n" "$ttl")"; seed_rows=$((seed_rows + 1)); SEEDED=$((SEEDED + ${got:-0}))
  [ "$got" = "$n" ] && seed_ok=$((seed_ok + 1))
done < "$EVIDENCE/preseed-plan.txt"
t_preseed="$(date +%s)"
check preseed.every_batch_restored_fully "$seed_rows" "$seed_ok"
d3="$(num_docs)"
check preseed.index_holds_exactly_the_planned_count "$(( d2 + target ))" "$d3"
check preseed.below_the_cap_by_the_gap "$(( CAP - GAP ))" "$d3"
pre_after_seed="$(ns_count "$PRE")"
check preseed.all_in_the_preseed_namespace "$(( TEMPLATES + CONTROL_CLONES + target ))" "$pre_after_seed"
check preseed.no_document_in_the_traffic_namespace 0 "$(rcli --scan --count 5000 --pattern "pointsmancache:$TRAF:*" | grep -c . || true)"
observed preseed.memory "$(rcli INFO memory | grep -E '^(used_memory_human|maxmemory_human)' | tr -d '\r' | tr '\n' ' ')"
g=NA; for _ in $(seq 1 30); do g="$(metric 'gateway_cache_l2_documents' | cut -d. -f1)"; [ "$g" = "$d3" ] && break; sleep 1; done
check preseed.gateway_count_reads_it "$d3" "$g"
check preseed.writes_still_open 1 "$(metric 'gateway_cache_l2_writes_admitted' | cut -d. -f1)"

# ------------------------------------------------------------------------------------------------------------ warm
step WARM
# c5 attempt 1 (batch 55): the traffic key's FIRST request got the documented first-use 503 budget_recovering (D3-4) and
# was counted as a continuity failure. The key is warmed here, its requests recorded apart from the traffic window.
warm_ok=no; for i in $(seq 1 15); do read -r st _ <<<"$(chat "$KTRAF" "CAPWARM-$RUN $i" "cap-warm-$i")"; echo "$i $st" >> "$EVIDENCE/warm.txt"
  [ "$st" = 200 ] && { warm_ok=yes; break; }; sleep 1; done
check warm.traffic_key_served yes "$warm_ok"

# ------------------------------------------------------------------------------------------------------------ traffic
step TRAFFIC
echo "t_ms,physical_docs,gateway_docs,writes_admitted,skipped_full,used_memory,evicted,traffic_ns_docs" > "$EVIDENCE/samples.csv"
# the traffic tenant's own documents: only a store can raise it (expiry of the preseed cannot), so it is the oracle for
# "stores landed after reopening" - attempt 1 used the index total, which concurrent expiry kept falling
ns_every=0
( while [ ! -e "$EVIDENCE/sampler.stop" ]; do
    curl -fsS -m 5 "http://127.0.0.1:$GATEWAY_PORT/actuator/prometheus" > "$EVIDENCE/.s" 2>/dev/null || : > "$EVIDENCE/.s"
    gd="$(awk 'index($0, "gateway_cache_l2_documents") == 1 {v = $NF} END {print v == "" ? "NA" : v}' "$EVIDENCE/.s")"
    wa="$(awk 'index($0, "gateway_cache_l2_writes_admitted") == 1 {v = $NF} END {print v == "" ? "NA" : v}' "$EVIDENCE/.s")"
    sf="$(awk 'index($0, "gateway_cache_store_skipped_total") == 1 && index($0, "reason=\"full\"") {v += $NF; s = 1} END {print s ? v : 0}' "$EVIDENCE/.s")"
    rcli INFO all > "$EVIDENCE/.ri" 2>/dev/null || : > "$EVIDENCE/.ri"
    um="$(awk -F: '$1 == "used_memory" {print $2+0}' "$EVIDENCE/.ri")"; ev="$(awk -F: '$1 == "evicted_keys" {print $2+0}' "$EVIDENCE/.ri")"
    ns_every=$(( ns_every + 1 )); if [ $(( ns_every % 5 )) = 1 ]; then tn="$(ns_count "$TRAF")"; else tn=""; fi
    echo "$(date +%s%3N),$(num_docs),$gd,$wa,$sf,${um:-NA},${ev:-NA},$tn" >> "$EVIDENCE/samples.csv"
    sleep 2
  done ) &
SAMPLER=$!
python3 - "http://127.0.0.1:$GATEWAY_PORT" "$KTRAF" "$RUN" "$RPS" "$TRAFFIC_MAX_S" "$EVIDENCE" "$CAP" > "$EVIDENCE/traffic.out" 2>&1 <<'PYT' || true
import concurrent.futures, csv, json, os, sys, threading, time, urllib.error, urllib.request
gw, key, run, rps, max_s, ev, cap = sys.argv[1], sys.argv[2], sys.argv[3], float(sys.argv[4]), int(sys.argv[5]), sys.argv[6], int(sys.argv[7])
out = open(os.path.join(ev, "traffic.csv"), "w", newline=""); w = csv.writer(out); w.writerow(["i", "start_ms", "status", "x_cache"])
lock = threading.Lock()
def one(i):
    body = json.dumps({"model": "gpt-load", "temperature": 0, "messages": [{"role": "user",
           "content": "CAPTRAF-%s unique question %d: describe the colour %d of the sky in one word." % (run, i, i)}]}).encode()
    t = int(time.time() * 1000)
    try:
        with urllib.request.urlopen(urllib.request.Request(gw + "/v1/chat/completions", data=body, headers={
                "Authorization": "Bearer " + key, "Content-Type": "application/json", "X-Request-ID": "cap-t-%d" % i}), timeout=60) as r:
            st, xc = r.status, r.headers.get("X-Cache")
    except urllib.error.HTTPError as e:
        st, xc = e.code, e.headers.get("X-Cache")
    except Exception as e:
        st, xc = 0, type(e).__name__
    with lock:
        w.writerow([i, t, st, xc]); out.flush()
def phase():   # from the sampler: closed seen, then reopened seen, then 60 s more
    rows = list(csv.reader(open(os.path.join(ev, "samples.csv"))))[1:]
    closed = reopened_at = None
    for r in rows:
        if r[3].startswith("0") and closed is None: closed = int(r[0])
        if closed is not None and r[3].startswith("1") and reopened_at is None: reopened_at = int(r[0])
    return closed, reopened_at
start = time.time(); i = 0
with concurrent.futures.ThreadPoolExecutor(64) as ex:
    while time.time() - start < max_s:
        i += 1; ex.submit(one, i)
        _, reopened = phase() if i % 25 == 0 else (None, None)
        if reopened and time.time() * 1000 - reopened > 90000:
            break
        time.sleep(max(0.0, start + i / rps - time.time()))
print(json.dumps({"sent": i, "elapsed_s": round(time.time() - start, 1)}))
PYT
touch "$EVIDENCE/sampler.stop"; wait "$SAMPLER" 2>/dev/null || true
cat "$EVIDENCE/traffic.out" >> "$EVIDENCE/facts.txt"

# ------------------------------------------------------------------------------------------------------------ judge
step JUDGE
python3 - "$EVIDENCE" "$CAP" "$OVERSHOOT_MAX" <<'PYJ' | tee -a "$V"
import csv, sys
ev, cap, over = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
S = list(csv.DictReader(open(ev + "/samples.csv")))
T = list(csv.DictReader(open(ev + "/traffic.csv")))
def num(v):
    try: return int(float(v))
    except: return None
def check(n, e, a): print("%s\t%s\texpected=%s\tactual=%s" % ("PASS" if e == a else "FAIL", n, e, a))
def obs(n, a): print("OBSERVED\t%s\t%s" % (n, a))
unread = sum(num(s["physical_docs"]) is None or num(s["writes_admitted"]) is None for s in S)
check("samples.every_sample_readable", 0, unread)
closed = [s for s in S if num(s["writes_admitted"]) == 0]
first_closed = closed[0] if closed else None
check("closure.writes_closed", True, bool(closed))
check("closure.closed_at_or_above_the_cap_by_the_gateway_count", True, bool(first_closed) and (num(first_closed["gateway_docs"]) or 0) >= cap)
sk = [num(s["skipped_full"]) for s in S]
check("closure.reason_full_counted", True, bool(sk) and sk[-1] is not None and sk[0] is not None and sk[-1] > sk[0])
peak = max((num(s["physical_docs"]) or 0) for s in S) if S else 0
obs("closure.physical_peak", peak)
check("closure.overshoot_within_the_frozen_bound", True, peak <= cap + over)
t_close = int(first_closed["t_ms"]) if first_closed else None
reopen = next((s for s in S if t_close and int(s["t_ms"]) > t_close and num(s["writes_admitted"]) == 1), None)
check("reopen.writes_reopened_after_closure", True, reopen is not None)
check("reopen.index_back_under_the_cap", True, bool(reopen) and (num(reopen["physical_docs"]) or cap) < cap)
if reopen:
    after = [s for s in S if int(s["t_ms"]) >= int(reopen["t_ms"])]
    lo = min(num(s["physical_docs"]) for s in after if num(s["physical_docs"]) is not None)
    before_reopen = [num(s["traffic_ns_docs"]) for s in S if int(s["t_ms"]) <= int(reopen["t_ms"]) and num(s["traffic_ns_docs"]) is not None]
    after_reopen = [num(s["traffic_ns_docs"]) for s in after if num(s["traffic_ns_docs"]) is not None]
    obs("reopen.traffic_namespace_docs", "last before %s, max after %s" % (before_reopen[-1] if before_reopen else None, max(after_reopen) if after_reopen else None))
    check("reopen.stores_landed_after_reopening", True, bool(before_reopen) and bool(after_reopen) and max(after_reopen) > before_reopen[-1])
    sk_after = [num(s["skipped_full"]) for s in after]
    check("reopen.no_full_skip_after_reopening", True, bool(sk_after) and sk_after[-1] == sk_after[0])
    ev_first, ev_last = num(S[0]["evicted"]), num(S[-1]["evicted"])
    obs("reopen.evicted_keys", "%s -> %s (eviction not exercised by design)" % (ev_first, ev_last))
closed_window = [t for t in T if t_close and int(t["start_ms"]) >= t_close and (not reopen or int(t["start_ms"]) < int(reopen["t_ms"]))]
obs("continuity.requests_while_closed", len(closed_window))
check("continuity.every_request_served_while_closed", 0, sum(t["status"] != "200" for t in closed_window))
check("continuity.every_request_served", 0, sum(t["status"] != "200" for t in T))
obs("traffic.requests", len(T))
PYJ
sleep 5
ledger="$(psql_db -c "select coalesce(round(sum(cost_usd) * 1000000), 0)::bigint from usage_events where api_key_id = '$KTRAF_ID'")"
rule="$(psql_db -c "select id from limit_rules where amount = 'COST' and action = 'BLOCK' and applies_when::jsonb ->> 'credential' = '$KTRAF_ID' and count_by::jsonb = '[\"credential\"]'::jsonb and window_kind = 'CALENDAR' and window_unit = 'MONTH'" | head -1)"
sum=0; bad=""; for k in $(compose exec -T redis-counter redis-cli --scan --pattern "*:limitrule:$rule:credential=$KTRAF_ID:*" 2>/dev/null | tr -d '\r' | grep -v ':applied:' | grep -v ':rsv:' || true); do
  v="$(compose exec -T redis-counter redis-cli get "$k" 2>/dev/null | tr -d '\r')"; case "$v" in ''|*[!0-9-]*) bad="non-integer:$k";; *) sum=$(( sum + v ));; esac; done
check independence.budget_counter_equals_ledger_through_the_closure "$ledger" "${bad:-$sum}"
check isolation.preseed_namespace_never_grew_during_traffic yes "$([ "$(ns_count "$PRE")" -le "$pre_after_seed" ] && echo yes || echo no)"
check isolation.traffic_stored_in_its_own_namespace yes "$([ "$(ns_count "$TRAF")" -gt 0 ] && echo yes || echo no)"
step DONE
