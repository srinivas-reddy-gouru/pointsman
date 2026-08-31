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
