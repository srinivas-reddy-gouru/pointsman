# crash-resolution-procedure.sh - sourced by run-crash-resolution-drill.sh (RESOLVE phase). The supported operator
# procedure of docs/operating-notes.md ("Requests in flight when a gateway process died"), on the crash state:
# list -> establish liability -> fence -> refuse an under-floor attestation -> attest at the floor -> confirm.
# Liability: the fake provider's contract price is CALL_PRICE micros per call. The documented step is "attest each counter
# at the floor plus whatever the provider billed above the reserves": a request reserved BELOW its bill (b2-crash, attempt
# 1: 12-micro reserves under max_tokens 16, 35-micro bills) adds its excess; one reserved above its bill cannot be given back
# (the floor holds the reserve). With a real provider the excess comes from its usage records, or the tag stays fenced /
# the cap is attested; the reserved amount is never read as a bill maximum.
CALL_PRICE=35
TAG="$(psql_db -c "select distinct substring(counter_key from '^\{([^}]+)\}') from counter_reservation where counter_key like '%credential=$KEY_ID:%'")"
check resolve.one_tag_for_the_key 1 "$(printf '%s\n' "$TAG" | grep -c .)"
admin GET /admin/budget/trust "$EVIDENCE/trust-before.json" > /dev/null
GEN="$(jq -r --arg t "$TAG" '.[] | select(.tag == $t) | .generation' "$EVIDENCE/trust-before.json")"
check resolve.tag_trusted_before TRUSTED "$(jq -r --arg t "$TAG" '.[] | select(.tag == $t) | .state' "$EVIDENCE/trust-before.json")"
# 1. LIST: every crashed request, per counter, by id
check resolve.evidence_read 200 "$(admin GET "/admin/budget/trust/$TAG/evidence" "$EVIDENCE/evidence-before.json")"
ncounters="$(jq '.counters | length' "$EVIDENCE/evidence-before.json")"
check resolve.unresolved_total_is_inflight_times_counters "$(( N_INFLIGHT * ncounters ))" "$(jq '.unresolvedReservations.total' "$EVIDENCE/evidence-before.json")"
psql_db -c "select request_id from usage_events where client_request_id like 'cr-inflight-%' order by 1" > "$EVIDENCE/inflight-request-ids.txt"
check resolve.listed_ids_are_exactly_the_crashed_requests yes "$(jq -r '.unresolvedReservations.items[].requestId' "$EVIDENCE/evidence-before.json" | sort -u | diff -q - "$EVIDENCE/inflight-request-ids.txt" > /dev/null && echo yes || echo no)"
check resolve.every_listed_reason_interrupted_dispatched yes "$(jq -r '[.unresolvedReservations.items[].reason] | unique | if . == ["interrupted_dispatched"] then "yes" else tostring end' "$EVIDENCE/evidence-before.json")"
check resolve.listed_holds_sum_to_the_manifest_hold yes "$(jq --argjson h "$held0" --argjson n "$ncounters" '[.unresolvedReservations.items[].reservedMicros] | add == ($h * $n)' "$EVIDENCE/evidence-before.json" | sed 's/true/yes/;s/false/no/')"
# 2. LIABILITY (fixture contract): known per request; the floor must cover it on every counter
liability=$(( N_INFLIGHT * CALL_PRICE ))
observed resolve.floor_vs_known_liability "$(jq -c --argjson s "$settled0" --argjson l "$liability" '[.counters[] | {k: .counterKey[-30:], floor: .attestationFloor, settled_plus_liability: ($s + $l)}]' "$EVIDENCE/evidence-before.json")"
# 3. FENCE
check resolve.fence 200 "$(admin POST "/admin/budget/trust/$TAG/fence" "$EVIDENCE/fence.json" "$(jq -nc --argjson g "$GEN" '{expected_generation:$g,evidence_ref:"crash drill: unresolved interrupted reservations listed in evidence-before.json",reason:"crash-held reservations under review"}')")"
check resolve.fenced_request_refused "503" "$(chat cr-fenced-1 "while fenced")"
admin GET "/admin/budget/trust/$TAG/evidence" "$EVIDENCE/evidence-fenced.json" > /dev/null
before_state="$(psql_db -c "select generation || '/' || state from budget_trust where tag = '$TAG'")"
# 4. UNDER THE FLOOR: refused, nothing written
fk="$(jq -r '.counters[0].counterKey' "$EVIDENCE/evidence-fenced.json")"; ff="$(jq -r '.counters[0].attestationFloor' "$EVIDENCE/evidence-fenced.json")"
under="$(jq -c --arg k "$fk" --argjson b "$((ff - 1))" '[.counters[] | {(.counterKey): .attestationFloor}] | add | .[$k] = $b' "$EVIDENCE/evidence-fenced.json")"
check resolve.under_floor_attestation_refused 409 "$(admin POST "/admin/budget/trust/$TAG/attest" "$EVIDENCE/attest-under.json" "$(jq -nc --argjson g "$GEN" --argjson b "$under" '{expected_generation:$g,evidence_ref:"crash drill under-floor probe",balances:$b}')")"
check resolve.under_floor_wrote_nothing "$before_state" "$(psql_db -c "select generation || '/' || state from budget_trust where tag = '$TAG'")"
# 5. AT THE FLOOR
# per counter: floor + sum over its listed unresolved reservations of max(0, CALL_PRICE - reservedMicros)
atfloor="$(jq -c --argjson p "$CALL_PRICE" '.unresolvedReservations.items as $u | [.counters[] | .counterKey as $k
  | {($k): (.attestationFloor + ([$u[] | select(.counterKey == $k) | (if $p > .reservedMicros then $p - .reservedMicros else 0 end)] | add // 0))}] | add' "$EVIDENCE/evidence-fenced.json")"
check resolve.balances_cover_settled_plus_known_liability yes "$(jq --argjson s "$settled0" --argjson l "$liability" '[.[] | . >= ($s + $l)] | all' <<<"$atfloor" | sed 's/true/yes/;s/false/no/')"
echo "$atfloor" > "$EVIDENCE/attestation-balances.json"
t_att="$(date +%s)"
check resolve.attestation_at_floor_plus_billed_excess 200 "$(admin POST "/admin/budget/trust/$TAG/attest" "$EVIDENCE/attest.json" "$(jq -nc --argjson g "$GEN" --argjson b "$atfloor" --arg e "crash drill: fixture contract ${CALL_PRICE} micros/call; floor holds the reserves" '{expected_generation:$g,evidence_ref:$e,balances:$b}')")"
check resolve.new_generation "$((GEN + 1))" "$(psql_db -c "select generation from budget_trust where tag = '$TAG'")"
c1="$(counter_micros)"
check resolve.no_regrant_counter_equals_attested_balance "$(jq -r --arg id "$KEY_ID" 'to_entries[] | select(.key | contains("credential=" + $id + ":")) | .value' "$EVIDENCE/attestation-balances.json")" "$c1"
check resolve.counter_not_below_settled_plus_held yes "$([ "$c1" -ge $(( settled0 + held0 )) ] && echo yes || echo no)"
# 6. CONFIRM: gauge to zero, alert resolved at the sink, stale repeat refused, the rows kept as the record
g=""; for _ in $(seq 1 60); do g="$(gauge pointsman_budget_reservation_unresolved)"; [ "${g%.*}" = 0 ] && break; sleep 5; done
check resolve.gauge_back_to_zero 0 "${g%.*}"
check resolve.alert_resolved_at_sink yes "$(wait_sink BudgetReservationUnresolved resolved "$t_att" 300)"
after_state="$(psql_db -c "select generation || '/' || state from budget_trust where tag = '$TAG'")"
check resolve.stale_repeat_refused 409 "$(admin POST "/admin/budget/trust/$TAG/attest" "$EVIDENCE/attest-repeat.json" "$(jq -nc --argjson g "$GEN" --argjson b "$atfloor" '{expected_generation:$g,evidence_ref:"crash drill stale repeat",balances:$b}')")"
check resolve.stale_repeat_wrote_nothing "$after_state" "$(psql_db -c "select generation || '/' || state from budget_trust where tag = '$TAG'")"
check resolve.rows_kept_as_record "$admitted0" "$(psql_db -c "select count(*) from counter_reservation where counter_key like '%credential=$KEY_ID:%' and state = 'ADMITTED' and apply_status like 'reserve_unresolved:%'")"
# 7. REOPENED: one new request served and charged exactly once on top of the attested balance
st="$(chat cr-after-1 "after resolution")"
check resolve.served_after_resolution 200 "$st"
sleep 3
cost="$(psql_db -c "select round(cost_usd * 1000000)::bigint from usage_events where client_request_id = 'cr-after-1'")"
check resolve.charged_once_on_top_of_the_attested_balance "$(( c1 + cost ))" "$(counter_micros)"
