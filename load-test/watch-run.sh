#!/usr/bin/env bash
# A waiter that validates progress, not only completion (15 September: a mutation run sat parked on an unbounded latch
# for two hours while the plain waiter kept waiting for its finish marker).
#
# It watches one run and exits on the FIRST of:
#   DONE      the status file shows the finish pattern                                  -> exit 0
#   STUCK     nothing under the watched paths changed for STALL_MINUTES, or the current step
#             has run longer than its budget                                            -> exit 2, with diagnostics
#   GONE      the run's session has no processes left but the finish pattern never came -> exit 4, with diagnostics
#   DEADLINE  the whole run exceeded DEADLINE_MINUTES                                   -> exit 3, with diagnostics
# It never stops or kills anything: stopping a stuck job is a decision, made after reading the diagnostics.
#
# The run's processes are found by its SESSION: the run is launched with setsid, so its session id is the launcher's
# PID, recorded in RUN_PIDFILE (or given as RUN_SID). No machine-wide name matching.
#
# Diagnostics: the last status lines, the newest files under the watched paths, every process in the run's session
# with its elapsed time, and for each Java process a thread dump filtered to frames from dev.pointsman code.
#
# KNOBS (env)
#   STATUS            the run's status file (required)
#   DONE_PATTERN      extended regex on status lines meaning finished (default '^(ALL-DONE|TERMINAL )')
#   WATCH_PATHS       space-separated files/directories whose newest modification counts as progress (required)
#   RUN_PIDFILE       file holding the launcher PID (= session id), or RUN_SID directly (one is required)
#   STALL_MINUTES     no progress for this long = STUCK (default 15)
#   STEP_BUDGETS      space-separated step=minutes, a step being the first word of a status line (optional)
#   DEADLINE_MINUTES  whole-run ceiling (default 600)
#   POLL_SECONDS      (default 30)
set -uo pipefail

: "${STATUS:?set STATUS}"; : "${WATCH_PATHS:?set WATCH_PATHS}"
DONE_PATTERN="${DONE_PATTERN:-^(ALL-DONE|TERMINAL )}"
STALL_MINUTES="${STALL_MINUTES:-15}"; DEADLINE_MINUTES="${DEADLINE_MINUTES:-600}"; POLL_SECONDS="${POLL_SECONDS:-30}"
STEP_BUDGETS="${STEP_BUDGETS:-}"
if [ -z "${RUN_SID:-}" ]; then
  : "${RUN_PIDFILE:?set RUN_PIDFILE or RUN_SID}"
  RUN_SID="$(tr -dc '0-9' < "$RUN_PIDFILE")"
fi

started="$(date +%s)"
stamp() { date -u +%FT%TZ; }

newest_change() {   # epoch seconds of the newest modification under the watched paths, directories included
  # Directories count: a journal's record files live for milliseconds (written, renamed, replayed, deleted), so what stays
  # on disk is an old lock file while the DIRECTORY's own mtime moves on every create, rename and delete. Watching files
  # alone reported a healthy journal-enabled smoke as stuck (15 September).
  local p newest=0 t
  for p in $WATCH_PATHS; do
    [ -e "$p" ] || continue
    t="$(find "$p" -printf '%T@\n' 2>/dev/null | sort -n | tail -1 | cut -d. -f1)"
    [ -n "$t" ] && [ "$t" -gt "$newest" ] && newest="$t"
  done
  echo "$newest"
}

session_processes() { ps -eo pid=,sid=,etime=,args= | awk -v s="$RUN_SID" '$2 == s' | cut -c1-200; }

current_step() {   # the last status line that is not an indented detail
  grep -v '^ ' "$STATUS" 2>/dev/null | tail -1
}

step_started_at() {   # when the current step's status line was written, from the file's line order and mtime history
  local file="$1"
  stat -c %Y "$file" 2>/dev/null || echo "$started"
}

diagnose() {   # diagnose <verdict> <reason>
  echo "WATCH $1 $(stamp): $2"
  echo "--- last status lines"
  tail -8 "$STATUS" 2>/dev/null
  echo "--- newest files under watched paths"
  for p in $WATCH_PATHS; do
    [ -e "$p" ] && find "$p" -type f -printf '%TY-%Tm-%Td %TH:%TM:%.2TS %p\n' 2>/dev/null
  done | sort | tail -6
  echo "--- processes in run session $RUN_SID"
  local procs; procs="$(session_processes)"
  echo "${procs:-none}"
  local pid
  for pid in $(echo "$procs" | awk '$4 ~ /(^|\/)java$/ {print $1}'); do
    echo "--- thread dump (dev.pointsman frames) of java $pid"
    timeout 20 jcmd "$pid" Thread.print 2>/dev/null \
      | awk '/^"/ {thread=$0} /dev\.pointsman/ {if (thread != shown) {print thread; shown=thread} print}' | head -40
  done
}

last_step=""; last_step_since="$started"
while true; do
  now="$(date +%s)"
  if grep -Eq "$DONE_PATTERN" "$STATUS" 2>/dev/null; then
    echo "WATCH DONE $(stamp)"
    cat "$STATUS"
    exit 0
  fi
  step="$(current_step | awk '{print $1}')"
  if [ "$step" != "$last_step" ]; then last_step="$step"; last_step_since="$now"; fi
  changed="$(newest_change)"
  if [ "$changed" -gt 0 ] && [ $(( now - changed )) -gt $(( STALL_MINUTES * 60 )) ]; then
    diagnose STUCK "no progress for $(( (now - changed) / 60 )) min (limit $STALL_MINUTES) during step '${step:-none}'"
    exit 2
  fi
  for budget in $STEP_BUDGETS; do
    name="${budget%%=*}"; minutes="${budget#*=}"
    if [ -n "$step" ] && [[ "$step" == "$name"* ]] && [ $(( now - last_step_since )) -gt $(( minutes * 60 )) ]; then
      diagnose STUCK "step '$step' running $(( (now - last_step_since) / 60 )) min, over its $minutes min budget"
      exit 2
    fi
  done
  if [ -z "$(session_processes)" ]; then
    sleep 5
    grep -Eq "$DONE_PATTERN" "$STATUS" 2>/dev/null && continue
    diagnose GONE "run session $RUN_SID has no processes left, but the status never reached '$DONE_PATTERN'"
    exit 4
  fi
  if [ $(( now - started )) -gt $(( DEADLINE_MINUTES * 60 )) ]; then
    diagnose DEADLINE "run exceeded $DEADLINE_MINUTES min"
    exit 3
  fi
  sleep "$POLL_SECONDS"
done
