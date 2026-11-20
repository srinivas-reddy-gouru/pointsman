#!/usr/bin/env bash
# THE FEATURE-COST LADDER: the same benchmark four times, one subsystem added per run, so the cost
# of each is the difference between consecutive rungs rather than a guess.
#
# WHAT THIS LADDER CANNOT DO, stated first because the rung names would otherwise imply it.
# There is NO WAY to run this gateway without rate limits and budgets. Verified against the config
# rather than assumed:
#
#   * The only pointsman.ratelimit.* properties are window sizes, the strategy name and global
#     ceilings. None of them is an on/off switch.
#   * Every rate-limit strategy, the concurrency dimension and the LedgerBudgetOracle are each
#     @ConditionalOnProperty(pointsman.redis.enabled). That flag is the only switch that removes
#     them, and it removes the identity L2 and the cross-instance channels with them.
#   * That flag cannot be used here anyway. RedisProperties is published by
#     @EnableConfigurationProperties on RedisConfig, which is conditional on the same flag, while
#     CacheBackendConfig.cacheRedisClient(RedisProperties) is conditional only on
#     pointsman.cache.vector-backend=redis (the shipped default). Turning Redis off therefore
#     removes a bean the cache graph requires and the context fails to start, whatever
#     pointsman.cache.enabled says.
#
# So REDIS STAYS CONNECTED ON EVERY RUNG and rung 1 is NOT a forwarding-only measurement. It is
# "Redis infrastructure present, limits still active", which is what the configuration can actually
# deliver. Every rung's cost includes the admission reservation, and the ladder attributes only what
# it can genuinely turn off: auth, guardrails, the cache.
#
#   1 baseline     Redis up and limits ACTIVE; auth, guardrails and cache off.
#   2 +auth        virtual-key resolution on the request path.
#   3 +guardrails  the input/output rule chain.
#   4 +cache       the semantic cache. This rung is the SHIPPED configuration.
#
# The consequence for comparability is worth being blunt about: rung 1 is NOT the like-for-like
# figure against a competitor's flags-off number, because it still reserves against the counter
# store on every request. Pricing rate limiting would need a code change (a real
# pointsman.ratelimit.enabled, or a no-op engine when the store is absent), not a different env
# var. Until then the honest statement is a floor with limits included, and this script says so in
# the arm label so no CSV row can be read as more than that.
#
# Each rung restarts the gateways, so JIT state does not carry between arms.
#
# Usage: ./run-ladder.sh              (all four rungs)
#        RUNGS="baseline cache" ./run-ladder.sh    (a subset, same labels)
set -euo pipefail
cd "$(dirname "$0")"

RUNGS="${RUNGS:-baseline auth guardrails cache}"
RESULTS_DIR="${RESULTS_DIR:-results}"
mkdir -p "$RESULTS_DIR"

# Each rung inherits everything before it, which is what makes consecutive differences meaningful.
# REDIS_ENABLED is deliberately absent: it is true on every rung and is not this ladder's to move.
flags_for() {
  case "$1" in
    baseline)   echo "AUTH_ENABLED=false SEND_AUTH=false GUARDRAILS_ENABLED=false CACHE_ENABLED=false" ;;
    auth)       echo "AUTH_ENABLED=true  SEND_AUTH=true  GUARDRAILS_ENABLED=false CACHE_ENABLED=false" ;;
    guardrails) echo "AUTH_ENABLED=true  SEND_AUTH=true  GUARDRAILS_ENABLED=true  CACHE_ENABLED=false" ;;
    cache)      echo "AUTH_ENABLED=true  SEND_AUTH=true  GUARDRAILS_ENABLED=true  CACHE_ENABLED=true" ;;
    *) echo "unknown rung: $1" >&2; return 1 ;;
  esac
}

# The label is the row's only defence against being read as something it is not, so rung 1 carries
# its caveat in the label itself rather than in a comment nobody reads next to the CSV.
label_for() {
  case "$1" in
    baseline)   echo "1-baseline (limits active, no auth/guardrails/cache)" ;;
    auth)       echo "2-auth" ;;
    guardrails) echo "3-guardrails" ;;
    cache)      echo "4-cache (shipped)" ;;
    *) echo "unknown rung: $1" >&2; return 1 ;;
  esac
}

echo "== feature-cost ladder: $RUNGS =="
echo "== Redis stays connected on every rung; limits and budgets are active throughout =="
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

  # compile is not optional: exec:java does not build, so without it a rung silently measures
  # whatever was compiled last.
  # shellcheck disable=SC2086
  env $flags ARM="$label" RESULTS_DIR="$RESULTS_DIR" \
    mvn -q -o compile exec:java -Dexec.mainClass=dev.pointsman.loadtest.OverheadScenario \
    || echo "!! rung $label did not pass its sanity gates; its row is still in the CSV, marked FAIL"
done

./stop-gateways.sh >/dev/null 2>&1 || true
echo
echo "== ladder complete. Per-feature cost is the difference between consecutive rows in"
echo "== $RESULTS_DIR/overhead.csv, in arm order. Rung 1 is a floor WITH limits, not without."
