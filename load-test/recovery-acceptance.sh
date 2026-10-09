# Step 3, B5: the RECOVERY ACCEPTANCE mode of run-backup-restore.sh (RESTORE_ACCEPTANCE=true; requires RESTORE_V1=true).
# Sourced by run-backup-restore.sh, which owns the stack, the helpers (compose, chat, check, record, psql_q, journal_scan,
# redis_counters, provider_count) and the order of the phases; this file adds what the acceptance matrix needs
# (STEP-03-RECOVERY-CONTRACT.md section 4, R1-R10):
#
#   * a FIXTURE LOG of every request the drill sends (fixture-log.jsonl): who sent it, what the client saw and what it
#     cost by the fixture's own arithmetic. recovery-oracle.py turns it into per-counter ground truth; the gateway's
#     tables are never the oracle.
#   * a second key under organisation A (R4: two keys share one org cap), an organisation C created before the backup
#     but first budgeted after it (R3), two held settlements with a POSITIVE and a NEGATIVE unapplied delta (R5) and one
#     request still at the provider at the failure (R6: an unresolved dispatch).
#   * after each restore (R1 Redis retained, R2 Redis lost): every budget tag held before any provider call; the evidence
#     report and the held list read; an under-attestation refused without mutation; every tag attested at the truth's
#     upper bound (the backup gap filled from the fixture log, standing in for provider evidence); the held records then
#     archivable, archived once, a repeat a no-op (R8); every counter equal to its attested balance plus what was sent
#     after reopening and never below the truth; the exhausted key still refused (no regrant); a restart changing
#     nothing (R7 repeated replay); the alerts fired and resolved at the LOCAL recording sink (R10).
#   * restore B also interrupts one attestation between its commit and its activation (R9): the gateway is killed while
#     the counter store is paused, restarted, and the next request completes the activation.
#
# Every assertion is a check (verdicts.tsv); the section a check belongs to is in its name (acceptance.r<n>.*).

ACC_PRICE_PROMPT_TENTHS=2   # 0.0002 USD / 1k prompt tokens  = 0.2 micros per token
ACC_PRICE_COMPLETION_TENTHS=6   # 0.0006 USD / 1k completion tokens = 0.6 micros per token
acc_micros() { echo $(( ($1 * ACC_PRICE_PROMPT_TENTHS + $2 * ACC_PRICE_COMPLETION_TENTHS) / 10 )); }
ACC_STD_MICROS="$(acc_micros 25 50)"           # the standard stub answer: 35
ACC_POS_MICROS="$(acc_micros 25 500)"          # held, completion far above the reservation's estimate: 305
ACC_NEG_MICROS="$(acc_micros 25 5)"            # held, completion far below it: 8
ACC_ORACLE="$ROOT/load-test/recovery-oracle.py"
ACC_LOG="$EVIDENCE_DIR/fixture-log.jsonl"
: >"$ACC_LOG"
ALERT_OVERLAY=(-f "$ROOT/load-test/recovery-alerts.compose.yml")
EXTRA_LOG_SERVICES="${EXTRA_LOG_SERVICES:-} prometheus alertmanager alert-sink"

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

# flog <kind> <key id> <label> [actual micros | reserved micros]: one fixture-log line
flog() {
  case "$1" in
    ack|held) jq -nc --arg k "$1" --arg id "$2" --arg l "$3" --argjson m "$4" '{kind:$k,key_id:$id,label:$l,actual_micros:$m}' ;;
    inflight) jq -nc --arg id "$2" --arg l "$3" --argjson m "$4" '{kind:"inflight",key_id:$id,label:$l,reserved_micros:$m}' ;;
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
}

acc_seed_traffic() {
  local i
  for i in 1 2; do check "acceptance.seed.key_a2_request_$i" 200 "$(chat "$KEY_A2" gpt-restore seed-a2)"; done
}

# calibration: the oracle's price arithmetic must be the gateway's, or the ground truth means nothing
acc_seed_calibration() {
  check acceptance.seed.cost_calibration_micros "$ACC_STD_MICROS" \
    "$(psql_q "select string_agg(distinct (round(cost_usd * 1000000))::bigint::text, ',') from usage_events where origin = 'UPSTREAM'")"
}

acc_window_traffic() {
  check acceptance.window.key_a2_request 200 "$(chat "$KEY_A2" gpt-restore window-a2)"
  check acceptance.window.org_c_first_budgeted_request 200 "$(chat "$ORG_C_KEY" gpt-restore window-c)"
  ACC_WINDOW_EXTRA=2
}

# ---- the failure window: two held settlements with opposite deltas, one request still at the provider -------------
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
  acc_stub "$inflight" 50 180000   # still at the provider when the gateway stops
  before="$(provider_count)"
  acc_send "$ACTIVE_KEY" "$inflight" inflight 60 & ACC_INFLIGHT_PID=$!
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
    elif [ "$cost" = "$ACC_NEG_MICROS" ]; then HELD_NEG_EVENT_ID="$(jq -er '.eventId' "$f")"; fi
  done
  check acceptance.r5.held_positive_journaled_at_its_cost yes "$([ -n "$HELD_EVENT_ID" ] && echo yes || echo no)"
  check acceptance.r5.held_negative_journaled_at_its_cost yes "$([ -n "$HELD_NEG_EVENT_ID" ] && echo yes || echo no)"
  [ -n "$HELD_EVENT_ID" ] && [ -n "$HELD_NEG_EVENT_ID" ] || { echo "acceptance: held records not journaled" >&2; exit 1; }
  cp "$held_file" "$EVIDENCE_DIR/held-journal-entry.json"
  HELD_COST_MICROS="$ACC_POS_MICROS"
  HELD_DISPATCH_ID="$(jq -er '.attemptId' "$held_file")"
  flog held "$ACTIVE_KEY_ID" held-pos "$ACC_POS_MICROS"
  flog held "$KEY_A2_ID" held-neg "$ACC_NEG_MICROS"
  # the deltas, from the journal records' own reservations: positive above, negative below
  record acceptance.r5.held_records "$(for f in $(journal_scan "$JOURNAL_DIR" paths --selector request-settled); do
    jq -c '{event:.eventId, cost:.costUsd, reserved:[.settlement.counters[].reservedMicros], adjustment:[.settlement.counters[].legacyAdjustment]}' "$f"; done | paste -sd' ' -)"
}

# with the SOURCE database briefly up after the failure: the in-flight request's reservations, by its request id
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
  # the largest of its counters' reservations: the upper bound of what the provider may bill for it
  reserved="$(awk -F '|' '$3 > m { m = $3 } END { print m + 0 }' "$EVIDENCE_DIR/failure-inflight-reservations.psv")"
  record acceptance.r6.inflight_reservation_amounts "$(cut -d'|' -f3 "$EVIDENCE_DIR/failure-inflight-reservations.psv" | sort -u | paste -sd, -)"
  flog inflight "$ACTIVE_KEY_ID" inflight "${reserved:-0}"
  record acceptance.r6.inflight_reserved_micros "${reserved:-none}"
  if [ -n "${ACC_INFLIGHT_PID:-}" ]; then kill "$ACC_INFLIGHT_PID" 2>/dev/null || true; wait "$ACC_INFLIGHT_PID" 2>/dev/null || true; fi
  # the ground truth is fixed HERE, at the failure point: requests sent after a restore belong to that restore's world
  cp "$ACC_LOG" "$EVIDENCE_DIR/fixture-log-at-failure.jsonl"
  python3 "$ACC_ORACLE" truth --log "$EVIDENCE_DIR/fixture-log-at-failure.jsonl" --counters "$EVIDENCE_DIR/failure-redis-counters.tsv" \
    >"$EVIDENCE_DIR/truth.json"
  check acceptance.oracle.every_key_maps_to_counters '[]' "$(jq -c '.keys_without_counters' "$EVIDENCE_DIR/truth.json")"
  record acceptance.oracle.counters "$(jq -c '.counters | to_entries | map({(.key): [.value.lower, .value.upper]}) | add' "$EVIDENCE_DIR/truth.json")"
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

# ---- after a restore: hold, evidence, attest, archive, reopen ---------------------------------------------------------
# acc_reopen <label> <retained|lost>
acc_reopen() {
  local label="$1" mode="$2" before tag tags generation balances status held floor_key floor started t0 sent
  local r="acceptance.$label"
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
    "$(jq -r --arg t "$(jq -r --arg k "$ORG_C_KEY_ID" '.tag_of_key[$k]' "$EVIDENCE_DIR/truth.json")" \
      '.[] | select(.tag == $t) | .state' "$EVIDENCE_DIR/$label-trust-held.json")"
  # R10: the held settlements are visible after the restart, by name, not yet archivable; the alerts fire
  status="$(acc_admin "$EVIDENCE_DIR/$label-held-before.json" GET /admin/budget/held)"
  check "$r.r10.held_list_status" 200 "$status"
  check "$r.r10.held_records_listed" "$(printf '%s\n%s\n' "$HELD_EVENT_ID" "$HELD_NEG_EVENT_ID" | sort | paste -sd, -)" \
    "$(jq -r '[.[].eventId] | sort | join(",")' "$EVIDENCE_DIR/$label-held-before.json")"
  check "$r.r10.held_not_archivable_before_attestation" 0 "$(jq '[.[] | select(.archivable)] | length' "$EVIDENCE_DIR/$label-held-before.json")"
  check "$r.r10.alert_evidence_held_fired_at_sink" yes "$(acc_wait_alert BudgetEvidenceHeld firing "$started" 120)"
  check "$r.r10.alert_tag_fenced_fired_at_sink" yes "$(acc_wait_alert BudgetTagFenced firing "$started" 120)"
  # P6: the evidence report per held tag; the org A cap carries both held settlements; the backup gap is stated
  tags="$(jq -r '.[] | select(.state != "TRUSTED") | .tag' "$EVIDENCE_DIR/$label-trust-held.json")"
  for tag in $tags; do
    status="$(acc_admin "$EVIDENCE_DIR/$label-evidence-$tag.json" GET "/admin/budget/trust/$tag/evidence")"
    check "$r.evidence_report_status.$tag" 200 "$status"
  done
  check "$r.backup_gap_stated_not_observable" yes \
    "$(jq -r '.backupGap' "$EVIDENCE_DIR/$label-evidence-$ORG_A_TAG.json" | grep -q '^not observable' && echo yes || echo no)"
  floor_key="$(jq -r --arg t "$ORG_A_TAG" '.counters | to_entries[] | select(.value.tag == $t and .value.credential == null) | .key' \
    "$EVIDENCE_DIR/truth.json" | head -1)"
  check "$r.org_a_cap_counter_known" yes "$([ -n "$floor_key" ] && echo yes || echo no)"
  check "$r.r5.org_a_cap_held_is_both_settlements" "$((ACC_POS_MICROS + ACC_NEG_MICROS))" \
    "$(jq -r --arg k "$floor_key" '.counters[] | select(.counterKey == $k) | .held' "$EVIDENCE_DIR/$label-evidence-$ORG_A_TAG.json")"
  # P4: an attestation one micro below the gateway's own floor is refused and writes nothing
  floor="$(jq -r --arg k "$floor_key" '.counters[] | select(.counterKey == $k) | .attestationFloor' "$EVIDENCE_DIR/$label-evidence-$ORG_A_TAG.json")"
  generation="$(jq -er --arg t "$ORG_A_TAG" '.[] | select(.tag == $t) | .generation' "$EVIDENCE_DIR/$label-trust-held.json")"
  t0="$(psql_q "select generation || '/' || state || '/' || (select count(*) from budget_counter_init where tag = '$ORG_A_TAG') from budget_trust where tag = '$ORG_A_TAG'")"
  status="$(acc_admin "$EVIDENCE_DIR/$label-p4-below-floor.json" POST "/admin/budget/trust/$ORG_A_TAG/attest" "$(jq -nc --argjson g "$generation" --arg k "$floor_key" \
    --argjson b "$((floor - 1))" '{expected_generation:$g,evidence_ref:"acceptance under-attestation probe",balances:{($k):$b}}')")"
  check "$r.p4.below_floor_refused" 409 "$status"
  check "$r.p4.below_floor_mutated_nothing" "$t0" \
    "$(psql_q "select generation || '/' || state || '/' || (select count(*) from budget_counter_init where tag = '$ORG_A_TAG') from budget_trust where tag = '$ORG_A_TAG'")"
  # R1/R2: attest every held tag at the truth's upper bound (exact where nothing was in flight)
  for tag in $tags; do
    generation="$(jq -er --arg t "$tag" '.[] | select(.tag == $t) | .generation' "$EVIDENCE_DIR/$label-trust-held.json")"
    balances="$(jq -c --arg t "$tag" '[.counters | to_entries[] | select(.value.tag == $t) | {(.key): .value.upper}] | add // {}' "$EVIDENCE_DIR/truth.json")"
    if [ "$mode" = lost ] && [ "$tag" = "$ACC_INTERRUPT_TAG" ]; then
      acc_interrupted_attestation "$label" "$tag" "$generation" "$balances"
      continue
    fi
    status="$(acc_admin "$EVIDENCE_DIR/$label-attest-$tag.json" POST "/admin/budget/trust/$tag/attest" "$(jq -nc --argjson g "$generation" --argjson b "$balances" \
      --arg e "fixture-log-at-failure.jsonl sha256 $(sha256sum <"$EVIDENCE_DIR/fixture-log-at-failure.jsonl" | cut -d' ' -f1)" \
      '{expected_generation:$g,evidence_ref:$e,balances:$b}')")"
    check "$r.attest.$tag" 200 "$status"
    # R8: the same submission again is a stale generation: 409, nothing written
    t0="$(psql_q "select generation || '/' || (select count(*) from budget_counter_init where tag = '$tag') from budget_trust where tag = '$tag'")"
    status="$(acc_admin "$EVIDENCE_DIR/$label-attest-replay-$tag.json" POST "/admin/budget/trust/$tag/attest" \
      "$(jq -nc --argjson g "$generation" --argjson b "$balances" '{expected_generation:$g,evidence_ref:"acceptance replay",balances:$b}')")"
    check "$r.r8.repeated_attestation_refused.$tag" 409 "$status"
    check "$r.r8.repeated_attestation_mutated_nothing.$tag" "$t0" \
      "$(psql_q "select generation || '/' || (select count(*) from budget_counter_init where tag = '$tag') from budget_trust where tag = '$tag'")"
  done
  local attested_at archived_at
  attested_at="$(date -u +%s)"   # after the last attestation (and after R9's kill/restart, whose stale series resolve too)
  # R8 / P3: both held records are now included; each archives once and a repeat is a no-op
  acc_admin "$EVIDENCE_DIR/$label-held-after-attest.json" GET /admin/budget/held >/dev/null
  check "$r.r10.held_archivable_after_attestation" 2 "$(jq '[.[] | select(.archivable)] | length' "$EVIDENCE_DIR/$label-held-after-attest.json")"
  for held in "$HELD_EVENT_ID" "$HELD_NEG_EVENT_ID"; do
    status="$(acc_admin "$EVIDENCE_DIR/$label-archive-$held.json" POST "/admin/budget/held/$held/archive" \
      '{"evidence_ref":"acceptance: included by the attestation"}')"
    check "$r.r8.archive.$held" "200 ARCHIVED" "$status $(jq -r '.outcome' "$EVIDENCE_DIR/$label-archive-$held.json")"
    status="$(acc_admin "$EVIDENCE_DIR/$label-archive-repeat-$held.json" POST "/admin/budget/held/$held/archive" \
      '{"evidence_ref":"acceptance repeat"}')"
    check "$r.r8.archive_repeat_is_noop.$held" "200 ALREADY_ARCHIVED" \
      "$status $(jq -r '.outcome' "$EVIDENCE_DIR/$label-archive-repeat-$held.json")"
  done
  archived_at="$(date -u +%s)"
  check "$r.r10.archived_records_in_the_journal_archive" 2 "$(journal_scan "$JOURNAL_DIR" count --selector archived --name "*.held.json")"
  check "$r.r10.alert_evidence_held_resolved_at_sink" yes "$(acc_wait_alert BudgetEvidenceHeld resolved "$archived_at" 120)"
  check "$r.r10.alert_tag_fenced_resolved_at_sink" yes "$(acc_wait_alert BudgetTagFenced resolved "$attested_at" 120)"
  # reopened: one request per organisation, then the exhausted key - which must still be refused (no regrant)
  # one request on EVERY key, so every counter is re-initialized from its attested balance and can be compared
  check "$r.reopened.active_key_serves" 200 "$(chat "$ACTIVE_KEY" gpt-restore "$label-reopened-active")"
  FIRST_COMPLETION_AT="$(now)"   # RTO ends at the first served request, not after the rest of the matrix
  check "$r.reopened.second_org_a_key_serves" 200 "$(chat "$KEY_A2" gpt-restore "$label-reopened-a2")"
  check "$r.reopened.tenant_b_serves" 200 "$(chat "$TENANT_B_KEY" gpt-restore-other "$label-reopened-b")"
  check "$r.reopened.org_c_serves" 200 "$(chat "$ORG_C_KEY" gpt-restore "$label-reopened-c")"
  check "$r.reopened.exhausted_budget_key_still_refused" 402 "$(chat "$BUDGET_KEY" gpt-restore "$label-reopened-budget")"
  sleep 3   # the applier's interval is 1 s: let the settlements' adjustments land
  if [ "$mode" = lost ]; then
    # R9: the interrupted attestation's activation was completed by the first request after the restart
    check "acceptance.$label.r9.activated_by_the_next_request" "ACTIVE" \
      "$(psql_q "select activation_state from budget_trust where tag = '$ACC_INTERRUPT_TAG'")"
  fi
  sent="$(acc_plus_args)"
  acc_compare "$label" after-reopen "$sent"
  # R7: a restart replays the journal and reruns the applier; nothing may move and no row may be duplicated
  t0="$(psql_q "select count(*) from usage_events")"
  compose restart gateway >"$EVIDENCE_DIR/$label-r7-restart.log" 2>&1
  wait_for_ready
  sleep 3
  check "$r.r7.restart_duplicated_no_usage_row" "$t0" "$(psql_q "select count(*) from usage_events")"
  acc_compare "$label" after-restart "$sent"
  check "$r.r7.no_owed_adjustment_left_unexplained" 0 \
    "$(psql_q "select count(*) from counter_reservation where apply_state in ('OWED', 'APPLYING')")"
  # the archive area, kept as evidence before the next scenario resets the journal; every file is its own name's sha256
  mkdir -p "$EVIDENCE_DIR/$label-journal-archive"
  cp -a "$JOURNAL_DIR/a"/. "$EVIDENCE_DIR/$label-journal-archive"/ 2>/dev/null || true
  check "$r.r10.archived_bytes_match_their_sha256_names" 2 "$(for f in "$EVIDENCE_DIR/$label-journal-archive"/*.held.json; do
      [ -f "$f" ] || continue; n="$(basename "$f")"; n="${n#*.}"; n="${n%%.*}"
      [ "$(sha256sum <"$f" | cut -d' ' -f1)" = "$n" ] && echo ok; done | grep -c ok || true)"
}

# after acc_reopen: what the journal and the restored ledger hold
acc_after_restore() {
  local label="$1" r="acceptance.$1" e
  for _ in $(seq 1 120); do test "$(journal_pending)" = 0 && break; sleep 0.25; done
  check "$r.journal_pending_after_archive" 0 "$(journal_pending)"
  if [ "$label" = restore-a ]; then
    check "$r.q0508.truncated_record_set_aside_intact" "$TRUNCATED_SHA" \
      "$(journal_scan "$JOURNAL_DIR" paths --selector quarantine --name "$TRUNCATED_NAME*.unreadable" | xargs -r sha256sum | cut -d' ' -f1)"
  fi
  for e in "$HELD_EVENT_ID" "$HELD_NEG_EVENT_ID"; do
    check "$r.held_usage_row_delivered.$e" 1 "$(psql_q "select count(*) from usage_events where event_id = '$e'")"
  done
  check "$r.held_dispatch_row_observed" 1 \
    "$(psql_q "select count(*) from provider_dispatches where dispatch_id = '$HELD_DISPATCH_ID' and request_id = '$HELD_EVENT_ID' and outcome = 'OBSERVED'")"
  psql_q "select event_id from usage_events order by 1" >"$EVIDENCE_DIR/$label-event-ids.txt"
  comm -23 "$EVIDENCE_DIR/source-event-ids.txt" "$EVIDENCE_DIR/$label-event-ids.txt" >"$EVIDENCE_DIR/$label-lost-event-ids.txt"
  check "$r.lost_rows_are_exactly_the_acknowledged_window" \
    "$(sha256sum <"$EVIDENCE_DIR/window-acknowledged-event-ids.txt" | cut -d' ' -f1)" \
    "$(sha256sum <"$EVIDENCE_DIR/$label-lost-event-ids.txt" | cut -d' ' -f1)"
  diag "$label-end"
}

# one line per acceptance row: PASS only when every check in it passed and at least one ran
acc_summary() {
  local row pattern total failed
  for row in "R1:acceptance.restore-a." "R2:acceptance.restore-b." "R3:.r3." "R4:.oracle_" "R5:.r5." "R6:.r6." \
             "R7:.r7." "R8:.r8." "R9:.r9." "R10:.r10." "oracle:acceptance.oracle." "seed:acceptance.seed."; do
    pattern="${row#*:}"
    total="$(awk -F '\t' -v p="$pattern" '($1 == "PASS" || $1 == "FAIL") && index($2, p) > 0' "$EVIDENCE_DIR/verdicts.tsv" | wc -l | tr -d ' ')"
    failed="$(awk -F '\t' -v p="$pattern" '$1 == "FAIL" && index($2, p) > 0' "$EVIDENCE_DIR/verdicts.tsv" | wc -l | tr -d ' ')"
    if [ "$total" -gt 0 ] && [ "$failed" = 0 ]; then
      record "acceptance.summary.${row%%:*}" "PASS ($total checks)"
    else
      record "acceptance.summary.${row%%:*}" "FAIL ($failed of $total checks failed)"
    fi
  done
}

# the --plus arguments: each request served after reopening adds the standard cost to its key's and its org's counters
acc_plus_args() {
  local k t
  for k in "$ACTIVE_KEY_ID" "$KEY_A2_ID" "$TENANT_B_KEY_ID" "$ORG_C_KEY_ID"; do
    t="$(jq -r --arg k "$k" '.tag_of_key[$k]' "$EVIDENCE_DIR/truth.json")"
    jq -r --arg t "$t" --arg k "$k" --argjson m "$ACC_STD_MICROS" \
      '.counters | to_entries[] | select(.value.tag == $t and (.value.credential == null or .value.credential == $k))
       | "--plus=\(.key)=\($m)"' "$EVIDENCE_DIR/truth.json"
  done | paste -sd' ' -
}

acc_compare() {   # acc_compare <label> <point> <plus args>
  local out="$EVIDENCE_DIR/$1-oracle-$2.tsv" rc
  redis_counters "$1-counters-$2.tsv"
  local tag
  for tag in $(jq -r '.tag_of_key | to_entries[].value' "$EVIDENCE_DIR/truth.json" | sort -u); do
    compose exec -T "$COUNTER_SERVICE" redis-cli SMEMBERS "{$tag}:budget:counters" | tr -d '\r'
  done | sed '/^$/d' | sort >"$EVIDENCE_DIR/$1-members-$2.txt"
  psql_q "select i.counter_key || E'\t' || i.initial_micros from budget_counter_init i join budget_trust t
          on t.tag = i.tag and t.generation = i.generation where i.basis = 'ATTESTED'" | sort >"$EVIDENCE_DIR/$1-attested.tsv"
  set +e
  # shellcheck disable=SC2086
  python3 "$ACC_ORACLE" compare --truth "$EVIDENCE_DIR/truth.json" --counters "$EVIDENCE_DIR/$1-counters-$2.tsv" \
    --attested "$EVIDENCE_DIR/$1-attested.tsv" --members "$EVIDENCE_DIR/$1-members-$2.txt" $3 >"$out" 2>"$out.err"
  rc=$?
  set -e
  check "acceptance.$1.oracle_$2.exit" 0 "$rc"
  check "acceptance.$1.oracle_$2.failed_counters" 0 "$(awk -F '\t' '$1 == "FAIL"' "$out" | wc -l | tr -d ' ')"
  record "acceptance.$1.oracle_$2.checked" "$(awk -F '\t' '$1 == "PASS"' "$out" | wc -l | tr -d ' ') passed, $(awk -F '\t' '$1 == "SKIP"' "$out" | wc -l | tr -d ' ') skipped (not in an epoch set)"
}

# R9 (restore B): commit an attestation, kill the gateway before its activation can finish, restart, and the next
# request completes the activation - never an admission at an inactive epoch, never a second activation's zeroing.
ACC_INTERRUPT_TAG=""
acc_interrupted_attestation() {
  local label="$1" tag="$2" generation="$3" balances="$4" r="acceptance.$1.r9" pid state
  compose pause "$COUNTER_SERVICE" >"$EVIDENCE_DIR/$label-r9-pause.log" 2>&1
  acc_admin "$EVIDENCE_DIR/$label-r9-attest.json" POST "/admin/budget/trust/$tag/attest" "$(jq -nc --argjson g "$generation" --argjson b "$balances" \
    --arg e "fixture-log-at-failure.jsonl (interrupted)" '{expected_generation:$g,evidence_ref:$e,balances:$b}')" \
    >"$EVIDENCE_DIR/$label-r9-attest-status.txt" & pid=$!
  # the attestation commits TRUSTED/NONE, and its activation immediately claims ACTIVATING before the Redis call that
  # blocks on the paused store: ACTIVATING is the committed-but-not-activated state to catch
  for _ in $(seq 1 60); do
    state="$(psql_q "select generation || '/' || state || '/' || activation_state from budget_trust where tag = '$tag'")"
    [ "$state" = "$((generation + 1))/TRUSTED/ACTIVATING" ] && break; sleep 0.5
  done
  check "$r.committed_not_activated" "$((generation + 1))/TRUSTED/ACTIVATING" "$state"
  compose kill gateway >"$EVIDENCE_DIR/$label-r9-kill.log" 2>&1
  wait "$pid" 2>/dev/null || true
  record "$r.attest_client_status" "$(cat "$EVIDENCE_DIR/$label-r9-attest-status.txt" 2>/dev/null)"
  compose unpause "$COUNTER_SERVICE" >>"$EVIDENCE_DIR/$label-r9-pause.log" 2>&1
  compose up --detach --no-deps gateway >"$EVIDENCE_DIR/$label-r9-gateway-up.log" 2>&1
  wait_for_ready
  check "$r.still_not_activated_after_restart" "$((generation + 1))/TRUSTED/ACTIVATING" \
    "$(psql_q "select generation || '/' || state || '/' || activation_state from budget_trust where tag = '$tag'")"
  record "$r.attested_generation" "$((generation + 1))"
  # inside the dead activator's lease (30 s, BudgetEpochActivator.LEASE_MILLIS) nothing may be admitted on this tag
  local remaining before
  remaining="$(psql_q "select greatest(0, 30 - extract(epoch from now() - activation_started_at))::int from budget_trust where tag = '$tag'")"
  record "$r.lease_seconds_remaining_after_restart" "$remaining"
  if [ "$remaining" -ge 5 ]; then
    before="$(provider_count)"
    check "$r.refused_inside_the_lease" 503 "$(chat "$TENANT_B_KEY" gpt-restore-other "$label-r9-inside-lease")"
    check "$r.no_provider_call_inside_the_lease" 0 "$(( $(provider_count) - before ))"
  else
    record "$r.refused_inside_the_lease" "not probed: the restart outlasted the lease"
  fi
  sleep "$((remaining + 2))"   # past the lease: the next request re-claims and completes the activation
}
