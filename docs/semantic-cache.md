# The semantic cache

**Who this is written for:** someone deciding whether to trust cached answers on real traffic
- which means knowing exactly how a paraphrase gets a stored answer, and what stops it getting
the *wrong* one, because a false positive here is not a slow response, it is a wrong answer
served confidently. Behaviour below is derived from the code at HEAD and was exercised live
while the [tuning how-to](how-to/tune-the-semantic-cache.md) was written. The full design
document this page replaced - every edge case with its reasoning, and the multimodal seams -
is preserved at [project/design/semantic-cache-design.md](project/design/semantic-cache-design.md).

## Two tiers, two questions

- **L1** is exact: an in-process cache answering "has *this tenant* sent the same
  content and answer contract before?" Its configured entry-equivalent and payload-weight
  bounds limit retention; the default TTL is 15 minutes. Estimated payload weight is not
  a measurement of JVM heap. See [configuration](reference/configuration.md). It is
  consulted first, and its hits read `X-Cache: HIT-L1`.
- **L2** is semantic: a Redis vector index answering "has this tenant asked *this question in
  other words*?" The prompt is embedded (MiniLM, locally, 384 dimensions), the index searched,
  and a stored entry whose cosine similarity clears the threshold (`0.92` by default,
  disclosed on every response as `X-Cache-Threshold`) is a candidate hit: `HIT-L2`.

L2 is where the money is: users rarely phrase things identically twice, and a hit costs zero
provider tokens. It is also where the risk is, which is why the rest of this page is mostly
about what *refuses* to hit.

An approximate index can omit an existing exact vector. In the 20 September diagnostic,
repeated inputs received distant Redis candidates below the configured threshold;
the gateway correctly fell back to the provider. A shared store does not guarantee recall.

A successful L2 replay can warm the serving replica's L1 only when its stored exact-cache
fingerprint matches the current request. The controller first checks the current caller's
allowed model/output cap and applies output guardrails; it then stores the guarded response
in L1. Paraphrases and older entries without that fingerprint are not promoted. The first
response still reports `HIT-L2`; subsequent identical requests can report `HIT-L1`, under
L1's normal TTL, weight and invalidation policy. This avoids repeated approximate searches
for already-validated exact requests; it does not guarantee a hit on a cold replica.

## The guards against serving the wrong answer

**The threshold, plus a lexical verifier behind it.** Embeddings occasionally score two
unrelated prompts as neighbours, so a vector match must also pass a word-overlap floor
(`verification-min-overlap`, default 0.4) before it serves. The threshold is tunable at
runtime and tunable *from evidence* - sampled hits with their scores land durably in
`cache_hit_samples` - all covered in [the tuning guide](how-to/tune-the-semantic-cache.md).

**Tenant scoping is an invariant, not a setting.** Every cache key - both tiers, every
modality namespace - carries the tenant id. A hit can only come from your own tenant's
traffic; there is no configuration in which tenant A's answer reaches tenant B.

**Keys are derived after guardrail redaction.** Two teams with different redaction rules
cannot collide by construction: what gets cached is what was actually about to be sent.

**Multi-turn conversations pin their history.** Under the default context mode, a follow-up
turn only hits after an *identical* prior conversation - the earlier turns fold byte-exactly
into the cache scope. Expect low hit rates on multi-turn chat, and read that as the guard
working: it is what stops a follow-up being served a different conversation's answer. Four
other context modes trade that pin for fuzzier matching (a per-request override header
exists: `X-Cache-Context-Mode`), each with its trade stated in the design document.

**Sameness gates.** Prompts under 20 characters skip the semantic tier (`skipped-short` -
"hello" and "help" embed too close for a match to mean anything); the exact L1 tier still
serves them. Requests that are not
deterministic-enough for the default semantic policy (an explicit temperature of zero)
stay off L2. L1 can still reuse identical requests; `X-Cache-Temperature-Mode` changes
the documented read/semantic policy. The model identity is part of the key, and the
tool set is too - in the strongest form: **a request carrying tools never touches the
semantic tier at all**, L1 or nothing, because "semantically similar" is not defined over
tool sets and a similarity score says nothing about whether two callers offered the model
the same options.

## Streaming, and the failure posture

A cached answer can serve a streaming request: the stored completion is replayed as SSE
(by default as a single content delta, instant - the cache's speed is the point; a `paced`
word-by-word replay with an 8ms inter-chunk delay is an opt-in for clients that want the
typewriter effect), and a streamed response is cached in assembled form so streamed and
non-streamed callers share entries. Turning streaming caching off (`pointsman.cache.streaming.enabled=false`)
turns off exactly that: the lookup and the write-through. The stream is still assembled for
the ledger, the counters and the reward, which it was not before 2026-09-04 (review finding 8.1).

Every failure path fails **open to the provider, never closed**: a sick Redis is a miss, not
an error. Redis commands have a configured timeout (50 ms by default), and a circuit
breaker skips further L2 work when failures open it. That timeout is per command,
not a bound on embedding plus the entire multi-command lookup. Observed live under deliberate host load: `X-Cache: MISS`,
`X-Cache-Semantic: error`, request served normally, cause named in the log. Concurrent
identical misses collapse to a single provider call (single-flight); a follower that waits
too long gives up and calls the provider itself.

## Operating it

- **Per request:** `X-Cache-Control: no-cache` skips reads on both tiers but still writes the
  fresh result; `no-store` skips reads, writes and single-flight. Use one of them on every
  request while verifying gateway changes, or a byte-identical cached response will gaslight you.
- **Per tenant:** `DELETE /internal/cache?tenant=...` invalidates one tenant's entries. The value
  is a literal id; glob characters are refused (review finding 8.19). On a multi-instance
  deployment the instance that takes the call flushes the shared L2 and publishes on
  `illg:cache:invalidate`, and every instance drops its own L1 (multi-instance slice B, M-3).
- **Globally:** bump the key salt (`pointsman.cache.version`) and everything misses at once -
  the honest flush after a change that makes old answers wrong.
- **Lifetimes:** L2 entries live 24 hours, hits extend them, a hard cap (168h) stops popular
  entries living forever, and volatile models can carry shorter per-model TTLs.
- **Size (Redis backend):** every qualifying miss adds an index document and a response for its whole lifetime, so a
  workload of unique prompts grows the tier until something stops it - a four-hour soak grew it to 2.3 million
  documents and 12 GB, and the Redis it shared with the budget counters ran out of CPU. Two bounds now apply. New L2
  writes stop while the index holds `POINTSMAN_CACHE_L2_MAX_DOCUMENTS` (default 200,000, checked every
  `POINTSMAN_CACHE_L2_SIZE_CHECK_MS`, rechecked when a queued write runs, and closed if the checks stop running) and
  reopen as entries expire or are evicted. That cap is a soft threshold - writes admitted since the last check,
  including writes already queued on other replicas, can still land - so the Redis memory limit below is the hard
  bound; a skipped write is counted in
  `gateway.cache.store.skipped` by reason and never slows or refuses a request. And the cache Redis should bound its own
  memory: run it as its own Redis with `maxmemory` and an `allkeys-lru` or `allkeys-lfu` policy.
  `POINTSMAN_CACHE_L2_STORE_CHECKS=enforce` stops L2 writes while that is missing; `report`, the default, shows it in
  the `l2WriteAdmission` health detail and `gateway.cache.l2.store_checks_failing`. Never give a Redis that also holds
  budget counters an eviction policy: the budget fence requires `noeviction` there.
- **Reading it:** hit rate, hit-vs-miss latency, and estimated savings are on
  `GET /admin/observe/analytics/cache`; per-response verdicts ride the `X-Cache-*` headers
  ([the full vocabulary](reference/response-headers.md)).

### Hosting your own embedding model

MiniLM is the default because it runs in-process with no key and no network. An operator with a
larger embedding model - self-hosted, or a provider's - can put it behind the cache instead, as
long as it speaks the OpenAI-compatible `/v1/embeddings` shape:

```
POINTSMAN_CACHE_EMBEDDER=hosted
POINTSMAN_CACHE_HOSTED_BASE_URL=https://embeddings.internal      # required
POINTSMAN_CACHE_HOSTED_MODEL=my-embedding-model                  # required
POINTSMAN_CACHE_HOSTED_MAX_INPUT_TOKENS=8191                     # required, see below
POINTSMAN_CACHE_HOSTED_API_KEY_ENV=EMBEDDINGS_API_KEY            # optional: the VARIABLE's name
```

The vector dimension is not configured: the boot probe embeds one string and reads the width
off the answer. If the probe fails, the gateway still starts, the semantic tier misses (the
`gateway.cache.embedder.semantic` gauge reads 0) and the embedder re-probes every 30 seconds
until the endpoint answers.

**`max-input-tokens` is mandatory, and the gateway refuses to start without it.** No embeddings
API discloses its context window, so there is no value the gateway could safely assume. What you
declare here becomes the cache's skip threshold: a prompt estimated to be longer than the window
is not embedded and not cached, and the response says so (`X-Cache-Semantic: skipped-window`).
This is
the setting to raise when a large model should be caching long prompts that MiniLM never could.

**The threshold is an estimate.** The guard is `text.length() / 4 <= maxInputTokens` - four
characters per token, the same divisor the rest of the gateway uses for character-based token
estimates. Dense code or non-Latin text tokenises heavier than that, so a prompt the guard admits
can still exceed the provider's real limit by a margin. Declare the real window, not a rounder
number above it.

**Declaring more than the provider's real window is worse than declaring less.** Under-declare
and long prompts are skipped: safe, and visible. Over-declare and the provider receives prompts
longer than it accepts. Most truncate silently, and a truncated prompt produces a vector of a
FRAGMENT that is stored as if it were the whole - under the same fingerprint as every honest
vector, indistinguishable from them, and matchable by a later query that shares the fragment but
asks something else. That is the defect MiniLM derives its own window to prevent - a tokenizer
artifact that silently capped input at 128 tokens once produced exactly such fragment vectors,
and full-window queries matched them with wrong answers - arriving by another door. The
fingerprint cannot catch it, because nothing changed on the gateway's side.

**Changing the window repartitions L2.** The declared window is part of the embedder fingerprint
(`text:hosted-<model>:<dim>:w<window>`), alongside the model name and the probed dimension. Change
any of the three and the semantic tier starts cold: old entries are unreachable under the new
scope and age out by their TTL. That is deliberate - vectors computed under one window are not
comparable with vectors computed under another - and it means a window change costs one cache
warm-up, not one silent mismatch.

## What is deliberately not here yet

The tiers and key namespaces are modality-agnostic - the design carries seams for image,
audio, and document embedders - but only the text embedder ships in v0.1. If the MiniLM model
cannot load, the embedder falls back to lexical hashing, loudly; deployments where a false
positive is worse than an outage can set `POINTSMAN_CACHE_REQUIRE_SEMANTIC=true` and refuse
to start instead.


### Lexical verification safety boundaries (20 September 2026)

The default lexical verifier requires stored source text. Legacy entries without it
are misses and are replaced by normal write-through; switching verification on no
longer silently accepts unverifiable old answers. Word matching uses Unicode letters
and numbers, so different non-Latin prompts do not compare as two empty ASCII sets.

Digit-bearing, whitespace-delimited tokens must match literally in order, including
signs, punctuation, identifiers and repetitions. Changing `100` to `1000`, `AB123`
to `AB124`, or `1/2` to `2/1` cannot pass just because most words match. This is a
conservative filter: a valid paraphrase that changes punctuation around a number
can miss. `verification=none` explicitly disables these checks along with lexical
overlap. No new numerical threshold is introduced.

This remains a heuristic, not proof that two questions have interchangeable answers.
It does not establish equivalence of spelled-out numbers, negation, units or other
facts. For workloads requiring literal request matching, disable semantic text reuse
with `pointsman.cache.modalities.text.enabled: false`; the L1 exact cache remains
available. Use `X-Cache-Control: no-store` to bypass both tiers for a request. The
shipped configuration enables semantic text reuse for eligible requests, including
`temperature: 0`. Despite its name, `temperature-mode: exact-only` skips semantic
reuse only for nonzero or omitted temperature; it is not a global L2-off switch.
Evaluate semantic reuse against a labeled workload before relying on it.
The hashing embedder can map distinct texts to identical vectors; unique request text
alone is not a guarantee of a cache miss in a semantic-cache benchmark.
