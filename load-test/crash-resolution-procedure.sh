# crash-resolution-procedure.sh - sourced by run-crash-resolution-drill.sh (RESOLVE phase). The supported operator
# procedure of docs/operating-notes.md ("Requests in flight when a gateway process died"), on the crash state:
# list -> establish liability -> fence -> refuse an under-floor attestation -> attest at the floor -> confirm.
# Batch 55 (review 54 F4) separates two checks:
#   QUIESCENT  after the attestation, with NO other traffic, wait (bounded) until the new generation's epoch is ACTIVE
#              in PostgreSQL and in Redis; the oracle is the ATTESTED balance, never a counter read before the first
#              charge (a new generation starts with an empty counter set and installs each counter from its attested
#              balance at its first reservation, so the old generation's Redis value - 625 in b2-crash-2 - is dead
#              data, not a regrant). One request then adds exactly its charge to EVERY attested counter.
#   RACE       fence again and attest a balance the old state would admit under and the attested state forbids (each
#              counter's ceiling minus one micro), while RACE_PROBES identified requests run across the call. Each is
#              counted: none may be served, reach the provider or be charged, and no counter may take any value other
#              than its pre-race value or its attested one. The deterministic interleavings of the same boundary are
#              BudgetActivationInterleavingTest's ATTESTATION RACE tests.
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
epoch_state() {   # "<durable generation>/<durable activation> <redis generation>/<redis active> <counters in the set>"
  printf '%s %s/%s %s' "$(psql_db -c "select generation || '/' || activation_state from budget_trust where tag = '$TAG'")" \
    "$(compose exec -T redis-counter redis-cli hget "{$TAG}:budget:epoch" generation 2>/dev/null | tr -d '\r')" \
    "$(compose exec -T redis-counter redis-cli hget "{$TAG}:budget:epoch" active 2>/dev/null | tr -d '\r')" \
    "$(compose exec -T redis-counter redis-cli scard "{$TAG}:budget:counters" 2>/dev/null | tr -d '\r')"
}
active_by=none; t0=$(date +%s)
for _ in $(seq 1 60); do es="$(epoch_state)"; case "$es" in "$((GEN + 1))/ACTIVE $((GEN + 1))/1 "*) active_by=$(( $(date +%s) - t0 ))s; break;; esac; sleep 1; done
observed resolve.quiescent_epoch_state "$es (active after $active_by, no request in between)"
check resolve.quiescent_new_generation_active_in_both_stores yes "$([ "$active_by" != none ] && echo yes || echo no)"
check resolve.quiescent_no_counter_carried_from_the_old_generation 0 "${es##* }"
redis_get() { compose exec -T redis-counter redis-cli get "$1" 2>/dev/null | tr -d '\r'; }
jq -r 'keys[]' "$EVIDENCE/attestation-balances.json" > "$EVIDENCE/attested-counters.txt"
while read -r k; do echo "$k $(redis_get "$k")"; done < "$EVIDENCE/attested-counters.txt" > "$EVIDENCE/counters-before-first-charge.txt"
observed resolve.old_generation_values_before_first_charge "$(awk '{print $2}' "$EVIDENCE/counters-before-first-charge.txt" | tr '\n' ' ')(dead data: not in the new set)"
# 6. CONFIRM: gauge to zero, alert resolved at the sink, stale repeat refused, the rows kept as the record
g=""; for _ in $(seq 1 60); do g="$(gauge pointsman_budget_reservation_unresolved)"; [ "${g%.*}" = 0 ] && break; sleep 5; done
check resolve.gauge_back_to_zero 0 "${g%.*}"
check resolve.alert_resolved_at_sink yes "$(wait_sink BudgetReservationUnresolved resolved "$t_att" 300)"
after_state="$(psql_db -c "select generation || '/' || state from budget_trust where tag = '$TAG'")"
check resolve.stale_repeat_refused 409 "$(admin POST "/admin/budget/trust/$TAG/attest" "$EVIDENCE/attest-repeat.json" "$(jq -nc --argjson g "$GEN" --argjson b "$atfloor" '{expected_generation:$g,evidence_ref:"crash drill stale repeat",balances:$b}')")"
check resolve.stale_repeat_wrote_nothing "$after_state" "$(psql_db -c "select generation || '/' || state from budget_trust where tag = '$TAG'")"
check resolve.rows_kept_as_record "$admitted0" "$(psql_db -c "select count(*) from counter_reservation where counter_key like '%credential=$KEY_ID:%' and state = 'ADMITTED' and apply_status like 'reserve_unresolved:%'")"
# 7. REOPENED: one new request served and charged exactly once on top of EVERY attested counter
st="$(chat cr-after-1 "after resolution")"
check resolve.served_after_resolution 200 "$st"
sleep 3
cost="$(psql_db -c "select round(cost_usd * 1000000)::bigint from usage_events where client_request_id = 'cr-after-1'")"
ncharged=0; nmatch=0
while read -r k; do
  a="$(jq -r --arg k "$k" '.[$k]' "$EVIDENCE/attestation-balances.json")"; v="$(redis_get "$k")"; ncharged=$((ncharged + 1))
  echo "$k attested=$a after=$v cost=$cost" >> "$EVIDENCE/counters-after-first-charge.txt"
  [ "$v" = "$(( a + cost ))" ] && nmatch=$((nmatch + 1))
done < "$EVIDENCE/attested-counters.txt"
check resolve.every_counter_is_attested_plus_exactly_one_charge "$ncharged" "$nmatch"
c1="$(counter_micros)"
check resolve.counter_not_below_settled_plus_held yes "$([ "${c1:-0}" -ge $(( settled0 + held0 )) ] 2>/dev/null && echo yes || echo no)"

# 8. RACE: an attestation the old state would admit under and the attested state forbids, with identified probes across it
step RACE
RACE_PROBES="${CRASH_RACE_PROBES:-30}"
admin GET /admin/budget/trust "$EVIDENCE/trust-race.json" > /dev/null
GEN2="$(jq -r --arg t "$TAG" '.[] | select(.tag == $t) | .generation' "$EVIDENCE/trust-race.json")"
check race.fence 200 "$(admin POST "/admin/budget/trust/$TAG/fence" "$EVIDENCE/fence-race.json" "$(jq -nc --argjson g "$GEN2" '{expected_generation:$g,evidence_ref:"crash drill race phase",reason:"race probe"}')")"
check race.evidence_read 200 "$(admin GET "/admin/budget/trust/$TAG/evidence" "$EVIDENCE/evidence-race.json")"
# each counter's ceiling minus one micro: above every floor, below one request's charge
: > "$EVIDENCE/race-ceilings.txt"
for k in $(jq -r '.counters[].counterKey' "$EVIDENCE/evidence-race.json"); do
  rid="$(printf '%s' "$k" | sed -n 's/.*:limitrule:\([0-9a-f-]*\):.*/\1/p')"
  cap="$(psql_db -c "select (budget * 1000000)::bigint from limit_rules where id = '$rid'")"
  echo "$k ${cap:-none}" >> "$EVIDENCE/race-ceilings.txt"
done
forbid="$(python3 - "$EVIDENCE/race-ceilings.txt" "$EVIDENCE/evidence-race.json" <<'PYR'
import json, sys
caps = dict(l.split() for l in open(sys.argv[1]) if l.strip())
ev = json.load(open(sys.argv[2]))
out = {}
for c in ev["counters"]:
    cap = caps.get(c["counterKey"])
    if cap in (None, "none", ""):
        raise SystemExit("no ceiling for " + c["counterKey"])
    out[c["counterKey"]] = max(int(cap) - 1, int(c["attestationFloor"]))
print(json.dumps(out))
PYR
)" || forbid=""
check race.forbidding_balances_computed yes "$([ -n "$forbid" ] && echo yes || echo no)"
echo "${forbid:-{\}}" > "$EVIDENCE/race-attestation-balances.json"
while read -r k _; do echo "$k $(redis_get "$k")"; done < "$EVIDENCE/race-ceilings.txt" > "$EVIDENCE/race-counters-before.txt"
before_race_calls="$(curl -fsS -H 'Content-Type: application/json' --data '{"method":"POST","urlPath":"/v1/chat/completions","bodyPatterns":[{"contains":"race-probe"}]}' "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" | jq -r .count)"
( for i in $(seq 1 "$RACE_PROBES"); do
    ( chat "cr-race-$i" "race-probe $i" > "$EVIDENCE/clients/cr-race-$i.status" ) &
    sleep 0.03
  done; wait ) &
RACERS=$!
sleep 0.2
t_race_att0="$(date +%s%3N)"
race_att="$(admin POST "/admin/budget/trust/$TAG/attest" "$EVIDENCE/attest-race.json" "$(jq -nc --argjson g "$GEN2" --argjson b "${forbid:-{\}}" '{expected_generation:$g,evidence_ref:"crash drill race: each counter at its ceiling minus one micro",balances:$b}')")"
t_race_att1="$(date +%s%3N)"
wait "$RACERS" || true
check race.forbidding_attestation_accepted 200 "$race_att"
observed race.attestation_call_ms "$t_race_att0..$t_race_att1"
sleep 3
served=0; refused=""; for i in $(seq 1 "$RACE_PROBES"); do
  st="$(cat "$EVIDENCE/clients/cr-race-$i.status" 2>/dev/null || echo missing)"
  [ "$st" = 200 ] && served=$((served + 1))
  refused="$refused $st/$(jq -r '.error.code // "none"' "$EVIDENCE/clients/cr-race-$i.body" 2>/dev/null || echo none)"
done
observed race.probe_outcomes "$(tr ' ' '\n' <<<"$refused" | grep . | sort | uniq -c | tr '\n' ';')"
check race.no_probe_served "0" "$served"
after_race_calls="$(curl -fsS -H 'Content-Type: application/json' --data '{"method":"POST","urlPath":"/v1/chat/completions","bodyPatterns":[{"contains":"race-probe"}]}' "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" | jq -r .count)"
check race.no_probe_reached_the_provider 0 "$(( after_race_calls - before_race_calls ))"
check race.no_probe_charged 0 "$(psql_db -c "select count(*) from usage_events where client_request_id like 'cr-race-%' and cost_usd <> 0")"
check race.every_probe_has_one_ledger_row "$RACE_PROBES" "$(psql_db -c "select count(distinct client_request_id) from usage_events where client_request_id like 'cr-race-%'")"
bad=0; while read -r k b; do
  a="$(jq -r --arg k "$k" '.[$k] // empty' "$EVIDENCE/race-attestation-balances.json")"; v="$(redis_get "$k")"
  echo "$k before=$b attested=$a after=$v" >> "$EVIDENCE/race-counters-after.txt"
  [ "$v" = "$b" ] || [ "$v" = "$a" ] || bad=$((bad + 1))
done < "$EVIDENCE/race-counters-before.txt"
check race.no_counter_took_any_value_but_its_old_or_attested_one 0 "$bad"
check race.new_generation "$((GEN2 + 1))" "$(psql_db -c "select generation from budget_trust where tag = '$TAG'")"
