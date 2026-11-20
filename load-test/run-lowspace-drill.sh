#!/usr/bin/env bash
# JOURNAL LOW-SPACE DRILL (Step 4, Q10.14 journal volume + J8 gauge; batch 53, owner-authorised persistent fixture).
#
# THE FIXTURE: one fresh image file (FIXTURE_BYTES, at most 2 GiB) in the evidence directory, attached to a loop device
# ONLY after verifying that the device maps to exactly that file, formatted ext4 and mounted under the evidence
# directory. The gateway's /data/usage is a bind of <mount>/journal - its own persistent mount, so the shipped
# JournalVolumeCheck accepts it on its merits (proven from the gateway's log and its /proc/self/mountinfo). Filler is
# written ONLY to <mount>/filler, beside the journal, never into it. No other loop device, mount, fstab entry, Docker
# storage root or host filesystem is touched; cleanup unmounts and detaches only this device. A failed run keeps the
# backing file as evidence.
#
# Phases (v1 profile + the drill-local Prometheus/Alertmanager/recording sink of recovery-alerts.compose.yml):
#   healthy   usable space above 1 GiB: traffic served, JournalVolumeLowSpace not firing.
#   low       filler leaves usable below 1 GiB (but space to journal): traffic still served; the gauge sees it; the
#             shipped alert (for: 5m) FIRES AT THE SINK no earlier than its duration.
#   full      filler leaves almost nothing: OBSERVED behaviour, judged strictly - every non-200 is a typed refusal,
#             nothing is dispatched without a journal record, nothing is charged twice.
#   restored  filler removed: traffic served again; the alert RESOLVES AT THE SINK (received after the restore).
#   accounting stores captured quiescent and reconciled; counter == ledger.
# Usage (as root): EVIDENCE=<empty dir> [PROBE_SUBNET=..] [PROBE_PROJECT=..] ./run-lowspace-drill.sh
set -Eeuo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; HERE="$ROOT/load-test"
PROJECT="${PROBE_PROJECT:-pointsman-lowspace}"
GATEWAY_PORT="${PROBE_GATEWAY_PORT:-28098}"; POSTGRES_PORT="${PROBE_POSTGRES_PORT:-25444}"
REDIS_PORT="${PROBE_REDIS_PORT:-26390}"; WIREMOCK_PORT="${PROBE_WIREMOCK_PORT:-28099}"
FIXTURE_BYTES="${FIXTURE_BYTES:-2147483648}"; LOW_WAIT_S="${LOWSPACE_WAIT_S:-480}"; CALL_COST="0.000035"
EVIDENCE="${EVIDENCE:?set EVIDENCE to an empty evidence directory}"
ADMIN_USER=lowspaceadmin; ADMIN_PASSWORD=lowspacepass123; AUTH_PEPPER=lowspace-pepper-not-a-secret
[ "$(id -u)" = 0 ] || { echo "the loop fixture needs root" >&2; exit 2; }
[ "$FIXTURE_BYTES" -le 2147483648 ] || { echo "the fixture is bounded at 2 GiB" >&2; exit 2; }
for c in docker curl jq python3 losetup mkfs.ext4 mount umount findmnt fallocate; do command -v "$c" >/dev/null || { echo "missing $c" >&2; exit 2; }; done
[ ! -d "$EVIDENCE" ] || [ -z "$(ls -A "$EVIDENCE")" ] || { echo "evidence directory must be empty" >&2; exit 2; }
[ -z "$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT")" ] || { echo "project $PROJECT is occupied" >&2; exit 2; }
mkdir -p "$EVIDENCE"; chmod 755 "$EVIDENCE"; EVIDENCE="$(cd "$EVIDENCE" && pwd)"
STATUS="$EVIDENCE/status"; : > "$STATUS"; V="$EVIDENCE/verdicts.tsv"; : > "$V"; FAILED=0; SENT="$EVIDENCE/requests-sent"; : > "$SENT"
stamp() { date -u +%FT%TZ; }
step() { echo "$1 $(stamp)" | tee -a "$STATUS"; }
check() { local r=FAIL; [ "$2" = "$3" ] && r=PASS; [ $r = PASS ] || FAILED=$((FAILED + 1)); printf '%s\t%s\texpected=%s\tactual=%s\n' "$r" "$1" "$2" "$3" | tee -a "$V"; }
observed() { printf 'OBSERVED\t%s\t%s\n' "$1" "$2" | tee -a "$V"; }
IMG="$EVIDENCE/fixture/journal.img"; MNT="$EVIDENCE/fixture/mnt"; DEV=""; MOUNTED=0
SUBNET_OVERLAY=()
if [ -n "${PROBE_SUBNET:-}" ]; then
  printf 'networks:\n  default:\n    ipam:\n      config:\n        - subnet: %s\n' "$PROBE_SUBNET" > "$EVIDENCE/subnet.compose.yml"
  SUBNET_OVERLAY=(-f "$EVIDENCE/subnet.compose.yml")
fi
printf 'services:\n  gateway:\n    volumes:\n      - type: bind\n        source: %s/journal\n        target: /data/usage\n' "$MNT" > "$EVIDENCE/lowspace.compose.yml"
compose() {
  JOURNAL_GATEWAY_PORT="$GATEWAY_PORT" JOURNAL_POSTGRES_PORT="$POSTGRES_PORT" JOURNAL_REDIS_PORT="$REDIS_PORT" \
  JOURNAL_WIREMOCK_PORT="$WIREMOCK_PORT" JOURNAL_WIREMOCK_DIR="$HERE/wiremock" DRILL_MANIFEST=true \
  POINTSMAN_AUTH_PEPPER="$AUTH_PEPPER" POINTSMAN_KEY_ENVIRONMENT=test POSTGRES_PASSWORD=postgres \
  POINTSMAN_ADMIN_USERNAME="$ADMIN_USER" POINTSMAN_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  docker compose -p "$PROJECT" -f "$ROOT/docker/docker-compose.yml" -f "$HERE/journal-recovery.compose.yml" \
    -f "$ROOT/docker/docker-compose.v1.yml" -f "$HERE/v1-probe.compose.yml" -f "$HERE/recovery-alerts.compose.yml" \
    -f "$EVIDENCE/lowspace.compose.yml" "${SUBNET_OVERLAY[@]}" "$@"
}
# shellcheck disable=SC1091
. "$HERE/journal-records.sh"
# shellcheck disable=SC1091
. "$HERE/evidence-capture.sh"
# shellcheck disable=SC1091
. "$HERE/journal-drill-lib.sh"
capture_problem="stores not captured yet"
psql_db() { compose exec -T postgres psql -U postgres -d pointsman -qAt -v ON_ERROR_STOP=1 "$@"; }
fixture_down() {   # only OUR device and OUR mount; the backing file stays unless the drill passed
  set +e
  if [ "$MOUNTED" = 1 ]; then umount "$MNT" >> "$EVIDENCE/fixture/cleanup.log" 2>&1 && MOUNTED=0; fi
  if [ -n "$DEV" ] && [ "$(losetup -n -O BACK-FILE "$DEV" 2>/dev/null | tr -d ' ')" = "$IMG" ]; then
    losetup -d "$DEV" >> "$EVIDENCE/fixture/cleanup.log" 2>&1; fi
  echo "after cleanup: mounted=$(findmnt -n "$MNT" >/dev/null 2>&1 && echo yes || echo no) loop=$(losetup -j "$IMG" | wc -l)" >> "$EVIDENCE/fixture/cleanup.log"
}
finish() {
  local rc=$?
  set +e +o pipefail
  [ -n "${S4_RUN_DIR:-}" ] && wc -l < "$SENT" | tr -d ' ' > "$S4_RUN_DIR/requests-actual"
  compose exec -T alert-sink cat /records/alerts.jsonl > "$EVIDENCE/sink-alerts.jsonl" 2>/dev/null
  if [ "$rc" = 0 ] && [ "$FAILED" = 0 ] && [ -z "$capture_problem" ]; then
    drill_set_verdict PASS 0 "low-space drill: $(grep -c ^PASS "$V") checks"
    drill_finish                      # PASS with complete capture: the disposable stack is removed (verified)
  else
    # batch 53: a FAILED fixture stays stopped and retained - no compose down, no volume removal
    compose logs --no-color --timestamps > "$EVIDENCE/compose-logs-at-exit.txt" 2>&1
    compose stop -t 30 > "$EVIDENCE/stop.log" 2>&1
    verdict_word=FAIL; verdict_rc=1
    echo "TERMINAL FAIL rc=1 rc=$rc failed_checks=$FAILED capture='${capture_problem}' (stack stopped and retained) $(stamp)" | tee -a "$STATUS"
  fi
  fixture_down
  if [ "$verdict_word" = PASS ] && [ "$MOUNTED" = 0 ] && [ "$(losetup -j "$IMG" | wc -l)" = 0 ]; then rm -f "$IMG"; echo "backing file removed after PASS" >> "$EVIDENCE/fixture/cleanup.log"; fi
  exit "$verdict_rc"
}
trap finish EXIT
wait_ready() { for _ in $(seq 1 150); do curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/health/readiness" 2>/dev/null | grep -q '"status":"UP"' && return 0; sleep 2; done; return 1; }
post_admin() { curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' --data "$2" "http://127.0.0.1:$GATEWAY_PORT$1"; }
OUT="$EVIDENCE/client-outcomes.raw"; : > "$OUT"
chat() {   # chat <phase> <n> -> status; one client row per attempt (reconciler columns)
  local id="ls-$1-$2-$$" s st code; s=$(date +%s%3N); echo x >> "$SENT"
  st="$(curl -sS -o "$EVIDENCE/last.body" -w '%{http_code}' -m 30 -H "Authorization: Bearer $API_KEY" -H 'Content-Type: application/json' \
    -H 'X-Cache-Control: no-cache' -H "X-Request-ID: $id" \
    --data "$(jq -nc --arg c "lowspace $id" '{model:"gpt-load",messages:[{role:"user",content:$c}],max_tokens:16}')" \
    "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" 2>/dev/null || echo 000)"
  code="$(jq -r '.error.code // "(none)"' "$EVIDENCE/last.body" 2>/dev/null || echo unparsed)"
  echo "$id,syn,WARMUP,A,$s,$(( $(date +%s)000 - s )),$st,$code,yes,,0,no,no,20" >> "$OUT"
  echo "$st/$code"
}
usable() {   # scrape to a file first: an awk that exits early would SIGPIPE curl, and under pipefail that killed run c3 (rc 23)
  curl -fsS -o "$EVIDENCE/.scrape" "http://127.0.0.1:$GATEWAY_PORT/actuator/prometheus" 2>/dev/null || { echo ""; return 0; }
  awk '/^gateway_usage_journal_volume_usable_bytes/ {print $2; exit}' "$EVIDENCE/.scrape"
}
sink() { compose exec -T alert-sink cat /records/alerts.jsonl 2>/dev/null || true; }
wait_sink() {   # wait_sink <alertname> <firing|resolved> <after epoch> <timeout s> -> yes|no
  local i; for i in $(seq 1 "$4"); do
    sink | jq -e -s --arg a "$1" --arg s "$2" --argjson t "$3" 'map(select(.alertname == $a and .status == $s and .received_at >= $t)) | length > 0' >/dev/null 2>&1 && { echo yes; return; }
    sleep 1; done; echo no; }

# ---------------------------------------------------------------------------------------------------------- fixture
step FIXTURE
mkdir -p "$EVIDENCE/fixture" "$MNT"
fallocate -l "$FIXTURE_BYTES" "$IMG"
DEV="$(losetup --find --show "$IMG")"
backing="$(losetup -n -O BACK-FILE "$DEV" | tr -d ' ')"
[ "$backing" = "$IMG" ] && [ "$(losetup -j "$IMG" | wc -l)" = 1 ] || { echo "loop device $DEV does not map to exactly $IMG ($backing)" >&2; exit 3; }
{ echo "image $IMG $(stat -c %s "$IMG") bytes"; echo "device $DEV backing $backing"; losetup -l "$DEV"; } > "$EVIDENCE/fixture/identity.txt"
mkfs.ext4 -q -F -m 0 -L pmlowspace "$DEV" > "$EVIDENCE/fixture/mkfs.log" 2>&1
mount -o nodev,nosuid,noexec "$DEV" "$MNT"; MOUNTED=1
mkdir -p "$MNT/journal" "$MNT/filler"
findmnt -n -o SOURCE,FSTYPE,SIZE,AVAIL "$MNT" >> "$EVIDENCE/fixture/identity.txt"

# ---------------------------------------------------------------------------------------------------------- stack
step SETUP
compose config > "$EVIDENCE/compose-effective.yml" 2>&1
compose build gateway > "$EVIDENCE/build.log" 2>&1
GW_IMAGE="$(compose config --images | grep -E 'gateway' | head -1)"
uid="$(docker run --rm --entrypoint id "$GW_IMAGE" -u)"; gid="$(docker run --rm --entrypoint id "$GW_IMAGE" -g)"
chown "$uid:$gid" "$MNT/journal"; echo "journal owner $uid:$gid" >> "$EVIDENCE/fixture/identity.txt"
compose up --detach gateway wiremock prometheus alertmanager alert-sink > "$EVIDENCE/compose-up.log" 2>&1
wait_ready || { echo "gateway never ready" >&2; exit 3; }
GATEWAY_ID="$(compose ps -q gateway)"; JOURNAL="$MNT/journal"
docker inspect -f '{{.Name}} {{.Image}} {{.Config.Image}}' $(compose ps -q) > "$EVIDENCE/container-images.txt"
docker inspect -f '{{range .Mounts}}{{.Type}} {{.Source}} -> {{.Destination}}{{println}}{{end}}' "$GATEWAY_ID" > "$EVIDENCE/gateway-mounts.txt"
check fixture.gateway_journal_is_the_loop_mount "bind $MNT/journal -> /data/usage" "$(grep ' -> /data/usage' "$EVIDENCE/gateway-mounts.txt" | head -1)"
check fixture.gateway_sees_ext4_at_data_usage ext4 "$(docker exec "$GATEWAY_ID" awk '$5 == "/data/usage" {for (i = 1; i <= NF; i++) if ($i == "-") {print $(i + 1); exit}}' /proc/self/mountinfo)"
check fixture.journal_volume_check_accepted_it yes "$(docker logs "$GATEWAY_ID" 2>&1 | grep -q 'Usage journal volume verified: /data/usage is on mount /data/usage (ext4)' && echo yes || echo no)"
org="$(post_admin /admin/organizations '{"name":"lowspace","max_budget":10000}' | jq -er .id)"
key="$(post_admin "/admin/organizations/$org/keys" '{"label":"lowspace","kind":"service","budget_usd":5000,"rate_limit_rpm":1000000,"rate_limit_tpm":1000000000}')"
API_KEY="$(jq -er .key <<<"$key")"; KEY_ID="$(jq -er .id <<<"$key")"
post_admin /admin/registry/models '{"provider_name":"openai","model_id":"gpt-load","input_per1k":0.0002,"output_per1k":0.0006,"context_window":128000,"capabilities":{"token_encoding":"cl100k_base"},"enabled":true}' > /dev/null
for i in $(seq 1 30); do [ "$(chat startup "$i")" = "200/(none)" ] && break; sleep 1; done

# ---------------------------------------------------------------------------------------------------------- healthy
step HEALTHY
ok=0; for i in $(seq 1 20); do [ "$(chat healthy "$i")" = "200/(none)" ] && ok=$((ok + 1)); done
check healthy.served 20 "$ok"
u0="$(usable)"; observed healthy.usable_bytes "$u0"
check healthy.usable_above_1gib yes "$(awk -v u="$u0" 'BEGIN {print (u + 0 >= 1073741824) ? "yes" : "no"}')"

# ---------------------------------------------------------------------------------------------------------- low
step LOW
avail="$(findmnt -n -b -o AVAIL "$MNT")"; fill=$(( avail - 900 * 1048576 ))   # leave ~900 MiB: below 1 GiB, room to journal
[ "$fill" -gt 0 ] && fallocate -l "$fill" "$MNT/filler/low.bin"
t_low="$(date +%s)"; observed low.filesystem_avail_bytes "$(findmnt -n -b -o AVAIL "$MNT")"
sleep 20; u1="$(usable)"; observed low.gauge_usable_bytes "$u1"
check low.gauge_sees_below_1gib yes "$(awk -v u="$u1" 'BEGIN {print (u != "" && u + 0 < 1073741824) ? "yes" : "no"}')"
low_ok=0; low_n=0; end=$(( t_low + LOW_WAIT_S ))
fired=no
while [ "$(date +%s)" -lt "$end" ]; do
  low_n=$((low_n + 1)); [ "$(chat low "$low_n")" = "200/(none)" ] && low_ok=$((low_ok + 1))
  if sink | jq -e -s --argjson t "$t_low" 'map(select(.alertname == "JournalVolumeLowSpace" and .status == "firing" and .received_at >= $t)) | length > 0' >/dev/null 2>&1; then fired=yes; break; fi
  sleep 2
done
check low.served_while_low "$low_n" "$low_ok"
check low.alert_fired_at_sink yes "$fired"
first="$(sink | jq -s --argjson t "$t_low" '[.[] | select(.alertname == "JournalVolumeLowSpace" and .status == "firing" and .received_at >= $t) | .received_at] | min // empty')"
observed low.alert_received_after_s "$([ -n "$first" ] && python3 -c "print(round($first - $t_low, 1))" || echo none)"
check low.alert_not_before_its_5m_duration yes "$([ -n "$first" ] && python3 -c "print('yes' if $first - $t_low >= 270 else 'no')" || echo no)"

# ---------------------------------------------------------------------------------------------------------- full
step FULL
avail="$(findmnt -n -b -o AVAIL "$MNT")"; fill=$(( avail - 64 * 1024 )); [ "$fill" -gt 0 ] && fallocate -l "$fill" "$MNT/filler/full.bin" || true
observed full.filesystem_avail_bytes "$(findmnt -n -b -o AVAIL "$MNT")"
: > "$EVIDENCE/full-statuses.txt"
for i in $(seq 1 40); do chat full "$i" >> "$EVIDENCE/full-statuses.txt"; done
observed full.statuses "$(sort "$EVIDENCE/full-statuses.txt" | uniq -c | tr -s ' ' | tr '\n' ';')"
# no documented contract names the disk-full answer; the strict reading: served, or the journal's own typed refusal
check full.no_untyped_failure 0 "$(grep -vE '^200/\(none\)$|^503/accounting_unavailable$' "$EVIDENCE/full-statuses.txt" | wc -l | tr -d ' ')"
docker logs --since 2m "$GATEWAY_ID" 2>&1 | grep -iE 'no space|ENOSPC|journal' | tail -50 > "$EVIDENCE/full-gateway-log.txt" || true

# ---------------------------------------------------------------------------------------------------------- restored
step RESTORED
rm -f "$MNT/filler/full.bin" "$MNT/filler/low.bin"; t_up="$(date +%s)"
observed restored.filesystem_avail_bytes "$(findmnt -n -b -o AVAIL "$MNT")"
ok=0; for i in $(seq 1 30); do [ "$(chat restored "$i")" = "200/(none)" ] && ok=$((ok + 1)); sleep 1; done
check restored.served_again yes "$([ "$ok" -ge 25 ] && echo yes || echo "no:$ok")"
check restored.alert_resolved_at_sink yes "$(wait_sink JournalVolumeLowSpace resolved "$t_up" 240)"

# ---------------------------------------------------------------------------------------------------------- accounting
step ACCOUNTING
sleep 10
compose stop -t 60 gateway > "$EVIDENCE/gateway-stop.log" 2>&1
S="$EVIDENCE/accounting"; mkdir -p "$S"
{ echo "client_request_id,cohort,phase,replica,started_at_ms,latency_ms,http_status,error_code,id_echoed,cache_header,stream_chunks,stream_done,cancelled,prompt_chars"; cat "$OUT"; } > "$S/client-outcomes.csv"
capture_problem=""
drill_capture_quiescent "$S" "gateway stopped after the drill; postgres running with no client" || { echo "capture incomplete" >&2; exit 4; }
# batch 55: the fake provider's own journal as MANDATORY receipts - "no unjournaled dispatch" is judged from the provider's
# side too, not only from the gateway's records
curl -fsS -m 120 "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests?limit=100000" > "$S/capture/provider-receipts.json" 2> "$S/capture/provider-receipts.err" \
  || echo "provider receipts not captured" >> "$EVIDENCE/facts.txt"
RECON_RC=0
RECONCILE_REQUIRE_RECEIPTS=1 RECONCILE_REQUIRE_CAPTURE=1 FIXTURE_JOURNAL_ENTRIES=0 RECONCILE_SINCE="" \
  RECONCILE_EXPECTED_CALL_COST="$CALL_COST" "$HERE/reconcile.sh" "$S" > "$S/reconcile.log" 2>&1 || RECON_RC=$?
observed accounting.reconcile_rc_original "$RECON_RC"
check accounting.reconciler_violations_zero 0 "$(awk '/^VIOLATIONS/{v=1;next} /^[A-Z]/{v=0} v && $2 ~ /^[0-9]+$/ {s+=$2} END {print s+0}' "$S/reconciliation.txt")"
observed accounting.unexplained "$(sed -n '/^UNEXPLAINEDS/,/^NOTES/p' "$S/reconciliation.txt" | awk '$2 ~ /^[0-9]+$/ && $2 > 0' | tr -s ' ' | tr '\n' ';')"
check accounting.reconciler_required_receipts yes "$(grep -q 'provider receipts are MANDATORY' "$S/reconciliation.txt" && echo yes || echo no)"
check accounting.reconciler_inputs_complete yes "$(grep -q 'INPUTS MISSING OR MALFORMED' "$S/reconciliation.txt" && echo no || echo yes)"
# every UNEXPLAINED key must be individually proven: only client_request_without_settlement, and only for a request the
# client saw refused with the journal's typed 503 accounting_unavailable (receipts, mandatory above, are joined to the
# dispatches by the reconciler itself: a provider call with no dispatch row is its own VIOLATION/UNEXPLAINED category)
python3 - "$S" > "$EVIDENCE/unexplained-proof.txt" <<'PYU' || true
import csv, json, re, sys
s = sys.argv[1]
text = open(s + "/reconciliation.txt").read()
sec = text.split("UNEXPLAINEDS", 1)[1].split("NOTES", 1)[0]
clients = {r["client_request_id"]: r for r in csv.DictReader(open(s + "/client-outcomes.csv"))}
bad, cat = [], None
for line in sec.splitlines():
    m = re.match(r"^  ([a-z_]+)\s+(\d+)$", line)
    if m:
        cat, n = m.group(1), int(m.group(2))
        if n and cat != "client_request_without_settlement": bad.append("category %s %d" % (cat, n))
        continue
    if re.match(r"^      \.\.\. \d+ more$", line): bad.append("truncated key list in " + str(cat)); continue
    if line.startswith("      ") and cat == "client_request_without_settlement":
        k = line.split()[0]; c = clients.get(k)
        if not c or (c["http_status"], c["error_code"]) != ("503", "accounting_unavailable"): bad.append("unproven " + k)
print("UNPROVEN %d %s" % (len(bad), "; ".join(bad[:20])))
PYU
check accounting.every_unexplained_key_is_a_proven_typed_refusal "UNPROVEN 0" "$(awk 'NR == 1 {print $1, $2}' "$EVIDENCE/unexplained-proof.txt")"
compose start gateway > /dev/null 2>&1; wait_ready || true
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
