# Exact and semantic cache design

Caching avoids a provider call only when an earlier answer is eligible for this request. Exact reuse and semantic approximation have different correctness guarantees, so Pointsman separates the tiers and exposes how reuse occurred.

![Cache design: establish eligibility and scope, try exact L1, consider semantic L2, validate replay; a miss proceeds to provider execution](cache.svg)

## Two tiers

| Tier | Representation | Benefit and tradeoff |
|---|---|---|
| L1 exact | In-process Caffeine entries keyed by the request contract and scope | Fast deterministic reuse; instance-local, bounded by size/TTL and invalidation |
| L2 semantic | Redis Stack vector index and response bodies, using an eligible embedding | Reuses sufficiently similar text; approximation can produce false positives and requires explicit verification |

The key/namespace binds tenant scope, admitted generation/configuration and the relevant request semantics: model scope, conversation context, temperature and tool-related contract. This prevents a configuration change from silently reusing an answer admitted under a different generation. Omitted temperature is distinct from an explicit value. Output caps are validated for replay rather than assumed satisfied by a key match.

## Lookup flow

1. Admission and input guardrails run first. Keys reflect the effective, potentially redacted request.
2. Apply cache enablement, request directives, temperature/context policy and reuse eligibility.
3. Try L1 exact lookup. A cached body still needs a servability check.
4. If eligible, derive the semantic context, embed it, query scoped nearest neighbors and apply similarity plus the configured lexical verifier. Exact-prefix is the conservative conversation default; alternative context modes change the reuse tradeoff.
5. Validate serving identity, current allowed models, admitted generation, finish reason/output cap and output policy before serving or promoting a response.
6. A miss enters routing. Store only an eligible completed result whose actual serving identity remains bound to the admitted scope.

Tools, short text, an unavailable embedder, excessive context, sampling policy or unsupported content can skip semantic reuse while leaving some exact reuse possible. A miss is not necessarily an error. Use `X-Cache` and `X-Cache-Semantic` according to the [header reference](../reference/response-headers.md).

## Sharing work and writing results

Eligible synchronous deterministic misses can share a single in-flight computation. Sharing is scoped to the admitted generation; each follower must still pass its own permissions, output-cap and response-policy checks. A leader's successful call is not blanket permission to replay it to every waiter.

L1 insertion is local. L2 writes use a bounded asynchronous path; overflow or a timeout can lose an insertion without failing a completed client response. Live streams use a completion/tee path with its own eligibility, while cache SSE replay starts from a complete validated response. Partial, conflicting or unbound serving results must not become reusable entries.

## Failure and isolation

Cache failure normally becomes a miss or a skipped write. The cache has its own operation bounds and breaker, separate from Redis control counters. A cache timeout therefore does not imply budgets should fail open. A miss can increase provider traffic and spend; reservations remain relevant.

Tenant scope is part of the exact digest and semantic namespace/query filter. That is a structural boundary, but semantic similarity is not a proof of equivalent meaning. The lexical verifier rejects some unsafe matches; it does not prove factual correctness, preserve every negation or make approximate reuse suitable for every application.

## Controls and observations

`no-cache` bypasses reads while allowing eligible writes; `no-store` bypasses reuse and storage. Keep deterministic exact caching distinct from opting into reuse of stochastic requests. Invalidation must cover local and shared tiers; expiry and capacity policies bound retention. Hosted embeddings or optional context processing introduce their own service dependencies and content transfers.

The accepted 24-hour run retained 29 lookup and 19 asynchronous store Redis timeouts at the 50 ms cache operation bound. These did not create unexpected client outcomes or accounting discrepancies, but they are not evidence of zero cache errors. See [release status](../release-status.md).

Implementation anchors: `cache/CacheService`, `CacheKeys`, `ExactMatchCache`, `SemanticCache`, `ContextResolver`, `LexicalOverlapHitVerifier`, generation scopes and the controller's replay checks. See [cache behavior](../semantic-cache.md), [cache tuning](../how-to/tune-the-semantic-cache.md) and [configuration](../reference/configuration.md).
