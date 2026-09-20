# Tune the semantic cache

**What you get at the end:** a higher hit rate you can defend - measured before and after, with
the false-positive risk held where you decided it should be, not where a default left it.

Every command below was run against a live gateway while this page was written; the numbers are
from that run.

## The instrument first

Every `/v1` response tells you what the cache did:

```
X-Cache: HIT-L1
X-Cache-Semantic: not-consulted
X-Cache-Threshold: 0.92
```

`X-Cache` is `MISS`, `HIT-L1` (exact match, in-process) or `HIT-L2` (semantic match, shared).
The semantic tier is consulted for deterministic requests only in the default `exact-only`
mode, and a request that names NO temperature is not deterministic: providers sample at their
own default for it, so since ruling R4 (September 2026 review) it is its own key value and the
exact tier alone serves its retries. Send `temperature: 0` for semantic reuse, or run `full` /
`probabilistic`; `X-Cache-Semantic: skipped-temperature` is the tell. Two more values that
header can carry: `replay-refused` (an entry existed but its served model is outside your key's
allow set; served as a miss and routed) and `skipped-mutable-image` (an image by remote URL,
whose bytes can change, is never cached).
`X-Cache-Semantic` says why the semantic tier did or did not run, and `X-Cache-Threshold` is
the similarity floor currently in force - the dial this page is about. The aggregate view is:

```bash
curl -s -u "$POINTSMAN_ADMIN_USERNAME:$POINTSMAN_ADMIN_PASSWORD" \
  "localhost:8080/admin/observe/analytics/cache?org=$ORG"
```

```json
{"hits": 3, "misses": 34, "hit_rate_pct": 8.1,
 "hit_mean_latency_ms": 189.0, "miss_mean_latency_ms": 1286.4,
 "saved_estimate_usd": 0.00003}
```

That latency pair is the argument for doing this tuning at all: on the gateway this was written
against, a hit answered in 189ms against 1286ms for a miss - roughly seven times faster, at
zero provider cost. Get your own before-numbers from this endpoint before touching anything,
or you will not know whether your tuning did anything.

## The one dial that matters

`pointsman.cache.modalities.text.threshold`, default `0.92`: how similar a stored prompt must
be (cosine similarity of embeddings) before its answer is served for a new prompt.

- **Lower it** and more paraphrases hit - and eventually prompts that *look* alike but ask
  different things start getting each other's answers. A false positive here is not a slow
  response; it is a **wrong answer served confidently**, which is the worst failure a cache
  can have.
- **Raise it** and false positives vanish - along with most of your semantic hits, until only
  near-verbatim rephrasing matches and L2 is an expensive way of doing what L1 already does.

It retunes on a running gateway, no restart:

```bash
curl -s -X POST localhost:8080/actuator/env \
  -u "$POINTSMAN_ADMIN_USERNAME:$POINTSMAN_ADMIN_PASSWORD" \
  -H 'Content-Type: application/json' \
  -d '{"name":"pointsman.cache.modalities.text.threshold","value":"0.95"}'
```

The very next response carried `X-Cache-Threshold: 0.95` when this was run. The change lives in
the running process's environment - a restart returns to the configured value, so once you
settle on a number, write it into your deployment config too.

## Tune from evidence, not vibes

Guessing a threshold from first principles does not work - similarity scores are a property of
the embedding model, not of your intuition. The gateway records evidence for you:
`POINTSMAN_CACHE_DEBUG_SAMPLE_RATE` (default 0.02) samples a fraction of semantic hits
durably, with their similarity scores. The workflow:

1. Run at the default threshold with sampling on. Traffic accumulates samples.
2. Read the sampled hits - they are durable rows in the `cache_hit_samples` table. Each is a
   pair your users actually sent, with the score that matched them.
3. Find where the pairs stop meaning the same thing. That score is your floor, plus a margin.

By default a sample stores scores and metadata but **not prompt text**
(`POINTSMAN_CACHE_DEBUG_SAMPLE_CONTENT=false`). Reading real pairs means turning content
sampling on, and the gateway warns loudly at startup when you do - prompts land durably in
your store, which is a data-retention decision, not a tuning detail.

Behind the vector match sits a second, cheaper guard: a lexical verifier
(`POINTSMAN_CACHE_VERIFICATION_MIN_OVERLAP`, default 0.4) that rejects a vector match whose
words barely overlap. It exists because embeddings occasionally score two unrelated prompts as
neighbours, and it is the reason lowering the threshold is survivable at all.

## What never caches, and why

- **Short prompts** - anything under `min-prompt-chars` (20) returns
  `X-Cache-Semantic: skipped-short`. "hello" and "help" embed too close together for a match
  to mean anything.
- **Requests that ask not to** - `X-Cache-Control: no-cache` on a request skips both tiers.
  Use it on every request while verifying gateway behaviour changes; the first draft of the
  guardrail guide chased a "bug" for several minutes that was a byte-identical cached response.
- **Other tenants' entries, ever.** Cache keys are tenant-scoped; a hit can only come from
  your own tenant's traffic. This is an invariant, not a setting.

## Lifetimes

L1 holds up to 10,000 exact entries for 15 minutes (entries, not bytes: a long-form workload
can put a gigabyte behind that number; see the sizing table in the operating notes). L2 entries live 24 hours by default, a hit
extends an entry's life (`refresh-on-hit`), and `max-age-hours` (168) caps how long popular
entries can keep themselves warm. Two levers worth knowing:

- **Per-model TTL overrides** (`model-ttl-hours`) - answers about volatile things should
  expire faster; a model you use for news summaries does not want yesterday's cache.
- **The version salt** (`pointsman.cache.version`) - bump it and every entry misses at once.
  This is the honest "flush everything" after a change that makes old answers wrong.

For one tenant rather than everyone:

```bash
curl -X DELETE "localhost:8080/internal/cache?tenant=$TENANT_ID" \
  -u "$POINTSMAN_ADMIN_USERNAME:$POINTSMAN_ADMIN_PASSWORD"
```

## When the cache degrades

L2 lookups carry a hard budget (`POINTSMAN_CACHE_L2_OP_TIMEOUT_MS`, 50ms): if Redis does not
answer in time, the request goes to the provider and the response says so. Observed live while
writing this page, under deliberate host load:

```
X-Cache: MISS
X-Cache-Semantic: error
```

with the gateway log naming the cause (`RedisCommandTimeoutException: Command timed out after
50 millisecond(s)`). This is the designed posture: a cache that saves 1100ms on a hit must not
be allowed to *add* more than 50ms on a bad day. If you see `error` steadily rather than under
load spikes, your Redis is undersized or far away - raising the budget hides that rather than
fixing it.

## When the cache stops accepting writes

The section above is the READ path. Writes have their own gate, and it fails differently: lookups
keep working, hits keep being served, and the hit rate slowly decays as the stored answers age out
and nothing replaces them. Nothing errors. You find it by looking.

The gate admits or refuses new L2 writes every `POINTSMAN_CACHE_L2_SIZE_CHECK_MS` (10s), and the
decision carries a reason you can read in the gateway log:

| Reason | What it means | What to do |
|---|---|---|
| `open` | Writes are being accepted. | Nothing. |
| `full` | The index reached `POINTSMAN_CACHE_L2_MAX_DOCUMENTS`. | Raise the cap, or give entries a lifetime so the store stops growing. |
| `size_unknown` | The document count could not be read. | Usually a timed-out `FT.SEARCH`; see below. |
| `store_checks` | The cache Redis has no memory bound or no allkeys eviction policy, or its configuration could not be read. | Set `maxmemory` and an `allkeys-*` policy on the server. |
| `*_tolerated` | A reading did not arrive and the gate is waiting for the next one. | Nothing, unless it persists. |

**Give entries a lifetime, then size for it.** Without `POINTSMAN_CACHE_L2_TTL_HOURS` the default is
24 hours, which never expires anything inside a shorter run, so the index grows until it hits a
bound. With a lifetime set, the steady-state document count is roughly `miss rate x TTL` and stops
growing. Size both bounds above that number and neither binds: the cap clear above `rate x TTL`,
and the store's memory above `rate x TTL x 5.8 KB` with headroom. Get this backwards and the
symptom misleads you - a cap set at the steady state closes writes with `full` while the store
holds a fifth of its memory, and a run sized by memory alone reads that as a cache problem.

**A closure of exactly one check interval is a timeout, not a limit.** Both readings the gate
depends on are Redis commands, and both can exceed `POINTSMAN_CACHE_L2_OP_TIMEOUT_MS` when the
cache store is busy - the document count is an `FT.SEARCH`, and the store check is a `CONFIG GET`.
Measured over six hours with the store at a third of its cap and a seventh of its memory: 136
closures on one replica, every one a command timeout, none of them `full`, and not one store-check
closure reporting an actual misconfiguration. A bounded run of unreadable readings is now tolerated
(`POINTSMAN_CACHE_L2_SIZE_UNKNOWN_TOLERANCE`, default 3) rather than closing writes each time, but
that is the gate's reaction, not the cause. If you see this steadily, the cache store needs more
CPU or a higher op budget - the same diagnosis as a steady `X-Cache-Semantic: error` above, and the
same warning: raising the budget hides an undersized store rather than fixing it.

## The honest loop

Change one thing, then read `hit_rate_pct` and your sampled hits again after real traffic has
flowed. The hit rate tells you what you gained; the samples tell you what it cost. A tuning
change you cannot see in those two numbers did not do anything.
