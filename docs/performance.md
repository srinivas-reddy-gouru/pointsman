# Latency and benchmark breakdown

Pointsman does not add a fixed 23 ms to every request. The earlier **23.4 ms** figure was the difference between the medians of a semantic-cache-miss run and a direct zero-delay provider run on the September build. It included several gateway stages. Cache bypass and exact cache hits followed different paths.

Use the path that matches your application, and keep three measurements separate:

| Measurement | What it answers | What it does not answer |
|---|---|---|
| Client-observed response latency | How long until this complete response arrives? | How much time belongs only to the gateway? |
| Gateway versus direct-provider distribution | How do two otherwise comparable test paths differ? | The p99 of added time for each individual request |
| A named stage timer | How long was that instrumented operation active? | An exclusive fraction of total request time |

For streaming, time to first token and time to completion are separate measurements. A slow reader can increase completion time without increasing time to first token. The short synchronous benchmark below measures neither streaming TTFT nor real-provider generation time.

## Current measurement

**28 October 2026, qualified runtime `e71e5da8`: two fresh repetitions at 50 requests/second.** Each path had 60 seconds of discarded warmup followed by 120 measured seconds. All eight measured legs completed **6,000/6,000 requests with HTTP 200**, with no measured timeouts, transport failures, outstanding requests or dropped launches. Misses, bypass and exact L1 hits each met their path-specific header checks.

The following are **client-observed total response times**, including the local fixture exchange where applicable. Each cell shows **Run 1 / Run 2**, not a pooled percentile or confidence interval.

| Path | Median p50 (ms) | p99 (ms) |
|---|---:|---:|
| Direct zero-delay fixture | 1.25 / 1.21 | 1.97 / 1.93 |
| Semantic-cache miss | 51.04 / 51.23 | 64.35 / 65.18 |
| Explicit cache bypass | 33.28 / 33.31 | 42.91 / 44.09 |
| Exact L1 cache hit | 20.29 / 20.50 | 28.14 / 28.64 |

![Client-observed median and p99 latency for direct, semantic miss, cache bypass and exact hit paths, shown separately for two runs](assets/benchmarks/latency-20261028.svg)

For forwarding paths only, subtracting the direct fixture’s percentile gives these **distribution differences**, not paired per-request overhead percentiles:

| Path | Difference of medians (ms), Run 1 / Run 2 | Difference of p99s (ms), Run 1 / Run 2 |
|---|---:|---:|
| Semantic-cache miss | 49.79 / 50.02 | 62.38 / 63.25 |
| Explicit cache bypass | 32.03 / 32.10 | 40.94 / 42.16 |

### Measured stages

These are **mean milliseconds per invocation**, again **Run 1 / Run 2**. A dash means the stage was not exercised. These are inclusive timer boundaries, not additive shares of the total.

| Stage | Semantic miss | Cache bypass | Exact hit |
|---|---:|---:|---:|
| `identity.auth` | 0.08 / 0.08 | 0.05 / 0.06 | 0.05 / 0.05 |
| `model.resolve` | 0.08 / 0.08 | 0.06 / 0.06 | 0.05 / 0.05 |
| `ratelimit.reserve` | 4.36 / 4.42 | 4.40 / 4.40 | 4.38 / 4.48 |
| `guardrail.input` | 0.08 / 0.08 | 0.07 / 0.08 | 0.07 / 0.07 |
| `cache.lookup` | 17.62 / 17.58 | — / — | 0.12 / 0.12 |
| `router.select` | 0.50 / 0.49 | 0.50 / 0.51 | — / — |
| `provider.attempt` | 14.14 / 14.30 | 13.98 / 14.07 | — / — |
| `guardrail.output` | 0.04 / 0.04 | 0.03 / 0.04 | 0.03 / 0.03 |
| `ledger.write` | 10.90 / 11.01 | 11.13 / 11.18 | 10.31 / 10.47 |

![Mean duration of nine instrumented stages on the semantic miss path; timings are inclusive and must not be summed](assets/benchmarks/stage-cost-20261028.svg)

The cache lookup, provider-attempt work and durable settlement dominate this profile. The small local stages are reported as measured means rather than misleading sub-millisecond histogram quantiles. These observations do not extend to cold identities, large prompts, custom rules or external moderation.

Download the [client timing and attempt counts](assets/benchmarks/latency-20261028.csv) and [stage means, call counts and histogram percentile bounds](assets/benchmarks/stage-cost-20261028.csv). The stage CSV also separates L2 operations and reservation-manifest transactions; those are nested/background component observations, not extra milliseconds to add to the table.

### Profile and validity

- One gateway container, unchanged qualified image `a294897dcb30`, Java 21 with generational ZGC, 256–640 MiB heap and a 2.5 GiB container limit.
- Shared 16-vCPU Linux KVM machine. Gateway affinity: eight vCPUs; generator: three; stores/fixture/learner: four. No concurrent foreign containers during these measurements. The generator and dependencies share the machine.
- Durable journal, enforced counter/cache store checks, reservation manifests and transaction-first settlement enabled; intake limit 32. Authentication and the shipped local guardrail chain enabled. INFO logging; tracing export disabled.
- MiniLM and Redis semantic cache enabled. Native artifacts were copied to new owned caches with hashes retained. The model uses `cl100k_base` and the gateway uses tokenizer mode.
- Short synthetic user prompts (`soak` plus ten pseudorandom vocabulary items), `temperature: 0`, nonstreaming, no tools/images, one named model and one row-backed provider deployment. Exact hits use a prepopulated set of 20 prompts.
- Internal Docker HTTP network with no external connectivity. WireMock injects zero delay. No real provider, external guardrail, judge or optional adaptive-routing call is part of the measured request.

The final captures are checked for ledger-row agreement with successful gateway responses, journal drain, container identity and restart/OOM state. These are benchmark validity checks, not a new endurance or full accounting qualification. Initial rig setup failures occurred before measured traffic and are retained; no measured traffic failure was discarded.

The September numbers are not comparable as a single-variable experiment: this refresh includes durable request accounting, tokenizer mode, a different resource profile and changed runtime code. The current measurements describe this heavier profile; they do not isolate the cost of any one change. Cache observations from the longer qualification runs remain disclosed in [release status](release-status.md); a short benchmark cannot supersede them.

## What each section does

The [request lifecycle](design/README.md#follow-a-request) explains ordering and failure handling. These timer names let an operator connect a latency observation to that design.

| Section | Timer | Included work and boundaries |
|---|---|---|
| Authentication | `identity.auth` | Parse/validate the virtual key and resolve its identity. Warm identity caches are part of this workload; this is not a cold database-lookup benchmark. The timer closes before downstream processing. |
| Model authorization and resolution | `model.resolve` | Allowed-model composition, model/capability resolution and counted context requirements. It does not separately isolate tokenization or every scope-path operation. |
| Rate limits and budgets | `ratelimit.reserve` | Match applicable rules and reserve their counters. Durable reservation-manifest work may sit inside this span. Per-provider budget checks and final reconciliation also occur elsewhere. |
| Input guardrails | `guardrail.input` | Run the enabled local input chain. The defaults include message bounds, secret detection and a prompt-injection heuristic. Empty blocked-pattern lists do not simulate a large custom regex ruleset. |
| Cache lookup | `cache.lookup` | Exact L1 lookup, and eligible semantic L2 work: native window checks/embedding, vector lookup and hit verification. Cache bypass skips this timer. An L1 hit does not pay the semantic embedding path. |
| Routing | `router.select` | Filter and choose among eligible deployments. A single named-model deployment does not measure a large candidate set or adaptive strategy cost. |
| Provider attempt | `provider.attempt` | Includes attempt budget/accounting work, request translation, HTTP exchange, response decoding and attempt settlement. **It is not a pure provider-inference timer**, even when the fixture injects no delay. |
| Output guardrails | `guardrail.output` | Apply enabled complete-response checks. External moderation, webhook and ML guardrails have their own latency and are not exercised here. |
| Usage recording and settlement | `ledger.write` | In the durable profile, the call includes journal append and applicable synchronous settlement delivery. It is not just an asynchronous enqueue. Other journal intent/dispatch operations occur outside this timer. |

`gateway.cache.l2.op` and `pointsman.budget.manifest` provide additional component timers. L2 lookup timing can include embedding; it is not a Redis-only network measurement. Asynchronous cache storage is background work and must not be added to the foreground response latency. Manifest timers are nested within broader operations.

## Policy authorization and the policy service

The [scope/grant authorization core](design/authorization.md) is enabled by default, while request-path tree composition is disabled by default. This benchmark keeps those defaults. It measures virtual-key authentication and the fixed request allow-set path; it does **not** assign a millisecond cost to administrative grant changes, deep scope inheritance or opt-in tree composition.

The Python [policy service](design/policy-service.md) is a learner, separate from authorization. Normal adaptive selection uses a gateway-local parameter snapshot; reward delivery and parameter refresh happen in the background. This named-model test does not exercise adaptive choices and does not establish an adaptive-routing latency number. Optional external judges, cascades and context processing need separate measurements.

## Read the stage numbers correctly

Stage means use the change in accumulated timer duration divided by the change in call count. Stage percentiles are estimates from the change in Prometheus histogram buckets. Component timers that publish only sums/counts have no percentile estimate; their percentile CSV fields stay blank. Small operations can fall entirely within the first bucket, so an apparent sub-millisecond percentile has limited resolution; use the mean alongside its sample count.

The boundary scrapes bracket the client measurement and the harness's own metric reads. Their populations can differ slightly from the client-window population because requests cross those boundaries. Raw counts are retained; the tables do not claim exact per-request tracing.

Do not sum stage p50s or p99s. They come from different observations, and some timers nest. Uninstrumented work, HTTP encoding/decoding, scheduling, socket transfers and response delivery remain outside these named timers. Do not label a residual obtained by subtracting unrelated percentiles as “network time.”

A cache hit avoids the provider call entirely, so its client-observed total is the useful number. Subtracting a direct provider call from a cache-hit distribution does not describe the overhead of forwarding that request.

## Scope and limitations

This is a short, single-instance, warm, fixed-arrival-rate benchmark with a local zero-delay fixture and short synthetic prompts. It is separate from the accepted [12-hour and 24-hour reliability runs](release-status.md). Their latency distributions include simulated provider delay, long prompts, streaming, deliberate cancellations and slow readers; they must not be presented as gateway overhead.

Shared vCPUs, co-located stores/provider/load generator, corpus, prompt size, connection reuse, cache occupancy, logging, durable accounting, JVM/native allocations and configured controls all affect results. CPU affinity is not a dedicated physical-core guarantee. These measurements do not establish internet/TLS ingress latency, a production p99 SLO, maximum capacity, real semantic hit quality or a comparison with another gateway.

The September baseline used a different runtime, a 512 MiB heap, estimated token counting and no durable usage journal. Keep it as historical evidence; changes between the two profiles cannot be attributed to a single feature or called a controlled performance improvement.

## Reproduce and measure your deployment

Use the repository's standalone `load-test/OverheadScenario` on disposable, isolated stores and a fake provider. Record the runtime/image identity, full effective configuration, CPU/memory limits, native model/library hashes, corpus, offered rate, attempt outcomes, cache headers and start/end metrics. Keep warmup separate from measurement, retain failed attempts and drain before checking final accounting.

The harness is configured against an already running disposable rig; it does not make an arbitrary production target safe to test. Set all endpoint and output variables explicitly.

The harness supports `RPS`, `WARMUP_SEC`, `MEASURE_MIN`, `GATEWAY_A`, `WIREMOCK_URL`, `PG_URL`, `RESULTS_DIR` and `BENCHMARKS_MD`. `BENCH_TOKEN_ENCODING=cl100k_base` declares the benchmark model's encoding; leaving it unset preserves the old unspecified-encoding behavior. `RAW_METRICS_DIR` saves immutable before/after Prometheus snapshots for each leg. Use a fresh output directory for every repetition. The provider URL must be reachable from both the generator and the gateway.

Run the direct, miss, bypass and hit legs with the same client/load shape. Preserve each distribution, verify the cache-path headers and report timeout/transport/drop counts beside percentiles. A missing stage is “not exercised” or “unavailable,” never zero cost. To price a specific optional feature, run a matched experiment changing only that feature and inspect both distributions and stage timers; a difference in p99s is still not a per-request overhead percentile.
