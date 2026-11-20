#!/usr/bin/env bash
# Red-first mutations for the budget gate's counter-store outage path (review of the 15 September stores smoke: under
# failure-mode deny the gate read historical ledger spend sums before refusing, and a stalled gateway held every pooled
# database connection in them). Each mutation reintroduces one hole; its named test must go red. Snapshot, mutate, run,
# restore, checksum. Runs where the tests run (the Hetzner host); never leaves a mutation behind. Same mechanics as
# journal-mutations.sh.
set -uo pipefail
G="$(cd "$(dirname "$0")/../../gateway" && pwd)"
OUT="${MUTATION_OUT:-$G/../load-test/out/budget-outage-mutations}"
mkdir -p "$OUT"
cd "$G"
GATE=src/main/java/dev/pointsman/gateway/ratelimit/RequestBudgetGate.java
ENGINE=src/main/java/dev/pointsman/gateway/ratelimit/LimitRuleEngine.java
ADMISSION=src/main/java/dev/pointsman/gateway/pipeline/RequestAdmission.java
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
# b1: deny falls through to the ledger again - the spend-sum flood of the soak.
mutate deny-reads-the-ledger "$GATE" 's/if \(failureMode == BudgetFailureMode\.DENY\) \{\n(\s*)meters\.counter\("pointsman\.budget\.unverifiable_refusals"\)/if (false) {\n$1meters.counter("pointsman.budget.unverifiable_refusals")/' \
  BudgetOutageModeTest denyRefusesAnEnforcingCapWithoutReadingTheLedger
# b2: resolution is never marked complete, so every outage reads as unknown and the applicable caps are lost.
mutate resolution-never-complete "$ENGINE" 's/\s*count\.resolutionComplete = true;   \/\/ every applicable counter is known before the store is touched\n/\n/' \
  OutageApplicabilityTest aStoreErrorAfterResolutionStillReportsTheEnforcingCostCaps
# b3: unknown applicability reads as "no spend cap", so a resolution failure admits capped spend.
mutate unknown-reads-as-uncapped "$ENGINE" 's/if \(!resolutionComplete\) \{\n(\s*)return -1;/if (!resolutionComplete) {\n$1return 0;/' \
  OutageApplicabilityTest aResolutionThatFailsLeavesApplicabilityUnknown
# b4: the advisory balance is read from the ledger under deny during the outage.
mutate advisory-read-under-deny "$ADMISSION" 's/if \(deny \|\| !ledgerFallback\.tryAcquire\(\)\)/if (!ledgerFallback.tryAcquire())/' \
  AdvisoryBudgetReadTest denyOutageNeverReadsTheLedger
# b5: allow's ledger reads are unbounded.
mutate allow-reads-unbounded "$GATE" 's/if \(!ledgerFallback\.tryAcquire\(\)\) \{\n(\s*)meters\.counter\("pointsman\.budget\.ledger_fallback_saturated"\)/if (false) {\n$1meters.counter("pointsman.budget.ledger_fallback_saturated")/' \
  BudgetOutageModeTest allowLedgerReadsAreBoundedAndOverflowIsTheOutage
# b6: the store checks' result never reads as stale, so checks that stopped running look current.
mutate store-checks-never-stale src/main/java/dev/pointsman/gateway/ratelimit/BudgetStoreChecks.java \
  's/return checkedAt == 0 \|\| clock\.getAsLong\(\) - checkedAt > staleAfterMillis;/return false;/' \
  BudgetStoreChecksTest aStalePassIsVisibleButKeepsAdmitting
echo "all_red=$all_red"
[ "$all_red" = 1 ]
