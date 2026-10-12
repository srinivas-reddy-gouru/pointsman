# Step 3, B5: the RECOVERY ACCEPTANCE mode of run-backup-restore.sh (RESTORE_ACCEPTANCE=true; requires RESTORE_V1=true).
# Sourced by run-backup-restore.sh, which owns the stack, the helpers (compose, chat, check, record, psql_q, journal_scan,
# redis_counters, provider_count) and the order of the phases. Contract: STEP-03-RECOVERY-CONTRACT.md section 4 (R1-R10)
# as repaired after review 49. The cases and the checks each REQUIRES are frozen in recovery-acceptance-cases.json;
# recovery-acceptance-summary.py decides each case from them (a missing check is INCOMPLETE, never a pass).
#
# THE LINEAGE. One deployment's history, in order:
#   seed -> stopped-write backup -> window (acknowledged requests; organisation C budgeted for the first time) ->
#   FAILURE 1 (two settlements held in the journal - one above its reservation, one below - and one request still at
#   the provider: the gateway is killed, PostgreSQL is lost) ->
#   RESTORE A (PostgreSQL from the backup, counter store retained, declared): every tag held; evidence; attest from the
#   fixture truth; held records archived; reopened traffic; a restart ->
#   FAILURE 2 (the gateway is killed again, the counter store is lost, PostgreSQL is restored AGAIN from the same backup -
#   from before restore A's attestations; the journal volume, with restore A's archive, survives) ->
#   RESTORE B (counter store lost, declared): every tag held; the ARCHIVED held records count again because their
#   inclusions were lost (review 49, F4); attest; one attestation interrupted between its commit and its activation (R9).
#
# THE ORACLE (recovery-oracle.py) reads only the drill's own fixture: fixture.json (the organisations and keys the drill
# created, the calendar bucket) and fixture-log.jsonl (every request, what the client saw, and its liability by the stub
# contract). The expected counter population is DERIVED from the fixture and checked EXACTLY against each failure-point
# capture (review 49, F1). The in-flight request's liability is the stub's configured usage at the registered prices;
# the gateway's reservation for it is recorded beside it, never used as truth (F2).

ACC_PRICE_PROMPT_TENTHS=2   # 0.0002 USD / 1k prompt tokens  = 0.2 micros per token
ACC_PRICE_COMPLETION_TENTHS=6   # 0.0006 USD / 1k completion tokens = 0.6 micros per token
acc_micros() { echo $(( ($1 * ACC_PRICE_PROMPT_TENTHS + $2 * ACC_PRICE_COMPLETION_TENTHS) / 10 )); }
ACC_STD_MICROS="$(acc_micros 25 50)"           # the standard stub answer: 35
ACC_POS_MICROS="$(acc_micros 25 500)"          # held, completion far above the reservation's estimate: 305
ACC_NEG_MICROS="$(acc_micros 25 5)"            # held, completion far below it: 8
ACC_INFLIGHT_STUB_COMPLETION=50
ACC_INFLIGHT_LIABILITY="$(acc_micros 25 "$ACC_INFLIGHT_STUB_COMPLETION")"   # what the provider can bill for it: 35
ACC_ORACLE="$ROOT/load-test/recovery-oracle.py"
ACC_SUMMARY="$ROOT/load-test/recovery-acceptance-summary.py"
ACC_CASES="$ROOT/load-test/recovery-acceptance-cases.json"
ACC_LOG="$EVIDENCE_DIR/fixture-log.jsonl"
: >"$ACC_LOG"
ALERT_OVERLAY=(-f "$ROOT/load-test/recovery-alerts.compose.yml")
EXTRA_LOG_SERVICES="${EXTRA_LOG_SERVICES:-} prometheus alertmanager alert-sink"
ACC_INTERRUPT_TAG=""
# the focused phase's passed test ids (one per line), for the cases whose evidence is a real-Redis test rather than this
# drill (R7's expired-deduplication replay). Without it those cases are INCOMPLETE and the drill does not pass.
ACC_EXTERNAL_EVIDENCE="${RESTORE_ACC_EXTERNAL_EVIDENCE:-}"

key_id_of() {
  case "$1" in
    "${ACTIVE_KEY:-}") echo "$ACTIVE_KEY_ID" ;;
    "${KEY_A2:-}") echo "$KEY_A2_ID" ;;
    "${BUDGET_KEY:-}") echo "$BUDGET_KEY_ID" ;;
    "${REVOKED_KEY:-}") echo "$REVOKED_KEY_ID" ;;
    "${TENANT_B_KEY:-}") echo "$TENANT_B_KEY_ID" ;;
    "${ORG_C_KEY:-}") echo "$ORG_C_KEY_ID" ;;
    *) echo unknown ;;
  esac
}

# flog ack|held <key id> <label> <actual micros>
# flog inflight <key id> <label> <liability max micros> <reserved micros, information only>
# flog refused <key id> <label> <status>
flog() {
  case "$1" in
    ack|held) jq -nc --arg k "$1" --arg id "$2" --arg l "$3" --argjson m "$4" '{kind:$k,key_id:$id,label:$l,actual_micros:$m}' ;;
    inflight) jq -nc --arg id "$2" --arg l "$3" --argjson m "$4" --argjson r "$5" \
                '{kind:"inflight",key_id:$id,label:$l,liability_max_micros:$m,reserved_micros:$r}' ;;
    *) jq -nc --arg id "$2" --arg l "$3" --arg s "${4:-}" '{kind:"refused",key_id:$id,label:$l,status:$s}' ;;
  esac >>"$ACC_LOG"
}

# called by chat() for every request: a 200 from the standard stub costs ACC_STD_MICROS; anything else costs nothing
acc_log_chat() {
  if [ "$3" = 200 ]; then flog ack "$(key_id_of "$1")" "$2" "$ACC_STD_MICROS"; else flog refused "$(key_id_of "$1")" "$2" "$3"; fi
}

# acc_admin <body file> <method> <path> [json]: the status is printed, the body lands in the named file. The caller names
# the file because most calls run inside $(...), where an assignment would not survive.
acc_admin() {
  if [ -n "${4:-}" ]; then
    curl -sS -o "$1" -w '%{http_code}' -u "$ADMIN_USER:$ADMIN_PASSWORD" -X "$2" -H 'Content-Type: application/json' \
      --data "$4" "http://127.0.0.1:$GATEWAY_PORT$3" || true
  else
    curl -sS -o "$1" -w '%{http_code}' -u "$ADMIN_USER:$ADMIN_PASSWORD" -X "$2" "http://127.0.0.1:$GATEWAY_PORT$3" || true
  fi
}

# the tag of an organisation by the gateway's documented naming, computed by the oracle from the fixture
acc_tag_of_key() { jq -r --arg k "$1" '.tag_of_key[$k]' "$ACC_TRUTH"; }
acc_role_of_tag() {
  case "$1" in
    "$(acc_tag_of_key "$ACTIVE_KEY_ID")") echo org_a ;;
    "$(acc_tag_of_key "$TENANT_B_KEY_ID")") echo org_b ;;
    "$(acc_tag_of_key "$ORG_C_KEY_ID")") echo org_c ;;
    *) echo "unexpected_tag_$1" ;;
  esac
}

# ---- seed ------------------------------------------------------------------------------------------------------------
acc_seed_keys() {
  local a2 org_c c
  a2="$(issue "$ORG_A_ID" restore-active-2 gpt-restore 5)"
  KEY_A2="$(jq -er '.key' <<<"$a2")"; KEY_A2_ID="$(jq -er '.id' <<<"$a2")"
  org_c="$(post_admin /admin/organizations "$(jq -nc --arg n "restore-c-$MARKER" '{name:$n,max_budget:10}')")"
  ORG_C_ID="$(jq -er '.id' <<<"$org_c")"
  c="$(issue "$ORG_C_ID" restore-c gpt-restore 5)"
  ORG_C_KEY="$(jq -er '.key' <<<"$c")"; ORG_C_KEY_ID="$(jq -er '.id' <<<"$c")"
  record acceptance.seed.org_c_created_before_backup_never_budgeted "$ORG_C_ID"
  # the DECLARED fixture: every organisation and key the drill created (all keys carry a budget), and the calendar
  # bucket it runs in. A month rollover during the drill shows up as an unexpected counter, never as a pass.
  jq -n --arg bucket "m$(( $(date -u +%Y) * 12 + 10#$(date -u +%m) - 1 ))" \
    --arg a "$ORG_A_ID" --arg b "$ORG_B_ID" --arg c "$ORG_C_ID" \
    --arg ka "$ACTIVE_KEY_ID" --arg ka2 "$KEY_A2_ID" --arg kbud "$BUDGET_KEY_ID" --arg krev "$REVOKED_KEY_ID" \
    --arg kb "$TENANT_B_KEY_ID" --arg kc "$ORG_C_KEY_ID" \
    '{bucket:$bucket, orgs:[{id:$a,label:"org_a"},{id:$b,label:"org_b"},{id:$c,label:"org_c"}],
      keys:[{id:$ka,org:$a,label:"active"},{id:$ka2,org:$a,label:"a2"},{id:$kbud,org:$a,label:"budget"},
            {id:$krev,org:$a,label:"revoked"},{id:$kb,org:$b,label:"tenant_b"},{id:$kc,org:$c,label:"org_c"}]}' \
    >"$EVIDENCE_DIR/fixture.json"
}

acc_seed_traffic() {
  local i
  for i in 1 2; do check "acceptance.seed.key_a2_request_$i" 200 "$(chat "$KEY_A2" gpt-restore seed-a2)"; done
}

# calibration: the oracle's price arithmetic must be the gateway's, or the ground truth means nothing
acc_seed_calibration() {
  check acceptance.seed.cost_calibration_micros "$ACC_STD_MICROS" \
    "$(psql_q "select string_agg(distinct (round(cost_usd * 1000000))::bigint::text, ',') from usage_events where origin = 'UPSTREAM' and status = 200")"
  # (refusals are recorded too - 402/403/503 rows at cost 0 - and are not priced requests; host drill 1, 2026-10-09)
}

acc_window_traffic() {
  check acceptance.window.key_a2_request 200 "$(chat "$KEY_A2" gpt-restore window-a2)"
  check acceptance.window.org_c_first_budgeted_request 200 "$(chat "$ORG_C_KEY" gpt-restore window-c)"
  ACC_WINDOW_EXTRA=2
}

# ---- failure 1: two held settlements with opposite deltas, one request still at the provider -----------------------
acc_stub() {   # acc_stub <marker> <completion tokens> <delay ms>
  curl -fsS -H 'Content-Type: application/json' "http://127.0.0.1:$WIREMOCK_PORT/__admin/mappings" --data "$(jq -nc \
    --arg m "$1" --argjson c "$2" --argjson d "$3" '
    {priority:1,request:{method:"POST",urlPath:"/v1/chat/completions",
       bodyPatterns:[{matchesJsonPath:("$[?(@.messages[0].content == \"" + $m + "\")]")}]},
     response:{status:200,headers:{"Content-Type":"application/json"},fixedDelayMilliseconds:$d,
       jsonBody:{id:"chatcmpl-acc",object:"chat.completion",created:1700000000,model:"gpt-restore",
         choices:[{index:0,message:{role:"assistant",content:"acc"},finish_reason:"stop"}],
         usage:{prompt_tokens:25,completion_tokens:$c,total_tokens:(25 + $c)}}}}')" >/dev/null
}
acc_send() {   # acc_send <key> <marker> <out-name> <max-time>: background request, status in <out-name>-status.txt
  curl -sS --max-time "$4" -o "$EVIDENCE_DIR/responses/$3.json" -w '%{http_code}' \
    -H "Authorization: Bearer $1" -H 'Content-Type: application/json' -H 'X-Cache-Control: no-cache' \
    --data "$(jq -nc --arg m "$2" '{model:"gpt-restore",temperature:0,max_tokens:50,messages:[{role:"user",content:$m}]}')" \
    "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" >"$EVIDENCE_DIR/$3-status.txt" 2>"$EVIDENCE_DIR/$3.stderr"
}

acc_held_window() {
  local pos="$MARKER-held-pos" neg="$MARKER-held-neg" inflight="$MARKER-inflight" before pos_pid neg_pid f cost
  acc_stub "$pos" 500 10000
  acc_stub "$neg" 5 10000
  acc_stub "$inflight" "$ACC_INFLIGHT_STUB_COMPLETION" 180000   # still at the provider when the gateway is killed
  before="$(provider_count)"
  stub_allowance_guard 3 || { echo "acceptance: the stub-request allowance does not cover the failure window" >&2; exit 1; }
  acc_send "$ACTIVE_KEY" "$inflight" inflight 300 & ACC_INFLIGHT_PID=$!   # outlives the stub delay: never a client cancel
  acc_send "$ACTIVE_KEY" "$pos" held-pos 45 & pos_pid=$!
  acc_send "$KEY_A2" "$neg" held-neg 45 & neg_pid=$!
  for _ in $(seq 1 200); do [ "$(provider_count)" -ge $((before + 3)) ] && break; sleep 0.1; done
  [ "$(provider_count)" -ge $((before + 3)) ] || { echo "acceptance: the three window requests never all reached the provider" >&2; exit 1; }
  compose stop --timeout 0 postgres >"$EVIDENCE_DIR/held-postgres-stop.log" 2>&1
  wait "$pos_pid" || true; wait "$neg_pid" || true
  check acceptance.r5.held_positive_client_status 200 "$(cat "$EVIDENCE_DIR/held-pos-status.txt")"
  check acceptance.r5.held_negative_client_status 200 "$(cat "$EVIDENCE_DIR/held-neg-status.txt")"
  for _ in $(seq 1 80); do
    [ "$(journal_scan "$JOURNAL_DIR" count --selector request-settled)" -ge 2 ] && break; sleep 0.1
  done
  HELD_EVENT_ID=""; HELD_NEG_EVENT_ID=""
  for f in $(journal_scan "$JOURNAL_DIR" paths --selector request-settled); do
    cost="$(jq -er '(.costUsd | tonumber) * 1000000 + 0.5 | floor' "$f")"
    if [ "$cost" = "$ACC_POS_MICROS" ]; then HELD_EVENT_ID="$(jq -er '.eventId' "$f")"; held_file="$f"
    elif [ "$cost" = "$ACC_NEG_MICROS" ]; then HELD_NEG_EVENT_ID="$(jq -er '.eventId' "$f")"; neg_file="$f"; fi
  done
  check acceptance.r5.held_positive_journaled_at_its_cost yes "$([ -n "$HELD_EVENT_ID" ] && echo yes || echo no)"
  check acceptance.r5.held_negative_journaled_at_its_cost yes "$([ -n "$HELD_NEG_EVENT_ID" ] && echo yes || echo no)"
  [ -n "$HELD_EVENT_ID" ] && [ -n "$HELD_NEG_EVENT_ID" ] || { echo "acceptance: held records not journaled" >&2; exit 1; }
  # F2: actual usage above and below what was reserved - the reservation is not a bound on the bill
  check acceptance.r5.positive_actual_exceeds_its_reservation yes \
    "$(jq -r --argjson m "$ACC_POS_MICROS" '[.settlement.counters[].reservedMicros] | if all(. < $m) then "yes" else "no" end' "$held_file")"
  check acceptance.r5.negative_actual_below_its_reservation yes \
    "$(jq -r --argjson m "$ACC_NEG_MICROS" '[.settlement.counters[].reservedMicros] | if all(. > $m) then "yes" else "no" end' "$neg_file")"
  cp "$held_file" "$EVIDENCE_DIR/held-journal-entry.json"
  cp "$neg_file" "$EVIDENCE_DIR/held-neg-journal-entry.json"
  HELD_COST_MICROS="$ACC_POS_MICROS"
  HELD_DISPATCH_ID="$(jq -er '.attemptId' "$held_file")"
  flog held "$ACTIVE_KEY_ID" held-pos "$ACC_POS_MICROS"
  flog held "$KEY_A2_ID" held-neg "$ACC_NEG_MICROS"
}

# acc_truth <n> <capture>: the oracle's truth from the log as it stands, its population checked EXACTLY against the
# failure-point capture (F1); the check is mandatory in the case manifest
acc_truth() {
  local rc
  cp "$ACC_LOG" "$EVIDENCE_DIR/fixture-log-at-failure-$1.jsonl"
  set +e
  python3 "$ACC_ORACLE" truth --fixture "$EVIDENCE_DIR/fixture.json" --log "$EVIDENCE_DIR/fixture-log-at-failure-$1.jsonl" \
    --observed "$EVIDENCE_DIR/$2" >"$EVIDENCE_DIR/truth-$1.json" 2>"$EVIDENCE_DIR/truth-$1.err"
  rc=$?
  set -e
  check "acceptance.oracle.population_exact_at_failure_$1" 0 "$rc"
  record "acceptance.oracle.coverage_failures_at_failure_$1" \
    "$(jq -c '[.coverage[]? | select(.[0] == "FAIL") | .[1]]' "$EVIDENCE_DIR/truth-$1.json" 2>/dev/null || echo unreadable)"
  record "acceptance.oracle.truth_at_failure_$1" \
    "$(jq -c '.counters | to_entries | map({(.key): [.value.lower, .value.upper]}) | add' "$EVIDENCE_DIR/truth-$1.json" 2>/dev/null || echo unreadable)"
  [ "$rc" = 0 ] || { echo "acceptance: the oracle refused the failure-$1 population (see truth-$1.json)" >&2; exit 1; }
}

# with the SOURCE database briefly up after failure 1: identify the in-flight request, record its reservations beside
# its stub-contract liability, then fix the truth for restore A
acc_failure_capture() {
  local rows reserved
  ACC_INFLIGHT_REQUEST_ID="$(psql_q "select request_id from counter_reservation where state in ('PREPARED', 'ADMITTED', 'UNKNOWN')
    and request_id not in ('$HELD_EVENT_ID', '$HELD_NEG_EVENT_ID') group by request_id")"
  check acceptance.r6.exactly_one_unsettled_request_besides_the_held 1 "$(printf '%s' "$ACC_INFLIGHT_REQUEST_ID" | grep -c . || true)"
  ACC_INFLIGHT_REQUEST_ID="$(printf '%s' "$ACC_INFLIGHT_REQUEST_ID" | head -1)"
  psql_q "select counter_reservation_id, counter_key, reserved_micros, state from counter_reservation
          where request_id = '${ACC_INFLIGHT_REQUEST_ID:-none}' order by 1" >"$EVIDENCE_DIR/failure-inflight-reservations.psv"
  rows="$(grep -c . "$EVIDENCE_DIR/failure-inflight-reservations.psv" || true)"
  check acceptance.r6.inflight_request_has_reservations_at_failure yes "$([ "$rows" -ge 1 ] && echo yes || echo no)"
  check acceptance.r6.no_settlement_record_for_the_inflight_at_failure 0 \
    "$(journal_scan "$JOURNAL_DIR" count --selector request-settled --name "${ACC_INFLIGHT_REQUEST_ID:-none}*")"
  reserved="$(awk -F '|' '$3 > m { m = $3 } END { print m + 0 }' "$EVIDENCE_DIR/failure-inflight-reservations.psv")"
  record acceptance.r6.inflight_liability_by_stub_contract_micros "$ACC_INFLIGHT_LIABILITY"
  record acceptance.r6.inflight_reservation_micros_information_only "${reserved:-none}"
  flog inflight "$ACTIVE_KEY_ID" inflight "$ACC_INFLIGHT_LIABILITY" "${reserved:-0}"
  if [ -n "${ACC_INFLIGHT_PID:-}" ]; then kill "$ACC_INFLIGHT_PID" 2>/dev/null || true; wait "$ACC_INFLIGHT_PID" 2>/dev/null || true; fi
  acc_truth 1 failure-redis-counters.tsv
  ACC_TRUTH="$EVIDENCE_DIR/truth-1.json"
}

# failure 2 (before restore B): the gateway is killed with restore A's world on its journal and counter store; the
# counter store is captured (its population checked against the truth) and then lost by the caller
acc_failure2_capture() {
  compose kill gateway >"$EVIDENCE_DIR/failure2-gateway-kill.log" 2>&1
  redis_counters failure2-redis-counters.tsv
  acc_truth 2 failure2-redis-counters.tsv
  ACC_TRUTH="$EVIDENCE_DIR/truth-2.json"
  ACC_INTERRUPT_TAG="$(acc_tag_of_key "$TENANT_B_KEY_ID")"
  journal_manifest "$JOURNAL_DIR" >"$EVIDENCE_DIR/journal-at-failure-2.sha256"
}

acc_lineage_journal_before_boot() {
  local label="$1"
  check "acceptance.$label.f4.journal_holds_no_live_held_record" 0 "$(journal_scan "$JOURNAL_DIR" count --selector request-settled)"
  check "acceptance.$label.f4.journal_archive_holds_both_held_records" 2 \
    "$(journal_scan "$JOURNAL_DIR" count --selector archived --name "*.held.json")"
  journal_manifest "$JOURNAL_DIR" >"$EVIDENCE_DIR/$label-journal-before-boot.sha256"
  check "acceptance.$label.f4.journal_is_the_one_failure_2_left" \
    "$(sha256sum <"$EVIDENCE_DIR/journal-at-failure-2.sha256" | cut -d' ' -f1)" \
    "$(sha256sum <"$EVIDENCE_DIR/$label-journal-before-boot.sha256" | cut -d' ' -f1)"
}

# ---- alerts at the local sink ----------------------------------------------------------------------------------------
acc_sink() { compose exec -T alert-sink cat /records/alerts.jsonl 2>/dev/null || true; }
# acc_wait_alert <alertname> <firing|resolved> <after epoch seconds> <timeout s>: yes when the sink recorded it
acc_wait_alert() {
  local i
  for i in $(seq 1 "$4"); do
    if acc_sink | jq -e --arg a "$1" --arg s "$2" --argjson t "$3" \
      'select(.alertname == $a and .status == $s and .received_at >= $t)' >/dev/null 2>&1; then echo yes; return; fi
    sleep 1
  done
  echo no
}
# acc_last_alert_status <alertname>: the status of the sink's LATEST record for that alert (by received_at), or none
acc_last_alert_status() {
  acc_sink | jq -rs --arg a "$1" '[.[] | select(.alertname == $a)] | sort_by(.received_at) | last | .status // "none"' 2>/dev/null || echo none
}

# ---- after a restore: hold, evidence, attest, archive, reopen ---------------------------------------------------------
# acc_reopen <label> <retained|lost>
acc_reopen() {
  local label="$1" mode="$2" before tag tags role generation balances status held floor_key floor started t0 sent
  local r="acceptance.$label" expected_held_ids attested_at archived_at
  started="${ACC_SCENARIO_STARTED:?}"   # taken before the gateway booted: a firing sent during boot still counts
  compose up --detach --no-deps prometheus alertmanager alert-sink >"$EVIDENCE_DIR/$label-alert-path-up.log" 2>&1
  # R1/R2/R3: every budget tag held before any provider call. The declared restore fences every TRUSTED tag at boot
  # (declared_restore); organisation C has no trust row in the restored database and is held at its first request.
  acc_admin "$EVIDENCE_DIR/$label-trust-at-boot.json" GET /admin/budget/trust >/dev/null
  check "$r.no_tag_trusted_at_boot" 0 "$(jq '[.[] | select(.state == "TRUSTED")] | length' "$EVIDENCE_DIR/$label-trust-at-boot.json")"
  check "$r.tags_fenced_by_the_declared_restore" 2 \
    "$(jq '[.[] | select(.state == "FENCED" and .fenceReason == "declared_restore")] | length' "$EVIDENCE_DIR/$label-trust-at-boot.json")"
  before="$(provider_count)"
  check "$r.active_key_refused" 503 "$(chat "$ACTIVE_KEY" gpt-restore "$label-held-active")"
  check "$r.second_org_a_key_refused" 503 "$(chat "$KEY_A2" gpt-restore "$label-held-a2")"
  check "$r.tenant_b_refused" 503 "$(chat "$TENANT_B_KEY" gpt-restore-other "$label-held-b")"
  check "$r.r3.org_c_first_budgeted_after_backup_refused" 503 "$(chat "$ORG_C_KEY" gpt-restore "$label-held-c")"
  check "$r.refusals_are_budget_recovering" 4 \
    "$(grep -l '"budget_recovering"' "$EVIDENCE_DIR"/responses/*-"$label"-held-*.json 2>/dev/null | wc -l | tr -d ' ')"
  check "$r.provider_calls_while_held" 0 "$(( $(provider_count) - before ))"
  acc_admin "$EVIDENCE_DIR/$label-trust-held.json" GET /admin/budget/trust >/dev/null
  check "$r.r3.org_c_recovering" RECOVERING \
    "$(jq -r --arg t "$(acc_tag_of_key "$ORG_C_KEY_ID")" '.[] | select(.tag == $t) | .state' "$EVIDENCE_DIR/$label-trust-held.json")"
  # R10 / F4: the held settlements are visible after the restart, by name. In restore A they are live journal records;
  # in restore B they exist only in the archive, and count again because restore B's database predates their inclusion
  expected_held_ids="$(printf '%s\n%s\n' "$HELD_EVENT_ID" "$HELD_NEG_EVENT_ID" | sort | paste -sd, -)"
  status="$(acc_admin "$EVIDENCE_DIR/$label-held-before.json" GET /admin/budget/held)"
  check "$r.r10.held_list_status" 200 "$status"
  check "$r.r10.held_records_listed" "$expected_held_ids" \
    "$(jq -r '[.[].eventId] | sort | join(",")' "$EVIDENCE_DIR/$label-held-before.json")"
  check "$r.r10.held_not_archivable_before_attestation" 0 "$(jq '[.[] | select(.archivable)] | length' "$EVIDENCE_DIR/$label-held-before.json")"
  check "$r.f4.held_listed_as_archived" "$([ "$label" = restore-b ] && echo 2 || echo 0)" \
    "$(jq '[.[] | select(.archived)] | length' "$EVIDENCE_DIR/$label-held-before.json")"
  check "$r.r10.alert_evidence_held_fired_at_sink" yes "$(acc_wait_alert BudgetEvidenceHeld firing "$started" 120)"
  check "$r.r10.alert_tag_fenced_fired_at_sink" yes "$(acc_wait_alert BudgetTagFenced firing "$started" 120)"
  # P6: the evidence report per held tag; the org A cap carries both held settlements once; the backup gap is stated
  tags="$(jq -r '.[] | select(.state != "TRUSTED") | .tag' "$EVIDENCE_DIR/$label-trust-held.json")"
  check "$r.held_tags_are_exactly_the_three_organisations" "org_a,org_b,org_c" \
    "$(for tag in $tags; do acc_role_of_tag "$tag"; done | sort | paste -sd, -)"
  for tag in $tags; do
    role="$(acc_role_of_tag "$tag")"
    status="$(acc_admin "$EVIDENCE_DIR/$label-evidence-$role.json" GET "/admin/budget/trust/$tag/evidence")"
    check "$r.evidence_report_status.$role" 200 "$status"
  done
  check "$r.backup_gap_stated_not_observable" yes \
    "$(jq -r '.backupGap' "$EVIDENCE_DIR/$label-evidence-org_a.json" | grep -q '^not observable' && echo yes || echo no)"
  check "$r.f4.no_archive_problems" 0 "$(jq '.archiveProblems | length' "$EVIDENCE_DIR/$label-evidence-org_a.json")"
  floor_key="$(jq -r --arg t "$ORG_A_TAG" '.counters | to_entries[] | select(.value.tag == $t and .value.credential == null) | .key' \
    "$ACC_TRUTH" | head -1)"
  check "$r.r5.org_a_cap_held_is_both_settlements_once" "$((ACC_POS_MICROS + ACC_NEG_MICROS))/2" \
    "$(jq -r --arg k "$floor_key" '.counters[] | select(.counterKey == $k) | "\(.held)/\(.heldCount)"' "$EVIDENCE_DIR/$label-evidence-org_a.json")"
  # P4: an attestation one micro below the gateway's own floor is refused and writes nothing
  floor="$(jq -r --arg k "$floor_key" '.counters[] | select(.counterKey == $k) | .attestationFloor' "$EVIDENCE_DIR/$label-evidence-org_a.json")"
  generation="$(jq -er --arg t "$ORG_A_TAG" '.[] | select(.tag == $t) | .generation' "$EVIDENCE_DIR/$label-trust-held.json")"
  t0="$(psql_q "select generation || '/' || state || '/' || (select count(*) from budget_counter_init where tag = '$ORG_A_TAG') from budget_trust where tag = '$ORG_A_TAG'")"
  status="$(acc_admin "$EVIDENCE_DIR/$label-p4-below-floor.json" POST "/admin/budget/trust/$ORG_A_TAG/attest" "$(jq -nc --argjson g "$generation" --arg k "$floor_key" \
    --argjson b "$((floor - 1))" '{expected_generation:$g,evidence_ref:"acceptance under-attestation probe",balances:{($k):$b}}')")"
  check "$r.p4.below_floor_refused" 409 "$status"
  check "$r.p4.below_floor_mutated_nothing" "$t0" \
    "$(psql_q "select generation || '/' || state || '/' || (select count(*) from budget_counter_init where tag = '$ORG_A_TAG') from budget_trust where tag = '$ORG_A_TAG'")"
  # R1/R2: attest every held tag at the truth's upper bound (the in-flight request at its stub-contract liability)
  for tag in $tags; do
    role="$(acc_role_of_tag "$tag")"
    generation="$(jq -er --arg t "$tag" '.[] | select(.tag == $t) | .generation' "$EVIDENCE_DIR/$label-trust-held.json")"
    balances="$(jq -c --arg t "$tag" '[.counters | to_entries[] | select(.value.tag == $t) | {(.key): .value.upper}] | add // {}' "$ACC_TRUTH")"
    if [ "$mode" = lost ] && [ "$tag" = "$ACC_INTERRUPT_TAG" ]; then
      acc_interrupted_attestation "$label" "$tag" "$generation" "$balances"
      continue
    fi
    # the attestation that includes the held/archived evidence (org A's cap carries both settlements): the earliest moment
    # BudgetEvidenceHeld may legitimately resolve is when it starts (campaign 78: at 5,000,000 rows the alert resolved
    # between this attestation and R9's unrelated kill/restart of org B, so an anchor after R9 missed a real resolution)
    [ "$tag" = "$ORG_A_TAG" ] && org_a_attest_started_at="$(date -u +%s)"
    status="$(acc_admin "$EVIDENCE_DIR/$label-attest-$role.json" POST "/admin/budget/trust/$tag/attest" "$(jq -nc --argjson g "$generation" --argjson b "$balances" \
      --arg e "$(basename "$ACC_TRUTH") sha256 $(sha256sum <"$ACC_TRUTH" | cut -d' ' -f1)" \
      '{expected_generation:$g,evidence_ref:$e,balances:$b}')")"
    check "$r.attest.$role" 200 "$status"
    # R8: the same submission again is a stale generation: 409, nothing written
    t0="$(psql_q "select generation || '/' || (select count(*) from budget_counter_init where tag = '$tag') from budget_trust where tag = '$tag'")"
    status="$(acc_admin "$EVIDENCE_DIR/$label-attest-replay-$role.json" POST "/admin/budget/trust/$tag/attest" \
      "$(jq -nc --argjson g "$generation" --argjson b "$balances" '{expected_generation:$g,evidence_ref:"acceptance replay",balances:$b}')")"
    check "$r.r8.repeated_attestation_refused.$role" 409 "$status"
    check "$r.r8.repeated_attestation_mutated_nothing.$role" "$t0" \
      "$(psql_q "select generation || '/' || (select count(*) from budget_counter_init where tag = '$tag') from budget_trust where tag = '$tag'")"
  done
  attested_at="$(date -u +%s)"   # after the last attestation (and after R9's kill/restart, whose stale series resolve too)
  acc_admin "$EVIDENCE_DIR/$label-held-after-attest.json" GET /admin/budget/held >/dev/null
  if [ "$label" = restore-a ]; then
    # R8 / P3: both live held records are now included; each archives once and a repeat is a no-op
    check "$r.r10.held_archivable_after_attestation" 2 "$(jq '[.[] | select(.archivable)] | length' "$EVIDENCE_DIR/$label-held-after-attest.json")"
    for held in "$HELD_EVENT_ID" "$HELD_NEG_EVENT_ID"; do
      role="$([ "$held" = "$HELD_EVENT_ID" ] && echo held_pos || echo held_neg)"
      status="$(acc_admin "$EVIDENCE_DIR/$label-archive-$role.json" POST "/admin/budget/held/$held/archive" \
        '{"evidence_ref":"acceptance: included by the attestation"}')"
      check "$r.r8.archive.$role" "200 ARCHIVED" "$status $(jq -r '.outcome' "$EVIDENCE_DIR/$label-archive-$role.json")"
      status="$(acc_admin "$EVIDENCE_DIR/$label-archive-repeat-$role.json" POST "/admin/budget/held/$held/archive" \
        '{"evidence_ref":"acceptance repeat"}')"
      check "$r.r8.archive_repeat_is_noop.$role" "200 ALREADY_ARCHIVED" \
        "$status $(jq -r '.outcome' "$EVIDENCE_DIR/$label-archive-repeat-$role.json")"
    done
  else
    # F4: the archived records are carried by the new attestations - resolved without being re-archived or replayed;
    # an archive request for one is an idempotent no-op
    check "$r.f4.archived_records_resolved_by_attestation" 0 "$(jq 'length' "$EVIDENCE_DIR/$label-held-after-attest.json")"
    for held in "$HELD_EVENT_ID" "$HELD_NEG_EVENT_ID"; do
      role="$([ "$held" = "$HELD_EVENT_ID" ] && echo held_pos || echo held_neg)"
      status="$(acc_admin "$EVIDENCE_DIR/$label-archive-repeat-$role.json" POST "/admin/budget/held/$held/archive" \
        '{"evidence_ref":"acceptance repeat after the restore"}')"
      check "$r.r8.archive_repeat_is_noop.$role" "200 ALREADY_ARCHIVED" \
        "$status $(jq -r '.outcome' "$EVIDENCE_DIR/$label-archive-repeat-$role.json")"
    done
  fi
  archived_at="$(date -u +%s)"
  check "$r.r10.archived_records_in_the_journal_archive" 2 "$(journal_scan "$JOURNAL_DIR" count --selector archived --name "*.held.json")"
  check "$r.r10.alert_evidence_held_resolved_at_sink" yes \
    "$(acc_wait_alert BudgetEvidenceHeld resolved "$([ "$label" = restore-a ] && echo "$archived_at" || echo "${org_a_attest_started_at:?}")" 120)"
  # and nothing left firing (a killed instance's stale series must resolve too): the latest record is a resolution
  check "$r.r10.alert_evidence_held_not_firing_at_end" resolved "$(acc_last_alert_status BudgetEvidenceHeld)"
  check "$r.r10.alert_tag_fenced_resolved_at_sink" yes "$(acc_wait_alert BudgetTagFenced resolved "$attested_at" 120)"
  # reopened: one request on EVERY key that can spend (its counters re-initialized from the attested balances and
  # compared), then the exhausted key - which must still be refused (no regrant)
  check "$r.reopened.active_key_serves" 200 "$(chat "$ACTIVE_KEY" gpt-restore "$label-reopened-active")"
  FIRST_COMPLETION_AT="$(now)"   # RTO ends at the first served request, not after the rest of the matrix
  check "$r.reopened.second_org_a_key_serves" 200 "$(chat "$KEY_A2" gpt-restore "$label-reopened-a2")"
  check "$r.reopened.tenant_b_serves" 200 "$(chat "$TENANT_B_KEY" gpt-restore-other "$label-reopened-b")"
  check "$r.reopened.org_c_serves" 200 "$(chat "$ORG_C_KEY" gpt-restore "$label-reopened-c")"
  check "$r.reopened.exhausted_budget_key_still_refused" 402 "$(chat "$BUDGET_KEY" gpt-restore "$label-reopened-budget")"
  sleep 3   # the applier's interval is 1 s: let the settlements' adjustments land
  if [ "$mode" = lost ]; then
    # R9: the interrupted attestation's activation was completed by the first request after the lease
    check "$r.r9.activated_by_the_next_request" "ACTIVE" \
      "$(psql_q "select activation_state from budget_trust where tag = '$ACC_INTERRUPT_TAG'")"
  fi
  sent="$(acc_plus_args)"
  acc_compare "$label" after-reopen "$sent"
  # R4: the organisation cap moved by exactly what its keys' caps moved (both org A keys served once; the exhausted key
  # was refused) - the oracle's per-counter verdicts for the org A cap and its key caps, all PASS
  check "$r.r4.org_a_cap_and_its_key_caps_exact" 0 \
    "$(awk -F '\t' -v t="{$ORG_A_TAG}:" '$1 == "FAIL" && index($2, t) > 0' "$EVIDENCE_DIR/$label-oracle-after-reopen.tsv" | wc -l | tr -d ' ')"
  check "$r.r4.org_a_counters_compared" 3 \
    "$(awk -F '\t' -v t="{$ORG_A_TAG}:" '$1 == "PASS" && index($2, "live_equals_attested_plus_sent." t) == 1' "$EVIDENCE_DIR/$label-oracle-after-reopen.tsv" | wc -l | tr -d ' ')"
  # R7: a restart replays the journal and reruns the applier; nothing may move and no row may be duplicated. (The
  # expired-deduplication replay is NOT exercised here: ReconcileApplierTest, real Redis, in the focused phase - see the
  # case manifest's external evidence.)
  t0="$(psql_q "select count(*) from usage_events")"
  compose restart gateway >"$EVIDENCE_DIR/$label-r7-restart.log" 2>&1
  wait_for_ready
  sleep 3
  check "$r.r7.restart_duplicated_no_usage_row" "$t0" "$(psql_q "select count(*) from usage_events")"
  acc_compare "$label" after-restart "$sent"
  check "$r.r7.no_owed_adjustment_left_unexplained" 0 \
    "$(psql_q "select count(*) from counter_reservation where apply_state in ('OWED', 'APPLYING')")"
  # R6: the in-flight request was never SETTLED or CHARGED after recovery - its liability lives only in the attestation.
  # (Corrected after host drill 1, 2026-10-09: replaying its journal intent records an UNCHARGED interruption - a usage
  # row with status 503 accounting_interrupted, cost 0, provenance UNKNOWN - and an UNKNOWN provider dispatch. That is
  # the honest record of an unresolved dispatch, not a settlement; the first version counted any row at all.)
  local inflight="${ACC_INFLIGHT_REQUEST_ID:-00000000-0000-0000-0000-000000000000}"
  check "$r.r6.inflight_never_settled_or_charged_after_recovery" 0 \
    "$(psql_q "select count(*) from usage_events where request_id = '$inflight' and (cost_usd > 0 or status between 200 and 299)")"
  check "$r.r6.inflight_has_no_charge_rows" 0 "$(psql_q "select count(*) from usage_charges where event_id = '$inflight'")"
  record "$r.r6.inflight_rows_after_recovery" "$(psql_q "select status || '/' || coalesce(error_type, '') || '/' || usage_provenance || '/' || cost_usd from usage_events where request_id = '$inflight'" | paste -sd' ' -)"
  if [ "$label" = restore-a ]; then
    # restore A replays the failure-1 journal, which still holds the in-flight request's dispatch intent
    check "$r.r6.inflight_dispatch_recorded_unknown" UNKNOWN \
      "$(psql_q "select string_agg(distinct outcome, ',') from provider_dispatches where request_id = '$inflight'")"
  fi
  # the archive area, kept as evidence; every file is its own name's sha256
  mkdir -p "$EVIDENCE_DIR/$label-journal-archive"
  cp -a "$JOURNAL_DIR/a"/. "$EVIDENCE_DIR/$label-journal-archive"/ 2>/dev/null || true
  check "$r.r10.archived_bytes_match_their_sha256_names" 2 "$(for f in "$EVIDENCE_DIR/$label-journal-archive"/*.held.json; do
      [ -f "$f" ] || continue; n="$(basename "$f")"; n="${n#*.}"; n="${n%%.*}"
      [ "$(sha256sum <"$f" | cut -d' ' -f1)" = "$n" ] && echo ok; done | grep -c ok || true)"
}

# after acc_reopen: what the journal and the restored ledger hold
acc_after_restore() {
  local label="$1" r="acceptance.$1" e expected
  for _ in $(seq 1 120); do test "$(journal_pending)" = 0 && break; sleep 0.25; done
  check "$r.journal_pending_after_archive" 0 "$(journal_pending)"
  psql_q "select event_id from usage_events order by 1" >"$EVIDENCE_DIR/$label-event-ids.txt"
  comm -23 "$EVIDENCE_DIR/source-event-ids.txt" "$EVIDENCE_DIR/$label-event-ids.txt" >"$EVIDENCE_DIR/$label-lost-event-ids.txt"
  if [ "$label" = restore-a ]; then
    check "$r.q0508.truncated_record_set_aside_intact" "$TRUNCATED_SHA" \
      "$(journal_scan "$JOURNAL_DIR" paths --selector quarantine --name "$TRUNCATED_NAME*.unreadable" | xargs -r sha256sum | cut -d' ' -f1)"
    for e in "$HELD_EVENT_ID" "$HELD_NEG_EVENT_ID"; do
      role="$([ "$e" = "$HELD_EVENT_ID" ] && echo held_pos || echo held_neg)"
      check "$r.held_usage_row_delivered.$role" 1 "$(psql_q "select count(*) from usage_events where event_id = '$e'")"
    done
    check "$r.held_dispatch_row_observed" 1 \
      "$(psql_q "select count(*) from provider_dispatches where dispatch_id = '$HELD_DISPATCH_ID' and request_id = '$HELD_EVENT_ID' and outcome = 'OBSERVED'")"
    cp "$EVIDENCE_DIR/window-acknowledged-event-ids.txt" "$EVIDENCE_DIR/$label-expected-lost.txt"
  else
    # F4: archived evidence is never replayed - restore B's ledger does not get the held usage rows back from the
    # archive (the archive is their billing evidence); its counters carry them through the attestation
    for e in "$HELD_EVENT_ID" "$HELD_NEG_EVENT_ID"; do
      role="$([ "$e" = "$HELD_EVENT_ID" ] && echo held_pos || echo held_neg)"
      check "$r.f4.archived_record_not_replayed_into_the_ledger.$role" 0 "$(psql_q "select count(*) from usage_events where event_id = '$e'")"
    done
    # the held settlements never committed in the failure-1 source database, so they are not "lost" relative to it;
    # their absence from restore B's ledger is the f4 check above
    cp "$EVIDENCE_DIR/window-acknowledged-event-ids.txt" "$EVIDENCE_DIR/$label-expected-lost.txt"
  fi
  check "$r.lost_rows_are_exactly_the_expected" \
    "$(sort "$EVIDENCE_DIR/$label-expected-lost.txt" | sha256sum | cut -d' ' -f1)" \
    "$(sort "$EVIDENCE_DIR/$label-lost-event-ids.txt" | sha256sum | cut -d' ' -f1)"
  diag "$label-end"
}

# the frozen case manifest decides; every case result is a check, so a missing or failed case fails the drill
acc_summary() {
  local rc
  # review 50, B: the host launcher's allowance was enforced before every send and never had to refuse one
  check acceptance.seed.stub_allowance_given yes "$([ -n "${RESTORE_STUB_REQUEST_ALLOWANCE:-}" ] && echo yes || echo no)"
  check acceptance.seed.stub_allowance_never_refused_a_send absent \
    "$([ -s "$EVIDENCE_DIR/allowance-refused" ] && echo present || echo absent)"
  set +e
  python3 "$ACC_SUMMARY" --cases "$ACC_CASES" --verdicts "$EVIDENCE_DIR/verdicts.tsv" \
    ${ACC_EXTERNAL_EVIDENCE:+--external "$ACC_EXTERNAL_EVIDENCE"} >"$EVIDENCE_DIR/acceptance-summary.tsv" 2>"$EVIDENCE_DIR/acceptance-summary.err"
  rc=$?
  set -e
  check acceptance.summary_exit 0 "$rc"
  check acceptance.summary_case_count "$(jq '.cases | length' "$ACC_CASES")" "$(grep -c . "$EVIDENCE_DIR/acceptance-summary.tsv" || true)"
  while IFS=$'\t' read -r case_id verdict detail; do
    [ -n "$case_id" ] || continue
    check "acceptance.case.$case_id" PASS "$verdict"
    record "acceptance.case_detail.$case_id" "$detail"
  done <"$EVIDENCE_DIR/acceptance-summary.tsv"
}

# the --plus arguments: each request served after reopening adds the standard cost to its key's and its org's counters
acc_plus_args() {
  local k t
  for k in "$ACTIVE_KEY_ID" "$KEY_A2_ID" "$TENANT_B_KEY_ID" "$ORG_C_KEY_ID"; do
    t="$(acc_tag_of_key "$k")"
    jq -r --arg t "$t" --arg k "$k" --argjson m "$ACC_STD_MICROS" \
      '.counters | to_entries[] | select(.value.tag == $t and (.value.credential == null or .value.credential == $k))
       | "--plus=\(.key)=\($m)"' "$ACC_TRUTH"
  done | paste -sd' ' -
}

acc_compare() {   # acc_compare <label> <point> <plus args>
  local out="$EVIDENCE_DIR/$1-oracle-$2.tsv" rc tag budget_cap
  redis_counters "$1-counters-$2.tsv"
  for tag in $(jq -r '.tag_of_key | to_entries[].value' "$ACC_TRUTH" | sort -u); do
    compose exec -T "$COUNTER_SERVICE" redis-cli SMEMBERS "{$tag}:budget:counters" | tr -d '\r'
  done | sed '/^$/d' | sort >"$EVIDENCE_DIR/$1-members-$2.txt"
  psql_q "select i.counter_key || E'\t' || i.initial_micros from budget_counter_init i join budget_trust t
          on t.tag = i.tag and t.generation = i.generation where i.basis = 'ATTESTED'" | sort >"$EVIDENCE_DIR/$1-attested.tsv"
  # the stage's ONE explicit lazy-initialisation allowance: the exhausted key's own cap, which reopening only refused
  budget_cap="$(jq -r --arg k "$BUDGET_KEY_ID" '.counters | to_entries[] | select(.value.credential == $k) | .key' "$ACC_TRUTH")"
  set +e
  # shellcheck disable=SC2086
  python3 "$ACC_ORACLE" compare --truth "$ACC_TRUTH" --counters "$EVIDENCE_DIR/$1-counters-$2.tsv" \
    --attested "$EVIDENCE_DIR/$1-attested.tsv" --members "$EVIDENCE_DIR/$1-members-$2.txt" \
    --allow-not-member "$budget_cap" $3 >"$out" 2>"$out.err"
  rc=$?
  set -e
  check "acceptance.$1.oracle_$2.exit" 0 "$rc"
  check "acceptance.$1.oracle_$2.failed_counters" 0 "$(awk -F '\t' '$1 == "FAIL"' "$out" | wc -l | tr -d ' ')"
  check "acceptance.$1.oracle_$2.expected_counters_compared" "$(jq '.counters | length' "$ACC_TRUTH")" \
    "$(awk -F '\t' 'index($2, "attested_is_truth_upper.") == 1' "$out" | wc -l | tr -d ' ')"
  record "acceptance.$1.oracle_$2.checked" "$(awk -F '\t' '$1 == "PASS"' "$out" | wc -l | tr -d ' ') passed, $(awk -F '\t' '$1 == "SKIP"' "$out" | wc -l | tr -d ' ') skipped (explicit allowance)"
}

# R9 (restore B): commit an attestation, kill the gateway before its activation can finish, restart, and inside the dead
# activator's lease nothing is admitted; after the lease the next request completes the activation.
acc_interrupted_attestation() {
  local label="$1" tag="$2" generation="$3" balances="$4" r9="acceptance.$1.r9" pid state remaining before
  compose pause "$COUNTER_SERVICE" >"$EVIDENCE_DIR/$label-r9-pause.log" 2>&1
  acc_admin "$EVIDENCE_DIR/$label-r9-attest.json" POST "/admin/budget/trust/$tag/attest" "$(jq -nc --argjson g "$generation" --argjson b "$balances" \
    --arg e "$(basename "$ACC_TRUTH") (interrupted)" '{expected_generation:$g,evidence_ref:$e,balances:$b}')" \
    >"$EVIDENCE_DIR/$label-r9-attest-status.txt" & pid=$!
  # the attestation commits TRUSTED/NONE, and its activation immediately claims ACTIVATING before the Redis call that
  # blocks on the paused store: ACTIVATING is the committed-but-not-activated state to catch
  for _ in $(seq 1 60); do
    state="$(psql_q "select generation || '/' || state || '/' || activation_state from budget_trust where tag = '$tag'")"
    [ "$state" = "$((generation + 1))/TRUSTED/ACTIVATING" ] && break; sleep 0.5
  done
  check "$r9.committed_not_activated" "$((generation + 1))/TRUSTED/ACTIVATING" "$state"
  compose kill gateway >"$EVIDENCE_DIR/$label-r9-kill.log" 2>&1
  wait "$pid" 2>/dev/null || true
  record "$r9.attest_client_status" "$(cat "$EVIDENCE_DIR/$label-r9-attest-status.txt" 2>/dev/null)"
  compose unpause "$COUNTER_SERVICE" >>"$EVIDENCE_DIR/$label-r9-pause.log" 2>&1
  compose up --detach --no-deps gateway >"$EVIDENCE_DIR/$label-r9-gateway-up.log" 2>&1
  wait_for_ready
  check "$r9.still_not_activated_after_restart" "$((generation + 1))/TRUSTED/ACTIVATING" \
    "$(psql_q "select generation || '/' || state || '/' || activation_state from budget_trust where tag = '$tag'")"
  # inside the dead activator's lease (30 s, BudgetEpochActivator.LEASE_MILLIS) nothing may be admitted on this tag.
  # The probe is MANDATORY (review 49, F3): a restart that outlasts the lease leaves the attempt INCOMPLETE, never a
  # pass. The production lease is not lengthened to make the drill convenient.
  remaining="$(psql_q "select greatest(0, 30 - extract(epoch from now() - activation_started_at))::int from budget_trust where tag = '$tag'")"
  remaining="${remaining:-0}"
  if [ "$remaining" -ge 5 ]; then
    check "$r9.lease_probe_window" open open
    before="$(provider_count)"
    check "$r9.refused_inside_the_lease" 503 "$(chat "$TENANT_B_KEY" gpt-restore-other "$label-r9-inside-lease")"
    check "$r9.no_provider_call_inside_the_lease" 0 "$(( $(provider_count) - before ))"
  else
    # no check is emitted: the case manifest then finds R9's lease checks MISSING and the case INCOMPLETE
    record "$r9.lease_probe_window_missed" "${remaining}s left after the restart"
  fi
  sleep "$((remaining + 2))"   # past the lease: the next request re-claims and completes the activation
}
