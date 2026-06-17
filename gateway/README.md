# Intelligent LLM Gateway - `gateway/`

Spring Boot 3.5 / Java 21 service that exposes an **OpenAI-compatible REST API** and routes requests across multiple LLM providers (OpenAI, Anthropic, Ollama) with automatic fallback, circuit breaking, and structured audit logging.

---

## Table of Contents

- [Prerequisites](#prerequisites)
- [Quick Start](#quick-start)
- [Environment Variables](#environment-variables)
- [Configuration Reference](#configuration-reference)
- [API Reference](#api-reference)
- [Provider Routing](#provider-routing)
- [Fallback Chain](#fallback-chain)
- [Guardrails](#guardrails)
- [Semantic Cache](#semantic-cache)
- [Architecture](#architecture)
- [Running Tests](#running-tests)
- [Key Design Decisions](#key-design-decisions)

---

## Prerequisites

| Tool | Version | Install |
|------|---------|---------|
| Java | 21 (LTS) | `brew install --cask temurin@21` |
| Maven | 3.9+ | bundled via `./mvnw` wrapper |
| PostgreSQL | 16 | via Docker Compose (see below) |
| Redis Stack | latest | only for the `redis` cache backend - `docker run -d -p 6379:6379 redis/redis-stack:latest` |

> **No Docker for local dev?** The default cache backends are in-process (no Redis, no model download), and the `test` profile swaps Postgres for H2 in-memory - so the full suite (~302 tests) runs Docker-free.

---

## Quick Start

> **Prerequisite - make Java 21 your default JDK.** Every `./mvnw` command below assumes `java -version` prints **21**. On macOS, set it for your shell (add to `~/.zshrc` to persist):
> ```bash
> export JAVA_HOME=$(/usr/libexec/java_home -v 21)
> ```
> (or manage versions with [`jenv`](https://www.jenv.be/) / [SDKMAN!](https://sdkman.io/)). If 21 isn't your default, prefix each command with that same `JAVA_HOME=$(/usr/libexec/java_home -v 21) ./mvnw …`.

### 1. Start infrastructure (requires Docker Desktop)

```bash
# From repo root
docker compose -f docker/docker-compose.yml up -d
```

This starts Postgres 16, Redis Stack 8, Prometheus, and Grafana.

### 2. Set required environment variables

```bash
export OPENAI_API_KEY=sk-...
export ANTHROPIC_API_KEY=sk-ant-...
# Optional - only needed if not using Docker Compose defaults
export POSTGRES_HOST=localhost
export POSTGRES_PORT=5432
export POSTGRES_DB=illg
export POSTGRES_USER=illg
export POSTGRES_PASSWORD=illg
export REDIS_HOST=localhost
export REDIS_PORT=6379
```

### 3. Run the gateway

```bash
cd gateway
./mvnw spring-boot:run
```

### 4. Verify

```bash
curl http://localhost:8080/actuator/health
# {"status":"UP"}

curl http://localhost:8080/internal/thread-info
# {"name":"...", "isVirtual":true, ...}
```

### 5. Send your first request

```bash
curl http://localhost:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d '{
    "model": "gpt-4o-mini",
    "messages": [{"role": "user", "content": "Hello!"}]
  }'
```

---

## Environment Variables

All secrets and infrastructure coordinates are supplied via environment variables - **never committed to source control**.

### Required for production

| Variable | Description | Example |
|----------|-------------|---------|
| `OPENAI_API_KEY` | OpenAI API key | `sk-proj-...` |
| `ANTHROPIC_API_KEY` | Anthropic API key | `sk-ant-api03-...` |
| `POSTGRES_PASSWORD` | Postgres password | `illg` |

### Optional (have safe defaults for local dev)

| Variable | Default | Description |
|----------|---------|-------------|
| `OPENAI_BASE_URL` | `https://api.openai.com` | Override for Azure OpenAI or a local proxy |
| `OLLAMA_BASE_URL` | `http://localhost:11434` | Ollama server URL |
| `POSTGRES_HOST` | `localhost` | Postgres hostname |
| `POSTGRES_PORT` | `5432` | Postgres port |
| `POSTGRES_DB` | `illg` | Database name |
| `POSTGRES_USER` | `illg` | Database user |
| `REDIS_HOST` | `localhost` | Redis Stack hostname |
| `REDIS_PORT` | `6379` | Redis Stack port |
| `POLICY_SERVICE_URL` | `http://localhost:8081` | Python bandit policy service URL |

### Example `.env` file (never commit this)

```bash
# gateway/.env  - source before running
OPENAI_API_KEY=sk-proj-xxxxxxxxxxxx
ANTHROPIC_API_KEY=sk-ant-api03-xxxxxxxxxxxx
POSTGRES_PASSWORD=supersecret
```

```bash
source .env && ./mvnw spring-boot:run
```

---

## Configuration Reference

Full configuration lives in `src/main/resources/application.yml`. Key sections:

### Provider fallback models

```yaml
illg:
  providers:
    openai-fallback-model: gpt-4o-mini           # used when falling back TO OpenAI
    anthropic-fallback-model: claude-haiku-4-5          # used when falling back TO Anthropic
    ollama-fallback-model: llama3.2              # used when falling back TO Ollama
```

These are the model names substituted when a fallback provider handles a request that was originally destined for a different provider.

### Policy service

```yaml
illg:
  policy:
    base-url: http://localhost:8081   # Python bandit policy service
    timeout-ms: 50                    # hard timeout - gateway never blocks on policy
```

### Resilience4j - circuit breaker

```yaml
resilience4j:
  circuitbreaker:
    instances:
      openai:                          # instance name matches provider name
        failure-rate-threshold: 50     # open circuit after 50% failures
        minimum-number-of-calls: 5     # need at least 5 calls to calculate rate
        wait-duration-in-open-state: 10s
        sliding-window-size: 10
      anthropic: { ... same ... }
      ollama: { ... same ... }
```

### Resilience4j - retry

```yaml
resilience4j:
  retry:
    instances:
      openai:
        max-attempts: 2
        wait-duration: 500ms
        exponential-backoff-multiplier: 2
        retry-exceptions:
          - java.io.IOException
          - java.util.concurrent.TimeoutException
          - org.springframework.web.reactive.function.client.WebClientRequestException
      ollama:
        wait-duration: 1s              # Ollama is local; give it slightly more time
```

### Server

```yaml
server:
  port: 8080
  tomcat:
    threads:
      max: 200   # virtual threads make this largely irrelevant but kept as a safety cap
```

---

## API Reference

### `POST /v1/chat/completions`

OpenAI-compatible chat completions endpoint.

**Request**

```json
{
  "model": "gpt-4o-mini",
  "messages": [
    {"role": "system", "content": "You are a helpful assistant."},
    {"role": "user",   "content": "Explain virtual threads in one sentence."}
  ],
  "max_tokens": 256,
  "temperature": 0.7,
  "stream": false
}
```

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `model` | string | yes | Model name - determines which provider handles the request |
| `messages` | array | yes | Conversation history; each item has `role` and `content` |
| `max_tokens` | integer | no | Maximum tokens in the response |
| `temperature` | float | no | Sampling temperature (0–2) |
| `stream` | boolean | no | `true` for SSE streaming, `false`/absent for JSON |

**Headers**

| Header | Values | Description |
|--------|--------|-------------|
| `X-Cache-Control` | `no-cache`, `no-store` | Per-request [cache](#semantic-cache) opt-out. `no-cache` forces a fresh provider call but still stores the result; `no-store` bypasses the cache entirely. |
| `X-Cache-Temperature-Mode` | `exact-only`, `full`, `probabilistic` | Per-request override of how `temperature > 0` is cached, beating the global default. See [Temperature handling](#temperature-handling). |
| `X-Cache-Context-Mode` | `exact-prefix`, `last-turn`, `recent-window`, `summarize`, `selective` | Per-request override of multi-turn context handling. See [Context handling](#context-handling-multi-turn). |

**Non-streaming response** (`"stream": false`)

```json
{
  "id": "chatcmpl-abc123",
  "object": "chat.completion",
  "created": 1717430400,
  "model": "gpt-4o-mini",
  "choices": [
    {
      "index": 0,
      "message": {"role": "assistant", "content": "Virtual threads are lightweight..."},
      "finish_reason": "stop"
    }
  ],
  "usage": {
    "prompt_tokens": 25,
    "completion_tokens": 12,
    "total_tokens": 37
  }
}
```

**Streaming response** (`"stream": true`)

Returns `Content-Type: text/event-stream`. Each `data:` line is a JSON chunk:

```
data: {"id":"chatcmpl-abc123","object":"chat.completion.chunk","created":1717430400,"model":"gpt-4o-mini","choices":[{"index":0,"delta":{"role":"assistant","content":"Virtual"},"finish_reason":null}]}

data: {"id":"chatcmpl-abc123","object":"chat.completion.chunk","created":1717430400,"model":"gpt-4o-mini","choices":[{"index":0,"delta":{"content":" threads"},"finish_reason":null}]}

data: [DONE]
```

**Error responses**

All errors return OpenAI-shaped JSON:

```json
{"error": {"message": "model must not be blank", "type": "invalid_request_error"}}
```

| HTTP status | When |
|-------------|------|
| `400` | Missing/invalid request fields (`model` blank, `messages` empty) |
| `502` | All providers exhausted or upstream returned an error |

---

### `GET /actuator/health`

Spring Boot Actuator health check.

```bash
curl http://localhost:8080/actuator/health
# {"status":"UP","components":{...}}
```

### `GET /actuator/metrics` / `GET /actuator/prometheus`

Micrometer metrics in JSON or Prometheus format.

```bash
curl http://localhost:8080/actuator/prometheus
```

### `GET /internal/thread-info`

Diagnostic endpoint - confirms virtual threads are active.

```bash
curl http://localhost:8080/internal/thread-info
# {"name":"virtual-...","isVirtual":true,"threadId":42,"state":"RUNNABLE"}
```

---

## Provider Routing

The `ModelRouter` selects a provider based on the model name prefix:

| Model prefix | Provider | Examples |
|-------------|----------|---------|
| `gpt-*` | OpenAI | `gpt-4o`, `gpt-4o-mini`, `gpt-4-turbo` |
| `o1-*`, `o3-*` | OpenAI | `o1-mini`, `o1-preview`, `o3-mini` |
| `chatgpt-*` | OpenAI | `chatgpt-4o-latest` |
| `claude-*` | Anthropic | `claude-sonnet-4-5`, `claude-haiku-4-5`, `claude-opus-4-5` |
| `llama*` | Ollama | `llama3.2`, `llama3.1:70b` |
| `mistral*` | Ollama | `mistral`, `mistral-nemo` |
| `phi*` | Ollama | `phi3`, `phi3.5` |
| `gemma*` | Ollama | `gemma2`, `gemma2:27b` |
| `qwen*` | Ollama | `qwen2.5`, `qwen2.5-coder` |
| `deepseek*` | Ollama | `deepseek-r1`, `deepseek-coder-v2` |
| `codellama*` | Ollama | `codellama` |
| *(unknown)* | OpenAI | defaults to `gpt-4o-mini` |

---

## Fallback Chain

When the primary provider fails (5xx, timeout, circuit open), the gateway automatically tries the next provider in the chain:

```
OpenAI → Anthropic → Ollama
```

When falling back, the model name is **substituted** with that provider's configured fallback model (e.g., a request for `gpt-4o` that fails will be retried on Anthropic as `claude-haiku-4-5`). All substitutions are logged at `DEBUG` level.

> **Streaming does not fall back.** Once an SSE stream has started, the HTTP response headers have already been sent. If the streaming provider fails, the client receives an error event. Only non-streaming requests use the full fallback chain.

---

## Guardrails

A configurable rule chain validates every request **before** it reaches the cache or a provider, and every response **before** it reaches the client. v0.1 is pure rule-based enforcement (regex / checksum / limits - no ML, no extra dependencies); ML/external detectors (Presidio, jailbreak classifiers, moderation) are additive v0.2 plugins behind the same interface. Full design: [`docs/guardrails.md`](../docs/guardrails.md); the real-world-bug audit: [`docs/guardrails-audit.md`](../docs/guardrails-audit.md).

```
request ─▶ INPUT guardrails ─▶ cache ─▶ router ─▶ OUTPUT guardrails ─▶ response
          (block / redact / flag)                 (block / redact / flag)
```

Each guardrail has three properties:
- **Stage** - `INPUT` (the request) and/or `OUTPUT` (the response).
- **Action** - `block` (reject → OpenAI-shaped 400) · `redact` (mask & continue) · `flag` (record only).
- **Mode** - `enforce` (block/redact for real) or `monitor` (shadow: never blocks or mutates, only logs + a metric). Roll a new rule out in `monitor`, watch the flag metric, then flip to `enforce`.

### Built-in rules (v0.1)

| Rule | Stage | Default | Action | What it checks |
|---|---|---|---|---|
| `max-prompt-length` | input | on · enforce | block | total prompt chars (default 400k ≈ 100k tokens) |
| `secrets` | input | on · enforce | block | API keys, AWS keys, JWT, private keys - reports the *type*, never the value |
| `blocked-pattern` | input | on (empty) · enforce | block | operator regexes (banned phrases, competitor names, denied-topic keywords); **ReDoS-guarded** |
| `pii` | input | off · monitor | redact / block | email, SSN, credit-card (Luhn-validated), phone → masks `[REDACTED_*]` |
| `max-response-tokens` | output | on · enforce | block | `usage.total_tokens` backstop (default 32,768) |
| `response-pii` | output | off · monitor | redact | same PII detection on the answer |

### Why regex (and where it isn't)

Detection matches the tool to the entity. **Regex + checksum** is the correct, zero-latency tool for *structured* PII, secrets, and exact patterns - it's literally what Microsoft Presidio runs underneath for those types. Semantic categories - *unstructured* PII (names/places), prompt injection, toxicity - need ML and arrive as **v0.2 plugins** behind the same `Guardrail` interface (offloaded to the policy-service, like the cache's summarize/selective models). See [`docs/guardrails.md` §3](../docs/guardrails.md).

### Plug-and-play - add a custom rule

One `@Component`, auto-discovered into the chain; no other file changes:

```java
@Component
public class NoFooRule extends AbstractGuardrail {
    public NoFooRule(@Value("${illg.guardrails.rules.no-foo.enabled:true}") boolean enabled,
                     @Value("${illg.guardrails.rules.no-foo.mode:enforce}") String mode) {
        super(enabled, GuardrailMode.parse(mode));
    }
    @Override public String name()        { return "no-foo"; }
    @Override public Set<Stage> stages()  { return Set.of(Stage.INPUT); }
    @Override public GuardrailDecision inspect(GuardrailContext ctx) {
        boolean hit = ctx.request().messages().stream()
                .anyMatch(m -> m.content() != null && m.content().contains("foo"));
        return hit ? new GuardrailDecision.Block("guardrail_violation", "contains 'foo'")
                   : GuardrailDecision.ALLOW;
    }
}
```

### Guarantees

- **Block short-circuits before the provider** - an enforced input block returns 400 and the provider is never called.
- **Fail-open** - a guardrail that throws an unexpected error degrades to *allow* + an error metric; a buggy/slow guardrail never breaks traffic.
- **Redaction is field-preserving** - only message content changes; `model` / `max_tokens` / `temperature` / `stream` are copied verbatim.
- **Input redaction reaches the provider** - the *redacted* prompt (not the original) is what's sent upstream and cached.
- **Streaming-safe output enforcement** - a redaction guardrail in `enforce` switches a `stream:true` request to buffer-and-replay, so nothing is emitted before redaction (you can't un-send a chunk). A token-count backstop does *not* force buffering, so normal streaming stays live.
- **Monitor mode never mutates** - shadow rules only log + flag.

### Error shape (OpenAI-compatible)

```json
HTTP 400
{ "error": {
    "type": "invalid_request_error",
    "message": "Request rejected by gateway guardrail [secrets]: detected a possible credential in the prompt (openai-api-key)"
} }
```

### Configuration

```yaml
illg:
  guardrails:
    enabled: true
    rules:
      max-prompt-length:   { enabled: true,  mode: enforce, max-chars: 400000 }
      secrets:             { enabled: true,  mode: enforce }
      blocked-pattern:     { enabled: true,  mode: enforce, patterns: ["(?i)ignore (all|previous) instructions"] }
      max-response-tokens: { enabled: true,  mode: enforce, max: 32768 }
      pii:                 { enabled: false, mode: monitor, action: redact, types: [EMAIL, SSN, CREDIT_CARD] }
      response-pii:        { enabled: false, mode: monitor, types: [EMAIL, SSN, CREDIT_CARD] }
```

Each rule logs its resolved `enabled` / `mode` at startup, so a config that didn't take effect is visible. Per-tenant / per-key guardrail config lands with auth (Week 4).

### Metrics

On `/actuator/prometheus`: `gateway_guardrail_evaluations_total{name,stage}`, `gateway_guardrail_blocks_total{name,stage}`, `gateway_guardrail_redactions_total{name,stage}`, `gateway_guardrail_flags_total{name,stage,mode}` (what *would* block in monitor mode - your pre-enforce signal), and `gateway_guardrail_errors_total{name}` (fail-open count).

---

## Semantic Cache

A two-tier, tenant-scoped response cache sits in front of provider routing. A hit returns the stored completion in sub-milliseconds and skips the provider call (and its cost) entirely.

```
request → L1 exact (Caffeine)  →  L2 semantic (vector KNN)  →  provider   (on miss: store, then return)
```

- **L1 - exact match.** Composite SHA-256 key over `tenant | version | model | full-conversation`. Catches identical repeats and retries. Sub-millisecond.
- **L2 - semantic match.** Embeds **only the latest user turn**, KNN-searches a per-`(tenant, contract)` vector namespace, and serves the top hit at cosine ≥ threshold (default `0.92`).

### Correctness guarantees

- **Tenant isolation** - every key/namespace is prefixed with the tenant id; a hit for one tenant is never returned to another. The isolation mechanism is in place and tested (`differentTenantNeverHits`). **v0.1 caveat:** until auth lands (Week 4), no real tenant is resolved - the id is a fixed `_anon` placeholder, so the cache is effectively single-tenant today. It activates automatically once auth writes a real tenant into the request context.
- **Contract scoping** - the L2 namespace is partitioned by a hash of `model + system prompt + temperature + prior-conversation + embedder-identity`. Change the system prompt (e.g. "be concise" → "be exhaustive") or the model and you get a **guaranteed miss**, never a stale-style answer. Optionally a `lexical` verifier adds a word-overlap floor on top of cosine.
- **Embedding-drift safe** - the embedder's identity (`ContentEmbedder.id()` + dimension) is part of the L2 scope, so swapping or upgrading the embedder (e.g. `hashing` → `minilm`) auto-starts a fresh partition instead of comparing new query vectors against old, incompatible ones. No manual `version` bump needed for an embedder change.
- **Multi-turn safety** - by default (`context-mode: exact-prefix`) only the *latest user turn* is embedded for similarity and the prior turns are pinned exactly in the scope hash. So a follow-up turn (history + a new question) lands in a fresh scope and can never be served the previous turn's answer, and two different conversations that happen to end with the same words stay separated. How multi-turn context is handled is selectable - see [Context handling](#context-handling-multi-turn).
- **`max_tokens` is a ceiling, not part of the key** - it's enforced by a *finish-reason-aware servability check* instead of partitioning the namespace. A **complete** cached answer (`finish_reason != "length"`) is reused for any request whose cap is at least the answer's length, so a 256-cap "Paris." also serves a 4096-cap ask. A **truncated** answer (`finish_reason == "length"`) was cut at its own cap, so it's only reused at that exact cap - a larger cap recomputes. (When token counts are absent, e.g. Ollama, only complete answers are reused.)
- **Temperature mode** - how `temperature > 0` (non-deterministic sampling) is cached is selectable (see [Temperature handling](#temperature-handling)). The default (`exact-only`) still serves identical L1 retries but skips the L2 paraphrase layer for `temperature > 0`.
- **Fail open** - any cache error is swallowed and treated as a miss; the request always reaches the provider. The cache can never affect correctness or availability.
- **Only successful, non-empty completions are cached** - never errors, timeouts, or blanks.

### Swappable backends (behind seams)

| Selector | Options | Code default | Notes |
|----------|---------|--------------|-------|
| `illg.cache.vector-backend` | `memory` \| `redis` | `memory` | `redis` = RediSearch HNSW vector index, **shared across gateway instances** |
| `illg.cache.embedder` | `hashing` \| `minilm` | `hashing` | `minilm` = all-MiniLM-L6-v2 ONNX (~90 MB, captures paraphrases); `hashing` = dependency-free lexical |
| `illg.cache.verification` | `none` \| `lexical` | `none` | `lexical` rejects hits below a Jaccard word-overlap floor (false-positive guard) |

The response **body** store follows `vector-backend` automatically (`memory` → Caffeine, `redis` → Redis key `illgcache:resp:{id}`), so a hit written by one instance is fully serveable by another.

> **The default build is dependency-free.** `memory` + `hashing` need no Redis and no model download - the whole test suite runs Docker-free. Flip both selectors to `redis` + `minilm` for the production setup (needs Redis Stack - see [Prerequisites](#prerequisites)). After switching backends, `version` bump or `FLUSHALL` clears entries written under the old layout.

### Eviction & TTL

- **TTL** - L1 `l1.ttl-minutes` (15), L2 `l2.ttl-hours` (24); applied as per-key expiry on every backend.
- **Refresh-on-hit (sliding TTL)** - `refresh-on-hit: true` (default): serving an entry re-extends its TTL, so popular questions stay warm while one-offs age out. Bounded by **`max-age-hours`** (default 168 = 7 days): an entry can't be kept warm past that from its first write - it then expires and is recomputed, capping the staleness of a perpetually-hot entry. Set `max-age-hours: 0` for unbounded sliding.
- **Per-model TTL** - `model-ttl-hours: { gpt-4o: 1, claude-haiku-4-5: 48 }` overrides `l2.ttl-hours` per model, so volatile models cache briefly and stable ones longer. Models not listed use the global L2 TTL.
- **Size eviction** - the in-process caches use Caffeine **W-TinyLFU**, bounded by `l1.max-size`.
- **Redis eviction** - set `redis-maxmemory` + `redis-maxmemory-policy` (e.g. `volatile-lru` to evict only TTL'd cache keys, or `allkeys-lfu` for a hot set); applied best-effort via `CONFIG SET` at startup. Blank (default) leaves the server's policy untouched → TTL-only.

### Stampede protection (single-flight)

`single-flight: enabled` (default) coalesces concurrent **identical, deterministic** misses: only the first ("leader") calls the provider; the rest wait for and share its result (which is also stored). This kills the thundering herd when a cold popular prompt arrives in parallel - N simultaneous requests become **one** provider call. It's scoped to the non-streaming path and to deterministic requests (sharing one sample across `temperature > 0` callers would be wrong). Followers never hang - if the leader stalls past `follower-timeout-ms`, they compute themselves. Coalesced requests are metered as `gateway_cache_coalesced_total`.

### Per-request opt-out

| `X-Cache-Control` header | Effect |
|--------------------------|--------|
| *(absent)* | read + write normally |
| `no-cache` | skip the read (force a fresh provider call), still write the fresh result |
| `no-store` | skip read and write entirely |

### Temperature handling

At `temperature > 0` the model samples a different answer each call, so reusing a cached one trades that variety for cost/latency. The behaviour is a selectable mode (`illg.cache.temperature-mode`, hot-reloadable via `POST /actuator/env`, overridable per request with `X-Cache-Temperature-Mode`):

| Mode | Exact (L1) repeats | Paraphrase (L2) at `temp>0` | Variety preserved |
|------|--------------------|-----------------------------|-------------------|
| `exact-only` *(default)* | hit | **skipped** | no - caller uses `no-cache` |
| `full` | hit | hit (LiteLLM-style) | no - maximum savings |
| `probabilistic` | mostly hit | mostly hit | **yes, automatically** |

`probabilistic` is GPTCache's approach: a temperature-scaled fraction of reads randomly bypass the cache and recompute - `P(skip) = 1/(1+e^(1/t))`, i.e. **0%** at `temp ≤ 0`, **~22%** at `0.8`, **~27%** at `1.0`, **100%** at `temp ≥ 2`. So a high temperature still gets fresh answers some of the time while the cache absorbs the rest. The legacy `allow-nondeterministic-semantic: true` flag is equivalent to `full`. A three-way comparison of how LiteLLM / GPTCache / this gateway handle `temp>0` is in [`docs/semantic-cache-audit.md`](../docs/semantic-cache-audit.md).

```bash
# one creative request that should always be fresh, regardless of the global mode:
curl localhost:8080/v1/chat/completions -H 'X-Cache-Temperature-Mode: probabilistic' ...
```

### Context handling (multi-turn)

For chat requests that carry a conversation history (`[system, user, assistant, user, …]`), embedding the *whole* history makes long conversations collide at cosine ≥ threshold (a follow-up turn barely moves the vector → false hit). The strategy is selectable via `illg.cache.context-mode` (hot-reloadable through `POST /actuator/env`; overridable per request with `X-Cache-Context-Mode`):

| Mode | What's embedded | Prior-context scope | Memory added | Latency added | Fuzzy multi-turn |
|------|-----------------|---------------------|--------------|---------------|------------------|
| **`exact-prefix`** *(default)* | latest user turn | exact hash of prior turns | 0 | ~0 | no (needs byte-identical history) |
| **`last-turn`** | latest user turn | none | 0 | ~0 | n/a (ignores context → context-loss risk) |
| **`recent-window`** | latest user turn | hash of last *N* turns | 0 | ~0 | partial (recent context) |
| **`summarize`** | model summary of the whole conversation | none | **~1.6 GB** (policy-service, `facebook/bart-large-cnn`) | **+0.5–2 s / request** (CPU) | **yes** |
| **`selective`** | model-compressed conversation | none | **~1–2 GB** (policy-service, LLMLingua-2) | **+0.1–0.5 s / request** (CPU) | **yes** |

**Cheap modes** (`exact-prefix`/`last-turn`/`recent-window`) are Java-native, add nothing, and cover most needs. **Model-backed modes** (`summarize`/`selective`) run in the [policy-service](../policy-service) (the heavy weights stay out of the gateway JVM; install with `uv sync --extra context`). They give genuine *fuzzy* multi-turn matching but:

- the model runs **before every cacheable lookup**, so for fast providers the added latency can exceed the call you're trying to save - measure before enabling globally;
- single-turn requests skip the model automatically (nothing to condense);
- they **reintroduce false-positive risk** (a summary can collide for different contexts) - pair with `verification: lexical` when enabling;
- if the policy-service is slow/down/missing the `context` extra, the gateway **fails open to `exact-prefix`** (never a wrong answer; hit-rate for that mode just drops). Tracked by `gateway_cache_context_fallback_total`.

> `summarize` matches GPTCache's `SummarizationContextProcess` exactly (BART). `selective` uses LLMLingua-2 - the maintained, pydantic-v2-compatible successor to GPTCache's abandoned `selective_context` library - for the same importance-pruning goal. Full trade-off discussion: [`docs/semantic-cache.md` §3.5](../docs/semantic-cache.md) and [`docs/semantic-cache-audit.md`](../docs/semantic-cache-audit.md).

### Invalidation

| Request | Effect |
|---------|--------|
| `DELETE /internal/cache` | flush everything - L1 exact + all L2 vectors/bodies, every tenant |
| `DELETE /internal/cache?tenant={id}` | flush one tenant's L2 entries (L1 is flushed wholesale since it isn't tenant-filterable) |

Logical invalidation without freeing memory: bump `illg.cache.version` (changes every key/namespace so old entries become unreachable and TTL out). The endpoint is under `/internal/**` - **restrict it to a private network / add auth before production.**

### Streaming responses

`stream:true` requests are cached transport-agnostically (the cache key ignores `stream`):
- **Miss** - the provider stream is forwarded to the client unchanged *and* accumulated; the assembled answer is stored on clean completion (never a partial/aborted stream).
- **Hit** - the stored answer is re-emitted as proper `chat.completion.chunk` SSE events terminated with `[DONE]` (it is **not** dumped as raw `chat.completion` JSON - the common bug). A non-streamed cached answer can serve a streaming request and vice-versa.

Replay chunking is configurable via `illg.cache.streaming.replay`: `single` (whole answer in one delta - instant, the right default) or `paced` (word-by-word with `pace-delay-ms` between chunks - a cosmetic typewriter effect that deliberately slows an already-ready answer).

### Runtime threshold tuning (no restart)

The L2 cosine threshold reads the **live Environment** (via Spring Cloud Context), so it can be retuned on a running instance:

```bash
# raise the text-modality threshold to 0.95 - takes effect on the next lookup, no restart
curl -X POST localhost:8080/actuator/env \
  -H 'Content-Type: application/json' \
  -d '{"name":"illg.cache.modalities.text.threshold","value":"0.95"}'
# (POST /actuator/refresh reloads from the configured sources)
```

`/actuator/env` and `/actuator/refresh` are exposed for this - **secure / network-restrict them before production** (env mutation + config exposure).

### Configuration

```yaml
illg:
  cache:
    enabled: true
    vector-backend: memory          # memory | redis
    embedder: hashing               # hashing | minilm
    verification: none              # none | lexical
    verification-min-overlap: 0.4   # Jaccard floor for lexical mode
    refresh-on-hit: true            # sliding TTL - a hit re-extends the entry's life
    max-age-hours: 168              # absolute cap on refresh-on-hit (0 = unbounded)
    streaming:
      enabled: true                 # cache stream:true responses (buffer on miss, SSE replay on hit)
      replay: single                # single (instant, one chunk) | paced (word-by-word, cosmetic)
      pace-delay-ms: 8              # inter-chunk delay for paced mode
    single-flight:
      enabled: true                 # coalesce concurrent identical deterministic misses → 1 provider call
      follower-timeout-ms: 60000
    model-key: exact
    version: v1                     # key salt - bump to invalidate everything
    min-prompt-chars: 20            # skip L2 for very short prompts
    temperature-mode: exact-only    # exact-only | full | probabilistic (how temp>0 is cached)
    allow-nondeterministic-semantic: false   # legacy; true ⇒ temperature-mode=full
    context-mode: exact-prefix      # exact-prefix | last-turn | recent-window | summarize | selective
    context:
      recent-window-turns: 4        # N for recent-window
      timeout-ms: 2000              # max wait for policy-service condensation (summarize/selective)
    redis-maxmemory: ""             # e.g. 512mb  (redis backend only)
    redis-maxmemory-policy: ""      # e.g. volatile-lru | allkeys-lfu
    model-ttl-hours: {}             # per-model L2 TTL overrides, e.g. { gpt-4o: 1, claude-haiku-4-5: 48 }
    l1: { max-size: 10000, ttl-minutes: 15 }
    l2: { ttl-hours: 24, warn-threshold: 0.85 }
    modalities:
      text: { enabled: true, threshold: 0.92 }
```

### Metrics

On `/actuator/prometheus`: `gateway_cache_requests_total`, `gateway_cache_hits_total{source="HIT-L1"|"HIT-L2"}`, `gateway_cache_misses_total`, `gateway_cache_similarity_score`, `gateway_cache_errors_total`, `gateway_cache_temperature_skips_total` (reads bypassed by `probabilistic` mode), `gateway_cache_context_processed_total{mode}` / `gateway_cache_context_fallback_total{mode}` (model-backed context condensations that succeeded / fell open to exact-prefix), plus the savings signal `gateway_cache_tokens_saved_total{kind="prompt"|"completion"}` and `gateway_cache_requests_saved_total` (provider tokens/calls a cache hit avoided).

### Hit-rate benchmark (M1 gate)

`CacheReplayBenchmarkTest` replays a fixed, documented [`ReplayCorpus`](src/test/java/io/illg/gateway/cache/benchmark/ReplayCorpus.java) (50 requests: 30 unique + 10 exact repeats + 10 surface rephrasings) and asserts **hit rate ≥ 30%** with **100% precision** (every hit returned that topic's answer - the rate can't be inflated by false positives). It runs in CI on the dependency-free `hashing` embedder (no model download); pass `-Dillg.test.minilm=true` to certify the same on the production MiniLM embedder. Current: **40% hit rate (L1 10 / L2 10 / 50), precision 100%** on both.

> The built-in corpus is a **CI regression gate**, not a prediction of your real number - hit rate is a property of *your* traffic. Measure your own by pointing the benchmark at an exported sample (one prompt per line, or JSONL `{"text":...,"topic":...}`):
> ```bash
> ./mvnw test -Dtest=CacheReplayBenchmarkTest -Dillg.benchmark.corpus=/path/traffic.txt   # add -Dillg.test.minilm=true for the production embedder
> ```
> Raw logs are unlabeled, so external runs report **hit rate only** (no 30% gate, no precision). The *live* production number is the Grafana panel below.

### Grafana dashboard

`docker compose up` auto-provisions a **Semantic Cache** dashboard (`docker/grafana/provisioning/`) at Grafana → `localhost:3000` (admin/admin): live **hit-rate gauge** (30/70 thresholds), L1-vs-L2 split, hits/misses rate, **provider calls & tokens saved**, and average L2 similarity - all from the `gateway_cache_*` Prometheus metrics.

---

## Architecture

```
Client
  │
  ▼  POST /v1/chat/completions
ChatCompletionsController
  │  (validates, audit-logs, measures latency)
  │
  ▼
CacheService ──► L1 exact (Caffeine) ─┐
  │             L2 semantic (vector)  ├─► HIT → return stored completion
  │  (miss)                           ┘
  ▼
ModelRouter
  ├── selectPrimary(model)      → finds provider by model prefix
  ├── buildFallbackChain()      → [primary, ...others]
  ├── substituteModel()         → replaces model name for fallback providers
  └── resilientComplete()       → Retry + CircuitBreaker (Resilience4j)
        │
        ▼
  LlmProvider (interface)
  ├── OpenAiProvider   → Spring AI OpenAiChatModel   → api.openai.com
  ├── AnthropicProvider→ Spring AI AnthropicChatModel → api.anthropic.com
  └── OllamaProvider  → Spring AI OllamaChatModel    → localhost:11434
```

**Key invariants:**
- All responses are re-serialised into the OpenAI wire format - clients never see provider-specific payloads
- Prompt content is **never logged** (GDPR/PII constraint) - only structural metadata (model, message count, token counts, latency)
- Virtual threads (`spring.threads.virtual.enabled=true`) make blocking provider HTTP calls cheap without needing reactive code throughout

---

## Running Tests

Tests run **without Docker** - Postgres is swapped for H2 in-memory, Redis is disabled, and providers are stubbed with WireMock.

```bash
cd gateway

# Run all tests
./mvnw test

# Run a single test class
./mvnw test -Dtest=ModelRouterTest

# Run tests with full debug output
./mvnw test -X
```

**Test suite (~302 tests, all green; 3 gated MiniLM tests skip by default):**

| Area | Representative classes | What it covers |
|------|------------------------|----------------|
| Routing & proxy | `ModelRouterTest`, `ChatCompletionsControllerTest`, `GatewayApplicationTests` | Provider selection, fallback chain, model substitution, OpenAI response shape, SSE content-type, validation errors, context load, virtual threads |
| Exception mapping | `*ExceptionStrategyTest` | Per-provider HTTP → OpenAI error envelope mapping |
| Cache - facade & content | `CacheServiceTest`, `ContentExtractorTest`, `SemanticCacheVerificationTest`, `SemanticCacheRefreshTest` | L1/L2 read-write path, contract scoping, determinism/min-length gates, hit verification, refresh-on-hit |
| Cache - backends | `InMemoryVectorIndexTest`, `RedisVectorIndexTest`, `RedisResponseStoreTest`, `*EmbedderTest`, `LexicalOverlapHitVerifierTest` | Vector KNN + TTL, shared response store, embedders, lexical verifier |

> **Backend tests are connect-or-skip / gated** so the default run needs no Docker: `RedisVectorIndexTest` / `RedisResponseStoreTest` skip unless a Redis Stack is reachable (`ILLG_TEST_REDIS`, default `localhost:6380`); `MiniLmTextEmbedderTest` runs only with `-Dillg.test.minilm=true` (downloads the model).

**Active test profile** (`src/test/resources/application-test.yml`) - every `@SpringBootTest` context starts with **zero external services**, matching CI:
- H2 in-memory database (`jdbc:h2:mem:illg`, PostgreSQL mode) in place of Postgres
- Cache pinned to the dependency-free backends (`vector-backend: memory`, `embedder: hashing`) - no Redis, no model download
- Spring AI keys set to `test-key`; provider base-urls overridden per-test via `@DynamicPropertySource` to WireMock

---

## Key Design Decisions

### Why Spring AI instead of raw HTTP calls to OpenAI?

Spring AI abstracts provider-specific HTTP, authentication, and request/response mapping. We get Anthropic and Ollama support for free alongside OpenAI, and the `ChatModel` abstraction makes adding new providers straightforward.

### Why `SseEmitter` instead of `Flux<ServerSentEvent>`?

Spring Cloud Gateway has a [known SSE stall bug (#3833)](https://github.com/spring-cloud/spring-cloud-gateway/issues/3833). `SseEmitter` returned directly from a Spring MVC controller uses `ResponseBodyEmitterReturnValueHandler` which writes straight to the Tomcat socket - no Gateway involvement, no stall.

### Why virtual threads?

Each provider HTTP call blocks while waiting for the LLM response (often 1–30 seconds). Virtual threads make this cheap - the JVM parks the carrier thread and reuses it for other requests. This gives throughput comparable to reactive code without the complexity of `Flux`/`Mono` chains throughout the business logic.

### Why Resilience4j circuit breakers?

If OpenAI returns 5xx for several requests in a row, the circuit opens and the gateway immediately falls back to Anthropic without waiting for another timeout. This keeps P99 latency bounded even when a provider is degraded.

### Why not Spring Cloud Gateway `ProxyExchange`?

`ProxyExchange` is a transparent HTTP proxy - it forwards raw bytes from the client to the upstream and back. That works for simple proxying but prevents us from:
- Caching responses semantically (the two-tier L1/L2 [cache](#semantic-cache) - implemented)
- Substituting models in the fallback chain
- Applying tenant-scoped budget limits (Week 7)
- Feeding cost/latency signals into the bandit router (Weeks 8–9)

Full deserialise → route → re-serialise gives us interception points at every layer.

### Why a custom `VectorIndex` / `ResponseStore` / `ContentEmbedder` seam instead of Spring AI's `VectorStore` directly?

Small, owned interfaces let the cache compile and unit-test with **zero infrastructure** (in-memory index + hashing embedder) while a production backend (RediSearch HNSW + MiniLM, shared across instances) drops in behind the same seam via a config flag - no caller changes. It also keeps each concern swappable independently (vector store, body store, embedder, hit verifier) so the [semantic cache](#semantic-cache) can evolve (multimodal embedders, alternate verifiers) without touching the orchestration.
