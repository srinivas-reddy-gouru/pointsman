#!/usr/bin/env bash
# BOUNDED CONNECTION-RETENTION DIAGNOSTICS, taken DURING sustained saturation.
#
# The ~3-minute connection retention was never explained, and the reason is that nothing was ever captured while
# it was happening: by the time anyone looked, the pool had drained and the evidence was gone. This takes one
# bounded sample set per invocation, cheap enough to run on a schedule inside a measured run.
#
# Every command here is bounded. An unbounded diagnostic during saturation becomes part of the incident: a
# thread dump that blocks, or a pg query that queues behind the very pool exhaustion being measured, changes the
# thing it is measuring and can push a healthy run over a deadline.
#
# THE PIDS COME FROM .gateway-pids, NOT FROM A PATTERN. A pattern match on "GatewayApplication" once selected
# postgres backends and then nothing at all, because the class name is not on the command line of a -jar launch.
# A pattern that matches the wrong process produces confident, wrong evidence.
#
# Usage: retention-diagnostics.sh <evidence-dir> <label>
set -uo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/journal-records.sh"
cd "$(dirname "$0")"

E="${1:?evidence directory}"; LABEL="${2:-sample}"
OUT="$E/retention/$LABEL"
mkdir -p "$OUT"
stamp() { date -u +%FT%TZ; }
echo "retention sample $LABEL at $(stamp)" >> "$E/retention/index.txt"

# ── 1. JVM thread dumps, from the recorded pids ──────────────────────────────────────────────────────────────
# DUMPS=skip takes everything else. At 200 rps a virtual-thread dump is large and not free, so a sampler that
# dumps on every tick perturbs the saturation it is measuring; the cheap gauges below can be taken far more often.
if [ "${DUMPS:-take}" = skip ]; then
  echo "thread dumps skipped for this sample (DUMPS=skip) - NOT a claim that threads were healthy" \
    > "$OUT/threads.skipped"
elif [ -r .gateway-pids ]; then
  while read -r pid; do
    [ -n "$pid" ] || continue
    kill -0 "$pid" 2>/dev/null || { echo "pid $pid is gone" > "$OUT/threads-$pid.txt"; continue; }
    timeout 20 jcmd "$pid" Thread.print > "$OUT/threads-$pid.txt" 2>&1 \
      || echo "jcmd Thread.print timed out or failed for $pid" >> "$OUT/threads-$pid.txt"
    # Carrier-thread and blocked-count summary: the shape that matters, not 4000 lines of stack.
    awk '/^"/{name=$1} /java.lang.Thread.State: BLOCKED/{b++} /java.lang.Thread.State: WAITING/{w++}
         /java.lang.Thread.State: TIMED_WAITING/{t++} /java.lang.Thread.State: RUNNABLE/{r++}
         END{printf "runnable=%d blocked=%d waiting=%d timed_waiting=%d\n", r, b, w, t}' \
      "$OUT/threads-$pid.txt" >> "$OUT/thread-summary.txt" 2>/dev/null
  done < .gateway-pids
else
  echo "NO .gateway-pids FILE - thread dumps not taken (NOT a claim that threads were healthy)" > "$OUT/threads.missing"
fi

# ── 2. Hikari gauges, per replica, from /actuator/prometheus ─────────────────────────────────────────────────
# NOT /actuator/metrics/<name>: that endpoint is AUTHENTICATED and answers 401, which the first samples of the
# 16 September counter-pause run recorded as six UNREADABLE lines per replica - honest, and useless. The
# prometheus endpoint is unauthenticated and is what SoakScenario already scrapes for these same series.
#
# The match is exact up to the '{' label brace. hikaricp_connections_active and hikaricp_connections_acquire_
# seconds_max share a prefix, so a startsWith match would silently read the acquire summary as the active gauge.
#
# usage_seconds_max and acquire_seconds_max are here because they are the two series that speak to RETENTION
# rather than to depth: how long a connection is HELD, and how long a caller waits for one. A pool can look calm
# at every instant and still be handing out connections that are held for minutes.
prom_series() {   # $1 = prometheus text, $2 = exact series name -> the value, or UNREADABLE
  printf '%s\n' "$1" | awk -v want="$2" '
    { line = $0
      brace = index(line, "{"); space = index(line, " ")
      cut = (brace > 0 && brace < space) ? brace : space
      if (cut == 0) next
      name = substr(line, 1, cut - 1)
      if (name == want) { print $NF; found = 1; exit } }
    END { if (!found) print "UNREADABLE" }'
}
for port in 8080 8081; do
  prom="$(curl -fsS -m 6 "http://localhost:$port/actuator/prometheus" 2>/dev/null)"
  if [ -z "$prom" ]; then
    echo "replica $port: /actuator/prometheus did not answer - pool state NOT measured (not an idle pool)" \
      >> "$OUT/warnings.txt"
    printf 'scrape\tUNREADABLE\n' > "$OUT/hikari-$port.tsv"
    continue
  fi
  {
    # gateway_intake_shed_total and gateway_intake_in_flight belong here because the 16 September counter-pause
    # run shed 2,085 requests with 503 overloaded, and the only evidence of it was a startup log line. The
    # COUNTER matters more than the gauge: in warmup the clean run sat at 34-35 in flight against a ceiling of
    # 256 and had still shed 51 requests, so the ceiling is crossed in BURSTS. Instantaneous depth sampled every
    # twenty seconds misses those entirely; a monotonic counter differenced between samples cannot.
    for s in hikaricp_connections_active hikaricp_connections_idle hikaricp_connections_pending \
             hikaricp_connections_max hikaricp_connections_min hikaricp_connections_timeout_total \
             hikaricp_connections_usage_seconds_max hikaricp_connections_acquire_seconds_max \
             hikaricp_connections_usage_seconds_sum hikaricp_connections_acquire_seconds_count \
             gateway_intake_in_flight gateway_intake_shed_total \
             jvm_threads_live_threads process_open_fds; do
      printf '%s\t%s\n' "$s" "$(prom_series "$prom" "$s")"
    done
  } > "$OUT/hikari-$port.tsv"
  grep -q 'UNREADABLE' "$OUT/hikari-$port.tsv" && \
    echo "replica $port: at least one pool series was unreadable - not a measurement of zero" >> "$OUT/warnings.txt"
done

# ── 3. PostgreSQL activity and transaction state ─────────────────────────────────────────────────────────────
timeout 20 docker compose -p "${PROJECT:-fault}" exec -T postgres \
  psql -U postgres -d pointsman -At -F'|' -c "
    select state, wait_event_type, wait_event, count(*),
           max(extract(epoch from (now() - state_change)))::int as max_seconds_in_state,
           max(extract(epoch from (now() - xact_start)))::int   as max_xact_seconds
      from pg_stat_activity where datname = 'pointsman'
     group by 1,2,3 order by 4 desc" > "$OUT/pg-activity.txt" 2>&1 \
  || echo "pg_stat_activity could not be read - NOT evidence of an idle database" >> "$OUT/warnings.txt"

# Connection ownership, where the server records it: which backend belongs to which application and client port.
timeout 20 docker compose -p "${PROJECT:-fault}" exec -T postgres \
  psql -U postgres -d pointsman -At -F'|' -c "
    select application_name, client_addr, client_port, state, backend_start, xact_start, query_start
      from pg_stat_activity where datname = 'pointsman' order by backend_start limit 200" \
  > "$OUT/pg-ownership.txt" 2>&1 || true

# ── 4. Per-replica journal backlog ───────────────────────────────────────────────────────────────────────────
for port in 8080 8081; do
  d="out/journal-$port"
  if [ -d "$d" ]; then
    if pending="$(journal_scan "$d" count --selector pending)" &&
       intents="$(journal_scan "$d" count --selector intent)" &&
       settled="$(journal_scan "$d" count --selector settled)"; then
      printf 'journal-%s pending records: %s (intents: %s, settled: %s)\n' "$port" "$pending" "$intents" "$settled" >> "$OUT/journal-backlog.txt"
    else
      echo "journal-$port inventory UNKNOWN: inspection failed" >> "$OUT/journal-backlog.txt"
    fi
  else
    echo "journal-$port directory absent - backlog NOT measured (not a backlog of zero)" >> "$OUT/journal-backlog.txt"
  fi
done

chmod -R go-rwx "$E/retention" 2>/dev/null   # diagnostic artefacts stay access-restricted
echo "  retention sample $LABEL written to $OUT"
