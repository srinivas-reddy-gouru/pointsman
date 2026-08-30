# Semantic Cache — Complete Design

> **Scope:** the gateway's response cache. Covers the v0.1 text implementation **and** the
> forward-compatible path to image / audio / document caching. Includes end-to-end flow,
> every scenario, edge cases, best practices, and trade-offs.
>
> **Plan placement:** Week 1 (data plane) + Week 2 (hardening) in `docs/project/plans/build-plan.md`.
> **Invariant:** the cache is tenant-scoped on every modality (build-plan invariant #2).
>
> ⚙️ **As-built (M1):** sections 1–15 are the original design. For what actually shipped — the real
> config knobs, threshold-tuning guide, false-positive prevention, TTL strategy, eviction, hot-reload,
> invalidation, metrics, and the chaos-validated fail-open — see **§16**, which is authoritative where
> the two differ.
>
> 🔎 **Hardening audit:** a cross-check of this cache against ~15 real LiteLLM cache bugs (what we're
> defended against + the open gaps with a fill-in timeline) lives in
> [`semantic-cache-audit.md`](project/research/semantic-cache-audit.md).

---

## 1. Why a cache, and what kind

LLM calls are the gateway's dominant cost and latency source. A large fraction of production
traffic is repeated or near-repeated: FAQ-style questions, retried prompts, templated requests,
the same document summarised twice. Caching those responses is the single highest-leverage
cost lever — and for vision/audio it is even more valuable (vision calls are ~7× chat latency
and several times the price).

We cache at **two tiers** and across **multiple modalities**, but the public contract is simple:
> *Given a request, can we return a previously-computed response that is "the same enough"?*

Two notions of "same enough":

| Tier | Match type | Mechanism | Latency | Catches |
|------|-----------|-----------|---------|---------|
| **L1** | Exact | Hash of canonicalised request | ~0.1 ms | Identical repeats, retries |
| **L2** | Semantic | Vector similarity ≥ threshold | ~2–5 ms | Paraphrases, reformattings, near-duplicates |

---

## 2. Architecture overview

```
                         ChatCompletionRequest
                                  │
                     ┌────────────▼─────────────┐
                     │      CacheService         │   facade — orchestrates everything
                     └────────────┬─────────────┘
                                  │ ContentExtractor → List<ContentPart>
              ┌───────────────────┼───────────────────────┐
              ▼                                            ▼
   ┌──────────────────────┐                   ┌────────────────────────┐
   │  L1 ExactMatchCache   │  miss             │   L2 SemanticCache      │
   │  (Caffeine, in-proc)  │ ───────────────▶  │   (Redis Stack vector)  │
   │  key = composite      │                   │   per-modality namespace│
   │        fingerprint    │  ◀─────────────── │   cosine ≥ threshold     │
   └──────────┬───────────┘   both miss        └────────────┬───────────┘
              │ hit                                          │ hit
              ▼                                              ▼
        return response  ◀───────────────────────────  return response
                                  │ total miss
                                  ▼
                          ModelRouter → provider
                                  │ response
                                  ▼
                    write-through: L2 (per part) + L1
```

### Modality-agnostic seams (built in v0.1, even though only text exists)

The cost of future image/audio support is paid **once, now**, by routing everything through three
interfaces. Each has exactly one implementation today (text); new modalities are new classes.

> **Grounding note (current DTOs).** Today `ChatMessage` is
> `record ChatMessage(String role, String content)` — `content` is a **plain String**, not an
> OpenAI `content[]` array. So in v0.1 `ContentExtractor` wraps each message's String as a single
> `TextPart`. The typed-parts machinery below is built now (cheap) but only ever sees text until
> the DTO grows a multimodal `content[]` in v0.2. **Do not** assume an array exists in code today.

```java
// A request message decomposes into typed parts. v0.1: every message yields exactly one TextPart
// (ChatMessage.content is a String). v0.2: a multimodal content[] DTO yields Image/Audio/Doc parts.
sealed interface ContentPart permits TextPart, ImagePart, AudioPart, DocumentPart {}
enum Modality { TEXT, IMAGE, AUDIO, DOCUMENT }

// L1 driver: deterministic bytes for exact match.
interface Fingerprinter { byte[] fingerprint(ContentPart part); Modality modality(); }

// L2 driver: a vector in a modality-specific space + which Redis namespace it lives in.
interface ContentEmbedder {
    float[] embed(ContentPart part);
    int     dimension();      // 384 text, 512 CLIP image …
    String  namespace();      // "text", "image", "audio", "document"
    Modality modality();
}
```

### Proposed package layout

```
cache/
├── CacheService.java          orchestration: extract → L1 → L2 → write-through      [v0.1]
├── ExactMatchCache.java       L1 Caffeine, keyed by composite fingerprint           [v0.1]
├── SemanticCache.java         L2 Redis vector, per-modality namespace               [v0.1]
├── CacheResult.java           record(hit, source, modality, similarity, response)   [v0.1]
├── CacheProperties.java       @ConfigurationProperties("pointsman.cache"), @RefreshScope [v0.1]
├── content/
│   ├── ContentPart.java       sealed: TextPart | ImagePart | AudioPart | DocPart    [v0.1: Text]
│   ├── Modality.java                                                                [v0.1]
│   └── ContentExtractor.java  ChatMessage.content (String) → 1 TextPart/message     [v0.1]
├── fingerprint/
│   ├── Fingerprinter.java                                                           [v0.1]
│   ├── TextFingerprinter.java     SHA-256(normalised text)                          [v0.1]
│   ├── ImageFingerprinter.java    SHA-256(bytes) + perceptual hash                  [v0.2]
│   └── AudioFingerprinter.java    SHA-256(bytes)                                    [v0.2]
└── embed/
    ├── ContentEmbedder.java                                                         [v0.1]
    ├── TextEmbedder.java          all-MiniLM-L6-v2 (384-d, ONNX)                    [v0.1]
    ├── ImageEmbedder.java         CLIP ViT-B/32 (512-d, ONNX)                       [v0.2]
    ├── AudioEmbedder.java         Whisper→TextEmbedder | CLAP (512-d)               [v0.2]
    └── DocumentEmbedder.java      extract→chunk→TextEmbedder                        [v0.2]
```

### Public contract (what the controller sees)

```java
/** Single entry point. Both methods are fail-open: they never throw to the caller. */
@Service
public class CacheService {
    /** L1 → L2 lookup. Returns CacheResult.miss() on any miss, bypass, or internal error. */
    CacheResult lookup(ChatCompletionRequest request, String tenantId);

    /** Write-through (L1 + per-part L2). No-op on error, on no-store, or on a non-cacheable response. */
    void store(ChatCompletionRequest request, ChatCompletionResponse response, String tenantId);
}

/** @param source "HIT-L1" | "HIT-L2" | "MISS" (matches the X-Cache header value). */
record CacheResult(
        boolean                hit,
        String                 source,
        Modality               modality,     // null on MISS
        double                 similarity,   // 1.0 for L1; cosine score for L2; NaN on MISS
        ChatCompletionResponse response) {    // null on MISS
    static CacheResult miss() { return new CacheResult(false, "MISS", null, Double.NaN, null); }
}
```

`ChatCompletionResponse` (the cached value) is
`record(String id, String object, long created, String model, List<ChatChoice> choices, Usage usage)`
— stored and replayed verbatim on a hit.

---

## 3. Cache key design

### 3.1 Canonicalisation (before hashing or embedding)

A request must be reduced to a **canonical form** so that semantically-irrelevant variations don't
cause false misses.

> **Grounding note (current DTO).** `ChatCompletionRequest` today is
> `record(String model, List<ChatMessage> messages, Integer maxTokens, Double temperature, Boolean stream)`.
> There is **no** `top_p`, `seed`, `tools`, `response_format`, `user`, or `stream_options` field.
> The v0.1 canonical key is therefore exactly **`model + messages + temperature`**,
> excluding `stream` (a transport flag — a streamed and a non-streamed call to the same prompt share
> a cache entry; see E1) **and `max_tokens`** (a ceiling, not part of the answer's identity — enforced
> by the finish-reason-aware servability check in §3.2b instead of the key). The struck-through fields
> below are **future** key inputs, added only when the DTO grows them; the `ContentPart`/canonical-form
> plumbing is designed so adding a field is a one-line change.

Canonicalisation rules:

- Trim and collapse internal whitespace in text parts.
- Exclude `stream` (transport-only) and any request-id / correlation headers.
- Exclude `max_tokens` from the key — it is a response *ceiling*, not part of the question's identity;
  reuse across caps is gated by the finish-reason-aware servability check (§3.2b).
- **Keep** the fields that change the output and exist today: `model` (or resolved model family —
  see 3.3), `messages` (role + content, in order), `temperature`.
- **L1 vs L2 use different views of `messages`.** L1 (exact) keys on the **whole conversation**. L2
  (semantic) **embeds only the latest user turn** and pins the prior turns + system prompt in the scope
  hash instead (§3.4) — embedding the full history makes long multi-turn chats collide at cosine ≥
  threshold (a false hit that worsens with conversation length). This is GPTCache's `last_content`
  best practice combined with our scoped-key partition.
- **Future inputs (not in the DTO yet):** ~~`top_p`~~, ~~`seed`~~, ~~`tools` / `tool_choice`~~,
  ~~`response_format`~~. Fold each into the canonical key when added.
- Normalise message roles and ordering exactly as sent (order is semantically meaningful).
- **Alias note:** the key is built from the request as the cache sees it. The cache wraps
  `router.complete()`, and `ModelRouter` resolves model aliases *inside* `complete()` — so the cache
  keys on the **client-sent** model string, before alias resolution. Two aliases of the same model
  therefore key separately at v0.1 (acceptable; revisit if it costs hit rate).

### 3.2 Tenant scoping (invariant #2)

Every key — L1 and every L2 namespace — is prefixed with `tenantId`:

```
L1 (Caffeine):  sha256( tenantId | version | modelKey | temperature | full-conversation )
L2 (Redis):     {tenantId}:sem:{modality}:{sha256(version|model|temperature|system|prior-turns|embedder-id)}  → indexEntryId
                (the embedded vector is the LATEST user turn only — see §3.1 / §3.4)
```

> **Embedding-drift guard (A-10).** The L2 scope includes the embedder identity (`ContentEmbedder.id()`
> + dimension via `SemanticCache.embedderFingerprint()`). Swapping or upgrading the embedder changes
> the scope, so old vectors become unreachable instead of being matched against new, incompatible query
> vectors — the most-cited semantic-cache production failure. L1 is unaffected (it never embeds).

Before auth (Weeks 1–3) `tenantId` is a fixed placeholder (`"_anon"`); after Week 4 it is the real
tenant. The prefix is **never** optional. A cross-tenant test is part of the Week 1 done-means.

### 3.2b `max_tokens` servability (finish-reason-aware reuse)

`max_tokens` is deliberately **absent from both keys** above. It is a response *ceiling*, not part of
the question's identity — folding it into the key would needlessly fragment the cache (every distinct
cap a client picks becomes a separate miss). Instead, after a key/namespace hit, `CacheService`
applies a **servability gate** (`servableForMaxTokens`) before returning the entry:

| cached answer | rule | example |
|---|---|---|
| **complete** (`finish_reason != "length"`) | serve if `requestMax >= completionTokens` (or no cap requested) | "Paris." stored at cap 256 serves a cap-4096 ask; not a cap-3 ask |
| **truncated** (`finish_reason == "length"`) | serve **only** if `requestMax == completionTokens` | a 100-token cut answer serves another cap-100 ask, but a cap-500 ask recomputes the full answer |
| **token counts absent** (e.g. Ollama, no `usage`) | reuse only a **complete** answer; never a truncated one | conservative fallback |

This applies to both L1 and L2 hits, so a complete short answer is reusable across larger caps while a
half-finished answer is never served to a caller who asked for more room. Covered by
`ServableForMaxTokensTest` + `CacheServiceTest`.

### 3.3 Model identity: exact model vs family

Caching decision: do `gpt-4o-2024-08-06` and `gpt-4o` share a cache entry?

- **L1 (exact):** key on the **exact** model string the client sent. Safe, predictable.
- **L2 (semantic):** key the namespace on the **routing family** (e.g. `gpt-4o`) so a paraphrase to
  the same family can hit. Configurable via `pointsman.cache.model-key: exact | family`. Default `exact`
  for v0.1 (conservative); `family` is an opt-in once you trust your replay metrics.

### 3.4 Temperature gate / mode (critical)

If `temperature > 0`, two calls are *supposed* to differ — reusing a cached one returns a stale
sample and silently reduces output diversity. But always bypassing the cache throws away real savings
on the (common) identical-retry case. How aggressively to cache `temperature > 0` is therefore a
**selectable mode** (`pointsman.cache.temperature-mode`), resolved by `TemperatureCachePolicy` and
implemented as `TemperatureMode`. The three points on the trade-off — and how LiteLLM and GPTCache
each sit on it — are documented in `docs/project/research/semantic-cache-audit.md`.

> **Grounding note.** The DTO has no `seed` field today, so the gate can only read `temperature`.
> When `seed` is added, treat "`seed` present" the same as `temperature == 0`.

In every mode, `temperature == 0` / `null` (absent ⇒ deterministic default) is fully cacheable, and
the exact (L1) layer always serves byte-identical retries. The mode only governs `temperature > 0`:

| Mode | L2 (paraphrase) at `temp>0` | Single-flight coalesces `temp>0` | Read-skip |
|------|-----------------------------|----------------------------------|-----------|
| `exact-only` *(default)* | disabled | no | no |
| `full` | enabled (LiteLLM-style) | yes | no |
| `probabilistic` | enabled | no (preserve per-call variety) | **yes** — `P = 1/(1+e^(1/t))` (GPTCache) |

- **Backward compat:** when `temperature-mode` is unset, the default is derived from the legacy
  `pointsman.cache.allow-nondeterministic-semantic` flag (`true ⇒ full`, else `exact-only`).
- **Runtime + per-request:** the global mode is read live from the `Environment`
  (`POST /actuator/env`), and a request can override it with the `X-Cache-Temperature-Mode` header.
- **Hard bypass** is still `X-Cache-Control: no-store | no-cache` (independent of the mode).
- **`probabilistic` skip math:** `softmax([0,1]/t)` over `[skip, keep]` ⇒ `P(skip) = 1/(1+e^(1/t))`,
  clamped to `0` at `t ≤ 0` and `1` at `t ≥ 2`; ~0.22 at 0.8, ~0.27 at 1.0. A skipped read counts as a
  miss and emits `gateway.cache.temperature_skips`. The write path still populates the cache, so it
  stays warm for the non-skipped fraction.

### 3.5 Context mode (multi-turn conversations)

For a request carrying history (`[system, user, assistant, user, …]`), *what* L2 embeds and *how* prior
turns scope the match is a selectable mode (`pointsman.cache.context-mode`), resolved by
`ContextCachePolicy` and applied by `ContextResolver`. Embedding the whole history makes long
conversations collide at cosine ≥ threshold (each appended turn barely moves the vector → false hit);
embedding only the last turn loses the context that disambiguates it. The modes span that trade-off:

| Mode | Embedded | Prior-context scope | Memory | Latency | Fuzzy multi-turn |
|------|----------|---------------------|--------|---------|------------------|
| `exact-prefix` *(default)* | latest user turn | exact prior turns | 0 | ~0 | no (byte-identical history) |
| `last-turn` | latest user turn | none | 0 | ~0 | n/a (ignores context) |
| `recent-window` | latest user turn | last *N* turns (`context.recent-window-turns`) | 0 | ~0 | partial |
| `summarize` | model summary of whole conversation | none | ~1.6 GB¹ | +0.5–2 s¹ | yes |
| `selective` | model-compressed conversation | none | ~1–2 GB¹ | +0.1–0.5 s¹ | yes |

¹ In the **policy-service**, not the gateway JVM. `summarize` = GPTCache `SummarizationContextProcess`
(`facebook/bart-large-cnn`); `selective` = LLMLingua-2 (the maintained, pydantic-v2-compatible successor
to GPTCache's abandoned `selective_context`). Install with `uv sync --extra context`.

Mechanics & guarantees:
- **Per-request + runtime:** global default is live from the `Environment` (`POST /actuator/env`); a
  request overrides with `X-Cache-Context-Mode`. Read and write resolve identically so the stored and
  queried vectors share a basis.
- **Single-turn skips the model:** with no prior turns there's nothing to condense → embed the only
  turn (no policy call), so the latency cost lands only on genuine multi-turn traffic.
- **Fail-open:** if the policy-service is slow/down/missing the `context` extra, model-backed modes
  fall back to `exact-prefix` (emit `gateway.cache.context_fallback`) — hit-rate drops, correctness
  holds (invariant #1). Successful condensations emit `gateway.cache.context_processed`.
- **False-positive caveat:** `summarize`/`selective` drop the exact prior-turn scope, so a summary can
  collide across different contexts. Pair them with `verification: lexical` (§16.3) when enabling.

---

## 4. End-to-end flow

### 4.1 Read path (request arrives)

```
1. CacheService.lookup(request, tenantId):
   a. If header X-Cache-Control: no-cache  → skip read, go straight to provider (still write after).
   b. If header X-Cache-Control: no-store  → skip read AND write (bypass cache entirely).
   c. Determinism gate (§3.4): decide {L1 only | L1+L2 | bypass}.
   d. ContentExtractor → List<ContentPart>.

2. L1 ExactMatchCache:
   - composite fingerprint = sha256( tenantId | modelKey | concat(part.fingerprint()) )
   - Caffeine.getIfPresent(fp)
   - HIT  → CacheResult(hit, source=L1, similarity=1.0) → return (record metric, ~0.1ms)
   - MISS → continue

3. L2 SemanticCache (if enabled by determinism gate):
   - For each part: embed → KNN query in {tenantId}:sem:{part.namespace()} (topK=1, threshold).
   - Single-part request: that part's top hit ≥ threshold → HIT.
   - Multi-part request: see §6 (gate vs joint).
   - HIT  → CacheResult(hit, source=L2, similarity=score) → return (record metric, ~2–5ms)
   - MISS → continue

4. Total miss → ModelRouter selects provider → provider returns response.

5. Write-through (§4.2).
```

### 4.2 Write path (after provider response)

```
6. CacheService.store(request, response, tenantId):
   a. If X-Cache-Control: no-store → do nothing.
   b. If response is an error / non-2xx / empty → do NOT cache (never cache failures).
   c. If determinism gate said "bypass" → skip.
   d. Apply min-length guard (§7): if every text part < min chars → skip L2 (keep L1).
   e. L1: Caffeine.put(compositeFingerprint, response)  (TTL 15 min).
   f. L2: for each part → store (embedding, responseId) in {tenantId}:sem:{namespace} (TTL 24h
         or short-TTL per §8 heuristics). All parts of one request point to the SAME responseId.
```

### 4.3 Sequence (single-part text, happy path)

```
Client → Gateway:  POST /v1/chat/completions {"What is Java?"}
Gateway: L1 miss → L2 miss → ModelRouter → OpenAI → "Java is a language…"
Gateway → L2.store(embed("What is Java?"), respId);  L1.put(fp, resp)
Gateway → Client:  200 + response   (X-Cache: MISS)

Client → Gateway:  POST  {"What is Java?"}                  (identical)
Gateway: L1 HIT
Gateway → Client:  200 + response   (X-Cache: HIT-L1, ~0.1ms)

Client → Gateway:  POST  {"Can you explain what Java is?"}  (paraphrase)
Gateway: L1 miss → L2 cosine 0.94 ≥ 0.92 HIT
Gateway → Client:  200 + response   (X-Cache: HIT-L2, similarity=0.94)
```

### 4.4 Integration seam (exact wiring into existing code)

The cache wraps the **non-streaming path** of `ChatCompletionsController.chatCompletions(...)`,
around the existing `router.complete(request)` call. No change to `ModelRouter`'s internals.

**Where today's sync path is:**

```java
// ChatCompletionsController.chatCompletions(...) — current sync branch
log.debug("sync request model={}", request.model());
long start = System.currentTimeMillis();
ChatCompletionResponse response = router.complete(request);     // ← wrap THIS
auditLogger.logResponse(request, response, System.currentTimeMillis() - start);
return response;
```

**After cache integration:**

```java
// tenantId comes from MDC / RequestCorrelationFilter; "_anon" until Week 4 auth.
String tenantId = resolveTenantId();

CacheResult cached = cacheService.lookup(request, tenantId);     // L1 → L2, fail-open
if (cached.hit()) {
    servletResponse.setHeader("X-Cache", cached.source());       // HIT-L1 | HIT-L2
    if (cached.source().equals("HIT-L2"))
        servletResponse.setHeader("X-Cache-Similarity", fmt(cached.similarity()));
    auditLogger.logResponse(request, cached.response(), 0);
    return cached.response();
}

long start = System.currentTimeMillis();
ChatCompletionResponse response = router.complete(request);
long elapsed = System.currentTimeMillis() - start;

cacheService.store(request, response, tenantId);                 // write-through, fail-open
servletResponse.setHeader("X-Cache", "MISS");
auditLogger.logResponse(request, response, elapsed);
return response;
```

**Seam decisions:**

- **Controller, not `ModelRouter`.** `lookup`/`store` sit in the controller so the cache short-circuits
  *before* the router's alias-resolution + circuit-breaker + retry machinery. A hit must not consume a
  circuit-breaker permit or a retry budget. (Consequence: the cache keys on the **client-sent** model,
  pre-alias — see §3.1.)
- **`CacheService` is a new `@Service`** injected into the controller's constructor alongside the
  existing `ModelRouter router, ObjectMapper objectMapper, ProviderCallLogger auditLogger`.
- **Streaming path (v0.1): no cache.** The streaming branch (`buildSseEmitter`) is left untouched in
  Week 1. Streaming read-replay + write-buffering (E1) lands in Week 2 — it needs server-side chunk
  assembly that the sync path doesn't.
- **Fail-open is mandatory at the seam:** `lookup` returning a miss (or `store` throwing) must never
  prevent the `router.complete(request)` call. Both methods swallow their own exceptions and emit
  `gateway.cache.*_errors` metrics; the controller treats any cache fault as a plain miss.

---

## 5. Text caching (v0.1 implementation detail)

| Concern | Choice |
|---|---|
| L1 store | Caffeine, `maximumSize=10_000`, `expireAfterWrite=15m`, `recordStats()` |
| L1 key | `SHA-256(tenantId \| exactModel \| canonicalText)` |
| L2 store | Redis Stack vector index, HNSW (FLAT acceptable in dev) |
| Embedder | `all-MiniLM-L6-v2` via ONNX Runtime, 384-dim; OpenAI `text-embedding-3-small` (512-dim) fallback |
| Similarity | Cosine; threshold `0.92` default |
| L2 key | `{tenantId}:sem:text:{ulid}` |
| L2 TTL | 24h default; 5 min for time-sensitive (§8) |
| Min length | 20 chars before L2 is attempted (§7) |
| Warn band | log hits in `(0.85, 0.92]` for offline false-positive review |

**Embedding model note:** MiniLM caps at 256 tokens. Long prompts must be truncated for the
*embedding* (the full prompt is still sent to the provider on a miss). Truncate from the **end**
of the most recent user message (the part most predictive of the answer), configurable.

---

## 6. Multimodal design (v0.2+)

### 6.1 The two hard problems

**Problem A — embedding spaces don't mix.** A 384-d text vector and a 512-d CLIP image vector are
incomparable. → **Per-modality namespaces**, each its own index, dimension, and threshold.

**Problem B — mixed-modality requests** (text + image in one message). Two matching strategies:

| Mode | How | Pros | Cons | Version |
|---|---|---|---|---|
| **gate** (decompose) | Embed each part in its own namespace; require **all** parts to match above their own threshold **and** resolve to the same `responseId` | Reuses per-modality embedders; explainable; no new model | Stricter — needs every part near-matched | v0.2 default |
| **joint** | One multimodal encoder (CLIP text+image, or Gemini for all) → one vector, one index, one threshold | Simplest matching; cross-modal semantics | Needs a true multimodal model (heavy local CLIP or paid API call) | v0.3 |

`pointsman.cache.multimodal-match: gate | joint`.

### 6.2 Per-modality technique table

| Modality | L1 exact fingerprint | L2 embedder | Threshold | Notes |
|---|---|---|---|---|
| **Text** | SHA-256(normalised text) | MiniLM-L6-v2 (384) | 0.92 | v0.1 |
| **Image** | SHA-256(bytes) **+ perceptual hash (pHash)** | CLIP ViT-B/32 (512) | ~0.95 | pHash catches resize/recompress for free before CLIP runs (layered cascade) |
| **Audio (speech)** | SHA-256(bytes) | Whisper transcript → **reuse TextEmbedder** | 0.90 | Cheapest path; folds into the text pipeline |
| **Audio (non-speech)** | SHA-256(bytes) | CLAP (512) | 0.90 | Only if you must match music/sound, not words |
| **Document** | SHA-256(extracted text) | extract → chunk → TextEmbedder | 0.92 | PDF/docx → text, then it *is* text caching |

**Key simplification:** speech-audio and documents collapse into the text pipeline
(transcribe / extract → MiniLM). The only genuinely new embedding space you ever add is **CLIP for
images**. That is the entire marginal cost of multimodal caching.

### 6.3 Layered image cascade (cheap → expensive)

```
1. byte hash      → exact same file?        (L1, ~0µs)        hit → return
2. perceptual hash→ resized/recompressed?   (~0.1ms)          hit → return
3. CLIP embedding → semantically same image?(~10–50ms+)       ≥ threshold → return
                                                              else → miss
```
Run each layer only on the previous layer's miss. Most real image repeats are caught by layers 1–2,
so the expensive CLIP embed fires rarely.

---

## 7. Edge cases

| # | Edge case | Handling |
|---|---|---|
| E1 | **Streaming (SSE) responses** | **Week 2** (the v0.1 Week-1 seam wraps the sync path only — see §4.4). Plan: buffer the full assembled completion server-side as `ChatChunk`s stream; cache the *assembled* `ChatCompletionResponse` keyed normally (the `stream` flag is excluded from the key, so a streamed write can serve a later non-streamed read and vice-versa). On a streaming-request hit, **replay** as SSE (chunk it back out) so the client still gets a stream. Never cache a partial/aborted stream. |
| E2 | **`temperature > 0`** | Determinism gate (§3.4): L1 only by default; L2 opt-in. Document loudly — caching nondeterministic outputs reduces diversity. |
| E3 | **Tool / function calls** *(future — no `tools` field in the DTO yet)* | Do **not** semantic-cache by default — the tool result depends on external state. Allow exact L1 only if `tools` are identical and `tool_choice` is deterministic. Config flag, default off. Inert until the DTO grows `tools`. |
| E4 | **`response_format: json_schema`** *(future — no `response_format` field yet)* | When added, include the schema in the canonical key; a different schema is a different request. |
| E5 | **System-prompt variance** | The system message is part of the canonical key. A changed system prompt correctly misses (it changes behaviour). |
| E6 | **Very short / ambiguous prompts** | Min-length guard: skip L2 below `pointsman.cache.min-prompt-chars` (default 20). "ok", "yes", "hi" must not collide semantically. |
| E7 | **Huge base64 payloads (image/audio)** | Never store raw bytes in the cache *value* or logs (satisfies log-redaction invariant). Store a content hash/reference; embeddings + responseId only. |
| E8 | **Embedding model failure / timeout** | Fail **open**: skip L2, proceed to provider. A cache is never on the critical path for correctness. Emit `gateway.cache.embed_errors`. |
| E9 | **Redis down** | Fail open: L1 still serves; L2 lookups short-circuit to miss. Circuit-breaker the Redis client so a dead Redis doesn't add latency. |
| E10 | **Threshold boundary false positive** | Warn band `(warn, threshold]` logged for offline review; min-length guard; per-modality thresholds. Tune from the similarity histogram (Week 2). |
| E11 | **Cache stampede** (N identical misses concurrently) | Optional single-flight: in-process per-key lock so only one of N concurrent identical misses calls the provider; the rest await and share the result. v0.2 enhancement. |
| E12 | **TTL expiry mid-traffic** | Expected; expiry → miss → recompute → re-store. No special handling. |
| E13 | **Invalidation** | `DELETE /v1/admin/cache?tenant=X` flushes that tenant's L1 entries and L2 namespaces. Scoped — never global by accident. |
| E14 | **Model upgrade changes outputs** | Cache keyed on model (or family). Bump `pointsman.cache.version` salt to invalidate everything on a deliberate behaviour change. |
| E15 | **PII in cached responses** | Cache inherits the same tenant boundary as live traffic; tenant-scoped keys mean no cross-tenant leakage. No extra exposure beyond the provider response itself. |
| E16 | **Per-request opt-out** | `X-Cache-Control: no-cache` (don't read, do write) and `no-store` (don't read or write). |
| E17 | **Mixed-modality partial hit** | In `gate` mode, if text matches but image doesn't → **miss** (all parts required). Never serve a response whose image part wasn't matched. |
| E18 | **Non-2xx / empty responses** | Never cached. Only successful, non-empty completions are stored. |

---

## 8. TTL strategy (Week 2)

| Query class | Detection | TTL |
|---|---|---|
| Time-sensitive | Heuristics: `today`, `current`, `now`, `latest`, date/price patterns | 5 min |
| Stable factual | Default | 24 h |
| Per-tenant override | `pointsman.cache.ttl.<tenant>` | configurable |

Short-TTL detection is a cheap regex pre-pass on the canonical text. False "stable" classification is
the dangerous direction (serving stale time-sensitive answers), so the heuristic errs toward short.

---

## 9. Best practices

1. **Fail open, always.** Any cache error (embed, Redis, serialization) → proceed to the provider.
   The cache improves cost/latency; it must never affect correctness or availability.
2. **Cache only successes.** Never store errors, timeouts, or empty completions.
3. **Tenant prefix is non-negotiable** on every key and every namespace.
4. **Determinism gate before L2.** Don't semantic-cache `temperature > 0` without a `seed`.
5. **Layered cascade per modality** — cheap exact/hash check before expensive embedding.
6. **Min-length guard** to kill short-prompt false positives.
7. **Warn band logging** to build a labelled set for threshold tuning instead of guessing.
8. **Never log or store raw payloads** (text prompts redacted; image/audio bytes referenced by hash).
9. **Hot-reload thresholds** via `@RefreshScope` + `/actuator/refresh` — tune without redeploy.
10. **Replay streams as streams** — a cached hit for a streaming request should still SSE.
11. **Salt the key with a cache version** so a deliberate behaviour change can wipe everything.
12. **Measure hit rate per source and per modality** — L1 vs L2 split tells you whether the embedding
    model and threshold are pulling their weight.

---

## 10. Trade-offs

| Decision | Lower | Higher | Our default |
|---|---|---|---|
| **Similarity threshold** | More hits, more false positives (wrong answers) | Fewer hits, safer | 0.92 text / 0.95 image |
| **L1 max size** | Less memory, more eviction/misses | More memory, more hits | 10,000 entries |
| **L1 TTL** | Fresher, lower hit rate | Staler, higher hit rate | 15 min |
| **L2 TTL** | Fresher, more recompute cost | Staler, more savings | 24 h (5 min time-sensitive) |
| **Model key: exact vs family** | exact = safe, fewer L2 hits | family = more hits, mild risk of cross-variant answers | exact (v0.1) |
| **Match mode: gate vs joint** | gate = simple/explainable, stricter | joint = flexible cross-modal, needs multimodal model + maybe paid call | gate (v0.2) |
| **Embedder: local vs API** | local (MiniLM/CLIP ONNX) = free, private, CPU-bound | API (OpenAI/Gemini) = better quality, costs money + adds a network hop | local default, API fallback |
| **Populate: sync vs async** | sync = next request hits sooner | async = lower miss-path latency, brief window of repeated misses | sync write-through (v0.1) |
| **Single-flight stampede guard** | off = simpler | on = no thundering herd, adds lock complexity | off (v0.1), on (v0.2) |

**The cardinal trade-off** is the threshold: every point you lower it trades correctness risk
(serving a subtly-wrong cached answer) for cost savings. Treat false positives as the expensive
failure and tune conservatively from the warn-band data, not by intuition.

---

## 11. Configuration reference

```yaml
pointsman:
  cache:
    enabled: true
    model-key: exact                 # exact | family
    multimodal-match: gate           # gate | joint
    version: v1                      # salt; bump to invalidate everything
    min-prompt-chars: 20
    allow-nondeterministic-semantic: false
    l1:
      max-size: 10000
      ttl-minutes: 15
    l2:
      ttl-hours: 24
      warn-threshold: 0.85           # log hits in (warn, threshold] for review
    modalities:
      text:     { enabled: true,  threshold: 0.92, embedder: minilm-l6-v2 }
      image:    { enabled: false, threshold: 0.95, embedder: clip-vit-b32, phash: true }
      audio:    { enabled: false, threshold: 0.90, embedder: whisper-then-text }
      document: { enabled: false, threshold: 0.92, embedder: extract-then-text }
    ttl-heuristics:
      time-sensitive-minutes: 5
      patterns: ["today", "current", "now", "latest"]
```

### `CacheProperties` (mirrors `RoutingProperties`'s record style)

Follows the existing `@ConfigurationProperties(prefix = "pointsman.routing")` record convention: a top-level
record with nested records and a compact constructor that applies defaults so a partial YAML (or none)
still binds.

```java
@ConfigurationProperties(prefix = "pointsman.cache")
public record CacheProperties(
        boolean        enabled,
        String         modelKey,                       // "exact" | "family"
        String         multimodalMatch,                // "gate"  | "joint"
        String         version,                        // key salt
        int            minPromptChars,
        boolean        allowNondeterministicSemantic,
        L1             l1,
        L2             l2,
        Map<String, Modality> modalities,              // "text" → {enabled, threshold, embedder, ...}
        TtlHeuristics  ttlHeuristics) {

    public CacheProperties {
        if (modelKey == null)        modelKey        = "exact";
        if (multimodalMatch == null) multimodalMatch = "gate";
        if (version == null)         version         = "v1";
        if (minPromptChars <= 0)     minPromptChars  = 20;
        if (l1 == null)              l1              = new L1(10_000, 15);
        if (l2 == null)              l2              = new L2(24, 0.85);
        if (modalities == null)      modalities      = Map.of();
        if (ttlHeuristics == null)   ttlHeuristics   = new TtlHeuristics(5, List.of());
    }

    public record L1(int maxSize, int ttlMinutes) {}
    public record L2(int ttlHours, double warnThreshold) {}
    public record Modality(boolean enabled, double threshold, String embedder, boolean phash) {}
    public record TtlHeuristics(int timeSensitiveMinutes, List<String> patterns) {}
}
```

> ⚠️ **As-built correction:** `CacheProperties` is a constructor-bound `record`, which Spring Cloud
> cannot `@RefreshScope`-proxy. The shipped design instead reads the threshold from the **live
> `Environment`** (`CacheThresholds`), so `POST /actuator/env` + `POST /actuator/refresh` still retune
> it with no restart. The actual config record also drops `multimodalMatch`/`ttlHeuristics` (above) and
> adds `vector-backend`, `embedder`, `verification`, `refresh-on-hit`, `model-ttl-hours`,
> `redis-maxmemory(-policy)`. See **§16.1 / §16.6**.

---

## 12. Metrics & observability

| Metric | Type | Use |
|---|---|---|
| `gateway.cache.requests{modality}` | Counter | Denominator for hit rate |
| `gateway.cache.hits{source=L1\|L2, modality}` | Counter | Hit rate by tier and modality |
| `gateway.cache.misses{modality}` | Counter | |
| `gateway.cache.similarity_score{modality}` | DistributionSummary | Threshold tuning histogram |
| `gateway.cache.cost_saved_usd` | Counter | Dashboard headline number |
| `gateway.cache.embed_errors` / `gateway.cache.redis_errors` | Counter | Fail-open visibility |
| `gateway.cache.warn_band_hits{modality}` | Counter | False-positive review queue |

Response headers (debugging + client trust): `X-Cache: HIT-L1 | HIT-L2 | MISS`,
`X-Cache-Similarity: 0.94` (on L2 hits).

Week 2 Grafana panel: hit rate %, L1 vs L2 split, cost saved $/h, similarity histogram, top-10
anonymised prompt prefixes.

---

## 13. Security & invariants

1. **Tenant isolation** (build-plan invariant #2): every L1 key and L2 namespace is `tenantId`-prefixed.
   A dedicated cross-tenant test ships in Week 1 and is re-run whenever cache code changes.
2. **No raw payloads in logs or cache values.** Text redacted; image/audio referenced by hash.
3. **Fail open.** Cache faults never break or slow the request path (Redis circuit-broken).
4. **Only successful responses cached.**
5. **Cache version salt** allows a clean global invalidation on deliberate behaviour changes.

---

## 14. Implementation phasing

| Phase | Ships | Notes |
|---|---|---|
| **v0.1 — Week 1** | Text L1+L2 end-to-end **through the modality seams** on the **sync path only** (§4.4); per-modality namespace keys; determinism gate (temperature-only); min-length guard; fail-open; cross-tenant test | Seams cost ~1–2h over a text-hardcoded version and save a full rewrite later |
| **v0.1 — Week 2** | Streaming cache (E1 buffer + SSE replay), TTL strategy, warn-band logging, invalidation API, `@RefreshScope` hot-reload, Grafana panel, single-flight (optional) | Milestone M1: hit rate ≥ 30% on a 100-query replay corpus |
| **v0.2** | `ImageEmbedder` (CLIP-ONNX) + `ImageFingerprinter` (pHash); `AudioEmbedder` (Whisper→text); `DocumentEmbedder` (extract→text). No `CacheService` change. | Additive classes only |
| **v0.3** | `joint` multimodal mode (single CLIP/Gemini vector per request) | Opt-in via one config line |

---

## 15. Open questions (decide before/while building)

1. **Streaming cache replay chunking** — replay cached SSE as one chunk, or re-chunk to mimic token
   pacing? (Lean: single chunk for v0.1; pacing is cosmetic.)
2. **Family-key rollout** — when do replay metrics justify flipping `model-key: family`?
3. **Cross-request embedding reuse** — cache the *query embedding* itself (keyed by text hash) so a
   repeated paraphrase doesn't re-embed? Small win; defer.
4. **Negative cache** — should we briefly cache "no good cache hit" to skip L2 for known-unique
   prompts? Probably not worth the complexity at v0.1.

---

## 16. As-built configuration, tuning & operations (v0.1 / M1)

> **Authoritative for what actually shipped.** Where sections 1–15 differ (the keyword-heuristic TTL
> in §8; the `multimodalMatch` / `ttlHeuristics` fields and the `@RefreshScope` claim in §11; the
> `cost_saved_usd` metric in §12), this section wins.

### 16.1 Configuration (matches `application.yml` / `CacheProperties`)

```yaml
pointsman:
  cache:
    enabled: true
    vector-backend: memory          # memory (InMemoryVectorIndex) | redis (RediSearch HNSW, shared)
    embedder: hashing               # hashing (lexical, dep-free) | minilm (all-MiniLM-L6-v2 ONNX, semantic)
    verification: none              # none | lexical  (post-cosine false-positive guard)
    verification-min-overlap: 0.4   # Jaccard floor for lexical mode
    refresh-on-hit: true            # sliding TTL: a hit re-extends the entry's life
    model-key: exact
    version: v1                     # key salt; bump to invalidate everything
    min-prompt-chars: 20
    allow-nondeterministic-semantic: false
    redis-maxmemory: ""             # e.g. 512mb (redis backend only)
    redis-maxmemory-policy: ""      # e.g. volatile-lru | allkeys-lfu
    model-ttl-hours: {}             # per-model L2 TTL override, e.g. { gpt-4o: 1, claude-haiku-4-5: 48 }
    l1: { max-size: 10000, ttl-minutes: 15 }
    l2: { ttl-hours: 24, warn-threshold: 0.85 }
    modalities:
      text: { enabled: true, threshold: 0.92 }
```

The response **body** store follows `vector-backend` (memory → Caffeine, redis → Redis key
`pointsmancache:resp:{id}`), so an L2 hit written by one instance is serveable by another (multi-instance
correctness).

### 16.2 Threshold tuning guide

- Start at **0.92** (text). Lower → more hits + more false positives; raise → fewer hits, safer.
- Tune from **data, not intuition**: the warn band `(warn-threshold, threshold]` and the full
  distribution are metered as `gateway_cache_similarity_score`; inspect it before moving the line.
- **Retune live, no restart**:
  `curl -X POST :8080/actuator/env -d '{"name":"pointsman.cache.modalities.text.threshold","value":"0.95"}'`
  (read from the live Environment by `CacheThresholds`; see 16.6).
- With `embedder: minilm`, pair a higher threshold with `verification: lexical` (16.3) to catch
  semantic over-generalisations.

### 16.3 False-positive prevention (defence in depth)

1. **Contract-scope partition** — the L2 namespace is
   `{tenant}:sem:{modality}:{sha256(version|model|temperature|system-prompt|prior-conversation)}`. A
   different system prompt / model / temperature / prior conversation is a *different bucket* → a
   structural miss, never a stale-contract answer. (`max_tokens` is intentionally **not** a partition
   dimension — it's a ceiling enforced by the finish-reason-aware servability gate, §3.2b, so a
   complete short answer can serve a larger-cap request instead of fragmenting the cache.)
2. **Latest-turn embedding** — only the final user turn is embedded (§3.1), so a multi-turn follow-up
   can't false-hit an earlier turn just because their histories overlap, and same-final-words /
   different-context requests stay in separate buckets via the prior-conversation scope above.
3. **Cosine threshold** (0.92) — the primary recall/precision dial.
4. **Lexical verification** (`verification: lexical`) — requires a Jaccard word-overlap floor between
   the query and the cached question; rejects embedding-close-but-different prompts.
5. **Min-length guard** (`min-prompt-chars`) — skips L2 for trivially short prompts (applied to the
   latest user turn, so a short follow-up like "why?" correctly skips L2).
6. **Determinism gate** — L2 is skipped for `temperature > 0` (unless `allow-nondeterministic-semantic`).

The benchmark (16.7) asserts **100% precision**, so the hit rate can't be gamed by loosening the threshold.

### 16.4 TTL strategy (as-built)

- **Base TTL** — L1 `ttl-minutes` (15), L2 `ttl-hours` (24), applied as per-key expiry on every backend.
- **Per-model TTL** — `model-ttl-hours` overrides L2 per model (volatile short, stable long). This is
  the realised, more-general form of §8's intent; the §8 keyword heuristic ("today"/"now" → 5 min) was
  **not** built.
- **Refresh-on-hit (sliding TTL)** — a hit re-extends the matched entry's life, so hot questions stay
  warm and one-offs age out. Bounded by **`max-age-hours`** (default 168 = 7 days): the slide is capped
  so an entry can't live past `first-write + max-age` — at the cap it serves one last hit then expires
  and is recomputed (`SemanticCache.capRefresh`). Set `0` for unbounded sliding.

### 16.5 Eviction

- **In-process** (L1 + Caffeine body store) — Window-TinyLFU bounded by `l1.max-size` + TTL.
- **Redis** — per-key TTL always; optional memory-pressure eviction via `redis-maxmemory` +
  `redis-maxmemory-policy` (`volatile-lru` evicts only TTL'd cache keys; `allkeys-lfu` for a hot set),
  applied best-effort via `CONFIG SET` at startup. Default leaves the server's policy untouched (TTL-only).

### 16.6 Operations

- **Threshold hot-reload** — `CacheThresholds` reads the live `Environment` (Spring Cloud Context).
  `POST /actuator/env` to set a value, `POST /actuator/refresh` to reload from sources. Secure /
  network-restrict these endpoints before production.
- **Invalidation** — `DELETE /internal/cache` (flush all) and `DELETE /internal/cache?tenant={id}`
  (flush a tenant's L2; L1 is flushed wholesale as it isn't tenant-filterable). Or bump `version` for a
  logical wipe. Restrict `/internal/**` before production.

### 16.7 Metrics, dashboard & benchmark

- **Prometheus** (`/actuator/prometheus`): `gateway_cache_requests_total`,
  `gateway_cache_hits_total{source="HIT-L1"|"HIT-L2"}`, `gateway_cache_misses_total`,
  `gateway_cache_similarity_score` (`_sum`/`_count`/`_max`), `gateway_cache_errors_total{stage}`,
  `gateway_cache_warn_band_hits_total`, and savings `gateway_cache_tokens_saved_total{kind}` +
  `gateway_cache_requests_saved_total`. *(No `cost_saved_usd` — that needs a pricing table; tokens
  saved is the honest signal.)*
- **Grafana** — auto-provisioned "Semantic Cache" dashboard (`docker/grafana/provisioning/`): hit-rate
  gauge (30/70), L1-vs-L2 split, hits/misses rate, provider calls & tokens saved, avg L2 similarity.
- **Hit-rate benchmark (M1 gate)** — `CacheReplayBenchmarkTest` replays a documented `ReplayCorpus`
  and asserts hit rate ≥ 30% with 100% precision. Point it at your own traffic with
  `-Dpointsman.benchmark.corpus=/path` (hit-rate-only on unlabeled logs). The *real* client number is the
  live Grafana panel; the corpus is a deterministic CI regression gate.

### 16.8 Fail-open (chaos-validated)

Every cache fault is swallowed and treated as a miss / no-op — the request always reaches the
provider. The L1 Caffeine layer is in-process, so it keeps serving even when Redis is down, and the
Redis index init tolerates a down Redis at startup (degrades, logs, does not crash boot).
`CacheRedisOutageChaosTest` points the Redis backend at a closed port and asserts the gateway
constructs, fails open, and L1 still hits — honouring the per-milestone "a cache outage must never
break gateway traffic" invariant.

### 16.8b Single-flight (stampede protection)

`single-flight.enabled` (default true) coalesces concurrent **identical, deterministic** misses on the
non-streaming path: the first caller (leader) calls the provider; the rest (followers) wait on its result
instead of stampeding the upstream (`SingleFlight`, keyed by the L1 composite key). Non-deterministic
(`temperature > 0`) requests are never coalesced — each must get its own sample. Followers never hang:
past `single-flight.follower-timeout-ms` they compute themselves. Coalesced requests are metered as
`gateway_cache_coalesced_total`.

### 16.9 Streaming-response caching

`stream:true` is cached transport-agnostically (the key ignores `stream`). On a **miss** the provider
stream is forwarded to the client *and* accumulated (`StreamAccumulator`), then stored on clean
completion only. On a **hit** the stored answer is re-emitted by `StreamingCacheReplayer` as
`chat.completion.chunk` SSE events + `[DONE]` — re-shaping `message` → `delta` (dumping the raw
`chat.completion` JSON is the well-known SSE-break bug). Replay chunking is configurable —
`pointsman.cache.streaming.replay: single` (one content chunk, instant; default) or `paced` (word-by-word
with `pace-delay-ms`, cosmetic typewriter effect). A non-streamed answer serves a streamed request and
vice-versa.


---

## Tool requests use L1 only (T-2)

**A request carrying a non-empty `tools` array never touches the semantic tier**, on read or on
write. It is served from L1 or not at all.

**Why.** L2 matches on an embedding of message *content*. Two prompts can be near-identical while
offering the model completely different tools — so a similarity score above threshold says nothing
about whether the two callers offered the same options. **"Semantically similar" is not defined
over tool sets**, and inventing a definition for it inside a cache lookup is the wrong place to
make that ruling.

**Why it still works.** An agent loop repeats the *same* tool set on every turn, which is exactly
what an exact-match tier is good at. L1 carries this traffic well.

**The key.** `tools`, `tool_choice` and `parallel_tool_calls` all contribute to the exact key,
because two requests with identical messages and different tools are different requests: the
model's answer depends on what it was offered, so sharing an entry would return an answer computed
against a tool set the caller never offered. That is a correctness consequence, not an accuracy
one.

Tool definitions are canonicalised by sorting on function name before hashing — the tool set is a
set, and two callers offering the same tools in a different order should share the entry. JSON key
order *within* one schema is deliberately not canonicalised: the cost there is an extra miss, and
over-keying is safe in a way under-keying is not.

Observable as `gateway.cache.l2_skipped{reason="tools"}`.
