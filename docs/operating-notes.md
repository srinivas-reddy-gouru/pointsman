# Operating notes

> Running more than one gateway? Read [multi-instance.md](multi-instance.md) first - it states,
> for every piece of state, whether it is shared and correct, per-instance by design, or
> single-instance by invariant.

## Upgrading across the rename (one-time, breaking)

**`docker compose down -v` before the first boot on this version.** The Postgres database, user
and password were all literally named `illg` and are now `pointsman`. An existing
`postgres_data` volume still contains a database named `illg`, so the gateway connects to one
that does not exist and refuses to start. The volume must go.

Everything else in that break is deliberate and has no shim: `ILLG_*` environment variables are
now `POINTSMAN_*`, the `illg.*` property namespace is `pointsman.*`, and issued keys carry a
`pointsman_<env>_` prefix, so **every key ever issued is void** — reissue them. There were no
deployments when this landed, which is why it is a clean break rather than a migration.

Two behaviours an operator meets on first boot or first outage, salvaged from the pre-launch
README when it was replaced. Neither is discoverable from configuration reference alone.

## The embedding model is fetched at first boot

The semantic cache's default embedder is **semantic-when-possible**: MiniLM
(`all-MiniLM-L6-v2` ONNX) auto-loads at startup, and **the first boot downloads `model.onnx`
(~90 MB) and `tokenizer.json` from the Spring AI GitHub repository**.

**The `model_cache` volume does not prevent that re-download**, though this note used to say it
did. Three separate locations are in play, and only one of them is on a volume:

| what | where | survives a rebuild? |
|---|---|---|
| `model.onnx` (~87 MB) + `tokenizer.json` | `${java.io.tmpdir}/spring-ai-onnx-generative` | **no** - inside the container |
| DJL native runtime (PyTorch engine, tokenizers) | `~/.djl.ai`, the `model_cache` volume | yes |
| ONNX Runtime JNI library | `${java.io.tmpdir}/onnxruntime-java*` | no - re-extracted per boot |

So every `up --build` re-fetches about 87 MB from GitHub. Measured on this host: a 9 second
download inside a 28 second boot, before the health check passed, so it costs boot time and an
air-gapped host a hard failure, but it is outside every steady-state memory figure.
`docker/docker-compose.yml` states the same thing at the volume declaration; this note was the one
that disagreed.

If the model cannot load, the cache **falls back to the lexical hashing embedder loudly** — a
boot WARN plus the `gateway.cache.embedder.semantic` gauge at 0. Lexical hashing is
false-positive-prone on semantically different prompts, so the fallback is a degradation, not an
equivalent:

- `pointsman.cache.require-semantic=true` refuses the degradation and fails the boot instead.
  Regulated deployments that would rather not start than silently degrade want this.
- The gauge reads 1 **only after a readiness probe** (one real embed) passes. Until then L2
  lookups miss rather than serve lexical hits — a warming model never answers with the wrong
  mechanism.

**Offline, air-gapped, or deterministic deployments:** bake the two artifacts into the image and
point `pointsman.cache.minilm.model-uri` and `pointsman.cache.minilm.tokenizer-uri` at `file:`
or `classpath:` resources. Those are used as-is, with no network access attempted.

## Set a memory limit, or the heap flags mean nothing

The image sets no `-Xmx`, so the JVM uses `MaxRAMPercentage=25` against **whatever memory it can
see**. Without a container limit that is the whole host: on an 8 GB machine, a 2 GB heap chosen by
accident. The estate's test fork ran at exactly that default and spent 11,014 of 12,000 seconds in
stop-the-world collection across 3,359 Full GCs; capping it turned a 200 minute run into 15.
**The flag was never the hazard. The absent limit was.**

`docker-compose.yml` now sets `mem_limit: 2g` on the gateway. (`docker-compose.minimal.yml` defines
only postgres and redis-stack, with no gateway service, so there is nothing there to limit.)

### What 2 GB buys, measured under a real cgroup

Ubuntu 24.04, cgroup v2, the shipped entrypoint unmodified, MiniLM embedder, 15,000 cache-miss
requests at 50 RPS:

| | 2g limit | 3g limit |
|---|---|---|
| max heap the JVM chose | 512 MB | 768 MB |
| NMT committed | 1139 MB | 1456 MB |
| peak RSS (`VmHWM`) | 1796 MB | 2217 MB |
| `memory.peak` | 2048 MB (the limit) | 2733 MB |
| OOM-killed | no | no |
| p99 / p99.9 | 45.18 / 55.90 ms | 45.28 / 55.26 ms |

The JVM picked exactly 25 percent of the limit, as documented. Latency at 2g is
indistinguishable from 3g, so the smaller limit costs nothing.

### Read `memory.peak` carefully

At 2g it sits exactly on the limit, which looks alarming and is not. Page cache expands to fill
whatever is available and is handed back on demand. The number that actually constrains a container
is **anonymous** memory, which cannot be reclaimed. Measured at a 3g limit, mid-load:

```
anon  1378 MB     heap, native, direct buffers, metaspace, thread stacks
file  1308 MB     page cache: the jar, the ONNX model, DJL native libraries
```

So the real margin at a 2 GB limit is 2048 minus 1378, about **670 MB**, not the zero that
`memory.peak` implies. Raising the limit is safe; lowering it is not. Below roughly 1.6 GB the
anonymous floor stops fitting and the container is OOM-killed rather than merely slowed.

### Direct buffers are pinned, and it is a guard rather than a saving

When `MaxDirectMemorySize` is unset the JVM sets the direct-buffer ceiling **equal to the max
heap**. Since the max heap is itself implicit here, that ceiling silently tracks the container
limit: move the limit from 2 GB to 4 GB and the ceiling goes from 512m to 1g with nothing written
down. The Dockerfile now pins it at `512m` so a limit change moves one number instead of two.

It does not free memory on Linux. Measured direct-buffer USE plateaus and does not track the heap:

| max heap | direct buffers in use |
|---|---|
| 256m | 68 MB |
| 512m | 169 MB |
| 1024m | 203 MB |

Adding a 256m cap at a 1024m heap moved total committed memory by 15 MB, which is noise. **512m
rather than 256m** because measured peak use reached 213 MB at only 50 RPS - 83 percent of a 256m
cap, too close to a hard `OutOfMemoryError: Direct buffer memory` for a ceiling that must hold at
concurrencies nobody has measured. 512m leaves about 2.4x headroom and equals what the JVM already
chooses at a 2 GB limit, so it changes nothing today and prevents drift tomorrow.

### Leave MaxRAMPercentage alone

The default 25 is correct once a limit exists, and it was confirmed under the cgroup above. It is
the least valuable of the three settings to change, and the one most likely to be changed for the
wrong reason.

### A warning about numbers measured on macOS

An earlier pass measured all of this on macOS as bare processes and produced a tidy model,
`total = 1.73 x heap + 539 MB`, together with a table of supportable percentages. **It did not
survive Linux and has been removed rather than corrected**, because two of its inputs were platform
artifacts:

- macOS committed direct buffers in proportion to the ceiling (`Other` grew 94 -> 291 -> 579 MB
  with the heap); Linux does not (68 -> 169 -> 203 MB, plateauing).
- macOS committed full thread stacks: 167 MB against Linux's 9 MB for the same workload.

The mechanism (an unset ceiling defaulting to the heap) is real on both. The magnitude was not.
Size against the cgroup numbers above, not against a model fitted on a developer laptop.

## Size the L1 cache in bytes, because the setting counts entries

`pointsman.cache.l1.max-size` (10,000 by default) is an ENTRY count, not a byte budget:
`CaffeineResponseStore` builds `Caffeine.maximumSize(maxSize)`, and each entry is a whole
`ChatCompletionResponse` object held on the heap. So the memory L1 can take scales with your
average response size, and nothing in the gateway measures or bounds it in bytes. Budget it
yourself:

    L1 heap  ~=  max-size  x  average response bytes  x  2 to 3

The multiplier is Java's per-object overhead plus UTF-16 strings, and it is the right order
for responses that are mostly text. Worked examples at the shipped 10,000 entries:

| average response | L1 at capacity | against the shipped 512 MB max heap |
|---|---|---|
| 2 KB (short chat turns) | about 50 MB | fine |
| 10 KB (typical assistant answers) | about 250 MB | half the heap; watch GC |
| 40 KB (long-form, code, tool results) | about 1 GB | does not fit; lower max-size or raise the heap |

L1 is per instance and exact-match only, so the entries a tenant hits repeatedly are the ones
worth holding; a busy long-form workload does better with a smaller L1 and the shared L2 (which
lives in Redis, off the heap) doing the work. The 15-minute TTL bounds age, not size. The
setting is a `@ConfigurationProperties` leaf, so it is not on the generated configuration
reference; the comment above it in `application.yml` says the same thing this section does.

## What to alert on when the counter store fails open

Rate limits fail open when Redis is unreachable; budgets fail closed onto the ledger
(`docs/gateway-controls.md`, "When Redis is down"). Two things exist to see it happen today,
and one thing does not:

- `pointsman_limits_engine_errors_total{stage="attempt"}` increments once per request that
  reached the reservation and got no verdict from the store. Its rate is the fail-open rate.
  The name says "errors", not "fail open", which is why it is easy to miss.
- The `counterStore` health indicator reports DEGRADED with `consequence: rate limits fail
  open`, and logs the transition once per state change. It probes only when `/actuator/health`
  is read.
- There is NO gauge that says "failing open right now". The budget side's
  `pointsman_budget_failclosed_active` is, despite its name, a counter of requests that REACHED
  the ledger fallback - since the September 2026 review that is admissions under
  `failure-mode=allow` plus refusals under `deny`, so it is neither a state nor an admission
  count. `pointsman.budget.unverifiable_refusals` is the refusal half on its own. The clean signal would be a 0/1
  gauge on `RedisBreaker`'s open state, which is what actually decides fast-failing; it is
  proposed, not built, in `docs/project/record/launch-checklist.md` (A6). Until then, alert on
  the rate of the errors counter above.
- The Lettuce connection pools (commons-pool2, `pointsman.redis.pool.*`) register no metrics;
  pool exhaustion shows up only as `RedisConnectionFailureException` in the same errors counter.
  Micrometer's `CommonsObjectPool2Metrics` binder would expose them once the pools are JMX-enabled.

## Run the counter Redis with AOF persistence

The counter store holds rate and budget counters. Running it with **AOF persistence** bounds
budget-counter exposure to deliberate flushes: a data-loss event forgives at most one budget
window (default one day), because the usage ledger in Postgres keeps the durable record and the
counters are a fast projection of it, not the source of truth.

Without AOF, a Redis restart silently resets every counter — which reads to a tenant as a budget
that refilled itself. The ledger would still show the spend, so the two surfaces would disagree,
and the counter is the one that gates admission.

Related: when the counter store is unreachable entirely, rate limits fail open and budget
enforces estimate-only against the ledger, with a check-then-act overshoot window that
`pointsman_budget_failclosed_active` counts and `alert-rules.yml` alerts on. That is a different
situation from a flushed store and is described at `CounterStoreHealthIndicator`.

## Running against Redis Cluster

**Both endpoints cluster.** The counter endpoint refused to start under `mode=cluster` in an
earlier release; that refusal is gone, and nothing replaces it.

| endpoint | serves | cluster? |
|---|---|---|
| `pointsman.redis.counter` | rate limits, budgets, cooldowns, outbound provider tallies | **yes** |
| `pointsman.redis.cache` | identity L2, the invalidation and registry pub/sub channels | **yes** |
| `pointsman.redis.cache` with `vector-backend=redis` | the L2 semantic cache | **no - refuses at boot** |

Declare the mode explicitly per endpoint; it is never guessed from the shape of the host list,
because a typo that silently produced standalone behaviour against a cluster would work perfectly
until a key moved to another shard.

```yaml
pointsman:
  redis:
    counter:
      mode: cluster
      nodes: "redis-1:6379,redis-2:6379,redis-3:6379"
    cache:
      mode: cluster
      nodes: "redis-1:6379,redis-2:6379,redis-3:6379"
```

Under the shipped compose stack the same settings arrive as environment variables, which is the
door `docker/.env.example` documents:

```
REDIS_COUNTER_MODE=cluster
REDIS_COUNTER_NODES=redis-1:6379,redis-2:6379,redis-3:6379
REDIS_CACHE_MODE=cluster
REDIS_CACHE_NODES=redis-1:6379,redis-2:6379,redis-3:6379
```

Note the compose stack itself runs `redis/redis-stack`, a single-node distribution that cannot run
cluster mode. Cluster means your own Redis 8; the stack cannot demonstrate it.

### What changed, and why the refusal existed

Rate limiting reserves every counter a request touches in ONE atomic script. That is not a
performance choice: the script checks every counter has room before it writes any of them, which
is what stops a request half-spending a budget it was about to be refused for. Under cluster mode
every key in one such call must live on one hash slot.

The refusal existed because no single tag seemed to do that. Tag by the requesting tenant and any
counter SHARED across tenants - a deployment-wide ceiling - splits into one per tenant, which is
not a ceiling. Tag by each counter's own scope and the call spans slots.

The tag now asks a different question: **is this COUNTER shared across tenants?** Counters that
are not take the tenant's tag and co-locate. The few that are take a fixed `platform` tag and
reserve in a second call, exactly rather than approximately. A request's keys therefore span at
most two slots by construction, and the engine issues one call per slot.

**The second call costs one extra round trip and only where a deployment configures a
deployment-wide ceiling** - `global-rpm`, `global-tpm` and `global-budget-micros` are unset by
default, so most deployments pay nothing at all.

### What an operator sees on deploy

**Counter keys are renamed by this**, because the hash tag is part of the key. Two consequences,
both bounded:

- **Rate counters reset.** They are all TTL'd within a minute, so the worst case is one window in
  which rate limits are looser than configured. No action needed.
- **Cost counters rebuild rather than reset.** Calendar budget counters re-seed from
  `usage_events`, which is the durable ledger and remains authoritative for spend. Budgets are not
  lost and no tenant gets a free day.

There is no migration to run and no downtime beyond the restart itself.

### The one thing that still refuses

`pointsman.redis.cache.mode=cluster` refuses when `pointsman.cache.vector-backend=redis`. The L2
semantic tier issues RediSearch queries through a client whose cluster interface does not expose
them, so it would dial one node and miss most of its data rather than failing. Either run the
cache endpoint on a single Redis, or set `vector-backend=memory` - the L1 exact-match tier is
unaffected and keeps working. The refusal names both ways out.
