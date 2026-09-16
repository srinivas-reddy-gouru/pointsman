#!/usr/bin/env bash
# Waits for a fault to be INJECTED, then takes bounded retention samples across the fault and recovery windows.
#
# In the repository, not /tmp. The first version of this lived in /tmp on the test host: untracked, absent from
# the tree that gets shipped, and gone on reboot - so a run that depended on it was reproducible only by accident.
# Driver scratch files outside the repo have already cost this project once, when four of them were swept into a
# generated file listing.
#
# The trigger is the injection log, which run-fault.sh writes ONLY after it has waited for load to be running and
# then slept through warmup and steady. It cannot appear during ledger seeding, so the samples cannot be burned
# before the window they exist to capture.
#
# Thread dumps are taken on a minority of samples. At 200 rps a virtual-thread dump is large and not free, and a
# sampler that dumps on every tick perturbs the saturation it is there to observe.
set -u
cd "$(dirname "$0")"

E="${1:?evidence directory}"
WAIT_TICKS="${SAMPLER_WAIT_TICKS:-240}"     # 5s each: 20 minutes, enough to cover a five-million-row seed
SAMPLES="${SAMPLER_SAMPLES:-15}"
INTERVAL="${SAMPLER_INTERVAL:-20}"
DUMP_EVERY="${SAMPLER_DUMP_EVERY:-5}"

for _ in $(seq 1 "$WAIT_TICKS"); do
  [ -s "$E/fault-injection.log" ] && break
  sleep 5
done

if [ ! -s "$E/fault-injection.log" ]; then
  # Say so rather than sampling a quiet system and filing it as the fault window.
  echo "NO INJECTION SEEN within $((WAIT_TICKS * 5))s - no retention samples taken (this is NOT evidence that the pool was healthy)" \
    >> "$E/retention-sampler.log"
  exit 0
fi

echo "fault injection seen at $(date -u +%FT%TZ); taking $SAMPLES samples every ${INTERVAL}s" >> "$E/retention-sampler.log"
for i in $(seq 1 "$SAMPLES"); do
  label="s$(printf '%02d' "$i")-$(date -u +%H%M%S)"
  if [ $(( i % DUMP_EVERY )) -eq 1 ]; then
    ./retention-diagnostics.sh "$E" "$label" >> "$E/retention-sampler.log" 2>&1
  else
    DUMPS=skip ./retention-diagnostics.sh "$E" "$label" >> "$E/retention-sampler.log" 2>&1
  fi
  sleep "$INTERVAL"
done
echo "sampling complete at $(date -u +%FT%TZ)" >> "$E/retention-sampler.log"
