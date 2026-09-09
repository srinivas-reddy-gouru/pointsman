#!/usr/bin/env bash
# THE FEATURE-COST LADDER: the same benchmark five times, one subsystem added per run, so the
# cost of each is the difference between consecutive rungs rather than a guess.
#
# Nobody in this category publishes this. Every competitor number is a single flags-off figure,
# and every number this project published until now was a single flags-on figure, so the two were
# never comparable and neither said what any individual feature costs. The ladder produces both:
# rung 1 IS the like-for-like number, rung 5 IS the shipped number, and the gaps are attribution.
#
#   1 forwarding   auth off, no counter store, no guardrails, no cache. The comparable figure.
#   2 +auth        virtual-key resolution on the request path.
#   3 +limits      the counter store: rate limits AND budgets AND live concurrency (see below).
#   4 +guardrails  the input/output rule chain.
#   5 +cache       the semantic cache. This rung is the SHIPPED configuration.
#
# HONEST LABEL ON RUNG 3. There is no pointsman.ratelimit.enabled. Rate limiting, budgets and the
# concurrency dimension are each @ConditionalOnProperty(pointsman.redis.enabled), so this rung buys
# all three at once and its cost cannot be split between them without a code change. The rung is
# named "+limits" and the arm label says limits+budgets, so the table does not imply an attribution
# the method cannot support.
#
# Each rung restarts the gateways, so JIT state does not carry between arms.
#
# Usage: ./run-ladder.sh            (all five rungs)
#        RUNGS="forwarding cache" ./run-ladder.sh   (a subset, same labels)
set -euo pipefail
cd "$(dirname "$0")"

RUNGS="${RUNGS:-forwarding auth limits guardrails cache}"
RESULTS_DIR="${RESULTS_DIR:-results}"
mkdir -p "$RESULTS_DIR"

# Each rung's flag set. A rung inherits everything before it, which is what makes consecutive
# differences meaningful.
flags_for() {
  case "$1" in
    forwarding) echo "AUTH_ENABLED=false SEND_AUTH=false REDIS_ENABLED=false GUARDRAILS_ENABLED=false CACHE_ENABLED=false" ;;
    auth)       echo "AUTH_ENABLED=true  SEND_AUTH=true  REDIS_ENABLED=false GUARDRAILS_ENABLED=false CACHE_ENABLED=false" ;;
    limits)     echo "AUTH_ENABLED=true  SEND_AUTH=true  REDIS_ENABLED=true  GUARDRAILS_ENABLED=false CACHE_ENABLED=false" ;;
    guardrails) echo "AUTH_ENABLED=true  SEND_AUTH=true  REDIS_ENABLED=true  GUARDRAILS_ENABLED=true  CACHE_ENABLED=false" ;;
    cache)      echo "AUTH_ENABLED=true  SEND_AUTH=true  REDIS_ENABLED=true  GUARDRAILS_ENABLED=true  CACHE_ENABLED=true" ;;
    *) echo "unknown rung: $1" >&2; return 1 ;;
  esac
}

# A rung with the cache off cannot pass the cache-hit sanity gate, and should not pretend to. The
# scenario's hit leg is skipped there by the arm label the scenario reads.
label_for() {
  case "$1" in
    forwarding) echo "1-forwarding" ;;
    auth)       echo "2-auth" ;;
    limits)     echo "3-limits+budgets" ;;
    guardrails) echo "4-guardrails" ;;
    cache)      echo "5-cache (shipped)" ;;
    *) echo "unknown rung: $1" >&2; return 1 ;;
  esac
}

echo "== feature-cost ladder: $RUNGS =="
echo "== results append to $RESULTS_DIR/overhead.csv =="

for rung in $RUNGS; do
  label="$(label_for "$rung")"
  flags="$(flags_for "$rung")"
  echo
  echo "======================================================================"
  echo "== rung: $label"
  echo "== flags: $flags"
  echo "======================================================================"

  ./stop-gateways.sh >/dev/null 2>&1 || true
  # shellcheck disable=SC2086
  env $flags ARM="$label" ./run-gateways.sh

  # shellcheck disable=SC2086
  env $flags ARM="$label" RESULTS_DIR="$RESULTS_DIR" \
    mvn -q -o compile exec:java -Dexec.mainClass=dev.pointsman.loadtest.OverheadScenario \
    || echo "!! rung $label did not pass its sanity gates; its row is still in the CSV, marked FAIL"
done

./stop-gateways.sh >/dev/null 2>&1 || true
echo
echo "== ladder complete. Per-feature cost is the difference between consecutive rows in"
echo "== $RESULTS_DIR/overhead.csv, in arm order."
