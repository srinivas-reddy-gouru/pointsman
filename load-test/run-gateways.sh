#!/usr/bin/env bash
# Builds the gateway jar and launches TWO local-JVM instances against the compose infra.
# Local JVMs (not containers) so jcmd GC.run and GC logs are first-class. PIDs go to .gateway-pids.
set -euo pipefail
cd "$(dirname "$0")"

echo "-- building gateway jar (tests skipped; the suite runs separately) --"
(cd ../gateway && JAVA_HOME="${JAVA_HOME:-$(dirname $(dirname $(command -v java)))}" ./mvnw -q -DskipTests package)
JAR=$(ls ../gateway/target/gateway-*.jar 2>/dev/null | grep -v sources | head -1)
[ -n "$JAR" ] || { echo "gateway jar not found"; exit 1; }

COMMON_ENV=(
  POSTGRES_PORT=5434
  REDIS_CACHE_PORT=6380
  REDIS_COUNTER_PORT=6380
  OPENAI_BASE_URL=http://localhost:8089
  SPRING_AI_ANTHROPIC_BASE_URL=http://localhost:8089
  OLLAMA_BASE_URL=http://localhost:8089
  OPENAI_API_KEY=sk-load-dummy
  POINTSMAN_ADMIN_USERNAME=loadadmin
  POINTSMAN_ADMIN_PASSWORD=loadpass123
  POINTSMAN_OBSERVABILITY_OTEL_ENABLED=${OTEL_ENABLED:-true}
  POINTSMAN_CACHE_VECTOR_BACKEND=${VECTOR_BACKEND:-redis}
  POINTSMAN_CACHE_EMBEDDER=${CACHE_EMBEDDER:-hashing}          # determinism: no model download, no network
  POINTSMAN_INTAKE_MAX_IN_FLIGHT=${INTAKE_MAX:-256}   # scenario 7 drives a small ceiling to force sheds
  # THE FEATURE KNOBS, for labelled arms and the cost ladder. Every one defaults to the SHIPPED
  # value, so a bare ./run-gateways.sh is byte-identical to what it was before they existed.
  #
  # Property names are the REAL ones, read out of application.yml, not invented:
  #   auth        pointsman.auth.require-virtual-key   (true = a key is required on /v1/**)
  #   guardrails  pointsman.guardrails.enabled
  #   cache       pointsman.cache.enabled
  #   limits      pointsman.redis.enabled              <- see the warning below
  #
  # LIMITS AND BUDGETS SHARE ONE GATE, and it is not a rate-limit flag. There is no
  # pointsman.ratelimit.enabled: every strategy, the concurrency dimension and the
  # LedgerBudgetOracle are each @ConditionalOnProperty(pointsman.redis.enabled). Turning it off
  # removes rate limits AND budgets AND live concurrency AND the identity L2 AND the cross-instance
  # channels in one move. That is honest for a "no counter store" arm and it is NOT a way to price
  # rate limiting alone - the ladder's +limits rung buys all of them together and says so.
  POINTSMAN_AUTH_REQUIRE_VIRTUAL_KEY=${AUTH_ENABLED:-true}
  POINTSMAN_GUARDRAILS_ENABLED=${GUARDRAILS_ENABLED:-true}
  POINTSMAN_CACHE_ENABLED=${CACHE_ENABLED:-true}
  POINTSMAN_REDIS_ENABLED=${REDIS_ENABLED:-true}
)

mkdir -p out
: > .gateway-pids
for PORT in 8080 8081; do
  echo "-- starting gateway :$PORT --"
  env "${COMMON_ENV[@]}" SERVER_PORT=$PORT \
    "${JAVA_HOME:-$(dirname $(dirname $(command -v java)))}/bin/java" \
      -Xmx512m -Xms256m -Xlog:gc:file=out/gc-$PORT.log -XX:+ExitOnOutOfMemoryError -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=out/ \
      -jar "$JAR" > out/gateway-$PORT.log 2>&1 &
  echo $! >> .gateway-pids
done

echo "-- waiting for health --"
for PORT in 8080 8081; do
  for i in $(seq 1 90); do
    if curl -sf "http://localhost:$PORT/actuator/health" | grep -q UP; then
      echo "gateway :$PORT UP"; break
    fi
    [ "$i" = 90 ] && { echo "gateway :$PORT failed to start; see out/gateway-$PORT.log"; exit 1; }
    sleep 2
  done
done
echo "PIDs: $(tr '\n' ' ' < .gateway-pids)"
# The flag line the scenario also records. Printed here so a run's console log carries it even if
# the scenario never gets far enough to write a result.
echo "ARM=${ARM:-(unlabelled)} auth=${AUTH_ENABLED:-true} limits+budgets=${REDIS_ENABLED:-true} guardrails=${GUARDRAILS_ENABLED:-true} cache=${CACHE_ENABLED:-true} otel=${OTEL_ENABLED:-true}"
