#!/usr/bin/env bash
# THE SELF-TEST'S LOCK ARRANGEMENT, PROVED (review 46, R46-3; Linux: flock, fuser, setsid). Never touches the real host
# lock: a temporary file stands in for it (GATE_HOST_LOCK), and the endurance probes already use their own isolated lock.
#   1. the runner refuses ENDURANCE_TEST_LOCK without a self-test STAGE_CMD (a real run cannot be re-pointed);
#   2. host_coordinated: lock free -> yes; held by an UNRELATED process -> no; held by GATE_PARENT_LOCK_PID -> yes;
#      held by a process that merely CLAIMS to be the parent (a pid that holds nothing) -> no.
# Exit 0 = every case behaved.
set -uo pipefail
cd "$(dirname "$0")"
fails=0
ok() { echo "ok   $1"; }; bad() { echo "FAIL $1"; fails=$((fails + 1)); }
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT

out="$(ENDURANCE_TEST_LOCK="$tmp/x.lock" ./run-endurance.sh "$tmp/root" 2>&1)"; rc=$?
[ $rc = 2 ] && grep -q "honoured only with a self-test STAGE_CMD" <<<"$out" \
  && ok "runner refuses a test lock without STAGE_CMD (rc 2)" || bad "runner accepted a test lock without STAGE_CMD (rc $rc)"

eval "$(awk '/^host_coordinated\(\) \{/,/^\}/' gate-selftest.sh)"
type host_coordinated >/dev/null 2>&1 || { echo "FAIL could not extract host_coordinated"; exit 1; }
HOST_LOCK="$tmp/host.lock"; : > "$HOST_LOCK"

unset GATE_PARENT_LOCK_PID
host_coordinated && ok "a free host lock is coordinated" || bad "a free host lock read as busy"

( exec 8>"$HOST_LOCK"; flock -n 8; sleep 30 ) & unrelated=$!; sleep 0.5
host_coordinated && bad "a lock held by an unrelated process read as coordinated" || ok "an unrelated holder is not coordinated"
GATE_PARENT_LOCK_PID=999999999 host_coordinated && bad "a pid holding nothing was accepted" || ok "a claimed parent that holds nothing is refused"
kill $unrelated 2>/dev/null; wait $unrelated 2>/dev/null

exec 9>"$HOST_LOCK"; flock -n 9 || { bad "could not take the stand-in lock"; exit 1; }
GATE_PARENT_LOCK_PID=$$ host_coordinated && ok "the launcher's own lock is coordinated" || bad "the launcher's own lock read as busy"
exec 9>&-

echo "lock-arrangement controls: $fails failed"; exit $fails
