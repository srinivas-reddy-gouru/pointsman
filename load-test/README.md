# Load-test harness

A standalone Java virtual-thread harness (own pom - **never part of the gateway build or its test
suite**) that drives the gateway **over HTTP only**: no test hooks in production code. Produces the
relative performance baselines recorded in [`docs/project/record/perf-baseline.md`](../docs/project/record/perf-baseline.md).

> **What this baseline is NOT:** a clean bill against slow leaks. A 13-28-minute soak on static
> providers sets the *reference line*. The real slow-leak hunt is the **Phase 2 diff run** - an
> hour-plus soak with the runtime-built provider adapters in the path (the code that can actually
> leak, the LiteLLM disease) - compared against these numbers.

## Run scenario 1 (steady-state soak)

```bash
cd load-test
docker compose up -d          # postgres :5434, redis :6380, wiremock :8089 (dev stack keeps :5433/:6379)
./run-gateways.sh             # builds the gateway jar, launches 2 local JVMs (:8080/:8081)
JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn -q compile exec:java   # 2min warmup + 13min soak @ 100 RPS
./stop-gateways.sh && docker compose down
```

The fixture stores, fake provider and local gateway JVMs bind to `127.0.0.1` by
default. Direct external traffic belongs through the controlled ingress listener
(`run-ingress.sh`, normally 8443). `LOAD_TEST_BIND_IP` changes the fixture store/provider
bind address and `GATEWAY_BIND_ADDRESS` changes the JVM bind address for an explicitly
configured private-network lab. Neither setting adds authentication or firewall rules;
the disposable fixture is not a deployment template.

Knobs (env): `RPS` (100), `WARMUP_MIN` (2), `SOAK_MIN` (13), `REPEAT_PCT` (0 - keep 0 for
counter-exactness; raise for cache-hit soaks, which changes the cost arithmetic by design),
`PG_URL`, `PG_USER` and `PG_PASSWORD` (each has the local fixture default). The Postgres
credentials are explicit so the harness can validate an operator's Compose stack without assuming
its database password.

A passing soak requires nonempty successful observed traffic, no failed/refused outcomes,
no unfinished HTTP work and matching accounting. Empty or partially failed workloads cannot
pass merely because their successful subset balances. The provider-churn soak shares these accounting and traffic gates. These gates cover observed attempts;
the overhead scenario additionally tracks the population of scheduled offers.
The churn rebuild probe alternates between both gateway instances and requests `no-cache`,
so its provider marker proves a rebuilt client served rather than a response-cache replay.

## Direct ingress connection diagnostics

`ingress-generator.py` records TCP and TLS establishment separately when a connection
fails before any HTTP bytes are sent. `--connect-timeout-seconds` defaults to 30 and
bounds **both stages together**; it must not exceed the whole-request `--timeout`
(default 60 seconds). It does not add retries or change the traffic pass thresholds.
The JSONL diagnostic includes `connection_phase`, the original exception type/message
and, when TCP connected, the local and peer socket addresses. A partial transport is
closed and its pool slot returned on failure or cancellation. The generator requires
an active TLS transport before it can send an HTTP request.

These are generator observations, not proof that a failed request reached nginx or
the gateway. Correlate them with the retained access logs and a bounded server-side
capture when diagnosing the public path. A pre-HTTP failure still fails the strict
traffic gate; it cannot be silently retried or counted as a successful gateway request.

## What scenario 1 measures and asserts

- **Latency** p50/p99/p99.9 from an **open-loop** fixed-arrival-rate generator (ticks fire on
  schedule regardless of backlog - no coordinated omission), warmup discarded, HdrHistogram.
- **Heap observation:** `jcmd GC.run` at warmup end and soak end records the settled floor.
  A sustained rise warrants investigation; a flat floor alone does not prove the absence of
  leaks, especially in native memory. Heap values are recorded for inspection, not used as an
  automatic pass gate. The raw series (heap/GC/Hikari, 15 s cadence) lands in `out/prom-series.csv`.
- **Counter exactness, drained first**: the usage ledger write is async and TPM/budget reconcile is
  post-response, so the harness stops load, polls `usage_events` until the count is stable for 10 s
  (timeout 120 s -> loud FAIL - non-convergence would be a real dropped-write bug), then asserts
  `rows == 2xx count` and `sum(cost_usd) == 2xx x $0.000035` **exactly** (the WireMock stub pins
  25 in / 50 out tokens at $0.0002/$0.0006 per 1k).
- The registry runs as **DB truth** (the setup phase POSTs the model through
  `/admin/registry/models`), so the soak exercises the snapshot path, not the yaml seed.

The budget check resolves the issued credential's monthly cost rule from Postgres and scans
that rule's current Redis counter namespace. It refuses missing/ambiguous rules, read errors
and a UTC month boundary crossing; these are not recorded as zero spend. SCAN duplicates
are counted once. This replaces the obsolete `rl:fw:budget:key=*` lookup.
`COUNTER_SCAN_COUNT` (default 500, positive) is the Redis scan work hint for this quiesced
verification step; Redis may return more or fewer keys per page.

## Durable-journal forced-stop recovery

`run-journal-recovery.sh` starts a named, disposable normal Compose stack with durable usage
delivery enabled. It waits until a unique request's fsynced `.intent` file exists and WireMock has
received the request, force-stops the gateway, restarts it, and requires exactly one recovered
`UNKNOWN` ledger row with the same event/attempt id. The request must not receive a completed
response, and the journal must drain to zero after replay. It then dispatches a second delayed
provider request, stops Postgres after WireMock has accepted it, verifies the successful response
is held in the journal as `OBSERVED`, restarts Postgres, and requires one exact observed ledger row
with the same event/attempt id. Finally, it stops Postgres before a never-used virtual key is
resolved and requires a `service_unavailable` 503 before the configured client budget, with no
provider dispatch. `JOURNAL_DATABASE_ADMISSION_MAX_SECONDS` defaults to 4 seconds; the gateway's
actual acquisition budget is `POINTSMAN_DATABASE_CONNECTION_TIMEOUT_MS`, default 2 seconds.

```bash
./load-test/run-journal-recovery.sh
```

It binds only loopback ports by default and deletes its own Compose project and volumes on exit.
The evidence directory defaults to `load-test/out/journal-recovery-<UTC timestamp>`; set
`JOURNAL_EVIDENCE_DIR` to retain it elsewhere. This is a forced-container-stop recovery drill,
not a power-loss or provider-invoice reconciliation test.

## Overhead benchmark (gateway-only latency)

Compares direct and gateway response distributions against a zero-delay stub. Their percentile
differences are not percentiles of paired per-request added time. See [latency and stage
breakdown](../docs/performance.md) for current interpretation and `docs/benchmarks.md` for historical runs.

Four legs per arm: direct, gateway miss, gateway no-cache (`X-Cache-Control: no-cache`;
`NO_CACHE_LEG=false` skips it) and gateway hit (skipped on a cache-off arm). Four sanity gates fail
the run rather than record garbage, and each counts what it claims: 99.9% 2xx of every attempt the
window OFFERED (timeouts, refused connections, outstanding requests and dropped ticks all count
against the run); 99% `X-Cache: MISS` with `X-Cache-Semantic` proving the cache was consulted, or
disabled on a cache-off rung; 99% `X-Cache-Semantic: bypassed` on the no-cache leg; 95% hits on
the hit leg. The per-leg population by outcome and the header composition are CSV columns, and
`latency_basis` says the percentiles cover completed responses only (timeouts are censored). The
gates are unit-tested: `mvn -q test` in this directory.

The no-cache leg bypasses cache reads; eligible asynchronous stores and their embedding
work still run. `X-Cache-Control: no-store` disables both reads and stores and is a different
workload. Do not substitute it when comparing read-bypass results.

For durable profiles, record PostgreSQL `wal_segment_size`, `wal_init_zero`, `wal_buffers`,
`wal_sync_method`, `fsync`, `synchronous_commit` and `full_page_writes`, plus the filesystem
and storage topology. Fresh clusters can create WAL files on the request path before they
have enough recycled segments. Keep store initialization and warmup consistent between
variants; report startup and steady-state measurements separately if both are tested.

Overhead and session requests explicitly send `temperature: 0` on both direct and gateway
legs. An omitted temperature preserves provider sampling and is not eligible for semantic
caching under the default policy; it would not measure the advertised full cache path.
The overhead flag line records the temperature. This also applies to the footprint scenario,
which reuses the overhead request builder.
Steady-soak and provider-churn requests also set zero so their sustained full-path load includes
semantic-cache work. The overload scenario retains its original short-request shape.

```bash
RPS=50 WARMUP_SEC=60 MEASURE_MIN=5 JAVA_HOME=$(/usr/libexec/java_home -v 21) \
  mvn -q compile exec:java -Dexec.mainClass=dev.pointsman.loadtest.OverheadScenario
```

### Raw stage evidence and model encoding

Set `RAW_METRICS_DIR` to a fresh directory to retain immutable before/after Prometheus
scrapes for every leg. Existing filenames fail rather than overwrite evidence. The scrapes
bracket the client measurement and the harness's separate count/bucket reads; their timer
populations can differ slightly from the client samples. Counters and duration sums permit
independent mean-per-invocation calculation. Histogram percentiles have bucket-resolution
limits, and nested timers must not be added together.

`BENCH_TOKEN_ENCODING=cl100k_base` registers that encoding on the benchmark model. The
existing default leaves its encoding unspecified. The gateway token-counting mode is a
separate runtime setting; record both. Generator, gateway and fixture must agree on a
reachable `WIREMOCK_URL` because it is also the row-backed provider URL. For a container rig,
run the generator on the same private network rather than registering its host loopback URL
as a gateway upstream.

Place each arm's CSV and `metrics/` directory under a distinct `run-*` directory, then analyze
the preserved files offline:

```bash
python3 analyze-latency.py /path/to/benchmark-root --output /path/to/timer-analysis.json
python3 -m unittest -v test_latency_analysis.py
```

The analyzer uses timer-sum/count deltas and parses labels independently of their order.
Missing/unexecuted timers remain absent; resets are refused and open-ended percentile buckets
are marked unbounded. Raw metrics can contain deployment identifiers: curate a public summary
rather than copying complete captures into a website.

### Arms: label the run, or the number is not reusable

Every knob defaults to the SHIPPED value, so the command above is unchanged. `ARM` labels the run
and is recorded verbatim in both the markdown block and the CSV, next to a flag line derived from
the same env the launcher read, so no block can claim a feature set it did not run with.

```bash
# the leanest arm the configuration can actually deliver
ARM="1-baseline (limits active, no auth/guardrails/cache)" \
  AUTH_ENABLED=false SEND_AUTH=false GUARDRAILS_ENABLED=false CACHE_ENABLED=false \
  ./run-gateways.sh
```

| env | property it sets | default |
|---|---|---|
| `AUTH_ENABLED` | `pointsman.auth.require-virtual-key` | `true` |
| `SEND_AUTH` | (harness) whether the scenario sends a bearer key at all | `true` |
| `REDIS_ENABLED` | `pointsman.redis.enabled` | `true` |
| `GUARDRAILS_ENABLED` | `pointsman.guardrails.enabled` | `true` |
| `CACHE_ENABLED` | `pointsman.cache.enabled` | `true` |

### The JVM itself: collector, heap, native memory

The gateway JVMs are launched by `run-gateways.sh`, so the collector and the heap are knobs of this
harness, not of the gateway. Both are recorded in the arm's flag line and in the CSV, because a
latency tail without its collector is not a reusable number.

| env | flag it sets | default |
|---|---|---|
| `GC` | `-XX:+UseG1GC` (`g1`) or `-XX:+UseZGC -XX:+ZGenerational` (`zgc`) | `g1` |
| `HEAP_MAX` | `-Xmx` | `512m` |
| `HEAP_MIN` | `-Xms` | `256m` |

`g1` is deliberately NOT what production runs: `docker/gateway.Dockerfile` ships
`-XX:+UseZGC -XX:+ZGenerational`. The default here is G1 because every number already in
`docs/benchmarks.md` came from a JVM launched with no collector flag, which on this JDK is G1;
defaulting to `zgc` would silently make the next run incomparable with all of them. Measuring that
gap is what the `zgc` arm is for, and the two arms must differ in the collector flag and nothing
else, or the difference is not attributable to the collector.

```bash
GC=zgc HEAP_MAX=512m HEAP_MIN=256m ARM="gc-zgc (shipped features)" ./run-gateways.sh
```

**Native memory tracking is on for every arm** (`-XX:NativeMemoryTracking=summary`), on the
load-test JVMs only and never in the shipped image, where it would cost a few percent of footprint
permanently. It is what turns "peak RSS sat a few hundred MB above the heap" into a decomposition
instead of a shrug. `RunFacts.nativeMemoryCommittedKb` runs `jcmd <pid> VM.native_memory summary` at
report time and records committed KB per category into the `nmt_committed_kb` CSV column, alongside
`unaccounted_mb`: peak RSS minus the JVM's own committed total. The residual is named as a residual
on purpose. It is what the JVM does not account for (direct byte buffers, the allocator's retained
pages, mapped files), not something the harness has measured.

One thing that residual is NOT, on any run from this harness: the ONNX arena. `run-gateways.sh`
pins `POINTSMAN_CACHE_EMBEDDER=hashing` for determinism, so the benchmark JVMs never load the MiniLM
model at all. The shipped image defaults to `embedder: auto` and does load it, which means the
image's footprint is above every figure recorded here by whatever that model costs, and this harness
has not measured it.

### Limits cannot be turned off, and Redis cannot be turned off either

There is no `pointsman.ratelimit.enabled`. The only `pointsman.ratelimit.*` properties are window
sizes, the strategy name and global ceilings; every strategy bean, the concurrency dimension and
the `LedgerBudgetOracle` are each `@ConditionalOnProperty(pointsman.redis.enabled)`.

And that flag cannot be used with the shipped vector backend. `RedisProperties` is published by
`@EnableConfigurationProperties` on `RedisConfig`, which is conditional on the same flag, while
`CacheBackendConfig.cacheRedisClient(RedisProperties)` is conditional only on
`pointsman.cache.vector-backend=redis` (the default). Turning Redis off therefore removes a bean
the cache graph requires and the context fails to start, whatever `pointsman.cache.enabled` says.
`run-gateways.sh` refuses that pairing up front; `REDIS_ENABLED=false` is only usable with
`VECTOR_BACKEND=memory`.

The consequence for the ladder: **rate limiting and budgets are active on every rung**, so the
leanest arm is a floor WITH limits rather than a forwarding-only figure, and it is labelled that
way. Pricing rate limiting needs a code change, not a different env var.

An arm with `CACHE_ENABLED=false` has no cache-HIT leg: it is skipped rather than measured as zero,
because a zeroed row reads as "hits are free" instead of "there were none".

## Footprint (what the JVM costs, per heap size and per embedder)

`OverheadScenario` compares four latency paths, including a direct-provider leg that never
enters the gateway. `FootprintScenario` measures one cache-miss path so several heap sizes
can be compared under the same configuration. It captures the footprint at boot and under load.

```bash
GC=zgc CACHE_EMBEDDER=minilm HEAP_MAX=512m HEAP_MIN=256m ARM="minilm 512m" ./run-gateways.sh
GC=zgc CACHE_EMBEDDER=minilm HEAP_MAX=512m HEAP_MIN=256m ARM="minilm 512m" \
  mvn -q -o compile exec:java -Dexec.mainClass=dev.pointsman.loadtest.FootprintScenario
```

Two captures, because they answer different questions. **boot** is taken once health is UP and
before any load; MiniLM loads eagerly at bean construction, so the model is already resident and
its download (when the artifact is not cached) has already happened inside the boot wait - outside
every measured number. **loaded** is after a fixed count of cache-MISS requests.

Results append to `results/footprint.csv`, two rows per run. Both rows carry the workload's
verdict and response/cache composition. The scenario refuses failed traffic or the wrong cache
path using the overhead scenario's existing success and MISS gates. Use a fresh result directory
when upgrading the harness: the added columns change the footprint CSV schema.

### Read the delta, not the residual

The CSV carries a `residual_mb` column (peak footprint minus the JVM's committed total). **It is a
diagnostic, not a measurement**, because the two sides count different things: committed is what
the JVM asked the OS for, footprint is what is actually backed. A JVM commits pages it never
touches, so committed can exceed footprint and the subtraction goes negative with nothing wrong -
measured at 1193 MB committed against a 1024 MB peak. Pulling the other way, the ONNX arena lives
outside the JVM entirely and raises footprint without raising committed.

To price something, hold everything else constant and take a difference. The ONNX cost is
`minilm` minus `hashing` at the same heap and collector; the per-heap-MB cost is the slope across
heap sizes.

### The peak is a real peak now

`RunFacts.bestPeakMb` takes Linux's `VmHWM` where it exists and macOS's
`vmmap -summary` "Physical footprint (peak)" otherwise, falling back to `ps -o rss=` only as a last
resort. The CSV records which, in `peak_source`, because a peak and a current reading are not the
same measurement and were once reported as though they were. Note that `vmmap` prints three
significant figures, so a GB-scale peak is quantised to about 50 MB - fine for a 500 MB delta, too
coarse to fit a line against.

## Charts

`BenchmarkCharts` turns `docs/benchmarks-data/*.csv` into the five SVGs under
`docs/benchmarks-data/charts/`, writing SVG directly (no plotting library). Every value is read from
a CSV row at run time and named in a comment inside the SVG; regenerate rather than edit:

```bash
mvn -q -o compile exec:java -Dexec.mainClass=dev.pointsman.loadtest.charts.BenchmarkCharts
```

All five share one frame: the title is the finding, computed from the same CSV rows as the marks
so it cannot drift from them; the axis description is a muted subtitle; marks are labelled
directly instead of through a legend; the category key and a provenance line (CSV, arms, date,
host, gateway commit) sit in the footer. Words are set in the system sans-serif, numbers in a
monospace with tabular figures; no box, no axis line, light gridlines only. Colour is by category
(slate: cannot be disabled; indigo: optional feature; amber: dominant cost), never by sequence.
Each SVG carries its own stylesheet with a dark palette under `prefers-color-scheme: dark`, so
one file renders in both themes, and a `viewBox` with no fixed width, so it scales to its
container. A stage the histogram cannot resolve is drawn as a dotted stub labelled "below the
1 ms floor", not as zero.

## Feature-cost ladder

The same benchmark five times, adding one subsystem per run, so each feature's cost is the
difference between consecutive rows rather than a guess. Results append to
`results/overhead.csv`.

```bash
./run-ladder.sh                        # baseline, +auth, +guardrails, +cache
RUNGS="baseline cache" ./run-ladder.sh # a subset, same labels
```

Redis stays connected on every rung. Rung 1 is "limits active, no auth/guardrails/cache", which is
what the configuration can deliver, and the arm label says so, so no row can be read as a
limits-free measurement.

## Session overhead (multi-turn, the agentic shape)

Per-request overhead is the wrong unit for a workload that takes thirty turns to finish one task.
This runs a 30-turn conversation against the lognormal-delay stub (median 250 ms) and reports added
wall time per SESSION, plus the share of session time that is gateway.

```bash
SESSIONS=30 TURNS=30 ARM="5-cache (shipped)" JAVA_HOME=$(/usr/libexec/java_home -v 21) \
  mvn -q compile exec:java -Dexec.mainClass=dev.pointsman.loadtest.SessionOverheadScenario
```

A fresh conversation does not hit the cache by design: the default context mode folds every earlier
turn into the key byte-exactly. `REPEAT_SESSIONS=true` replays one conversation, which is the shape
that does hit; the gap between the two arms is what the cache buys a multi-turn workload.

## Scenarios 2-6 (built on demand, in this priority order)

2. **Burst at the limit** - exact admission at/over RPM under concurrency; 429 `Retry-After` +
   remaining-header coherence, asserted on a quiesced final window.
3. **Streaming + aborts** - concurrent SSE with mid-stream socket aborts (generalizes
   `SseAbortConcurrencyReleaseTest`); ZCARD stays bounded; TPM reconciles to tokens actually sent.
4. **Revocation under load** - revoke a hot key mid-soak; time-to-401 on BOTH instances
   (pub/sub-fast, not TTL).
5. **Registry change under load** - price flip mid-soak; zero request errors through the swap.
   **The assertion is the swap seam, not eventual consistency**: an in-flight request keeps the
   snapshot it started with (the AtomicReference contract), so every request prices at **exactly
   one** rate - old or new, never a blend, never null - and the old/new ledger split lines up with
   the swap timing. "All requests after the change use the new price" is the WRONG assertion: it
   would flag correctly-old-priced in-flight requests.
6. **Redis blip** - pause/kill Redis mid-soak: RPM/TPM fail open, budget fails closed via the
   ledger oracle, auth keeps serving via L1+Postgres, clean recovery on return.

## Scenario 7 - intake backpressure (built)

The stability proof: drive one gateway far past its intake ceiling and assert offered-load-over-
capacity **sheds** rather than **collapses**.

```bash
cd load-test
docker compose up -d
INTAKE_MAX=32 ./run-gateways.sh          # a deliberately small ceiling on :8080
JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn -q compile \
    exec:java -Dexec.mainClass=dev.pointsman.loadtest.BackpressureScenario
./stop-gateways.sh && docker compose down
```

Asserts three things (all must hold): admitted responses and verified **503** refusals both occur,
and refusal p99 meets the configured acceptance threshold; the **post-GC heap floor is flat**
across the overload (no latent growth from queued in-flight work - the collapse signature the fix
removes); and **admitted-request p99 stays in the same band** as an unloaded baseline (backpressure
protects the admitted, it doesn't smear everyone). Appends the result to `docs/project/record/perf-baseline.md`.

The overload workload requires every scheduled offer to finish, at least one admitted response
and one verified intake refusal. Only HTTP 503 with `error.code=overloaded` and a positive
`Retry-After` counts as an intake refusal. Every other HTTP/transport error fails the run: even
one can alter a provider's breaker or cooldown state and make a following cycle ambiguous.
Baseline samples are excluded from the overload population. Concurrent latency recording is
synchronized, and unfinished work refuses the verdict.
`BP_MAX_SHED_P99_MS` (default **100 ms**, finite and positive) is the explicit acceptance limit
for refusal p99; it is a benchmark threshold, not a gateway timeout. Heap growth <15 MiB and
admitted p99 <= baseline p99 ×3 +1000 ms remain the other bounded-workload criteria.

Before repeating this scenario in a resource or endurance series, calibrate the controlled
provider at the same admitted concurrency. It must complete every direct request with HTTP 200;
otherwise fixture failures can be mistaken for gateway resource behavior.

```bash
FIXTURE_CONCURRENCY=32 FIXTURE_ROUNDS=40 \
  mvn -q compile exec:java \
  -Dexec.mainClass=dev.pointsman.loadtest.ProviderFixtureBurstCalibrationScenario
```

For an open-loop rate (the soak's shape), check the fixture alone at the soak rate and above before a gateway run
relies on it. `run-fixture-capacity.sh` starts only WireMock, drives `ProviderFixtureRateScenario` at each rate with the
soak's request bodies, samples generator and WireMock CPU, and writes one `TERMINAL` line after verified cleanup:

```bash
EVIDENCE=out/fixture RATES="200 400" FIXTURE_SECONDS=180 ./run-fixture-capacity.sh
EVIDENCE=out/fixture-v1 FIXTURE_OVERRIDE=none RATES=200 ./run-fixture-capacity.sh   # the shared version-1 fixture
```

`soak-fixture.compose.yml` (version 2, asynchronous responses) is the soak's fixture override; the shared
`docker-compose.yml` fixture (version 1) is kept as it was. On the 15 September test host version 1 answered 4,106 of
24,001 requests at 200 rps and version 2 answered every request at 200 and 400 rps with p99 near 630 ms
(`docs/project/record/soak-validation-2026-09-15.md`).

Wait on long runs with `watch-run.sh`, not a loop on a finish line. It exits `0` when the status file shows the finish
pattern, `2` when nothing under `WATCH_PATHS` changed for `STALL_MINUTES` or a step exceeded its `STEP_BUDGETS`, `4` when
the run's session has no processes left, `3` past `DEADLINE_MINUTES`, printing status, newest files, the session's
processes and `dev.pointsman` thread frames. It never stops anything. Launch the run with `setsid` and record its PID:

```bash
STATUS=out/soak/status WATCH_PATHS="out/soak" RUN_PIDFILE=out/soak.pid STALL_MINUTES=15 ./watch-run.sh
```

Never put a file that something keeps appending to regardless of progress in `WATCH_PATHS`: on 15 September the harness
log kept receiving "prometheus poll failed" lines for 50 minutes after both gateways had stalled, and the waiter read
that as progress. Watch the status file, the setup logs and the journal directories (they change only while traffic
flows).

`run-soak.sh` runs the soak's stores the way production should (`soak-stores.compose.yml`): budget and rate-limit
counters on a dedicated Redis (`:6381`, `noeviction`, AOF, `redis-counter-users.acl` denying the commands the budget
fence checks), and the semantic cache on its own Redis with `maxmemory` (`CACHE_REDIS_MAXMEMORY`, default `2gb`) and
`allkeys-lru`. Both store checks are enforced, the cache document guard is `CACHE_MAX_DOCUMENTS` (default 200,000), and
no load is sent until both gateways report both checks passing and cache writes admitted (exit 16 otherwise). The load
generator moves to CPUs 0-2 and the counter Redis takes CPU 3. `STORES_OVERRIDE=none` restores the single shared Redis
of every earlier run, for comparison only. The lab counter Redis runs with `--protected-mode no` and no password, so its
port is published on `127.0.0.1` only: every client runs on the test host, and the command-denial ACL is not
authentication. A production counter Redis sets a password on the `default` user and the gateway sends
`REDIS_COUNTER_PASSWORD`. Check a Redis the way its clients reach it - through the published port - not with
`docker exec redis-cli`, which connects over loopback and passes where the gateway is refused.

## Fault qualification (`run-fault.sh`)

A soak fails on any refusal. A fault run REQUIRES refusals of a stated shape while a dependency is broken, and requires
them to stop when it is fixed, so it has its own driver and its own gates on the same two-replica split-stores stack:

```bash
EVIDENCE=out/fault-counter-pause FAULT=counter-pause ./run-fault.sh
EVIDENCE=out/fault-cache-latency FAULT=cache-latency CAPPED_UNDER_FAULT=served ./run-fault.sh
```

Two identities run side by side for the whole run: the CAPPED key (an organisation budget and a key budget, both
blocking cost rules) and an UNCAPPED key (an organisation with no budget). The run refuses to start if that second key
turns out to have a cost rule, because then it could not show fail-open. Before the load, `LEDGER_ROWS` (default
5,000,000) usage rows are seeded in the current calendar month on the capped identity, so that ANY historical spend sum
still reaching the admission path is expensive enough to show.

The default is five million because 50,000 was not: the first rehearsal passed at that size while two such paths were
still open - the FENCED path (the counter store answered, and answered that its balance cannot be believed) and the
ordinary healthy path during warmup, before any fault was injected. At five million rows each exhausted the twenty-
connection pool, and a gateway that cannot get a pooled connection cannot resolve an identity, so **both** traffic
classes were refused 503 at the auth filter - the budgeted one and the uncapped one alike. Seeding small does not make
the run cheaper; it makes it unable to fail.

The driver owns the schedule and the fault and writes `none`, `active` or `removed` into a marker file; the scenario
labels every completed request with the marker it saw, so there is one clock rather than two.

| `FAULT` | Injected | What must happen |
|---|---|---|
| `counter-pause` | `docker pause` on the counter Redis | capped traffic refuses `503 budget_unverifiable`, bounded (p99 `REFUSAL_P99_MS`, default 1000 ms); uncapped traffic keeps being served; no spend-sum EXECUTIONS and no pool waiters in `samples.csv`; the first capped success comes within `RECOVERY_WITHIN_MS` (default 30 s) of the unpause **on each replica**, with no gateway restart |
| `counter-latency` | `netem delay NETEM_DELAY_MS` (400 ms) in the counter Redis's network namespace, above its 250 ms command timeout | the same |
| `cache-latency` | `netem delay CACHE_DELAY_MS` (100 ms) on the cache Redis, above the L2 tier's 50 ms budget | the cache steps aside: both classes stay 2xx (`CAPPED_UNDER_FAULT=served`) |
| `cache-threshold` | no fault: a small `CACHE_MAX_DOCUMENTS`, then `maxmemory` lowered mid-run | writes close at the cap, eviction brings the index under it, writes reopen - all visible in `samples.csv` |

Recovery is judged in two parts, because it is not instant by design. With `store-checks=enforce` a counter-store outage
also fails the budget fence's store checks, and budgeted traffic stays refused (`503 budget_recovering`) until a check
passes. That used to mean the next SCHEDULED check, up to one `POINTSMAN_BUDGET_FENCE_STORE_CHECK_MS` interval away -
65.6 s in the first five-million-row pause run, and in the latency run budgeted traffic never recovered inside the
window. The counter breaker closing now asks for a fresh check, so the wait is the check itself rather than the
schedule: 3.2-4.2 s across four five-million-row runs, on both replicas, with removal timed at both ends of the check
cycle. The two-part gate stays, because settling is still not instantaneous: a first capped success within
`RECOVERY_WITHIN_MS`, then near-perfect service (99 percent) and a `SETTLED_P99_MS` latency ceiling for BOTH classes
only after `SETTLE_ALLOWANCE_MS` (default 30 s), reported as the `RECOVERY_SETTLING` and `RECOVERY_SETTLED` phases.
Averaging over the whole window instead would count the designed settling period as failure.

### What the harness proves, and what it could not prove before

The 16 September runs failed in a way the gates did not describe, so the gates changed too. Every item below exists
because its absence hid something real:

- **The spend-sum detector matches what Postgres SEES.** The repository says `sum(u.costUsd)`; Hibernate emits
  `sum(ue1_0.cost_usd)` with a generated alias. Matching the JPQL spelling reported a confident zero through every run
  while the sums executed in plain sight. The pattern now matches any alias, and the run REFUSES TO START (exit 19)
  unless the detector first matches a deliberately executed spend query - a detector that has never seen a positive
  cannot evidence a negative.
- **Executions, not snapshots.** `pg_stat_activity` shows only what is running at the instant it is sampled, so a flood
  between two samples leaves no trace. `samples.csv` now also carries the cumulative `pg_stat_statements` count, and the
  verdict fails on any spend sum EXECUTED during the fault or recovery window. The stores override starts Postgres with
  `shared_preload_libraries=pg_stat_statements` for this.
- **Missing telemetry is missing evidence.** 18 of 19 samples in the latency run carried no pool metrics, because the
  actuator could not answer within the timeout - while the gateway was saturated, which is the opposite of what a blank
  would suggest. Unreachable gateways now record `NA`/`no`, never a blank or a zero, and a run whose pool state went
  unobserved through the fault fails.
- **Both replicas, always.** Only gateway A was sampled and only an estate-wide recovery was gated, so a half-recovered
  estate would have read as recovered. Both are sampled, and recovery is required of each replica separately.
- **Removal is verified before the marker says so.** The marker is the clock every request is labelled by; `tc qdisc del`
  writes nothing on success or on some failures, so the state is read back (unpaused, no `netem`, `maxmemory` restored)
  and a removal that cannot be verified fails the run.
- **Every failed gate is reported.** The run used to return the first failure, so each re-run revealed one more problem.
  The latency run reported only "the capped class never recovered" while BOTH gateways were in fact refusing all
  traffic - capped and uncapped - at the auth filter.
- **The ledger surplus is bounded.** Missing rows are spend that was served and never recorded. A surplus is explicable
  only up to the number of requests that actually aborted; the previous assertion accepted any surplus, so it could not
  tell exactly-once from double billing. Identifier-level reconciliation - echoing a request id and matching it back -
  is NOT implemented, and exact equality with zero aborts is evidence rather than that proof.

Evidence per run: `status` (one `TERMINAL` line, published after verified cleanup), `fault.log` (per phase and class:
completed, 2xx, statuses, error codes, p50/p99), `samples.csv` (spend-sum queries and active backends in PostgreSQL,
Hikari pending and active, breaker state, cache admission and document count, every 5 s), `fault-injection.log`,
`facts.txt`. Exit codes follow `run-soak.sh`, plus 16 (the store checks never passed) and 17 (the fault could not be
injected or removed).

Session rows record their own nonempty-workload, 99% completed-turn and 1% non-200 gates;
they do not inherit the overhead scenario's 99.9% success or cache-composition thresholds.
Linux host labels distinguish the presence of a container marker without asserting bare metal;
record VM type separately in the run manifest.


## Backup/restore storage-volume profile

`run-backup-restore.sh` requires an unused Compose project and an absent or empty
evidence directory. It refuses to erase an occupied project or overwrite retained
results. Its terminal `status` is written after cleanup; `terminal.json` distinguishes
assertion/setup exit from cleanup exit. `RESTORE_KEEP_STACK=1` deliberately preserves
the fixture for inspection.

The default remains the small functional drill (`RESTORE_SEED_ROWS=0`). For a declared
storage-volume check, set `RESTORE_SEED_ROWS=5000000` and optionally
`RESTORE_SEED_BATCH_ROWS` (default 100000). The driver inserts explicitly marked
synthetic ledger history for the secondary tenant, distributed over the 30 days before
the current month, with the gateway stopped. It records the inserted count, timestamp
range, database/table sizes and seed time. These rows test backup storage volume;
they are not provider traffic, tenant-diversity coverage or evidence of live spending.
Do not run across a billing-month boundary without a separate boundary profile.

Fingerprints enumerate all current public tables, including recovery tables added by
new migrations. Each is a row count plus SHA-256 over sorted per-row MD5 lines,
preserving duplicate multiplicity without building one large SQL string. This is a
restore-consistency check, not an adversarial integrity guarantee. An export failure
fails the fingerprint. Historical reports using the earlier MD5/full-row scheme keep
their original evidence and table coverage.

Run on an otherwise quiet qualification host, with enough disk for the original and
two restored databases, the compressed dump, fingerprints and retained evidence. The
fixture overlay supplies its own environment and does not import `docker/.env` or
`learner.env`. Its gateway is built from the current source. Separate safe refusal,
manual reopening from attested balances, and complete spend recovery when interpreting
results: a larger successful database restore does not recover spend absent from the
backup or justify reopening on incomplete balances.

## Declared journal topology in retained evidence

`evidence-capture.sh` accepts `CAPTURE_GATEWAY_PORTS` as space-separated journal
identities (default `8080 8081`). With `CAPTURE_JOURNALS=required`, it retains
`capture/journal-replicas.txt`, one port per line, and requires the contents of every
listed journal. A single-container driver uses `CAPTURE_GATEWAY_PORTS=8080`; it must
copy the stopped gateway's journal into `out/journal-8080` before capture.

The reconciler refuses malformed, duplicate, missing required or unexpected retained
journals. Cancellation classification requires every declared journal to have been
read. Older captures without a declaration retain the historical two-replica
expectation; do not manufacture declarations for old runs to change their verdict.
The declaration names journal identities, not proof of an independently verified
running topology: the deployment driver must match it to its actual replicas.

### Prospective workload timing (observation protocol v1)

SoakScenario writes `workload-timing.json` beside `client-outcomes.csv` in EVIDENCE
(default `out`). A fresh run refuses an existing receipt. STARTED records the
planned wall interval anchored to a monotonic clock. The ticker admits no work at
or beyond that monotonic deadline. TICKER_STOPPED and CLIENTS_DRAINED remain
unsuccessful partial receipts; SEALED names the exact CSV hash and ledger-drain
result. A missing or unfinished receipt cannot qualify a prospective run.

The CSV appends `scheduled_at_ms`, `scheduled_elapsed_ns`, `started_elapsed_ns`. Capture contract v2 (28 Sep 2026) appends one more column
last, `gateway_request_id`: the response's `X-Pointsman-Request-ID`, the UUID the ledger, dispatch and reservation rows
carry. It is empty when no response headers arrived (a disconnect, a timeout, an aborted `syc` request) - that attempt
is unjoinable, never given a synthetic id - and `invalid` when a header arrived that is not a UUID. Every consumer reads
the file by column name; `SoakScenario.OutcomeLog.HEADER_V1` is the pre-v2 header. The v2 capture
(`evidence-capture.sh`) also exports `limit_rules.csv`, `scopes.csv` and `api_keys.csv` (non-secret columns) in the
ledger's snapshot, the configuration a reservation-set check derives its expectations from.
Schedule wall time is start-wall plus monotonic elapsed milliseconds, not a second
wall-clock reading. Actual starts retain `started_at_ms`; latency still measures
HTTP execution. Warmup carries -1 in the three new fields. Measured work is tied
to its accepted tick, including a request whose actual start is after planned end.
No such row is truncated or silently excluded. Readers must use column names.

`SOAK_OBSERVATION_POLICY_SHA256` records the driver's frozen policy hash (empty
means no externally declared policy); `SOAK_RUN_ID` binds receipt and request IDs.
`SOAK_CLIENT_DRAIN_SECONDS` defaults to 60 and waits for submitted, completed and
in-flight populations together. `SOAK_TICKER_STOP_SECONDS` defaults to 5. Failure
or timeout stops the run; it does not extend the measured interval. These receipts
are test evidence, not a crash-durable accounting journal or release qualification.

The initial observation diagnostic attributes service windows to admitted tick time
and preserves actual start and HTTP latency separately. Its declared dispatch-lag
bound is checked independently; classification by schedule does not excuse a late
or dropped task. Existing reconciliation still joins all outcomes by request ID.

## Jev offline evaluation (fake transport only)

`jev-eval.py` is the versioned harness for comparing current routing, explicit `X-Task-Type`
hints and Jev task classification on a labeled dev/held-out corpus - confusion, coverage and
abstention, per-arm task success with Wilson intervals, cost, latency, unknown-usage exposure.
Spec: `jev-eval-spec.v1.json`. Case shape: `jev-eval-cases.example.jsonl` (a synthetic shape
example, not a corpus; cases carry labels and per-model outcomes, never conversation text).

    python3 load-test/jev-eval.py --spec my-spec.json --cases my-cases.jsonl --out results/

In this batch it runs ONLY with a deterministic fake classifier: every output is marked
`synthetic` / `evidence_class: synthetic-fake-transport` and shows nothing about model quality,
cost savings or live qualification. `--mode live` exits 2 without network access until the
controls the spec lists exist (operator credential reference, max calls, max input tokens, max
spend, stop on exhaustion, unknown-charge report) and a spend cap is approved. A spec whose
dataset identity, license or provenance is blank refuses to run; held-out numbers are labeled
invalid while `policy.frozen` is false. Tests: `python3 -m unittest load-test/test_jev_eval.py`.

## Step 4 probes: provider credential lifecycle and token corpus (fixture only)

Both stand up the disposable v1-profile stack the other Step 4 probes use (`docker-compose.yml` +
`journal-recovery.compose.yml` + `docker-compose.v1.yml` + `v1-probe.compose.yml`, loopback ports only, WireMock 3.9.1
as the only provider), require an empty `EVIDENCE` directory and an unoccupied project, stop (never remove) the stack
at exit, write `verdicts.tsv` (PASS / FAIL / OBSERVED / NOT_RUN) and one `TERMINAL` line in `status`, and exit 0 only
when nothing FAILed. With `S4_RUN_DIR` set they write the client-attempt count, counted from files, to
`$S4_RUN_DIR/requests-actual`. Neither prints a virtual key, the admin password or an outbound key value into evidence;
a `secret-scan.txt` and a FAIL line record it if one ever does.

**`run-credential-lifecycle-probe.sh`** (Q04.13-.15, provider credential deleted mid-flight). A probe-owned
`openai_compatible` provider `credpool` on the same WireMock, primary `env:PROBE_POOL_PRIMARY_UNSET` (never set), two
sibling credentials A and B whose env values are random per run (`credentials.compose.yml` in the evidence names the
variables; the values never touch the disk). The journal's Authorization header is compared as a 12-hex sha256 prefix.
Phases: before (both members serve), during (one slow request in flight on each member, A deleted: the one on A
finishes 200, settled once and attributed to A; nothing after the delete reaches A), after (B only), refuse (deleting
the last live key while the provider is enabled is 409; after disable / delete / re-enable the pool has no live key
and the pool key gets `503 all_allowed_models_unavailable` with nothing sent and nothing charged), with a control key
on the code-backed `openai` provider serving 200 in every phase. Accounting: WireMock count = 200s = dispatch rows
claiming a send; per member, journal count = dispatch rows attributed to it; one ledger row of 0.000035 per 200;
budget counter = ledger per key; the last-live-key WARN logged exactly once.
Population: client attempts = 80 + warm-up retries (82 when each key's first request is served; at most 100);
upstream requests to WireMock = 77 exactly when correct (hard upper bound 95). Runtime: image build plus about two
minutes of traffic (two 8 s slow answers, about 80 sequential requests); budget 10 minutes.

**`run-token-corpus-probe.sh` + `token-corpus.py`** (Q09.09 code / JSON / non-Latin / long history / tool history /
near-window inputs, Q09.10 admission -> count -> window). 19 deterministic cases. Their expected admission counts are
frozen in `token-corpus.expected.json`, counted offline with jtokkit 1.1.0 (the gateway's own library and version)
through the gateway's formula; the probe refuses to start if the corpus drifted. Refreeze after changing the corpus:

    python3 load-test/token-corpus.py emit-strings | \
      java -cp ~/.m2/repository/com/knuddels/jtokkit/1.1.0/jtokkit-1.1.0.jar load-test/TokenCorpusCount.java | \
      python3 load-test/token-corpus.py freeze > load-test/token-corpus.expected.json

Each under-window case is sent once WITHOUT `max_tokens` to `gpt-load-4k` (window 4096) or `gpt-load` (8192); the cap
the gateway derives and sends upstream is `window - count`, so the gateway's own count is read from WireMock's journal
and compared exactly with the frozen number (the tool case only as a lower bound: the tool-definition term is the
gateway's canonical JSON). The boundary family is built from the measured count of the near-window case under the
documented rule `prompt + max_tokens <= window` (ContextFit): at the window 200, one over `422 context_length_exceeded`,
input alone over `400 no_capable_model_allowed` with `X-Missing-Capability: context_window`; refusals send nothing and
charge nothing. The stub's usage is fixed at 25/50, so the ledger's prompt tokens are compared only as "the provider's
report", never with the admission count. Population: client attempts = 26 + warm-up retries (27 normally, at most 36);
upstream requests = 23 exactly when correct (hard upper bound 32). Runtime: image build plus under a minute.
Tests: `python3 -m unittest load-test/test_token_corpus.py`.
