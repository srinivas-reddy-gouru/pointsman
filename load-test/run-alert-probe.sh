#!/usr/bin/env bash
# DEPLOYMENT ALERT PROBE (Step 4, G10 observability: Q10.11, Q10.13, Q10.14, Q10.16). The SHIPPED rules
# (docker/grafana/alert-rules.yml) evaluated by a real Prometheus scraping a real v1-profile gateway, routed through a
# drill-local Alertmanager to the local recording sink of recovery-alerts.compose.yml (decision D3-5: no host port, no
# external recipient; receipt there does not qualify an external notification service).
#
# Phases, in order; each writes PASS / FAIL / OBSERVED lines to verdicts.tsv. OBSERVED records a behaviour the shipped
# rules do not specify (no expectation is invented for it); the caller judges it against the register.
#   idle      warm traffic then idle: the target is up, NO alert is firing in Prometheus and none was delivered, Jev
#             series are absent and no Jev alert fires; the rule-referenced metrics absent from the scrape are listed
#             (first-use absence, Q10.11).
#   scrape    the gateway is stopped: up == 0 is recorded and its series go stale (Q10.13 scrape loss / stale series);
#             which alerts fire is OBSERVED. Restarted: up == 1 again, and over 60 s no increase()-based rule fires
#             from the counter reset (Q10.13 counter reset and recovery).
#   database  PostgreSQL stopped for DB_FAULT_S with a trickle of requests: the client statuses and every alert that
#             fires are OBSERVED; restarted: the gateway serves again and nothing stays firing (Q10.14 DB fault).
#   lowspace  NOT RUN live (see the phase): the J8 gauge's presence only.
#   override  the deployment-time threshold path: alert-policy.env copied with JEV_TARGET_DOWN_FOR=1m, rendered by the
#             shipped scripts/render-alert-rules.sh into a copy, loaded by the running Prometheus, and the loaded rule's
#             duration read back from /api/v1/rules (Q10.16). The shipped policy file governs the Jev group and the
#             gateway-availability group (GATEWAY_TARGET_DOWN_FOR, unchanged here, so only the Jev line may differ).
# Budget fence fire/resolve at the sink is Step 3 R10 evidence and is not repeated here.
# Usage: EVIDENCE=<empty dir> [PROBE_SUBNET=a.b.c.0/24] [PROBE_PROJECT=..] ./run-alert-probe.sh
# Writes requests-actual into $S4_RUN_DIR when set (the overnight launcher's request accounting).
set -Eeuo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; HERE="$ROOT/load-test"
PROJECT="${PROBE_PROJECT:-pointsman-alert-probe}"
GATEWAY_PORT="${PROBE_GATEWAY_PORT:-28086}"; POSTGRES_PORT="${PROBE_POSTGRES_PORT:-25439}"
REDIS_PORT="${PROBE_REDIS_PORT:-26385}"; WIREMOCK_PORT="${PROBE_WIREMOCK_PORT:-28093}"
DB_FAULT_S="${PROBE_DB_FAULT_S:-360}"; LOWSPACE_WAIT_S="${PROBE_LOWSPACE_WAIT_S:-420}"
EVIDENCE="${EVIDENCE:?set EVIDENCE to an empty evidence directory}"
ADMIN_USER=probeadmin; ADMIN_PASSWORD=probepass123; AUTH_PEPPER=alert-probe-pepper-not-a-secret
for c in docker curl jq python3; do command -v "$c" >/dev/null || { echo "missing $c" >&2; exit 2; }; done
[ ! -d "$EVIDENCE" ] || [ -z "$(ls -A "$EVIDENCE")" ] || { echo "evidence directory must be empty" >&2; exit 2; }
[ -z "$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT")" ] || { echo "project $PROJECT is occupied" >&2; exit 2; }
mkdir -p "$EVIDENCE"; chmod 700 "$EVIDENCE"
V="$EVIDENCE/verdicts.tsv"; : > "$V"; FAILED=0; SENT="$EVIDENCE/requests-sent"; : > "$SENT"
stamp() { date -u +%FT%TZ; }
step() { echo "$1 $(stamp)" | tee -a "$EVIDENCE/status"; }
check() { local r=FAIL; [ "$2" = "$3" ] && r=PASS; [ $r = PASS ] || FAILED=$((FAILED + 1)); printf '%s\t%s\texpected=%s\tactual=%s\n' "$r" "$1" "$2" "$3" | tee -a "$V"; }
observed() { printf 'OBSERVED\t%s\t%s\n' "$1" "$2" | tee -a "$V"; }

SUBNET_OVERLAY=()
if [ -n "${PROBE_SUBNET:-}" ]; then
  printf 'networks:\n  default:\n    ipam:\n      config:\n        - subnet: %s\n' "$PROBE_SUBNET" > "$EVIDENCE/subnet.compose.yml"
  SUBNET_OVERLAY=(-f "$EVIDENCE/subnet.compose.yml")
fi
compose() {
  JOURNAL_GATEWAY_PORT="$GATEWAY_PORT" JOURNAL_POSTGRES_PORT="$POSTGRES_PORT" JOURNAL_REDIS_PORT="$REDIS_PORT" \
  JOURNAL_WIREMOCK_PORT="$WIREMOCK_PORT" JOURNAL_WIREMOCK_DIR="$HERE/wiremock" DRILL_MANIFEST=true \
  POINTSMAN_AUTH_PEPPER="$AUTH_PEPPER" POINTSMAN_KEY_ENVIRONMENT=test POSTGRES_PASSWORD=postgres \
  POINTSMAN_ADMIN_USERNAME="$ADMIN_USER" POINTSMAN_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  docker compose -p "$PROJECT" -f "$ROOT/docker/docker-compose.yml" -f "$HERE/journal-recovery.compose.yml" \
    -f "$ROOT/docker/docker-compose.v1.yml" -f "$HERE/recovery-alerts.compose.yml" "${SUBNET_OVERLAY[@]}" "$@"
}
finish() {
  local rc=$?
  compose logs --no-color --timestamps > "$EVIDENCE/compose-logs.txt" 2>&1 || true
  compose exec -T alert-sink cat /records/alerts.jsonl > "$EVIDENCE/sink-alerts.jsonl" 2>/dev/null || true
  compose ps -a > "$EVIDENCE/ps-final.txt" 2>&1 || true
  [ -n "${S4_RUN_DIR:-}" ] && wc -l < "$SENT" | tr -d ' ' > "$S4_RUN_DIR/requests-actual"
  echo "requests sent: $(wc -l < "$SENT" | tr -d ' ')" >> "$EVIDENCE/facts.txt"
  if [ "$rc" = 0 ] && [ "$FAILED" = 0 ]; then
    echo "TERMINAL PASS $(grep -c ^PASS "$V") checks, $(grep -c ^OBSERVED "$V") observations $(stamp)" | tee -a "$EVIDENCE/status"
  else
    echo "TERMINAL FAIL rc=$rc failed_checks=$FAILED $(stamp)" | tee -a "$EVIDENCE/status"; [ "$rc" != 0 ] || rc=1
  fi
  compose stop -t 30 > "$EVIDENCE/stop.log" 2>&1 || true   # stopped, never removed: the caller removes after sealing
  exit "$rc"
}
trap finish EXIT

prom() { compose exec -T prometheus wget -qO- "http://localhost:9090/api/v1/$1" 2>/dev/null; }
promq() { prom "query?query=$(python3 -c 'import sys,urllib.parse;print(urllib.parse.quote(sys.argv[1]))' "$1")"; }
firing() {   # the firing alert names, comma-joined; "query-failed" (never an empty, passing answer) when Prometheus did not answer
  local out; out="$(promq 'ALERTS{alertstate="firing"}' || true)"
  jq -er 'select(.status == "success") | [.data.result[].metric.alertname] | unique | join(",")' <<<"$out" 2>/dev/null || echo query-failed
}
sink() { compose exec -T alert-sink cat /records/alerts.jsonl 2>/dev/null || true; }
sink_has() {   # sink_has <alertname> <firing|resolved> <after epoch> -> yes|no
  if sink | jq -e -s --arg a "$1" --arg s "$2" --argjson t "$3" 'map(select(.alertname == $a and .status == $s and .received_at >= $t)) | length > 0' >/dev/null 2>&1; then echo yes; else echo no; fi
}
wait_sink() { local i; for i in $(seq 1 "$4"); do [ "$(sink_has "$1" "$2" "$3")" = yes ] && { echo yes; return; }; sleep 1; done; echo no; }
wait_ready() { for _ in $(seq 1 150); do curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/health/readiness" 2>/dev/null | grep -q '"status":"UP"' && return 0; sleep 2; done; return 1; }
post_admin() { curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' --data "$2" "http://127.0.0.1:$GATEWAY_PORT$1"; }
chat() {   # chat <tag> -> HTTP status
  echo x >> "$SENT"   # a file, not a variable: chat runs inside $(...) and a subshell's counter is lost (run alerts-1 charged 0)
  curl -sS -o /dev/null -w '%{http_code}' -m 20 -H "Authorization: Bearer $API_KEY" -H 'Content-Type: application/json' -H 'X-Cache-Control: no-cache' \
    --data "$(jq -nc --arg c "alert probe $1" '{model:"gpt-load",messages:[{role:"user",content:$c}],max_tokens:16}')" \
    "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" 2>/dev/null || echo 000
}
up_value() { local out; out="$(promq 'up{job="gateway"}' || true)"; jq -er 'select(.status == "success") | .data.result[0].value[1] // "absent"' <<<"$out" 2>/dev/null || echo query-failed; }
wait_up() { local i; for i in $(seq 1 "$2"); do [ "$(up_value)" = "$1" ] && { echo "$1"; return; }; sleep 1; done; up_value; }

# ---------------------------------------------------------------------------------------------------------- setup
step SETUP
{ echo "started=$(stamp)"; echo "source=$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"
  echo "rules sha256 $(sha256sum "$ROOT/docker/grafana/alert-rules.yml" | cut -d' ' -f1)"
  echo "db fault ${DB_FAULT_S}s; lowspace wait ${LOWSPACE_WAIT_S}s; subnet ${PROBE_SUBNET:-docker-assigned}"; } > "$EVIDENCE/facts.txt"
compose up --detach --build gateway wiremock prometheus alertmanager alert-sink > "$EVIDENCE/compose-up.log" 2>&1
wait_ready || { echo "gateway never ready" >&2; exit 3; }
compose images > "$EVIDENCE/images.txt" 2>&1 || true
docker inspect -f '{{.Name}} {{.Image}} {{.Config.Image}}' $(compose ps -q) > "$EVIDENCE/container-images.txt"
org_id="$(post_admin /admin/organizations '{"name":"alert-probe","max_budget":10000}' | jq -er .id)"
key="$(post_admin "/admin/organizations/$org_id/keys" '{"label":"alert-probe","kind":"service","budget_usd":5000,"rate_limit_rpm":1000000,"rate_limit_tpm":1000000000}')"
API_KEY="$(jq -er .key <<<"$key")"
post_admin /admin/registry/models '{"provider_name":"openai","model_id":"gpt-load","input_per1k":0.0002,"output_per1k":0.0006,"context_window":128000,"capabilities":{"token_encoding":"cl100k_base"},"enabled":true}' > "$EVIDENCE/registry-model.json"
T0="$(date +%s)"

# ---------------------------------------------------------------------------------------------------------- idle
step IDLE
ok=0; for n in $(seq 1 20); do [ "$(chat "warm $n")" = 200 ] && ok=$((ok + 1)); done
check idle.warm_requests_served 20 "$ok"
sleep 90
check idle.target_up 1 "$(wait_up 1 30)"
check idle.no_alert_firing "" "$(firing)"
check idle.nothing_delivered_to_sink 0 "$(sink | jq -s 'map(select(.status == "firing")) | length')"
check idle.jev_enabled_series_absent_or_zero yes "$(promq 'pointsman_jev_enabled == 1' | jq -r 'if .status != "success" then "query-failed" elif (.data.result | length) == 0 then "yes" else "no" end')"
prom "rules" > "$EVIDENCE/rules-loaded.json"
check idle.shipped_rules_loaded yes "$(jq -r '[.data.groups[].rules[] | select(.type == "alerting")] | if length > 0 then "yes" else "no" end' "$EVIDENCE/rules-loaded.json")"
# first-use absence: every metric name a loaded rule references, and whether the scrape has it yet
jq -r '.data.groups[].rules[].query' "$EVIDENCE/rules-loaded.json" | grep -oE '\b(gateway|pointsman)_[a-z0-9_]+' | sed -E 's/_(bucket|count|sum)$//' | sort -u > "$EVIDENCE/rule-metrics.txt"
curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/prometheus" > "$EVIDENCE/scrape-idle.txt"
absent=""; while read -r m; do grep -qE "^${m}(\{| )" "$EVIDENCE/scrape-idle.txt" || absent="$absent $m"; done < "$EVIDENCE/rule-metrics.txt"
observed idle.rule_metrics_absent_from_scrape "${absent:- none}"
check idle.absent_first_use_metrics_raise_no_alert "" "$(firing)"

# ---------------------------------------------------------------------------------------------------------- scrape
step SCRAPE
# Batch 53 (owner decision: a gateway-down alert independent of Jev): the SHIPPED GatewayTargetDown (for: the rendered
# GATEWAY_TARGET_DOWN_FOR, 5m by default) must FIRE AT THE SINK after the target has been down that long - never before -
# and RESOLVE AT THE SINK after the gateway is back. Judged on the receiver's own records (received_at and the alert's
# startsAt/endsAt), so a stale series or an earlier record cannot pass for this failure or this repair.
DOWN_FOR_S="$(python3 - "$ROOT/docker/grafana/alert-policy.env" <<'PYD'
import re, sys
v = next(l.split("=", 1)[1].strip() for l in open(sys.argv[1]) if l.startswith("GATEWAY_TARGET_DOWN_FOR="))
n, u = int(re.match(r"(\d+)([smhd])", v).group(1)), re.match(r"(\d+)([smhd])", v).group(2)
print(n * {"s": 1, "m": 60, "h": 3600, "d": 86400}[u])
PYD
)"
echo "GATEWAY_TARGET_DOWN_FOR ${DOWN_FOR_S}s (from alert-policy.env)" >> "$EVIDENCE/facts.txt"
check scrape.jev_disabled_for_this_test yes "$(promq 'pointsman_jev_enabled == 1' | jq -r 'if .status != "success" then "query-failed" elif (.data.result | length) == 0 then "yes" else "no" end')"
check scrape.gateway_target_down_rule_loaded yes "$(prom rules | jq -r '[.data.groups[].rules[] | select(.name == "GatewayTargetDown")] | if length == 1 then "yes" else "no" end')"
t="$(date +%s)"; compose stop -t 30 gateway > "$EVIDENCE/scrape-stop.log" 2>&1; t_down="$(date +%s)"
check scrape.up_zero_recorded 0 "$(wait_up 0 30)"
sleep 20
check scrape.gateway_series_stale yes "$(promq 'gateway_usage_journal_held' | jq -r 'if .status != "success" then "query-failed" elif (.data.result | length) == 0 then "yes" else "no" end')"
# not before the declared duration: nothing for GatewayTargetDown at the sink before t_down + DOWN_FOR - 30 s of scrape slack
sleep $(( DOWN_FOR_S - 60 > 0 ? DOWN_FOR_S - 60 : 0 ))
check scrape.target_down_not_delivered_before_its_duration no "$(sink_has GatewayTargetDown firing "$t_down")"
fired="$(wait_sink GatewayTargetDown firing "$t_down" 240)"
check scrape.target_down_fired_at_sink yes "$fired"
sink > "$EVIDENCE/sink-after-down.jsonl"
python3 - "$EVIDENCE/sink-after-down.jsonl" "$t_down" "$DOWN_FOR_S" > "$EVIDENCE/target-down-timing.json" <<'PYT'
import json, sys
from datetime import datetime
recs = [json.loads(l) for l in open(sys.argv[1]) if l.strip()]
t, d = float(sys.argv[2]), int(sys.argv[3])
f = [r for r in recs if r.get("alertname") == "GatewayTargetDown" and r.get("status") == "firing" and r["received_at"] >= t]
first = min(f, key=lambda r: r["received_at"]) if f else None
starts = first.get("startsAt") if first else None
def ts(v):
    v = v.replace("Z", "+00:00")
    if "." in v:
        head, frac = v.split(".", 1); tz = frac[frac.index("+"):] if "+" in frac else "+00:00"
        v = head + "." + frac.split("+")[0][:6] + tz
    return datetime.fromisoformat(v).timestamp()
st = ts(starts) if starts else None
print(json.dumps({"down_at": t, "first_received_at": first["received_at"] if first else None,
                  "received_after_s": round(first["received_at"] - t, 1) if first else None,
                  "starts_at": starts, "starts_after_s": round(st - t, 1) if st else None, "for_s": d,
                  "instance": (first or {}).get("labels", {}).get("instance")}))
PYT
observed scrape.target_down_timing "$(cat "$EVIDENCE/target-down-timing.json")"
check scrape.target_down_delivered_no_earlier_than_its_duration yes "$(jq -r --argjson d "$DOWN_FOR_S" 'if .received_after_s != null and .received_after_s >= ($d - 30) then "yes" else "no" end' "$EVIDENCE/target-down-timing.json")"
observed scrape.alerts_firing_while_target_down "$(firing | sed 's/^$/none/')"
compose start gateway > "$EVIDENCE/scrape-start.log" 2>&1; wait_ready || { echo "gateway did not come back" >&2; exit 3; }
t_up="$(date +%s)"
check scrape.up_restored 1 "$(wait_up 1 30)"
check scrape.target_down_resolved_at_sink yes "$(wait_sink GatewayTargetDown resolved "$t_up" 240)"
sink > "$EVIDENCE/sink-after-up.jsonl"
check scrape.resolution_record_is_new_and_ends_after_restart yes "$(python3 - "$EVIDENCE/sink-after-up.jsonl" "$t_up" <<'PYR'
import json, sys
from datetime import datetime
t = float(sys.argv[2])
def ts(v):
    v = v.replace("Z", "+00:00")
    if "." in v:
        head, frac = v.split(".", 1); tz = frac[frac.index("+"):] if "+" in frac else "+00:00"
        v = head + "." + frac.split("+")[0][:6] + tz
    return datetime.fromisoformat(v).timestamp()
ok = [r for r in (json.loads(l) for l in open(sys.argv[1]) if l.strip())
      if r.get("alertname") == "GatewayTargetDown" and r.get("status") == "resolved" and r["received_at"] >= t
      and r.get("endsAt") and ts(r["endsAt"]) >= t - 30]
print("yes" if ok else "no")
PYR
)"
ok=0; for n in $(seq 1 10); do [ "$(chat "after restart $n")" = 200 ] && ok=$((ok + 1)); done
check scrape.served_after_restart 10 "$ok"
sleep 60
check scrape.counter_reset_raises_no_alert "" "$(firing)"

# ---------------------------------------------------------------------------------------------------------- database
step DATABASE
t="$(date +%s)"; compose stop -t 30 postgres > "$EVIDENCE/db-stop.log" 2>&1
: > "$EVIDENCE/db-fault-statuses.txt"; end=$(( $(date +%s) + DB_FAULT_S ))
while [ "$(date +%s)" -lt "$end" ]; do echo "$(date +%s) $(chat "db fault")" >> "$EVIDENCE/db-fault-statuses.txt"; sleep 5; done
observed database.client_statuses_during_fault "$(awk '{print $2}' "$EVIDENCE/db-fault-statuses.txt" | sort | uniq -c | tr -s ' ' | tr '\n' ';')"
check database.no_200_while_database_down 0 "$(awk '$2 == 200' "$EVIDENCE/db-fault-statuses.txt" | wc -l | tr -d ' ')"
observed database.alerts_firing_during_fault "$(firing | sed 's/^$/none/')"
observed database.alerts_delivered_during_fault "$(sink | jq -r -s --argjson t "$t" 'map(select(.status == "firing" and .received_at >= $t) | .alertname) | unique | join(",") | if . == "" then "none" else . end')"
curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/prometheus" > "$EVIDENCE/scrape-db-fault.txt" 2>/dev/null || true
compose start postgres > "$EVIDENCE/db-start.log" 2>&1
ok=0; for i in $(seq 1 60); do [ "$(chat "db recovered $i")" = 200 ] && { ok=1; break; }; sleep 2; done
check database.serves_after_recovery 1 "$ok"
sleep 90
observed database.alerts_firing_90s_after_recovery "$(firing | sed 's/^$/none/')"

# ---------------------------------------------------------------------------------------------------------- override
step OVERRIDE
O="$EVIDENCE/override"; mkdir -p "$O/repo/docker/grafana" "$O/repo/scripts"
cp "$ROOT/docker/grafana/alert-policy.env" "$ROOT/docker/grafana/alert-rules.jev.tmpl.yml" "$ROOT/docker/grafana/alert-rules.gateway.tmpl.yml" \
  "$ROOT/docker/grafana/alert-rules.yml" "$O/repo/docker/grafana/"
cp "$ROOT/scripts/render-alert-rules.sh" "$O/repo/scripts/"
sed -i.bak 's/^JEV_TARGET_DOWN_FOR=.*/JEV_TARGET_DOWN_FOR=1m/' "$O/repo/docker/grafana/alert-policy.env"
rc=0; bash "$O/repo/scripts/render-alert-rules.sh" > "$O/render.log" 2>&1 || rc=$?; check override.render_exit 0 "$rc"
check override.rendered_file_changed yes "$(cmp -s "$O/repo/docker/grafana/alert-rules.yml" "$ROOT/docker/grafana/alert-rules.yml" && echo no || echo yes)"
diff "$ROOT/docker/grafana/alert-rules.yml" "$O/repo/docker/grafana/alert-rules.yml" > "$O/rules.diff" || true
check override.only_jev_target_down_duration_changed 1 "$(grep -c '^>' "$O/rules.diff")"
# load the rendered file into a SECOND, disposable Prometheus (same image, same drill config, project network) and read
# the loaded rule back: the running one keeps its shipped rules, so the comparison is shipped vs overridden, both loaded
pc="$(compose ps -q prometheus)"; pimg="$(docker inspect -f '{{.Image}}' "$pc")"
pnet="$(docker inspect -f '{{range $k, $v := .NetworkSettings.Networks}}{{$k}}{{end}}' "$pc")"
# rules only, no alerting section and no scrape: the second instance must never notify the drill's sink
printf 'global:\n  evaluation_interval: 5s\nrule_files:\n  - /etc/prometheus/alert-rules.yml\n' > "$O/override-prometheus.yml"
docker create --name "$PROJECT-override-prom" --label "com.docker.compose.project=$PROJECT" --network "$pnet" \
  "$pimg" --config.file=/etc/prometheus/override.yml > "$O/second-prometheus.id"
# copied in, not bind-mounted: the evidence directory is 0700 and Prometheus runs as nobody
docker cp "$O/repo/docker/grafana/alert-rules.yml" "$PROJECT-override-prom:/etc/prometheus/alert-rules.yml"
docker cp "$O/override-prometheus.yml" "$PROJECT-override-prom:/etc/prometheus/override.yml"
docker start "$PROJECT-override-prom" > /dev/null
loaded=""; for _ in $(seq 1 30); do
  loaded="$(docker exec "$PROJECT-override-prom" wget -qO- http://localhost:9090/api/v1/rules 2>/dev/null \
    | jq -r '[.data.groups[].rules[] | select(.name == "JevTargetDown") | .duration] | first // empty' 2>/dev/null || true)"
  [ -n "$loaded" ] && break; sleep 1; done
docker logs "$PROJECT-override-prom" > "$O/second-prometheus.log" 2>&1 || true
docker rm -f "$PROJECT-override-prom" > /dev/null 2>&1 || true
check override.loaded_rule_duration_seconds 60 "${loaded:-not-loaded}"
check override.shipped_rule_duration_seconds 300 "$(jq -r '[.data.groups[].rules[] | select(.name == "JevTargetDown") | .duration] | first // "missing"' "$EVIDENCE/rules-loaded.json")"
check override.shipped_file_untouched "$(awk '/rules sha256/ {print $3}' "$EVIDENCE/facts.txt")" "$(sha256sum "$ROOT/docker/grafana/alert-rules.yml" | cut -d' ' -f1)"

# ---------------------------------------------------------------------------------------------------------- lowspace
# NOT RUN by design (9 Oct 2026, run alerts-1): JournalVolumeLowSpace needs usable < 1 GiB on a PERSISTENT volume. A
# tmpfs volume is refused at boot by JournalVolumeCheck ("not on a persistent volume of its own") - the guard working -
# and a small persistent filesystem needs a host loop mount, a host-level change the overnight permit forbids. The rule
# is covered by promtool (alert-rules.test.yml) and the gauge's presence in the scrape is recorded here.
check lowspace.usable_bytes_gauge_exported yes "$(grep -q '^gateway_usage_journal_volume_usable_bytes' "$EVIDENCE/scrape-idle.txt" && echo yes || echo no)"
observed lowspace.live_firing "NOT RUN: needs a small persistent filesystem (loop mount) - outside the permit"

step DONE
