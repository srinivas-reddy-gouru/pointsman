# Building a cache that earns the right to answer

<span id="exact-and-semantic-cache-design"></span>

A support assistant receives “How do I reset my account password?” for the thousandth time. Calling a model again looks wasteful. Yet the next request might come from another organization, carry a different system instruction, or ask about an account with a different recovery policy. Before we ask how quickly Pointsman can find an old answer, we have to ask whether it is allowed to reuse that answer at all.

This is the story of our two-tier cache: where it lives in the gateway, how it decides to reuse a response, and what we changed when the cache itself became work on the request path. The implementation and development history below are documented in our source. The regional designs at the end are options to evaluate, not announced features.

<div class="architecture-context">Read the diagrams for the system view, follow the request for the mechanics, and open the deeper explanations when you want to implement or tune it.</div>

## Start with the gateway, not Redis

Caching sits inside the governed request path. Authentication establishes the caller; model permissions and admission establish what the request may do; input guardrails produce the effective request that the cache will see. A cache lookup can avoid a provider call, but it does not create an alternate entrance around those controls.

The distinction matters even for a familiar answer. Suppose a user loses access to the model that produced an earlier response. The old response can still exist in memory, but its presence is not permission to serve it. Pointsman checks the cached serving identity and the caller's current allowed models before replay, and applies output policy to the response.

<div class="cache-figure" tabindex="0" role="region" aria-label="Scrollable cache diagram">

<img src="cache-placement.svg" alt="Gateway placement: admitted and input-guarded requests consult the cache; a valid hit avoids routing, a miss reaches the provider, and both paths retain settlement and output policy." loading="lazy" />

</div>

*Read this map left to right. The branch is a choice about where the answer comes from. The accounting boundary underneath applies to both branches; a cached answer still has a delivery record.*

### Three different meanings of “tokens”

An embedding converts text into a numerical vector for similarity search. Model tokens are the pieces of text used for inference and usage accounting. A **token bucket** is a rate-limiting algorithm: its tokens are units of admission capacity, not embeddings or cached responses. Mixing these concepts makes the architecture harder to operate.

Pointsman's token bucket belongs to the [rate limiter](rate-limiting.md). For a request-count rule of 60 requests per minute, its configured capacity is 60 and its refill rate is one unit per second. In an isolated example with a full bucket and no other constraints, a burst can consume those 60 units; one second restores one, up to the capacity. Redis executes the refill-and-consume operation atomically for the bucket key. Cache hit rate does not change that algorithm.

Admission precedes cache lookup. A successful cache hit still counts as a request, but it settles upstream token usage and upstream cost to zero because no provider performed new work for it. Its delivery remains recorded. This is why “a cached request costs no new provider tokens” does not mean “cached requests bypass limits.” See [durable accounting](durable-accounting.md) for the separate reservation and settlement protocol.

<details>
<summary>Why reserve before knowing whether the cache will hit?</summary>
<p>In the implemented pipeline, admission establishes the request's constraints before reuse is attempted. A later miss must not unexpectedly turn an otherwise unchecked request into a provider call. The cache result then informs settlement: a hit or coalesced follower has no new upstream usage, whereas the leader's provider result carries its actual usage. This describes the current ordering; it is not a claim that admitting cache hits without these reservations could never be designed safely.</p>
</details>

<span id="design-decisions"></span>

<span id="why-a-local-exact-tier-and-a-shared-semantic-tier"></span>

## Two tiers, with different jobs

An exact cache asks whether the same request contract already has an answer. A semantic cache asks whether an eligible request is close enough to an earlier one to consider its answer. Exact identity and approximate similarity solve different problems, so we keep them visible as separate tiers.

Our L1 exact tier uses Caffeine inside each gateway process. A hit avoids both a Redis round trip and semantic embedding. L2 uses a shared Redis vector index and response data. It gives multiple replicas access to a common pool of eligible semantic candidates, at the cost of embedding, network and index work. This is the implemented tradeoff: putting all reads in Redis would add that dependency even to exact repeats; keeping all entries local would forgo shared semantic reuse.

<div class="cache-figure" tabindex="0" role="region" aria-label="Scrollable cache diagram">

<img src="cache-topology.svg" alt="Cache component architecture: each gateway owns its Caffeine L1, MiniLM embedder, single-flight map and one bounded asynchronous writer. Both use shared Redis L2. Counter Redis and PostgreSQL are separate accounting dependencies." loading="lazy" />

</div>

*The boxes show ownership, not chronological steps. A warm L1 in replica A does not warm replica B. Dashed lines are asynchronous insertions, not a replicated transaction. The qualified deployment runs these services on one host; two gateway processes do not remove that host as a failure domain.*

| State | Where it lives | What happens when a gateway restarts? |
|---|---|---|
| Exact responses | Bounded Caffeine L1 in that process | That replica loses its local warmth |
| In-flight shared computation | Process-local single-flight map | It is not a durable or fleet-wide work queue |
| Embedding workers | Local ONNX session | Model readiness and worker setup happen again |
| Pending L2 stores | Bounded in-memory queue, one worker per gateway | Pending cache insertions are not durable accounting evidence |
| Semantic candidates and bodies | Shared cache Redis | Their lifetime follows cache retention and Redis state, not the gateway process |

<span id="two-tiers"></span>

### The key is an answer contract

Imagine these two messages: “Can I reset a password after 30 days?” and “Can I reset a password after 90 days?” Their vocabulary is almost identical, and their vectors may be close. Reusing one answer for the other could still be wrong. Similarity is therefore only a way to nominate candidates, not a correctness proof.

The exact key and semantic scope bind the tenant, configuration generation and relevant request semantics. Those include model scope, conversation context, temperature and tool-related constraints. The default conversation policy pins earlier turns exactly while considering the latest user turn for semantic reuse. A candidate must then survive similarity and lexical checks, followed by replay checks for serving identity, model permissions, finish reason and output cap. Output policy is applied before delivery.

<details>
<summary>Why a similarity threshold cannot guarantee a safe answer</summary>
<p>A cosine-similarity floor narrows a vector search; it does not reason about whether an answer remains true. The lexical verifier adds word-overlap and digit-bearing-token checks, which help reject some misleading matches. They still cannot prove equivalence, preserve every negation or understand every domain identifier. For a workflow where approximate reuse is unacceptable, use exact caching or bypass reuse. Evaluate false matches with your own prompts before optimizing the hit rate.</p>
</details>

## Follow one request through the decisions

Return to the password-reset question. First, its identity and effective request determine its cache scope. An exact repeat can use L1 if the response passes replay checks. A differently worded question reaches semantic lookup only if its request shape and policies permit that extra work. An omitted temperature is not an explicit zero: under the default temperature policy it skips semantic L2, although eligible exact reuse remains possible.

The decision flow below separates “no reusable answer” from “do not attempt semantic lookup.” Both can result in a provider call, but the operator should diagnose them differently. A low hit rate caused by short prompts or temperature policy is not evidence that Redis is slow.

<div class="cache-figure" tabindex="0" role="region" aria-label="Scrollable cache diagram">

<img src="cache-decisions.svg" alt="Decision flow: bypass directives skip reads; an exact candidate must pass replay checks; otherwise eligible requests attempt semantic search and verification. Skips, timeouts and rejected candidates fall back to the governed provider path." loading="lazy" />

</div>

*The provider path remains governed. A cache timeout does not authorize bypassing a budget fence, and a retrieved body is not served merely because a search returned it.*

<span id="lookup-flow"></span>

Now use the sequence to see **when** the participants exchange work. The architecture above explains who owns state; the decision flow explains which branch to take; this player explains message order. They answer different questions.

<div data-pointsman-flow="cache"></div>

<span id="sharing-work-and-writing-results"></span>

<span id="async-writes-are-not-batch-writes"></span>

### What happens when many requests miss together?

A popular question can arrive many times before the first answer is available. Pointsman can coalesce eligible synchronous deterministic misses within a gateway: one request computes, followers wait for the shared result, and each follower still undergoes its own replay checks. We do not use this local map as a distributed lock. Replica A and replica B can both miss and both call a provider.

After a successful eligible result, L1 insertion is local and L2 insertion is submitted to a bounded asynchronous writer. Its default queue holds 1,000 tasks and one worker executes individual stores. If it fills, an insertion is dropped and counted; a completed response is not held open to wait for cache space. This is **asynchronous insertion, not cross-request batch commit**. The test recorder's group-commit repair and the production accounting journal are different systems, with different durability obligations.

A live stream has a separate completion/tee path. Cache replay starts from a complete validated response; it must not turn an unfinished provider stream into a reusable answer. Cancellation and billing behavior are covered in the [streaming guidance](../cancellation-and-billing.md).

## When our cache was slow, the first explanation was wrong

Our September development records describe cache writes closing even while the store was below its capacity. It was tempting to read that as a busy Redis server. The recorded measurements contradicted that explanation: memory was falling as entries expired, and the expensive operation was the query we used to ask how many documents remained.

The old check used `FT.SEARCH <index> * LIMIT 0 0`. Returning no documents does not mean doing no search work: the wildcard still asks the index to evaluate a query. The record showed 226,197 live documents but a maximum document ID of 1,237,735 after churn. Expired or deleted entries had left a much larger ID space than the live population suggested. A cache that looked emptier could therefore become more expensive to count.

We changed the count path to read `num_docs` from `FT.INFO`, which already exposes index metadata, and retained the full query as an observable fallback. A real-Redis test checks that both methods agree, including after deletions. We also retained bounded tolerance for unreadable size observations, but corrected the explanation: tolerance was protection against transient uncertainty, not the root fix for the expensive count.

| What the incident taught us | What a reader can apply |
|---|---|
| Low memory usage did not explain write closures | Inspect the operation that closes admission, not just host utilization |
| “Return zero rows” still performed query work | Measure metadata checks independently from data retrieval |
| Expiry changed index history as well as live count | Include churn and elapsed time in cache testing |
| A previous log parser missed reopenings | Measure both open and closed intervals before reporting availability |

<details>
<summary>What this repair did—and did not—fix</summary>
<p>This was a cache write-admission repair, not a claim that every semantic lookup became faster. Missing cache insertions can reduce later hit rate and increase provider work, but their background duration should not be added to foreground response latency. Current code still handles unreadable metadata and fallback failures explicitly. The later two-replica qualification also recorded cache timeouts; the earlier count repair does not establish their cause.</p>
</details>

<span id="local-embedding-work"></span>

## Reducing semantic latency without weakening the match

A semantic miss is an especially useful path to measure. It pays for consultation but still has to call the provider. If we only benchmark an exact hit, we never exercise the embedding and vector-search work whose cost we want to understand.

Our October changes addressed local embedding execution. We omitted trailing padding only where every batch item masked it, keeping active tokens and positions intact. We then made worker sizing explicit and container-aware. The automatic pool uses half the processors available to the JVM, rounded down, with a minimum of one and maximum of four. The documented reason for the cap is that inference shares CPU with HTTP, tokenization and durable accounting; giving embedding every CPU can improve model time while making the complete request worse.

The worker policy also evolved. We first disabled idle spinning. Later we allowed spinning while inference is active and parked workers when the last concurrent inference returned. Spinning lets a worker look for work instead of sleeping, which can reduce wake-up delay but costs CPU. Parking after active work is the boundary that prevents that policy from becoming unrestricted idle polling.

<div class="cache-figure" tabindex="0" role="region" aria-label="Scrollable cache diagram">

<img src="cache-latency.svg" alt="Historical paired development measurements: cache lookup means changed from 17.54 and 17.67 ms to 14.32 and 14.25 ms; semantic-miss response p99 changed from 63.36 and 64.45 ms to 57.79 and 59.62 ms. These are different measures and must not be added." loading="lazy" />

</div>

*Historical development comparison, 28 October 2026: baseline `e71e5da8` and candidate `2981c99a`, two fresh runs each, 50 requests/s, 60-second warmup and 120-second measurement per path. Short synchronous prompts used a zero-delay local provider fixture. This is not a new benchmark of the shipped release.*

The lookup means fell in both repetitions, as did semantic-miss total response p99. However, the candidate also changed accounting SQL, so the total improvement cannot be attributed entirely to embeddings. The read-bypass tail did not consistently improve. We keep those boundaries because a useful optimization story should tell another engineer what the comparison can actually establish.

Model weights, tokenizer, similarity threshold, lexical verification, tenant scope and replay checks were not relaxed to obtain the result. Real-model regression tests compared vectors with the pinned upstream implementation at the existing `1e-6` component tolerance, including mixed-length batches and overlapping calls. These tests constrain the implementation change; they do not prove semantic answer equivalence for every application.

<details>
<summary>Where to measure before changing a timeout</summary>
<p>The cache lookup span can include eligibility, embedding, index work and verification. An L2 operation timer can include embedding too; it is not automatically a Redis network timer. The default L2 Redis limit is 50 ms per command, not 50 ms for the entire semantic path. Keep foreground spans, background stores, and end-to-end latency separate. If a timeout is caused by host scheduling, simply enlarging the Redis timeout may increase waiting without removing the contention.</p>
</details>

## Try the behavior in Pointsman

Use a disposable environment with an existing authorized virtual key and a model ID you can call. These commands can make real provider calls if that environment uses a real provider. Use your mock provider for a no-cost exercise. Pin the experiment to one replica if you want to observe its local L1; a proxy may send the next request to a different process.

### First make a reproducible exact request

Set the three variables to your deployment, then send the same request twice. The script prints the response headers and writes each body to a temporary file. It does not change gateway configuration.

```bash
export POINTSMAN_URL='http://localhost:8080'
export POINTSMAN_KEY='replace-with-a-test-virtual-key'
export POINTSMAN_MODEL='replace-with-an-authorized-model-id'

python3 - <<'PY'
import json, os, tempfile, urllib.request
body = json.dumps({
    "model": os.environ["POINTSMAN_MODEL"],
    "messages": [{"role": "user", "content":
                  "Explain the steps for resetting an account password."}],
    "temperature": 0,
    "stream": False
}).encode()
for attempt in (1, 2):
    request = urllib.request.Request(
        os.environ["POINTSMAN_URL"].rstrip("/") + "/v1/chat/completions",
        data=body, headers={
            "Authorization": "Bearer " + os.environ["POINTSMAN_KEY"],
            "Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=30) as response:
        print("Request", attempt, "HTTP", response.status)
        for name in ("X-Cache", "X-Cache-Semantic", "X-Cache-Threshold"):
            print(name + ":", response.headers.get(name, "not supplied"))
        with tempfile.NamedTemporaryFile(prefix="pointsman-cache-", suffix=".json",
                                         delete=False) as output:
            output.write(response.read())
            print("Body:", output.name)
PY
```

A cold first request will normally miss; a second eligible request on the same replica can return `HIT-L1`. Existing entries, eligibility or a changed policy can alter that result. Treat headers as observations, not a predetermined test pass. For semantic reuse, change the wording while keeping the tenant, model, prior context and explicit temperature fixed. A `HIT-L2` is a candidate success to inspect, not proof that the paraphrases should share an answer.

### Compare paths rather than one aggregate percentile

| Exercise | Change to the request | What it isolates |
|---|---|---|
| Exact repeat | Identical request on one replica | Local reuse, without embedding |
| Semantic candidate | Suitable paraphrase with the same contract | Eligibility, embedding, search and verification |
| Read bypass | Add `X-Cache-Control: no-cache` | No cache read; eligible asynchronous stores can still run |
| Full bypass | Add `X-Cache-Control: no-store` | No cache reads, writes or single-flight sharing |

<span id="controls-and-observations"></span>

### Tune workers as a controlled experiment

This is a Spring configuration fragment for the existing gateway configuration, not a complete deployment file. It restates the automatic worker policy so you can change one setting at a time in a test environment. Apply it through your deployment's normal configuration mechanism and restart that gateway; worker options are fixed when the ONNX session is created.

```yaml
pointsman:
  cache:
    minilm:
      intra-op-threads: 0
      allow-spinning: true
      force-spinning-stop: true
```

On a JVM that reports eight processors, automatic sizing resolves to four workers. On two processors it resolves to one. That is an implementation rule, not a capacity recommendation. Compare the automatic setting with a smaller explicit pool using the same prompts, offered load and CPU limits. Record semantic consultation rate, p50/p99, JVM CPU, queueing and accounting latency. An apparent latency improvement produced by silently skipping semantic lookup is a different result.

Retention and similarity need separate experiments. The default text similarity threshold is `0.92`; reducing it can increase unsuitable reuse. L1 defaults to a 15-minute TTL and L2 to 24 hours, with additional age and capacity controls. TTL determines how long an entry can remain eligible; it does not establish whether its answer is still true. The [tuning guide](../how-to/tune-the-semantic-cache.md) provides the threshold command, sampling controls, invalidation and write-admission metrics.

## If you are implementing your own gateway

The following is **language-neutral pseudocode**, not executable Pointsman source. It expresses the separation of responsibilities rather than all production error, streaming and recovery paths.

```text
identity, contract, reservation = authenticate_and_admit(request)
effective_request = apply_input_policy(request)

candidate = exact_cache.lookup(scoped_key(identity, contract, effective_request))
if candidate is absent and semantic_eligible(effective_request):
    candidate = semantic_search(scoped_vector(effective_request, contract))
    candidate = verify_similarity_and_literals(candidate, effective_request)

if candidate exists and replay_allowed(identity, contract, candidate):
    answer = apply_output_policy(candidate)
    settle_delivery(reservation, upstream_tokens=0, upstream_cost=0)
    return answer

answer, upstream_usage = governed_provider_call(effective_request, reservation)
answer = apply_output_policy(answer)
settle_upstream_result(reservation, upstream_usage)
if complete_and_cacheable(answer, contract):
    exact_cache.put(scoped_key(...), answer)
    bounded_background_queue.offer(cache_store_task(...))
return answer
```

Do not copy the background queue's loss tolerance into the accounting path. Losing a cache insertion means a future request may recompute; losing settlement evidence means usage may no longer reconcile. Likewise, a local single-flight map is only local even if all replicas share Redis. Distributed work ownership would need leases, expiry, cancellation and recovery semantics of its own.

<span id="failure-and-isolation"></span>

## Failure should be visible, even when the request succeeds

When Redis lookup fails, Pointsman normally treats it as a miss. When a background insertion fails, it can be skipped. The L2 breaker can temporarily avoid repeated failing work. These choices keep an optional cache failure from becoming a mandatory dependency for every response, but they transfer load to providers. Plan for that extra traffic instead of sizing the gateway only for its warm-cache hit rate.

Cache Redis and counter Redis have different requirements. Cache eviction can discard reusable answers; counter eviction can discard enforcement state. The cache may use its documented eviction policy, while counter Redis requires `noeviction`. Neither a cache timeout nor a low hit rate permits an unverifiable spend budget to fail open.

<span id="what-our-development-and-qualification-taught-us"></span>

Our current two-replica, 24-hour qualification recorded about 94 lookup and 86 store timeouts per million L2 operations, with no correctness failure observed. Their correlation is consistent with a shared trigger; its cause is not established. The historical optimizations above do not close that investigation. See [qualification scope](../performance.md) and [known limitations](../limitations.md).

## What we plan to improve

The immediate cache follow-up is to separate command time, embedding, connection waits and host pressure before changing defaults. A successful investigation should explain both the observed timeout and its consequences: missed reuse, provider demand and recovery. It should not merely make the error counter disappear by waiting longer.

<span id="one-region-is-the-current-boundary"></span>

### Multi-region Redis: decisions still to make

The current qualified topology is two gateway replicas on one host with a shared cache Redis. The Redis semantic-vector backend refuses Redis Cluster mode with the current client integration; configuring several nodes is not a supported shortcut to regional semantic search. Identity-cache and counter capabilities should not be mistaken for vector-backend capabilities.

These are **design options for evaluation, not a committed multi-region plan**:

| Option | Why consider it? | What must be resolved before support? |
|---|---|---|
| Independent cache Redis in each region | Keep cache lookups close to gateways and isolate regional cache failures | Cold-start cost, duplicated entries, residency, local eviction and whether invalidation must cross regions |
| Regional caches with versioned invalidation events | Share policy/version changes without forwarding every lookup across regions | Event loss, ordering, replay after disconnection and the maximum permitted staleness |
| One remote shared cache | Share one population of entries | WAN latency, partition behavior, failover, residency and whether reuse still saves time |

A useful evaluation would compare warm and cold latency, disconnect a region, revoke a model or policy generation during the partition, and check what can still be served afterward. It would also measure the provider surge after a cache reset. None of those outcomes follows just from Redis replication being enabled.

Budget topology is a separate design. Independent regional counter stores cannot be assumed to enforce one unchanged global hard cap. Regional allocation, a shared authority or another coordination protocol needs its own correctness argument and validation; cache replication does not supply it.

## Continue learning

Use [cache behavior](../semantic-cache.md) for the full contract, [cache tuning](../how-to/tune-the-semantic-cache.md) for operational controls, and [deployment architecture](deployment.md) for the supported failure boundaries.

[Uber's CacheFront article](https://www.uber.com/us/en/blog/how-uber-serves-over-40-million-reads-per-second-using-an-integrated-cache/) is useful further reading for its progression from workload to cache placement and failure handling. It is an editorial reference for this walkthrough, not the source of Pointsman's implementation or measurements.
