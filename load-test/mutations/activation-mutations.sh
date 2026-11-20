#!/usr/bin/env bash
# Red-first mutations for the budget epoch activation protocol (review of the 15 September soak). Each mutation
# reintroduces one hole the protocol closes; its named test must go red. Snapshot, mutate, run, restore, checksum.
# Runs where the tests run (the Hetzner host); never leaves a mutation behind (exit 1 on a failed restore).
#
# Not mutated, stated - defence in depth that no allowed interleaving reaches, so no test can distinguish it:
#  - the engine's single rerun after EPOCH_MISSING on a replica that cached ACTIVE (A2 writes the epoch before A3
#    records ACTIVE, so a missing epoch on the rerun is a real loss);
#  - the reserve script's refusal of an inactive epoch (reason 7): a replica reaches the script only with trust it
#    read as ACTIVE, and the one state where the epoch can still be inactive then (A3 done, A4 not) is completed, not
#    refused. A mutation dropping it stayed green on 15 September; the engine's gate is what closes window 2.
set -uo pipefail
G="$(cd "$(dirname "$0")/../../gateway" && pwd)"
OUT="${MUTATION_OUT:-$G/../load-test/out/activation-mutations}"
mkdir -p "$OUT"
cd "$G"
RS=src/main/resources/lua/limit_rule_reserve.lua
AS=src/main/resources/lua/budget_epoch_activate.lua
EN=src/main/java/dev/pointsman/gateway/ratelimit/LimitRuleEngine.java
TS=src/main/java/dev/pointsman/gateway/ratelimit/JdbcBudgetTrustStore.java
T=BudgetActivationInterleavingTest
all_red=1
mutate() {
  local name="$1" file="$2" expr="$3" cls="$4" expect="$5" before rc
  cp "$file" "$OUT/$name.orig"; before="$(sha256sum "$file" | cut -d' ' -f1)"
  perl -0pi -e "$expr" "$file"
  if [ "$(sha256sum "$file" | cut -d' ' -f1)" = "$before" ]; then echo "MUTATION-NOT-APPLIED $name"; all_red=0; return; fi
  ./mvnw --no-transfer-progress -q test -Dtest="$cls" -Dsurefire.failIfNoSpecifiedTests=false > "$OUT/$name.log" 2>&1; rc=$?
  cp "$OUT/$name.orig" "$file"
  [ "$(sha256sum "$file" | cut -d' ' -f1)" = "$before" ] || { echo "RESTORE-FAILED $name"; exit 1; }
  if [ "$rc" -ne 0 ] && grep -q "$cls.$expect .*<<< \(FAILURE\|ERROR\)!" "$OUT/$name.log"; then
    echo "RED(as required) $name :: $cls.$expect"
  else
    echo "NOT-RED(exit=$rc) $name :: $cls.$expect"; all_red=0
    grep -E 'COMPILATION ERROR|\[ERROR\] /.*java' "$OUT/$name.log" | head -3
  fi
}
# m2: step A2 writes the epoch already active: an unfinished activation can no longer be told apart from one that
#     admitted traffic, so a takeover cannot replace it.
mutate epoch-written-active "$AS" "s/\x27activation_id\x27, ARGV\[2\], \x27active\x27, \x270\x27\)/\x27activation_id\x27, ARGV[2], \x27active\x27, \x271\x27) -- MUTATED/" \
  "$T" anActivationStoppedAfterItsEpochWriteIsTakenOver
# m3: an expired ACTIVATING claim can never be taken over (a stopped activator blocks the tag forever).
mutate no-lease-takeover "$TS" 's/Timestamp leaseExpiredBefore = new Timestamp\(clock\.millis\(\) - leaseMillis\);/Timestamp leaseExpiredBefore = new Timestamp(0); \/\/ MUTATED/' \
  "$T" anActivationStoppedAfterItsEpochWriteIsTakenOver
# m4: the acknowledgement ignores which claim owns the activation (a superseded activator marks ACTIVE).
mutate ack-ignores-claim "$TS" 's/where tag = \? and generation = \? and activation_id = \? and activation_state = \x27ACTIVATING\x27",\n(\s*)tag, generation, activationId\);/where tag = ? and generation = ? and activation_state = \x27ACTIVATING\x27", \/\/ MUTATED\n$1tag, generation);/' \
  "$T" aSupersededActivatorCannotAcknowledgeItsSuccessorsClaim
# m5: a generation opened elsewhere is treated as a mismatch and fences instead of reloading.
mutate no-generation-reload "$EN" 's/            case GENERATION -> \{\n/            case GENERATION -> { if (true) return null; \/\/ MUTATED\n/' \
  "$T" aGenerationOpenedElsewhereReloadsInsteadOfFencing
# m6: a replica finding PostgreSQL ACTIVE and the epoch inactive does not complete step A4.
mutate no-completion "$EN" 's/            case ACTIVATING -> \{\n/            case ACTIVATING -> { if (true) return null; \/\/ MUTATED\n/' \
  "$T" anAcknowledgedActivationIsCompletedByAnotherReplica
# m7: the activation script ignores the claim's fencing token, so a stale activator overwrites its successor's epoch.
mutate stale-claim-overwrites "$AS" 's/      return -1                                -- a newer claim owns this inactive epoch[^\n]*/      -- MUTATED stale claim allowed/' \
  "$T" aStaleActivatorCannotOverwriteItsSuccessorsEpoch
echo "all_red=$all_red"
echo "markers-left=$(cat "$RS" "$AS" "$EN" "$TS" | grep -c MUTATED)"
