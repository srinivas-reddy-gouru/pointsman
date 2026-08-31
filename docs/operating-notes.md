# Operating notes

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
(~90 MB) and `tokenizer.json` from the Spring AI GitHub repository**. In the container image
these land on the `model_cache` volume (`~/.djl.ai`), so restarts do not re-download; without a
volume they land in `${java.io.tmpdir}` and do not survive a temp cleanup.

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

**Short version: everything clusters except the counter endpoint, and that is fine.**

This gateway uses two logical Redis endpoints, and they can be configured independently:

| endpoint | serves | cluster? |
|---|---|---|
| `pointsman.redis.cache` | identity L2, the invalidation and registry pub/sub channels | **yes** |
| `pointsman.redis.counter` | rate limits, budgets, cooldowns, outbound provider tallies | **no - refuses at boot** |

Declare the mode explicitly per endpoint; it is never guessed from the shape of the host list,
because a typo that silently produced standalone behaviour against a cluster would work perfectly
until a key moved to another shard.

```yaml
pointsman:
  redis:
    cache:
      mode: cluster
      nodes: "redis-1:6379,redis-2:6379,redis-3:6379"
    counter:
      mode: standalone          # required - see below
      host: redis-counter
```

Under the shipped compose stack the same settings arrive as environment variables, which is the
door `docker/.env.example` documents:

```
REDIS_CACHE_MODE=cluster
REDIS_CACHE_NODES=redis-1:6379,redis-2:6379,redis-3:6379
REDIS_COUNTER_MODE=standalone
REDIS_COUNTER_HOST=redis-counter
```

Note the compose stack itself runs `redis/redis-stack`, a single-node distribution that cannot run
cluster mode. Cluster means your own Redis 8; the stack cannot demonstrate it.

**A mixed deployment is the supported shape, not a compromise.** The two endpoints were always
separable - pointing the counter at its own Redis is the memory-isolation posture this project has
documented since before clustering was considered.

### Why the counter endpoint refuses

Rate limiting reserves every counter a request touches in ONE atomic script. That is not a
performance choice: the script checks every counter has room before it writes any of them, which is
what stops a request half-spending a budget it was about to be refused for.

Those keys cannot be made to share a hash slot. Limit rules are collected from every scope on a
request's path - your key's scope, your organisation's, the platform ceiling above both - and a
platform ceiling is deliberately ONE counter shared by all tenants. Tag the keys by the requesting
tenant and the call co-locates but the shared ceiling fragments into one ceiling per tenant, which
is not a ceiling. Tag each key by its own scope and the ceiling stays whole but the call spans
slots and Redis refuses it.

Splitting into one reserve per scope does work, and was measured at 2.38x the latency and 0.42x the
throughput, because the cost is round trips rather than keys. On this gateway's control plane that
is roughly a 45 percent increase in overhead on every request of every deployment - including the
ones not running a cluster. That was judged the wrong trade.

So the gateway refuses at startup rather than either taxing everyone or running a second, divergent
admission path under cluster mode.

### What you lose by running the counter endpoint on a single Redis

**Nothing you are likely to notice.** A single Redis serving the counter endpoint is what every
deployment of this gateway runs today. Measured, it sustains roughly 10,800 reserve operations per
second before the client and the CPU became the limit rather than Redis - and that figure is a
floor, taken with the load generator sharing cores with the server.

Rate limiting is also the one subsystem where a Redis outage is already survivable: rates fail open
and budgets fall back to the durable ledger, which is authoritative for spend. So the counter
endpoint is both hard to saturate and safe to lose, which is why concentrating it on one instance
is a reasonable place to spend your single point of failure.

### The L2 semantic cache is the other exception

`pointsman.redis.cache.mode=cluster` also refuses when `pointsman.cache.vector-backend=redis`. The
L2 tier issues RediSearch queries through a client whose cluster interface does not expose them, so
it would dial one node and miss most of its data rather than failing. Either run the cache endpoint
on a single Redis too, or set `vector-backend=memory` - the L1 exact-match tier is unaffected and
keeps working.

**All three refusals name the way out in their message.** None of them is a partial mode you have to
discover.
