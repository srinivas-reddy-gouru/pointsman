#!/usr/bin/env bash
# Red-first mutations for the semantic cache's Redis-tier bound (15 September four-hour soak: the index grew to 2.3
# million documents and the shared Redis ran out of CPU). Each mutation reintroduces one hole; its named test must go
# red. Snapshot, mutate, run, restore, checksum. Runs where the tests run (the Hetzner host); never leaves a mutation
# behind (exit 1 on a failed restore). Same mechanics as journal-mutations.sh.
set -uo pipefail
G="$(cd "$(dirname "$0")/../../gateway" && pwd)"
OUT="${MUTATION_OUT:-$G/../load-test/out/cache-bound-mutations}"
mkdir -p "$OUT"
cd "$G"
S=src/main/java/dev/pointsman/gateway/cache/CacheService.java
A=src/main/java/dev/pointsman/gateway/cache/L2WriteAdmission.java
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
# c1: the writer does not recheck admission when a queued write runs, so writes queued while open land after the guard
#     closed. This is the check that holds the guard. Not mutated, stated: the check before queueing only spares the
#     queue - with it removed the writer still refuses, so no test can tell (aClosedWriteAdmissionSkipsTheL2WriteAndCountsIt
#     passes either way).
mutate write-time-recheck-ignored "$S" 's/if \(atWrite != null && !atWrite\.admitsWrite\(\)\)/if (false)/' \
  CacheL2ArmorTest aWriteQueuedBeforeTheGuardClosedIsSkippedWhenItRuns
# c2: the document guard never closes at the cap.
mutate cap-ignored "$A" 's/if \(documents >= maxDocuments\)/if (false)/' \
  L2WriteAdmissionTest theGuardClosesAtTheCapAndReopensBelowIt
# c3: any eviction policy passes the store check, so a memory limit that never evicts reads as a bound.
mutate noeviction-accepted "$A" 's/policy == null \|\| !EVICTING_POLICIES\.contains\(policy\.trim\(\)\)/false/' \
  L2WriteAdmissionRedisTest theStoreCheckReadsTheCacheRedisItself
# c4: an open decision never expires, so writes stay open on an old answer when the checks stop running.
mutate stale-ignored "$A" 's/return clock\.getAsLong\(\) - decision\.checkedAtMillis\(\) > staleAfterMillis;/return false;/' \
  L2WriteAdmissionTest aStaleDecisionClosesWritesUntilTheNextCheck
echo "all_red=$all_red"
[ "$all_red" = 1 ]
