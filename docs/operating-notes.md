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
