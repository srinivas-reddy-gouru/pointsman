#!/usr/bin/env bash
# Red-first mutations for the durable journal's concurrency (15 September soak smoke: every journal write of a gateway was
# serialized under one monitor). Each mutation reintroduces one hole; its named test must go red. Snapshot, mutate, run,
# restore, checksum. Runs where the tests run (the Hetzner host); never leaves a mutation behind (exit 1 on a failed
# restore). Same mechanics as activation-mutations.sh.
set -uo pipefail
G="$(cd "$(dirname "$0")/../../gateway" && pwd)"
OUT="${MUTATION_OUT:-$G/../load-test/out/journal-mutations}"
mkdir -p "$OUT"
cd "$G"
J=src/main/java/dev/pointsman/gateway/tenancy/UsageJournal.java
T=UsageJournalTest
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
# j1: the journal-wide monitor comes back on the request intent write.
mutate monitor-serializes "$J" 's/public void beginRequest\(/public synchronized void beginRequest(/' \
  "$T" writesOfDifferentRequestsAreNotSerialized
# j2: capacity is checked, then the slot is taken after the write - two writers can both take the last slot.
mutate check-then-reserve "$J" 's/(if \(!slots\.containsKey\(identity\) && slots\.size\(\) >= maxEntries\)\n\s*throw new IOException\("usage journal capacity exhausted"\);\n)(\s*)slots\.merge\(fileIdentity, 1, Integer::sum\);/$1$2slotLock.unlock(); try { Thread.sleep(2); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } slotLock.lock();\n$2slots.merge(fileIdentity, 1, Integer::sum);/' \
  "$T" concurrentNewRequestsNeverExceedCapacity
# j3: a replayed record's file is deleted without returning its slot - the index drifts from the directory.
mutate replay-keeps-slot "$J" 's/deleteRecord\(path\);/Files.delete(path);/' \
  "$T" theSlotIndexAgreesWithTheDirectoryAfterConcurrentTraffic
# j4: a replay pass delivers one batch and stops, the fixed per-interval cap the replay-capacity measurement exposed.
mutate one-batch-per-pass "$J" 's/if \(delivered < replayBatchSize\) return;/return;/' \
  "$T" aReplayPassDrainsTheWholeBacklogInConfiguredBatches
# j5: replay goes back on the shared scheduler, where a draining pass delays every other fixed-delay job.
mutate replay-on-shared-scheduler "$J" 's/    public void replay\(\) \{/    \@org.springframework.scheduling.annotation.Scheduled(fixedDelay = 1000)\n    public void replay() {/' \
  "$T" replayRunsOnTheJournalsOwnThreadNotTheSharedScheduler
# j6: the gateway's scheduler has one thread, so one blocked fixed-delay job stops the others.
mutate scheduler-single-thread src/main/java/dev/pointsman/gateway/config/SchedulingConfig.java \
  's/scheduler\.setPoolSize\(poolSize\);/scheduler.setPoolSize(1);/' \
  SchedulingConfigTest aBlockedFixedDelayJobDoesNotStopTheOthers
echo "all_red=$all_red"
echo "markers-left=$(grep -c 'MUTATED' "$J")"
[ "$all_red" = 1 ]
