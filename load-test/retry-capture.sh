#!/usr/bin/env bash
# RETRY AN INCOMPLETE EVIDENCE CAPTURE against stores a driver deliberately preserved.
#
# When capture_evidence cannot retain the mandatory evidence, the driver refuses to run `compose down`, because
# the tmpfs database is then the only complete source. This re-runs the same capture against those preserved
# containers. It does NOT tear anything down: discarding the stores stays an explicit decision for whoever runs
# `docker compose -p <project> down` afterwards.
#
# Usage: EVIDENCE=<the run's evidence dir> PROJECT=<compose project> [CAPTURE_RECEIPTS=required|off]
#        [CAPTURE_JOURNALS=required|off] [CAPTURE_COUNTER_KEYS=required|off] ./retry-capture.sh
# Exit 0 = capture now complete; 22 = still incomplete.
set -uo pipefail
cd "$(dirname "$0")"
: "${EVIDENCE:?set EVIDENCE to the evidence directory of the run}"
: "${PROJECT:?set PROJECT to the preserved compose project}"
STATUS="$EVIDENCE/status"
stamp() { date -u +%FT%TZ; }
# Exec against containers that are already running: the project label is enough, no compose files needed.
compose() { docker compose -p "$PROJECT" "$@"; }
# shellcheck disable=SC1091
. ./evidence-capture.sh

if ! docker ps -q --filter "label=com.docker.compose.project=$PROJECT" --filter "name=$PROJECT-postgres" | grep -q .; then
  echo "retry-capture: no running postgres for project $PROJECT - the evidence source is gone"
  exit 22
fi
[ -d "$EVIDENCE/capture" ] && mv "$EVIDENCE/capture" "$EVIDENCE/capture-failed-$(date -u +%Y%m%dT%H%M%SZ)"
capture_evidence
if [ -n "$capture_problem" ]; then
  echo "retry-capture: STILL INCOMPLETE - $capture_problem"
  exit 22
fi
echo "retry-capture: capture COMPLETE; reconcile with ./reconcile.sh $EVIDENCE, then discard the stores deliberately"
exit 0
