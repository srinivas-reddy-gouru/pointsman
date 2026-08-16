# Gateway Control Plane: Guardrails, Auth, Rate Limiting, Budget & Pre-Routing Filters

> **Scope:** This document covers six control-plane features added to the v0.1
> roadmap: request/response guardrails, API key authentication, inbound rate
> limiting, token-budget-aware routing, context-window pre-checks, and proactive
> outbound provider health tracking (inspired by LiteLLM's Stage 2 / Stage 3
> pre-routing filter design).
> It supersedes the informal Week 7 notes in the research report and provides
> concrete implementation specs for each feature.

---

## 1. Gap Analysis vs. Research Report

| Feature | Research Report | Gap |
|---|---|---|
| **Guardrails** | Deferred to post-launch (Weeks 17–18) | No v0.1 implementation planned |
| **Auth / Virtual Keys** | Week 7 — designed ✅ | Not yet implemented |
| **Inbound Rate Limiting** | Mentioned in one line only ("rate-limit `/v1/feedback`") | No design, no week assigned |
| **Token / Budget-aware routing** | Week 7 — designed ✅ | Not yet implemented |
| **Context window pre-check** | Not mentioned | `ContextWindowExceededException` thrown only after a network round-trip |
| **Outbound provider health (TPM/RPM)** | Not mentioned | No proactive tracking; Resilience4j only reacts after a 429 or failure |

**Decision:**
- Basic guardrails → **Week 6** (no new dependencies, pure Java filter)
- Auth + inbound rate limiting + budget → **Week 7** (shared virtual-key infrastructure)
- Context window pre-check → **Week 7** (shares `ModelCostTable` and model metadata infrastructure)
- Outbound provider health (TPM/RPM) → **Week 8** (requires Redis from Week 5; feeds directly into bandit candidate filtering)

---

## 2. Updated 12-Week Plan

| Wk | Theme | Headline Deliverable | Status |
|----|-------|---------------------|--------|
| 1 | Foundation & learning | Repo scaffold, Spring AI hello-world, Sutton & Barto Ch. 2 | ✅ Done |
| 2 | OpenAI-compatible gateway shell | POST /v1/chat/completions proxies OpenAI; streaming SSE | ✅ Done |
| 3 | Multi-provider + fallback | Anthropic + Ollama; StaticRulesRouter; model alias resolution | ✅ Done |
| 4 | Proxy hardening | Exception mapping, retries, MDC correlation IDs, Spring AI body extraction | ✅ Done |
| 5 | Semantic cache (data plane) | Redis Stack semantic cache; hit rate ≥ 30% on replay corpus | 🔄 In Progress |
| **6** | **Cache milestone + Basic Guardrails** | **Cache observable; GuardrailFilter enforces length/pattern rules** | ⬜ |
| **7** | **Auth + Rate Limiting + Budget + Context Window** | **Virtual keys; per-key rate limits; pre/post-flight budget; context window pre-check in routing loop** | ⬜ |
| **8** | **Python policy service v0 + Provider Health Registry** | **Thompson sampling; bandit routing live; outbound TPM/RPM tracking filters unhealthy providers before bandit fires** | ⬜ |
| 9 | Contextual bandit + quality signals | LinUCB w/ task-type context; LLM-as-judge reward | ⬜ |
| 10 | React dashboard | Cost trends, cache hit rate, per-arm reward | ⬜ |
| 11 | Polish, docs, hardening | Docker Compose, README, k6 load test, blog draft | ⬜ |
| 12 | Launch prep | 90s video, HN post, Discord, contributor onboarding | ⬜ |

---

## 3. Week 6 Addition — Basic Guardrails

### Goal

Enforce gateway-level safety rules on every request **before** it reaches a
provider and on every response **before** it reaches the client. No ML model
required — pure rule-based enforcement. ML-based guardrails (Presidio PII
redaction, jailbreak classifier) are post-launch (Weeks 17–18).

### What it is NOT

- Not a content moderation system (that is the provider's job — we already map
  `ContentPolicyException` when a provider rejects content).
- Not PII detection (post-launch, via Microsoft Presidio).
- Not a jailbreak classifier (post-launch, fine-tuned model).

### Architecture

```
HTTP Request
    │
    ▼
RequestCorrelationFilter          ← already exists (Week 4)
    │
    ▼
GuardrailFilter  ◄──── NEW ────── evaluates GuardrailRules (request side)
    │
    ▼
[VirtualKeyAuthFilter]            ← Week 7
    │
    ▼
ChatCompletionsController
    │
    ▼
ModelRouter → Provider
    │
    ▼
GuardrailFilter (response side)  ◄──── NEW ─── evaluates response rules
    │
    ▼
HTTP Response
```

### Rules (v0.1)

> **As-built reference:** this section is the original plan; the shipped design (10 rules, the SPI,
> config keys, modes) lives in [`guardrails.md`](guardrails.md). Note: per-model prompt-size /
> context-window validation is **not** a guardrail (model-dependent) — it's the Week 5 context-window
> pre-check (`ModelContextWindowTable` → `ContextWindowExceededException`).

| Rule class | What it checks | Default | Config key |
|---|---|---|---|
| `MaxMessagesRule` | Number of messages in the array | 200 | `pointsman.guardrails.rules.max-messages` |
| `BlockedPatternRule` | Regex list matched against the full prompt | Empty list (operator-supplied) | `pointsman.guardrails.rules.blocked-pattern` |
| `MaxResponseTokensRule` | `usage.total_tokens` on the response | 32,768 | `pointsman.guardrails.rules.max-response-tokens` |

Rules are checked in the order listed. The first failing rule short-circuits the
chain and returns an error response immediately.

### Key classes

```
gateway/src/main/java/dev/pointsman/gateway/guardrail/
├── GuardrailService.java          @Service — evaluates rule list for request and response
├── GuardrailFilter.java           OncePerRequestFilter, @Order(HIGHEST_PRECEDENCE + 10)
├── GuardrailRule.java             interface: check(request) → Optional<GuardrailViolation>
├── GuardrailViolation.java        record: rule name + human message
├── rules/
│   ├── MaxMessagesRule.java
│   ├── BlockedPatternRule.java
│   └── MaxResponseTokensRule.java
└── GuardrailProperties.java       @ConfigurationProperties("pointsman.guardrails")
```

### Error response (OpenAI-compatible)

```json
HTTP 400 Bad Request
{
  "error": {
    "message": "Request rejected by gateway guardrail [secrets]: detected a possible credential in the prompt",
    "type":    "invalid_request_error",
    "code":    "guardrail_violation",
    "param":   "messages"
  }
}
```

### Config (`routing.yml`)

```yaml
pointsman:
  guardrails:
    enabled: true
    rules:
      max-messages:        { enabled: true, mode: enforce, max: 200 }
      max-response-tokens: { enabled: true, mode: enforce, max: 32768 }
      blocked-pattern:     { enabled: true, mode: enforce, patterns: [] }   # add regexes here
```

### Done means

- [ ] 400 returned when a secret / blocked pattern matches
- [ ] Rules configurable without code change (YAML only)
- [ ] `GuardrailFilter` is covered by unit tests (each rule tested independently)
- [ ] Guardrail violations logged with `requestId` in MDC

---

## 4. Week 7 Addition — Auth, Rate Limiting & Budget (Combined)

These three features are built together because they share a single
foundation: the **virtual key**. A virtual key identifies a tenant, carries
rate-limit configuration, and is linked to a budget. Building them in separate
weeks would mean scaffolding the key table twice.

### 4.1 Authentication & Authorization

#### Design

Every call to `/v1/**` must carry `Authorization: Bearer sk-pointsman-<32 hex chars>`.
A Spring Security filter resolves the key to a `TenantContext` and stores it in
`SecurityContextHolder` + MDC.

```
Client → Authorization: Bearer sk-pointsman-a1b2c3…
              │
              ▼
      VirtualKeyAuthFilter
              │
        hash key with SHA-256
              │
        SELECT * FROM virtual_keys WHERE key_hash = ?
              │                    │
           NOT FOUND          FOUND (active, not expired)
              │                    │
          HTTP 401          populate SecurityContext
                                  + MDC["tenantId"]
                                  + MDC["keyId"]
```

#### Postgres schema

```sql
CREATE TABLE tenants (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name        TEXT NOT NULL UNIQUE,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE virtual_keys (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       UUID NOT NULL REFERENCES tenants(id),
    key_hash        BYTEA NOT NULL UNIQUE,          -- SHA-256 of the raw key
    key_prefix      TEXT NOT NULL,                  -- first 8 chars, for display only
    label           TEXT,
    rate_limit_rpm  INT NOT NULL DEFAULT 60,        -- requests per minute
    expires_at      TIMESTAMPTZ,                    -- NULL = never expires
    revoked         BOOLEAN NOT NULL DEFAULT false,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE budgets (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       UUID NOT NULL REFERENCES tenants(id),
    period          TEXT NOT NULL DEFAULT 'monthly',  -- 'daily' | 'monthly' | 'lifetime'
    limit_usd       NUMERIC(12, 6) NOT NULL,
    reset_at        TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE usage_events (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       UUID NOT NULL REFERENCES tenants(id),
    key_id          UUID NOT NULL REFERENCES virtual_keys(id),
    model           TEXT NOT NULL,
    provider        TEXT NOT NULL,
    prompt_tokens   INT NOT NULL DEFAULT 0,
    completion_tokens INT NOT NULL DEFAULT 0,
    cost_usd        NUMERIC(12, 6) NOT NULL DEFAULT 0,
    feature         TEXT,                           -- from X-Feature header
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

#### Key classes

```
gateway/src/main/java/dev/pointsman/gateway/tenancy/
├── VirtualKeyAuthFilter.java      OncePerRequestFilter — hash, lookup, reject/allow
├── TenantContext.java             record: tenantId, keyId, rateLimitRpm, budgetId
├── VirtualKeyRepository.java      Spring Data JPA
├── TenantRepository.java
├── BudgetRepository.java
├── UsageEventRepository.java
└── KeyHasher.java                 SHA-256 utility
```

#### Admin endpoints

```
POST /admin/tenants              create tenant
POST /admin/keys                 generate + return raw key (shown once)
DELETE /admin/keys/{id}          revoke key
GET  /admin/usage?tenant=&from=&to=    usage summary
GET  /admin/usage/export.csv     chargeback export
```

Admin endpoints require a separate static admin token (`ADMIN_TOKEN` env var),
not a virtual key.

#### Done means

- [ ] `curl -H "Authorization: Bearer sk-pointsman-invalid" /v1/...` → 401
- [ ] Valid key resolves tenant; `tenantId` appears in every log line via MDC
- [ ] Revoked key rejected immediately (no cache — check DB on every request)
- [ ] Key not committed to logs (only `key_prefix` logged)

---

### 4.2 Inbound Rate Limiting

#### Design

Per-key sliding-window rate limiting enforced in Redis using **Bucket4j** with
a `JCacheManager` backed by Lettuce. Each virtual key carries a `rate_limit_rpm`
field (default 60). The limit is checked **after** auth (key must exist to have
a limit) and **before** the budget pre-flight check.

```
VirtualKeyAuthFilter (resolves key, sets TenantContext)
        │
        ▼
InboundRateLimitFilter     ← NEW
        │
    Redis BUCKET key="rl:{keyId}"
    capacity=rate_limit_rpm, refill=rate_limit_rpm/minute
        │                       │
    tokens available       no tokens left
        │                       │
    decrement              HTTP 429 + Retry-After header
        │
        ▼
BudgetPreflightFilter     ← see §4.3
```

#### Redis key structure

```
rl:{keyId}  →  Bucket4j token bucket (expires automatically after 2 minutes of inactivity)
```

#### Error response

```json
HTTP 429 Too Many Requests
Retry-After: 14
{
  "error": {
    "message": "Rate limit exceeded. Your key allows 60 requests/minute.",
    "type":    "rate_limit_error",
    "code":    "rate_limit_exceeded"
  }
}
```

#### Key classes

```
gateway/src/main/java/dev/pointsman/gateway/tenancy/
└── InboundRateLimitFilter.java    OncePerRequestFilter — Bucket4j + Redis check
```

#### Done means

- [ ] Key at 60 rpm: request 61 in the same minute → 429 with `Retry-After`
- [ ] Two different keys have independent buckets
- [ ] `rate_limit_rpm = 0` means unlimited (admin/internal keys)
- [ ] Rate-limit headers (`X-RateLimit-Limit`, `X-RateLimit-Remaining`) on every response

---

### 4.3 Token / Budget-Aware Controls

#### Design

Two stages around every provider call:

**Pre-flight:** Estimate the cost of this request before making it. If the
tenant's budget would be exceeded, reject with HTTP 402.

**Post-flight:** Record the actual cost (from `Usage` in the provider response)
to Redis (fast counter) and asynchronously to Postgres (`usage_events`).

```
BudgetPreflightFilter
    │
    ├── estimate input tokens = total_chars / 4  (conservative, ~GPT-4 average)
    ├── estimated_cost = input_tokens × model_input_price_per_1k / 1000
    ├── current_spend  = Redis INCRBYFLOAT budget:{tenantId}:{period}
    ├── if (current_spend + estimated_cost > budget_limit_usd) → HTTP 402
    │
    ▼
[Provider call]
    │
    ▼
UsageRecordingInterceptor (post-flight, runs in @Async virtual thread)
    ├── actual_cost = (prompt_tokens × input_price + completion_tokens × output_price) / 1000
    ├── Redis INCRBYFLOAT budget:{tenantId}:{period} += actual_cost
    └── INSERT INTO usage_events (async, fire-and-forget)
```

#### Model cost table (`routing.yml`)

```yaml
pointsman:
  model-costs:
    # format: model-prefix: { input: $/1K tokens, output: $/1K tokens }
    "gpt-4o":             { input: 0.005,   output: 0.015 }
    "gpt-4o-mini":        { input: 0.00015, output: 0.0006 }
    "claude-opus-4-5":    { input: 0.015,   output: 0.075 }
    "claude-sonnet-4-5":  { input: 0.003,   output: 0.015 }
    "claude-haiku-4-5":   { input: 0.001,   output: 0.005 }
    "llama3.2":           { input: 0.0,     output: 0.0 }   # local — free
```

Matching is prefix-based (same as model routing). Unknown models default to
a conservative `{input: 0.01, output: 0.03}` to avoid accidentally burning budgets.

#### Budget-aware routing hook

When `ModelRouter` selects from the fallback chain and the primary provider is
rate-limited or unavailable, it **also considers cost** if the tenant is within
10% of their budget. In that case it prefers the cheaper fallback model over the
nominally "best" one.

```
Normal fallback order:  OpenAI → Anthropic → Ollama  (by Resilience4j health)
Budget-aware order:     lowest-cost-available-provider  (when spend > 90% of limit)
```

#### Error response

```json
HTTP 402 Payment Required
{
  "error": {
    "message": "Budget exhausted. Monthly limit of $10.00 reached ($9.98 spent).",
    "type":    "budget_exceeded",
    "code":    "budget_exceeded"
  }
}
```

#### Key classes

```
gateway/src/main/java/dev/pointsman/gateway/tenancy/
├── BudgetPreflightFilter.java     OncePerRequestFilter — estimate + gate
├── UsageRecordingInterceptor.java runs post-response, @Async
├── ModelCostTable.java            @Component — prefix lookup → {inputPrice, outputPrice}
└── BudgetService.java             @Service — Redis counters + Postgres flush
```

#### Done means

- [ ] Tenant with $1.00 budget; one request estimated at $1.01 → 402
- [ ] Budget counter survives a gateway restart (persisted in Redis + Postgres)
- [ ] `GET /admin/usage?tenant=X` returns spend vs. limit
- [ ] Chargeback CSV export works
- [ ] Cheap-model preference activates when spend > 90% of budget

---

## 5. Execution Order — Complete Picture (After Week 8)

There are two distinct layers. They run at different points in the call lifecycle
and must not be confused.

### Layer A — HTTP Servlet Filters (run on every request, before the controller)

Spring Security resolves order via `@Order` annotations:

| Order value | Filter | Added in |
|---|---|---|
| `HIGHEST_PRECEDENCE` (−2147483648) | `RequestCorrelationFilter` | Week 4 ✅ |
| `HIGHEST_PRECEDENCE + 10` | `GuardrailFilter` (request side) | Week 6 |
| Spring Security default (−100) | `VirtualKeyAuthFilter` | Week 7 |
| Spring Security default (−99) | `InboundRateLimitFilter` | Week 7 |
| Spring Security default (−98) | `BudgetPreflightFilter` | Week 7 |
| _(controller)_ | `ChatCompletionsController` | Week 2 ✅ |
| _(post-response)_ | `UsageRecordingInterceptor` | Week 7 |
| _(post-response)_ | `GuardrailFilter` (response side) | Week 6 |

### Layer B — Routing Loop Stages (run inside `ModelRouter` per provider candidate)

These are **not** servlet filters. They execute inside `ModelRouter.complete()`
for each provider in the fallback chain and can eliminate a candidate before
any network call is made.

```
ModelRouter.complete(request)
    │
    ├─ resolve alias
    ├─ select primary provider
    ├─ build fallback chain  [openai, anthropic, ollama]
    │
    └─ for each provider candidate:
           │
           ├─ substitute model (cross-provider fallback)
           │
           ├─ [Stage 2] Context window pre-check           ← Week 7  (NEW)
           │     if estimatedTokens > model.contextWindow → skip, try next
           │
           ├─ [Stage 3] Outbound health check              ← Week 8  (NEW)
           │     if provider.currentTpm > limit×0.9 → skip, try next
           │     if provider.currentRpm > limit×0.9 → skip, try next
           │     if circuitBreaker.state == OPEN          → skip, try next
           │
           └─ resilientComplete(provider, request)
                  Resilience4j CB + Retry wrapping
                  → returns response  OR  throws GatewayException
```

This matches LiteLLM's Stage 2 → Stage 3 → strategy-fires ordering.
By the time `resilientComplete` is called, only genuinely available providers
with sufficient context window remain.

---

## 6. Week 7 Addition — Context Window Pre-Check (LiteLTM Stage 2)

### Why

Currently `ModelRouter` calls `resilientComplete()` without checking whether the
prompt fits inside the model's context window. If it doesn't, the provider
returns an error (mapped to `ContextWindowExceededException`) **after** a full
network round-trip — typically 200–800 ms wasted. Worse, if every provider in
the fallback chain has the same context limit, the router exhausts all of them
before giving up.

The fix is to estimate token count **before** attempting a provider and skip any
candidate whose context window is too small.

### Token estimation

Exact token counts require running the provider's tokeniser (tiktoken for OpenAI,
Anthropic's count_tokens API). For a pre-routing gate, a fast approximation is
sufficient:

```
estimated_tokens = (total_message_chars / 3.5) + 500
```

- `/3.5` is a conservative average across English prose, code, and JSON
  (GPT-4 averages ~3.8 chars/token; Claude averages ~3.5)
- `+500` is overhead for system prompt formatting, special tokens, and safety buffer
- We intentionally over-estimate: a false positive skips a provider unnecessarily
  but never sends a doomed request

### Model context window table (`routing.yml`)

```yaml
pointsman:
  model-context-windows:
    "gpt-4o":             128000
    "gpt-4o-mini":        128000
    "claude-opus-4-5":    200000
    "claude-sonnet-4-5":  200000
    "claude-haiku-4-5":   200000
    "llama3.2":            128000
    "mistral":              32768
    "phi":                  16384
```

Matching is prefix-based (longest prefix wins). Unknown models default to
`32768` — the most conservative safe assumption.

### Integration into `ModelRouter`

```java
// In ModelRouter.complete(), before resilientComplete():

int estimatedTokens = contextWindowTable.estimateTokens(effectiveReq);
int modelWindow     = contextWindowTable.getWindow(effectiveReq.model());

if (estimatedTokens > modelWindow) {
    log.info("[{}] skipping model={} — estimated {} tokens > context window {}",
            provider.name(), effectiveReq.model(), estimatedTokens, modelWindow);
    lastException = new ContextWindowExceededException(provider.name(),
            effectiveReq.model(), null);
    continue;   // try next provider in chain
}
```

This is a `continue` not a `break` — a longer-context provider later in the
chain may still serve the request (e.g. if OpenAI's `gpt-4o-mini` at 128k is
too small but Claude's 200k context fits).

### Key classes

```
gateway/src/main/java/dev/pointsman/gateway/routing/
└── ModelContextWindowTable.java   @Component — prefix lookup → max context tokens
                                   estimateTokens(ChatCompletionRequest) → int
```

### Done means

- [ ] Prompt estimated at 140,000 tokens sent to `gpt-4o-mini` (128k) → skipped,
      falls back to Claude (200k) without a network call
- [ ] `WARN` log line emitted with provider name, model, estimated vs. limit
- [ ] Window sizes configurable in YAML without code change
- [ ] Unit tests: estimation accuracy within 20% for English prose and JSON payloads

---

## 7. Week 8 Addition — Outbound Provider Health Registry (LiteLTM Stage 3)

### Why — the gap in pure reactive circuit breaking

Resilience4j's circuit breaker is **reactive**: it opens after a provider has
already returned failures. For rate limiting this means the sequence is:

```
Request 1-10  →  provider  →  200 OK
Request 11    →  provider  →  429 Too Many Requests  (we learn we're throttled HERE)
Request 12-13 →  provider  →  429 (Resilience4j records these as failures)
Request 14    →  Resilience4j opens circuit (after threshold failures)
```

By the time the circuit opens, we've wasted 3+ failed round-trips and the client
has experienced visible latency spikes. LiteLTM's Stage 3 avoids this by **tracking
outbound usage proactively**: if we know we've sent 9,900 out of our 10,000 RPM
quota in the current window, we stop routing to that provider **before** seeing
a 429.

### Design

A `ProviderHealthRegistry` tracks two sliding-window counters per provider in Redis:

```
health:rpm:{providerName}  →  sorted set of request timestamps (60s window)
health:tpm:{providerName}  →  running token count (60s window, INCRBY)
```

Before attempting a provider in the routing loop:

```
isAvailable(providerName, estimatedTokens):
    currentRpm = ZCARD health:rpm:{name} (timestamps in last 60s)
    currentTpm = GET   health:tpm:{name}

    if currentRpm >= configuredRpmLimit × 0.90 → NOT available (10% safety buffer)
    if currentTpm + estimatedTokens >= configuredTpmLimit × 0.90 → NOT available
    if circuitBreaker.state == OPEN → NOT available (Resilience4j, existing)

    return available
```

After a successful provider call:

```
recordOutbound(providerName, promptTokens, completionTokens):
    ZADD  health:rpm:{name}  now()  uuid   (with ZREMRANGEBYSCORE to prune old entries)
    INCRBY health:tpm:{name} (promptTokens + completionTokens)
    EXPIRE health:tpm:{name} 60
```

### Provider limit configuration (`routing.yml`)

```yaml
pointsman:
  providers:
    openai:
      fallback-model:  gpt-4o-mini
      rpm-limit:       10000    # OpenAI Tier 4: 10,000 RPM
      tpm-limit:       2000000  # OpenAI Tier 4: 2M TPM
    anthropic:
      fallback-model:  claude-haiku-4-5
      rpm-limit:       4000     # Anthropic default
      tpm-limit:       400000
    ollama:
      fallback-model:  llama3.2
      rpm-limit:       0        # 0 = unlimited (local, no quota)
      tpm-limit:       0
```

`rpm-limit: 0` / `tpm-limit: 0` means "no limit enforced" — appropriate for
local Ollama instances.

### Why Week 8 (not Week 7)?

1. **Redis dependency** — Redis is available from Week 5 (semantic cache), so this
   is ready to use. But the implementation needs to coordinate with
   `UsageRecordingInterceptor` (Week 7) which already writes to Redis for budget
   counters. Separating by a week avoids building on top of half-finished Week 7 code.

2. **Bandit integration** — The Week 8 `AdaptiveRouter` (Thompson sampling policy
   service) selects from a list of candidate providers. `ProviderHealthRegistry`
   should filter that candidate list **before** the bandit decision is made:

   ```
   AdaptiveRouter.selectProvider(model, tenantContext):
       candidates = allProviders
           .filter(p → contextWindowTable.fits(request, p.model()))  // Stage 2
           .filter(p → healthRegistry.isAvailable(p.name(), est))    // Stage 3
       → POST /policy/decide { candidates: [...healthy ones...] }
       → bandit returns choice from healthy subset
   ```

   This means the bandit never learns about or wastes exploration budget on
   providers that are temporarily over quota — a meaningful quality improvement.

3. **Redis-backed circuit breaker state** — Resilience4j in-memory state is
   per-instance. In a multi-replica deployment, each pod has its own view. The
   `ProviderHealthRegistry` in Redis provides a shared view across all instances.
   This is the v0.1 solution; migrating Resilience4j itself to Redis-backed state
   is a v0.2 optimisation.

### Key classes

```
gateway/src/main/java/dev/pointsman/gateway/routing/
└── ProviderHealthRegistry.java    @Service — Redis sliding-window RPM/TPM tracking
                                   isAvailable(name, estimatedTokens) → boolean
                                   recordOutbound(name, promptTokens, completionTokens)
```

### Updated routing loop (after Week 8)

```java
// ModelRouter.complete() — full candidate evaluation loop
for (LlmProvider provider : chain) {
    ChatCompletionRequest effectiveReq = substituteModel(resolvedRequest, provider);

    // [Stage 2] Context window — skip if prompt won't fit
    int est = contextWindowTable.estimateTokens(effectiveReq);
    if (est > contextWindowTable.getWindow(effectiveReq.model())) {
        log.info("[{}] model={} context window too small ({} > {}), skipping",
                provider.name(), effectiveReq.model(), est,
                contextWindowTable.getWindow(effectiveReq.model()));
        continue;
    }

    // [Stage 3] Outbound health — skip if near RPM/TPM quota
    if (!healthRegistry.isAvailable(provider.name(), est)) {
        log.info("[{}] near outbound quota — skipping to preserve headroom",
                provider.name());
        continue;
    }

    try {
        ChatCompletionResponse response = resilientComplete(provider, effectiveReq);
        healthRegistry.recordOutbound(provider.name(),
                response.usage() != null ? response.usage().promptTokens() : est,
                response.usage() != null ? response.usage().completionTokens() : 0);
        return response;
    } catch (...) { ... }
}
```

### Done means

- [ ] OpenAI configured at 10 RPM (test value); 11th request in the same minute
      routes to Anthropic without touching OpenAI
- [ ] After a successful call, RPM counter increments in Redis
- [ ] Counter expires automatically after 60 seconds (no stale state)
- [ ] `rpm-limit: 0` disables health gating for that provider (Ollama)
- [ ] Bandit candidate list in Week 8 only includes providers passing Stage 3

---

## 8. ML-Based Guardrails (Post-Launch — Weeks 17–18)

Deferred as per research report. When this is revisited:

- **PII redaction:** Microsoft Presidio (Python) as a sidecar, called via the
  same HTTP/JSON pattern as the policy service. Strips/masks entities before
  the prompt reaches a provider.
- **Jailbreak/prompt injection detection:** A small fine-tuned DistilBERT
  classifier (binary: safe / unsafe) running as a FastAPI endpoint. 50–80 ms
  per request; cached by embedding similarity.
- **Integration point:** Add `PiiRedactionRule` and `JailbreakDetectionRule`
  to the `GuardrailService` rule list — zero changes to `GuardrailFilter` or
  the controller.

---

## 9. What Each Feature Unblocks

```
Auth (virtual keys)
  └─► Inbound Rate Limiting   (needs key ID for per-key bucket)
  └─► Budget Controls         (needs tenant ID for spend tracking)
  └─► Cache scoping           (re-verify: cache key must include tenantId — already done Week 5)
  └─► Dashboard               (tenant dimension on all metrics)
  └─► Audit log export        (usage_events has key_id + tenant_id)

Basic Guardrails (Week 6)
  └─► Cost protection         (max prompt length limits runaway token spend before auth exists)
  └─► ML Guardrails           (same rule interface, just add new Rule implementations post-launch)

Context Window Pre-Check (Week 7)
  └─► Eliminates wasted round-trips for oversized prompts
  └─► Allows longer-context providers to serve as graceful fallback
  └─► Feeds accurate candidate list to bandit (Week 8)

Outbound Provider Health Registry (Week 8)
  └─► Bandit only chooses from genuinely available providers
  └─► Proactive quota management prevents 429 cascades
  └─► Shared Redis state works across multiple gateway replicas
  └─► UsageRecordingInterceptor (Week 7) already writes tokens to Redis —
      ProviderHealthRegistry reuses the same connection pool
```

---

## 10. Risks

| Risk | Mitigation |
|---|---|
| Week 7 scope creep — auth + rate limit + budget + context window is 4 features | Build in strict order: auth → inbound rate limit → budget → context window. Context window is the smallest (one class, ~80 lines) and can slip to Week 8 start if behind |
| SHA-256 key lookup on every request adds latency | Add `@Cacheable` on the key lookup with a 30s TTL (trade: revoked key takes ≤30s to propagate) |
| Redis counter drift under pod restarts | Periodic Postgres flush every 60s; Redis is the fast path, Postgres is the source of truth |
| Blocked-pattern regex DoS (ReDoS) | Compile patterns at startup, validate with `jregex` checker; reject patterns with catastrophic backtracking |
| Budget pre-flight estimation too conservative → legitimate requests blocked | Estimation is opt-in strict mode; default is soft-warn only; hard-block is tenant-configurable |
| Context window estimation inaccuracy — over-estimate skips a viable provider | Safety buffer is intentional; if over-estimation is a real problem, add `pointsman.guardrails.context-window-buffer-multiplier: 0.95` to reduce the buffer |
| Outbound RPM/TPM limits wrong in config → incorrect skipping | Emit a `WARN` metric `gateway.provider.health.skipped{provider}` so operators can observe over-skipping; limits tunable at runtime via Actuator refresh |
| ProviderHealthRegistry adds a Redis round-trip to every routing decision | Use Lettuce pipelining; the two ZCARD/GET ops are batched in a single pipeline call (~0.5 ms p99 on local Redis). Gate behind a feature flag for operators who don't configure limits |
