#!/usr/bin/env bash
# Builds the gateway jar and launches TWO local-JVM instances against the compose infra.
# Local JVMs (not containers) so jcmd GC.run and GC logs are first-class. PIDs go to .gateway-pids.
set -euo pipefail
cd "$(dirname "$0")"

# THE STALE-JAR HOLE, and why this is a clean build.
#
# `mvn package` prints nothing and exits 0 while leaving the jar untouched: maven-jar-plugin skips
# recreating the archive when the jar is NEWER than target/classes (forceCreation defaults to
# false). This is not theoretical - four memory arms were measured against a jar built 22 hours
# earlier, and the console said "building gateway jar" every time. The code happened to match, but
# nothing in the output could have told you either way.
#
# So: clean by default, and PROVE it afterwards. REUSE_JAR=true skips the build for a series of
# arms that are deliberately running identical code, and says loudly that it did.
BUILD_STARTED=$(date +%s)
if [ "${REUSE_JAR:-false}" = "true" ]; then
  echo "-- REUSE_JAR=true: NOT rebuilding. The jar below may predate your edits. --"
else
  echo "-- building gateway jar, clean (tests skipped; the suite runs separately) --"
  (cd ../gateway && JAVA_HOME="${JAVA_HOME:-$(dirname $(dirname $(command -v java)))}" \
      ./mvnw -q -DskipTests -Djar.forceCreation=true clean package)
fi
JAR=$(ls ../gateway/target/gateway-*.jar 2>/dev/null | grep -v sources | head -1)
[ -n "$JAR" ] || { echo "gateway jar not found"; exit 1; }

# The provenance line. A benchmark that cannot say which code it ran is not a benchmark, and the
# only way to know is to print it rather than infer it from a build that may have done nothing.
JAR_EPOCH=$(stat -c %Y "$JAR" 2>/dev/null || stat -f %m "$JAR")
JAR_BUILT=$(date -d "@$JAR_EPOCH" -u +"%Y-%m-%dT%H:%M:%SZ" 2>/dev/null \
            || date -r "$JAR_EPOCH" -u +"%Y-%m-%dT%H:%M:%SZ")
GIT_SHA=$(git -C .. rev-parse --short HEAD 2>/dev/null || echo unknown)
GIT_DIRTY=$(git -C .. status --porcelain 2>/dev/null | grep -q . && echo " +uncommitted-changes" || echo "")
echo "-- jar: $JAR"
echo "-- jar built: $JAR_BUILT   commit: ${GIT_SHA}${GIT_DIRTY}"
if [ "${REUSE_JAR:-false}" != "true" ] && [ "$JAR_EPOCH" -lt "$BUILD_STARTED" ]; then
  echo "REFUSED: the build left the jar untouched (mtime $JAR_BUILT predates this run)." >&2
  echo "  That is the maven-jar-plugin skip this script exists to prevent. Measuring would be" >&2
  echo "  measuring unknown code. Investigate before benchmarking." >&2
  exit 3
fi

COMMON_ENV=(
  SERVER_ADDRESS=${GATEWAY_BIND_ADDRESS:-127.0.0.1} # TLS ingress is the separately controlled external entry
  POSTGRES_PORT=5434
  REDIS_CACHE_PORT=6380
  REDIS_COUNTER_PORT=${COUNTER_REDIS_PORT:-6380}      # run-soak.sh points this at its dedicated counter Redis
  OPENAI_BASE_URL=http://localhost:8089
  SPRING_AI_ANTHROPIC_BASE_URL=http://localhost:8089
  OLLAMA_BASE_URL=http://localhost:8089
  OPENAI_API_KEY=sk-load-dummy
  POINTSMAN_ADMIN_USERNAME=loadadmin
  POINTSMAN_ADMIN_PASSWORD=loadpass123
  # ApiKeyFactory REFUSES to start without a pepper, so without this line the harness cannot launch
  # a gateway from a clean shell at all - it only ever worked in a shell that already had
  # POINTSMAN_AUTH_PEPPER exported, which is exactly the invisible-prerequisite class the estate
  # gate bans. A fixed literal is correct here for the same reason the dummy key and admin password
  # above are: Postgres runs on tmpfs, every run starts with an empty key table, and nothing this
  # harness issues outlives the run. It is NOT a secret and must never be reused anywhere real.
  POINTSMAN_AUTH_PEPPER=${AUTH_PEPPER:-load-test-pepper-not-a-secret}
  # The key environment is declared, never defaulted, since application.yml stopped supplying 'test'
  # (v1 qualification Q01.01): the harness declares it here, like the pepper above.
  POINTSMAN_KEY_ENVIRONMENT=${KEY_ENVIRONMENT:-test}
  POINTSMAN_OBSERVABILITY_OTEL_ENABLED=${OTEL_ENABLED:-true}
  POINTSMAN_CACHE_VECTOR_BACKEND=${VECTOR_BACKEND:-redis}
  POINTSMAN_CACHE_EMBEDDER=${CACHE_EMBEDDER:-hashing}          # determinism: no model download, no network
  POINTSMAN_INTAKE_MAX_IN_FLIGHT=${INTAKE_MAX:-256}   # scenario 7 drives a small ceiling to force sheds
  POINTSMAN_GC=${GC:-g1}                              # recorded in the arm; see GC_FLAGS below
  # THE FEATURE KNOBS, for labelled arms and the cost ladder. Every one defaults to the SHIPPED
  # value, so a bare ./run-gateways.sh is byte-identical to what it was before they existed.
  #
  # Property names are the REAL ones, read out of application.yml, not invented:
  #   auth        pointsman.auth.require-virtual-key   (true = a key is required on /v1/**)
  #   guardrails  pointsman.guardrails.enabled
  #   cache       pointsman.cache.enabled
  #   limits      pointsman.redis.enabled              <- see the warning below
  #
  # THERE IS NO WAY TO TURN LIMITS OFF. Confirmed by reading the config, not assumed: the only
  # pointsman.ratelimit.* properties are window sizes, the strategy name and global ceilings. Every
  # strategy bean, the concurrency dimension and the LedgerBudgetOracle are each
  # @ConditionalOnProperty(pointsman.redis.enabled), so the ONLY switch is the whole Redis layer.
  #
  # And that switch does not work either, with the shipped vector-backend. RedisProperties is
  # published by @EnableConfigurationProperties on RedisConfig, which is itself conditional on
  # pointsman.redis.enabled - so turning Redis off removes the RedisProperties BEAN, while
  # CacheBackendConfig.cacheRedisClient(RedisProperties) is conditional on
  # pointsman.cache.vector-backend=redis (the default) and unconditional otherwise. The context
  # then fails to start, whatever pointsman.cache.enabled says. The guard below refuses that
  # combination up front rather than letting it surface as an unexplained boot failure.
  POINTSMAN_AUTH_REQUIRE_VIRTUAL_KEY=${AUTH_ENABLED:-true}
  POINTSMAN_GUARDRAILS_ENABLED=${GUARDRAILS_ENABLED:-true}
  POINTSMAN_CACHE_ENABLED=${CACHE_ENABLED:-true}
  POINTSMAN_REDIS_ENABLED=${REDIS_ENABLED:-true}
)
# Store qualification knobs, passed only when set so an unset run keeps the shipped defaults.
if [ -n "${BUDGET_STORE_CHECKS:-}" ]; then
  COMMON_ENV+=(POINTSMAN_BUDGET_FENCE_STORE_CHECKS="$BUDGET_STORE_CHECKS")
fi
if [ -n "${CACHE_STORE_CHECKS:-}" ]; then
  COMMON_ENV+=(POINTSMAN_CACHE_L2_STORE_CHECKS="$CACHE_STORE_CHECKS")
fi
if [ -n "${CACHE_MAX_DOCUMENTS:-}" ]; then
  COMMON_ENV+=(POINTSMAN_CACHE_L2_MAX_DOCUMENTS="$CACHE_MAX_DOCUMENTS")
fi
# Extra gateway settings for one qualification run (space-separated KEY=VALUE), recorded in the log so the arm
# says what it ran with; e.g. GATEWAY_EXTRA_ENV="POINTSMAN_BUDGET_MANIFEST_ENABLED=true" for the slice-S2 measurement.
if [ -n "${GATEWAY_EXTRA_ENV:-}" ]; then
  for kv in $GATEWAY_EXTRA_ENV; do COMMON_ENV+=("$kv"); done
  echo "-- extra gateway env: $GATEWAY_EXTRA_ENV --"
fi

# The combination that cannot boot, refused where it is readable rather than 90 seconds later in a
# health-check timeout. Redis off with the memory vector backend is a legitimate pairing and is
# allowed through with a warning, because it is the only way this flag is usable at all.
if [ "${REDIS_ENABLED:-true}" = "false" ]; then
  if [ "${VECTOR_BACKEND:-redis}" = "redis" ]; then
    echo "REFUSED: REDIS_ENABLED=false with VECTOR_BACKEND=redis cannot start." >&2
    echo "  Turning Redis off removes the RedisProperties bean, and the redis vector backend's" >&2
    echo "  cacheRedisClient requires it, so the application context fails regardless of" >&2
    echo "  CACHE_ENABLED. Either keep Redis on, or pair REDIS_ENABLED=false with" >&2
    echo "  VECTOR_BACKEND=memory." >&2
    exit 2
  fi
  echo "WARNING: Redis is off. Rate limits, budgets and live concurrency are absent with it," >&2
  echo "         and there is no way to remove them individually." >&2
fi

# THE COLLECTOR, as an arm rather than an accident.
#
# DEFAULT IS G1, and the reason is comparability, not preference: every number recorded so far -
# the 157-173 MB post-GC floors, the pause totals, the six-hour heap stability - came from a JVM
# launched with no collector flag, which on this JDK is G1. Defaulting to zgc would silently make
# the next run incomparable with every row already in benchmarks.md. The SHIPPED image runs ZGC
# (docker/gateway.Dockerfile), so g1 here is deliberately NOT what production runs; that gap is the
# thing the zgc arm exists to measure, and it is why the collector is now recorded in every row.
#
# NativeMemoryTracking rides along on every arm: the load-test JVMs only, never the image, because
# it costs a few percent of footprint and some overhead to maintain. It is what turns "RSS was a
# few hundred MB above heap" into a decomposition.
case "${GC:-g1}" in
  g1)  GC_FLAGS=(-XX:+UseG1GC) ;;
  zgc) GC_FLAGS=(-XX:+UseZGC -XX:+ZGenerational) ;;   # exactly what gateway.Dockerfile ships
  *)   echo "unknown GC='${GC}'; use g1 or zgc" >&2; exit 2 ;;
esac
NMT_FLAGS=(-XX:NativeMemoryTracking=summary)

mkdir -p out
: > .gateway-pids
for PORT in 8080 8081; do
  echo "-- starting gateway :$PORT --"
  # THE DURABLE USAGE JOURNAL, per replica. Off unless JOURNAL=on, so every earlier arm stays comparable. When on,
  # each JVM gets its OWN directory: two replicas sharing one journal would replay each other's entries, which is the
  # misconfiguration docker-compose.yml warns about ("Replicas require SEPARATE stable persistent volumes").
  JOURNAL_ENV=()
  if [ "${JOURNAL:-off}" = "on" ]; then
    mkdir -p "out/journal-$PORT"
    JOURNAL_ENV=(POINTSMAN_USAGE_JOURNAL_DIRECTORY="$(pwd)/out/journal-$PORT")
    # Replay capacity knobs, passed only when set so an unset run measures the shipped defaults (batch 100 per 1000 ms).
    if [ -n "${JOURNAL_REPLAY_BATCH:-}" ]; then
      JOURNAL_ENV+=(POINTSMAN_USAGE_JOURNAL_REPLAY_BATCH_SIZE="$JOURNAL_REPLAY_BATCH")
    fi
    if [ -n "${JOURNAL_REPLAY_INTERVAL_MS:-}" ]; then
      JOURNAL_ENV+=(POINTSMAN_USAGE_JOURNAL_REPLAY_INTERVAL_MS="$JOURNAL_REPLAY_INTERVAL_MS")
    fi
  fi
  env "${COMMON_ENV[@]}" "${JOURNAL_ENV[@]}" SERVER_PORT=$PORT \
    "${JAVA_HOME:-$(dirname $(dirname $(command -v java)))}/bin/java" \
      -Xmx"${HEAP_MAX:-512m}" -Xms"${HEAP_MIN:-256m}" "${GC_FLAGS[@]}" "${NMT_FLAGS[@]}" \
      -Xlog:gc:file=out/gc-$PORT.log -XX:+ExitOnOutOfMemoryError -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=out/ \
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
echo "ARM=${ARM:-(unlabelled)} bind=${GATEWAY_BIND_ADDRESS:-127.0.0.1} gc=${GC:-g1} heap=${HEAP_MIN:-256m}-${HEAP_MAX:-512m} auth=${AUTH_ENABLED:-true} limits+budgets=${REDIS_ENABLED:-true} guardrails=${GUARDRAILS_ENABLED:-true} cache=${CACHE_ENABLED:-true} otel=${OTEL_ENABLED:-true} journal=${JOURNAL:-off}"
