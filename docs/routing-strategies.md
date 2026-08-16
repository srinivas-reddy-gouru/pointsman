# Routing Strategies — Static Fallback & Bandit Mode

> **Context:** The gateway ships with bandit-based adaptive routing (Thompson Sampling →
> LinUCB) as its headline feature. This document covers what happens when a user sets
> `pointsman.routing.strategy` to anything other than `bandit` — and how the common
> infrastructure underneath is shared by both modes.

---

## 1. The Two-Mode System

```
pointsman.routing.strategy: weighted-random   ← static mode (one of 5 options)
pointsman.routing.strategy: bandit            ← adaptive mode (default)
```

Regardless of which mode is active, the call always flows through the same three-layer
pipeline. The strategy only fires at Layer 3, on an already-filtered candidate list.

```
┌─────────────────────────────────────────────────────────────────────────────────┐
│ LAYER 1 — HTTP Servlet Filters (before controller)                              │
│                                                                                 │
│  RequestCorrelationFilter                                                       │
│       → GuardrailFilter (request side)              [Week 6]                   │
│       → VirtualKeyAuthFilter                        [Week 7]                   │
│       → InboundRateLimitFilter                      [Week 7]                   │
│       → BudgetPreflightFilter                       [Week 7]                   │
│       → ChatCompletionsController                                               │
└─────────────────────────────────────────────────────────────────────────────────┘
                                    │
                                    ▼
┌─────────────────────────────────────────────────────────────────────────────────┐
│ LAYER 2 — Pre-Selection Filters (inside ModelRouter, per candidate)            │
│           COMMON TO BOTH MODES — strategy never sees unhealthy candidates      │
│                                                                                 │
│  ① Alias resolution          (ModelAliasResolver)          [Week 3 ✅]         │
│  ② Context window filter     (ModelContextWindowTable)     [Week 7]            │
│  ③ Cooldown filter           (CooldownCache)               [Week 8]            │
│  ④ Outbound TPM/RPM filter   (ProviderHealthRegistry)      [Week 8]            │
│                                                                                 │
│  Result: healthyCandidates[]  (may be empty → use all with a WARN log)         │
└─────────────────────────────────────────────────────────────────────────────────┘
                                    │
                                    ▼
┌─────────────────────────────────────────────────────────────────────────────────┐
│ LAYER 3 — Strategy Selection (RouterStrategy.select(RoutingContext))           │
│                                                                                 │
│  Static mode (choose one):                                                     │
│    weighted-random    zero I/O, YAML weights                                   │
│    latency-based      rolling average + buffer zone                            │
│    cost-based         ModelCostTable lookup                                    │
│    least-busy         AtomicInt / Redis in-flight counter                      │
│    rate-limit-aware   lowest current TPM from ProviderHealthRegistry           │
│                                                                                 │
│  Bandit mode:                                                                  │
│    bandit             POST /policy/decide (Thompson Sampling → LinUCB)         │
└─────────────────────────────────────────────────────────────────────────────────┘
                                    │
                          ┌─────────┴──────────┐
                    primary choice          on failure:
                          │             remove from candidates
                          ▼             re-run Layer 3 on remainder
                  resilientComplete()
                  (Resilience4j CB + retry)
```

---

## 2. Common Infrastructure — Built Once, Used by All Strategies

These components are built in **Week 7–8** and feed every strategy. No strategy
builds its own health-checking or metrics collection.

### 2.1 CooldownCache

Tracks deployments that should be temporarily avoided after failures.
Equivalent to LiteLLM's `CooldownCache`.

**Trigger conditions (matching LiteLLM defaults):**

| Condition | Cooldown duration |
|---|---|
| Provider returns HTTP 429 | 5 seconds (configurable) |
| Failure rate > 50% AND total requests ≥ 5 in last minute | 5 seconds |
| Resilience4j circuit opens | Until circuit half-opens (10s, from `application.yml`) |

**Redis structure:**
```
Key:   "cooldown:{providerName}"
Value: "1"
TTL:   5 seconds (DEFAULT_COOLDOWN_SECONDS)
```

**Integration:** `ProviderExceptionMapper` already maps 429 → `RateLimitException`.
The `ModelRouter` catch block for `RateLimitException` sets the cooldown key.

**Java:**
```java
// CooldownCache.java
@Service
public class CooldownCache {
    private final StringRedisTemplate redis;

    public void cooldown(String providerName) {
        redis.opsForValue().set("cooldown:" + providerName, "1",
                Duration.ofSeconds(cooldownSeconds));
    }

    public boolean isOnCooldown(String providerName) {
        return Boolean.TRUE.equals(redis.hasKey("cooldown:" + providerName));
    }
}
```

**In-memory fallback:** If Redis is unavailable, fall back to a
`ConcurrentHashMap<String, Instant>` — slightly stale across instances but
never blocks a request.

---

### 2.2 LatencyTracker

Rolling window of response times per provider. Used by the `latency-based`
strategy and exposed as metrics regardless of active strategy.

**Algorithm (matching LiteLLM):**
- Last **10 samples** per provider (fixed-size ring buffer)
- Metric: **average** (not p95; simplicity over precision for v0.1)
- Timeout penalty: **+1000 seconds** added on timeout/circuit-open
- Streaming requests: track Time-To-First-Token (TTFT) instead of total latency

**Redis structure:**
```
Key:   "latency:{providerName}"      (JSON list, max 10 entries)
TTL:   3600 seconds (1 hour)
```

**Java:**
```java
// LatencyTracker.java
@Service
public class LatencyTracker {
    private static final int WINDOW_SIZE = 10;

    public void record(String providerName, long latencyMs) { ... }
    public void recordTimeout(String providerName) {
        record(providerName, 1_000_000L);  // 1000s penalty in ms
    }
    public OptionalDouble getAverage(String providerName) { ... }
}
```

**Metrics hook:** `ProviderCallLogger` already records latency per call (Week 3).
It will be extended to call `latencyTracker.record()` — no structural change needed.

---

### 2.3 InFlightTracker

Counts active (in-progress) requests per provider. Used by the `least-busy`
strategy and as a general operational metric.

**Java:**
```java
// InFlightTracker.java
@Service
public class InFlightTracker {
    // ConcurrentHashMap is sufficient — AtomicInteger per provider
    private final ConcurrentHashMap<String, AtomicInteger> counts = new ConcurrentHashMap<>();

    public void increment(String providerName) {
        counts.computeIfAbsent(providerName, k -> new AtomicInteger()).incrementAndGet();
    }

    public void decrement(String providerName) {
        AtomicInteger c = counts.get(providerName);
        if (c != null) c.decrementAndGet();
    }

    public int get(String providerName) {
        AtomicInteger c = counts.get(providerName);
        return c != null ? c.get() : 0;
    }
}
```

**Note:** In-memory only for v0.1 — counts reset on restart and are per-instance.
Redis-backed `INCR`/`DECR` is a v0.2 improvement when running multiple replicas.

---

### 2.4 ProviderHealthRegistry (outbound TPM/RPM)

Already designed in `gateway-controls.md` §7. Tracks outbound tokens and requests
per provider in Redis using 60-second sliding windows.

Used directly by the `rate-limit-aware` strategy as its primary data source, and
by the pre-selection filter (Layer 2) to exclude over-quota providers.

---

## 3. Updated `RouterStrategy` Interface

The existing interface receives only `model: String`. It must evolve to receive
the full routing context so strategies can act on health data, tenant context,
and the pre-filtered candidate list.

```java
// RouterStrategy.java  (evolved)
public interface RouterStrategy {

    /** Unique name, matches the YAML config value. */
    String name();

    /**
     * Select one provider from the health-filtered candidate list.
     *
     * @param context includes the original request, the list of healthy candidates
     *                (already filtered by context-window, cooldown, and TPM/RPM checks),
     *                and optional tenant context (null before Week 7)
     * @return the selected provider, or {@code null} to trigger the catch-all fallback
     */
    LlmProvider select(RoutingContext context);
}

// RoutingContext.java
public record RoutingContext(
    ChatCompletionRequest        request,
    List<LlmProvider>            healthyCandidates,
    @Nullable TenantContext      tenantContext,
    int                          estimatedTokens      // pre-computed in Layer 2
) {}
```

**Backward compatibility:** `StaticRulesRouter` is refactored to implement the new
interface. Its `select()` method picks from `healthyCandidates` the first one whose
`name()` matches the regex-based primary selection. If none match (all unhealthy),
it returns `healthyCandidates.get(0)` as a safe default.

---

## 4. Static Routing Strategies

### 4.1 `weighted-random` (default — recommended for production)

**LiteLTM equivalent:** `simple-shuffle`

**What it uses:** Static YAML config only. No runtime I/O, no Redis, no metrics reads.

**Algorithm:**
1. Read `weight` value per provider from config (default: equal weights)
2. `random.choices(healthyCandidates, weights=normalizedWeights)`
3. If all weights zero or absent → uniform random

**When to use:** Always the starting point. LiteLTM explicitly recommends this
for production because the precision gains from other strategies rarely justify
their overhead unless you have a specific problem to solve.

**Configuration:**
```yaml
pointsman:
  routing:
    strategy: weighted-random
    weights:
      openai:    60   # 60% of traffic
      anthropic: 30   # 30% of traffic
      ollama:    10   # 10% of traffic
```

**Java:**
```java
@Component
public class WeightedRandomStrategy implements RouterStrategy {
    private final RoutingProperties props;
    private final Random rng = new Random();

    @Override
    public String name() { return "weighted-random"; }

    @Override
    public LlmProvider select(RoutingContext ctx) {
        List<LlmProvider> candidates = ctx.healthyCandidates();
        List<Integer> weights = candidates.stream()
                .map(p -> props.weights().getOrDefault(p.name(), 1))
                .toList();
        int total = weights.stream().mapToInt(Integer::intValue).sum();
        int roll  = rng.nextInt(total);
        int cumulative = 0;
        for (int i = 0; i < candidates.size(); i++) {
            cumulative += weights.get(i);
            if (roll < cumulative) return candidates.get(i);
        }
        return candidates.get(candidates.size() - 1);
    }
}
```

**Latency overhead:** ~0 ms (no I/O, pure in-memory)

---

### 4.2 `latency-based`

**LiteLTM equivalent:** `latency-based-routing`

**What it uses:** `LatencyTracker` rolling average (Redis-backed); configurable buffer multiplier.

**Algorithm:**
1. Get average latency per healthy candidate from `LatencyTracker`
2. Find `minLatency` = lowest average across candidates
3. Compute `buffer = minLatency × latency_buffer_multiplier` (default 1.5)
4. Build candidate set: all providers where `avg <= minLatency + buffer`
5. `random.choice(candidateSet)` — avoids pile-on to the single fastest

**Why the buffer matters:** Without it, all traffic would route to the single fastest
provider until it becomes the slowest. The buffer (50% default) means "consider
anything within 150% of the fastest's latency" — keeps load spread while still
avoiding genuinely slow providers.

**Timeout penalty:** `LatencyTracker.recordTimeout()` adds 1,000,000ms (~16 min)
to a provider's average, effectively removing it from consideration until the window
refreshes with real measurements.

**Configuration:**
```yaml
pointsman:
  routing:
    strategy: latency-based
    latency-buffer-multiplier: 1.5   # consider providers within 150% of fastest
```

**Java:**
```java
@Component
public class LatencyBasedStrategy implements RouterStrategy {
    private final LatencyTracker latencyTracker;
    private final RoutingProperties props;

    @Override
    public String name() { return "latency-based"; }

    @Override
    public LlmProvider select(RoutingContext ctx) {
        List<LlmProvider> candidates = ctx.healthyCandidates();
        Map<String, Double> avgLatency = candidates.stream().collect(Collectors.toMap(
                LlmProvider::name,
                p -> latencyTracker.getAverage(p.name()).orElse(Double.MAX_VALUE)));

        double minLatency = avgLatency.values().stream()
                .mapToDouble(Double::doubleValue).min().orElse(0);
        double buffer = minLatency * props.latencyBufferMultiplier();

        List<LlmProvider> within = candidates.stream()
                .filter(p -> avgLatency.get(p.name()) <= minLatency + buffer)
                .toList();

        return within.get(ThreadLocalRandom.current().nextInt(within.size()));
    }
}
```

**Latency overhead:** ~2–5 ms (one Redis GET per candidate, batched via pipeline)

---

### 4.3 `cost-based`

**LiteLTM equivalent:** `cost-based-routing`

**What it uses:** `ModelCostTable` (already built in Week 7 for budget controls).
No Redis reads at routing time.

**Algorithm:**
1. For each healthy candidate, look up `{inputCostPer1k, outputCostPer1k}`
2. Estimate request cost: `estimated_tokens × input_cost / 1000`
3. Select the candidate with the lowest estimated cost
4. On tie: `random.choice(tied candidates)`
5. Provider not in cost table → penalty of $1.00/request (ensures unknown providers
   are never accidentally preferred over known cheaper ones)

**When to use:** Batch workloads, background processing, non-latency-sensitive tasks.
Not recommended for interactive chat (always picks the cheapest, which may be slow).

**Configuration:**
```yaml
pointsman:
  routing:
    strategy: cost-based
  model-costs:           # reused from budget controls (Week 7)
    "gpt-4o-mini":  { input: 0.00015, output: 0.0006 }
    "claude-haiku-4-5": { input: 0.001, output: 0.005 }
    "llama3.2":     { input: 0.0,     output: 0.0 }
```

**Java:**
```java
@Component
public class CostBasedStrategy implements RouterStrategy {
    private final ModelCostTable costTable;

    @Override
    public String name() { return "cost-based"; }

    @Override
    public LlmProvider select(RoutingContext ctx) {
        return ctx.healthyCandidates().stream()
                .min(Comparator.comparingDouble(p ->
                        costTable.estimateCost(p.fallbackModel(), ctx.estimatedTokens())))
                .orElse(ctx.healthyCandidates().get(0));
    }
}
```

**Latency overhead:** ~0 ms (no I/O; `ModelCostTable` is in-memory)

---

### 4.4 `least-busy`

**LiteLTM equivalent:** `least-busy`

**What it uses:** `InFlightTracker` (in-memory AtomicInteger counters).

**Algorithm:**
1. Get `InFlightTracker.get(provider.name())` for each healthy candidate
2. Find `minCount` = lowest in-flight count
3. Build set: all providers tied at `minCount`
4. `random.choice(tied set)` — prevents pile-on when all are equally idle

**Complementary to rate-limit-aware:** `rate-limit-aware` prevents hitting API quotas
(outbound RPM/TPM). `least-busy` prevents overloading a single deployment's concurrent
connection capacity. Use together in custom routing if needed.

**Configuration:**
```yaml
pointsman:
  routing:
    strategy: least-busy
```

**Java:**
```java
@Component
public class LeastBusyStrategy implements RouterStrategy {
    private final InFlightTracker inFlightTracker;

    @Override
    public String name() { return "least-busy"; }

    @Override
    public LlmProvider select(RoutingContext ctx) {
        List<LlmProvider> candidates = ctx.healthyCandidates();
        int min = candidates.stream()
                .mapToInt(p -> inFlightTracker.get(p.name()))
                .min().orElse(0);
        List<LlmProvider> tied = candidates.stream()
                .filter(p -> inFlightTracker.get(p.name()) == min)
                .toList();
        return tied.get(ThreadLocalRandom.current().nextInt(tied.size()));
    }
}
```

**Latency overhead:** ~0 ms (in-memory only; no I/O)

---

### 4.5 `rate-limit-aware`

**LiteLTM equivalent:** `usage-based-routing-v2`

**What it uses:** `ProviderHealthRegistry` (Redis, already used in Layer 2 health filtering).

**Algorithm:**
1. Candidates have already been filtered by `ProviderHealthRegistry.isAvailable()` in Layer 2
   (providers at > 90% of their TPM/RPM limit are excluded before this strategy fires)
2. Among the remaining healthy candidates, pick the one with the **lowest current TPM usage**
   (most headroom remaining in the current window)
3. On tie → `random.choice(tied)`

**Note:** There is intentional overlap with the Layer 2 TPM/RPM pre-filter. The pre-filter
uses a 90% threshold to exclude nearly-exhausted providers. This strategy refines further
by picking the one with the most remaining headroom. This two-pass design means even
in `weighted-random` mode, severely over-quota providers are already excluded by Layer 2.

**Redis read:** `MGET health:tpm:{providerName}` for all candidates → one batched round-trip.
`ProviderHealthRegistry` exposes `getCurrentTpm(providerName)` for this.

**Configuration:**
```yaml
pointsman:
  routing:
    strategy: rate-limit-aware
  providers:
    openai:
      tpm-limit: 2000000
    anthropic:
      tpm-limit: 400000
```

**Java:**
```java
@Component
public class RateLimitAwareStrategy implements RouterStrategy {
    private final ProviderHealthRegistry healthRegistry;

    @Override
    public String name() { return "rate-limit-aware"; }

    @Override
    public LlmProvider select(RoutingContext ctx) {
        return ctx.healthyCandidates().stream()
                .min(Comparator.comparingLong(p ->
                        healthRegistry.getCurrentTpm(p.name())))
                .orElse(ctx.healthyCandidates().get(0));
    }
}
```

**Latency overhead:** ~2–10 ms (one Redis MGET; shared with Layer 2 which already ran it)

---

## 5. Bandit Mode — How It Fits the Same Pipeline

The bandit strategy is another implementation of `RouterStrategy`. It receives the same
`healthyCandidates` list that all static strategies receive. The only difference is it
calls the policy service to make the selection.

```java
@Component
public class BanditStrategy implements RouterStrategy {
    private final PolicyClient policyClient;  // POST /policy/decide, 50ms timeout

    @Override
    public String name() { return "bandit"; }

    @Override
    public LlmProvider select(RoutingContext ctx) {
        List<String> candidateNames = ctx.healthyCandidates().stream()
                .map(LlmProvider::name).toList();

        // Policy service only receives the names of healthy providers
        // — it never "recommends" a cooled-down or over-quota provider
        PolicyDecision decision = policyClient.decide(
                ctx.tenantContext().tenantId(),
                inferTaskType(ctx.request()),
                candidateNames);

        return ctx.healthyCandidates().stream()
                .filter(p -> p.name().equals(decision.choice()))
                .findFirst()
                .orElse(ctx.healthyCandidates().get(0));  // safe fallback if policy returns unknown
    }
}
```

**Key property:** If the policy service is unavailable (timeout or 5xx), the circuit
breaker (Resilience4j) fires and the router falls back to `WeightedRandomStrategy`
automatically. The bandit is never a single point of failure.

---

## 6. What Is Shared Between Static and Bandit Modes

The table below shows which components are built once and used by both modes:

| Component | Static | Bandit | Built in |
|---|---|---|---|
| `CooldownCache` | ✅ Layer 2 filter | ✅ Layer 2 filter | Week 8 |
| `ProviderHealthRegistry` (TPM/RPM) | ✅ Layer 2 + `rate-limit-aware` | ✅ Layer 2 + candidate list | Week 8 |
| `ModelContextWindowTable` | ✅ Layer 2 filter | ✅ Layer 2 filter | Week 7 |
| `LatencyTracker` | ✅ `latency-based` | ✅ reward signal component | Week 8 |
| `InFlightTracker` | ✅ `least-busy` | ✅ reward signal component | Week 8 |
| `ModelCostTable` | ✅ `cost-based` + budget | ✅ reward signal component | Week 7 |
| `VirtualKeyAuthFilter` | ✅ tenant context | ✅ tenant context | Week 7 |
| `UsageRecordingInterceptor` | ✅ budget post-flight | ✅ reward signal source | Week 7 |

> **Architectural principle:** The bandit policy service learns from reward signals that
> include latency, cost, and quality. All three are already being tracked by the
> common infrastructure for static routing. The bandit reuses those measurements —
> it does not build its own.

---

## 7. Updated `ModelRouter` — Complete Routing Loop

```java
public ChatCompletionResponse complete(ChatCompletionRequest request) {

    // ── Alias resolution ────────────────────────────────────────────────────
    ChatCompletionRequest resolved = resolveAlias(request);

    // ── Layer 2: Pre-selection filtering ───────────────────────────────────
    int estimatedTokens = contextWindowTable.estimateTokens(resolved);

    List<LlmProvider> healthyCandidates = providers.stream()
            .filter(p -> {
                String model = substituteModel(resolved, p).model();
                // ① Context window
                if (estimatedTokens > contextWindowTable.getWindow(model)) {
                    log.debug("[{}] context window too small ({} > {}), excluding",
                            p.name(), estimatedTokens, contextWindowTable.getWindow(model));
                    return false;
                }
                // ② Cooldown
                if (cooldownCache.isOnCooldown(p.name())) {
                    log.debug("[{}] on cooldown, excluding", p.name());
                    return false;
                }
                // ③ Outbound health (TPM/RPM)
                if (!healthRegistry.isAvailable(p.name(), estimatedTokens)) {
                    log.debug("[{}] near outbound quota, excluding", p.name());
                    return false;
                }
                return true;
            })
            .collect(Collectors.toList());

    // Safety net: if all candidates filtered out, use all providers with a warning
    if (healthyCandidates.isEmpty()) {
        log.warn("All providers filtered by health checks — using full list as fallback");
        healthyCandidates = new ArrayList<>(providers);
    }

    // ── Layer 3: Strategy selection ─────────────────────────────────────────
    RoutingContext ctx = new RoutingContext(resolved, healthyCandidates,
            tenantContextHolder.getContext(), estimatedTokens);

    Exception lastException = null;
    List<LlmProvider> remaining = new ArrayList<>(healthyCandidates);

    while (!remaining.isEmpty()) {
        RoutingContext attempt = ctx.withCandidates(remaining);
        LlmProvider selected = routerStrategy.select(attempt);
        remaining.remove(selected);

        ChatCompletionRequest effectiveReq = substituteModel(resolved, selected);
        inFlightTracker.increment(selected.name());
        long startMs = System.currentTimeMillis();

        try {
            ChatCompletionResponse response = resilientComplete(selected, effectiveReq);

            // Post-success metrics
            latencyTracker.record(selected.name(), System.currentTimeMillis() - startMs);
            healthRegistry.recordOutbound(selected.name(),
                    response.usage() != null ? response.usage().promptTokens() : estimatedTokens,
                    response.usage() != null ? response.usage().completionTokens() : 0);
            return response;

        } catch (ModelNotFoundException mnfe) {
            // Intra-provider 404 retry (existing logic — unchanged)
            ...
        } catch (GatewayException ge) {
            lastException = ge;
            if (ge instanceof RateLimitException || ge instanceof ProviderUnavailableException) {
                cooldownCache.cooldown(selected.name());  // trigger cooldown on 429 / 503
            }
            if (!ge.isRetryable()) break;
        } catch (Exception ex) {
            lastException = ex;
            latencyTracker.recordTimeout(selected.name());
        } finally {
            inFlightTracker.decrement(selected.name());
        }
    }

    throw new RuntimeException("All providers exhausted", lastException);
}
```

---

## 8. Configuration Reference

```yaml
pointsman:
  routing:
    # ── Strategy selection ──────────────────────────────────────────────────
    strategy: weighted-random   # weighted-random | latency-based | cost-based |
                                # least-busy | rate-limit-aware | bandit
    latency-buffer-multiplier: 1.5   # for latency-based only
    default-provider: openai

    # ── Static weights (for weighted-random) ───────────────────────────────
    weights:
      openai:    60
      anthropic: 30
      ollama:    10

    # ── Cooldown settings ──────────────────────────────────────────────────
    cooldown-seconds: 5
    failure-rate-threshold: 0.5        # 50% failures triggers cooldown
    failure-threshold-min-requests: 5  # minimum sample before rate is computed

    # ── Provider rules (unchanged — used for primary candidate ordering) ───
    default-provider: openai
    rules:
      - provider: openai
        patterns: ["^gpt-", "^o[13]-", "^chatgpt-"]
      - provider: anthropic
        patterns: ["^claude-"]
      - provider: ollama
        patterns: ["^llama", "^mistral", "^phi", "^gemma", "^qwen", "^deepseek"]

  # ── Per-provider limits (used by health registry + rate-limit-aware) ─────
  providers:
    openai:
      rpm-limit: 10000
      tpm-limit: 2000000
      fallback-model: gpt-4o-mini
    anthropic:
      rpm-limit: 4000
      tpm-limit: 400000
      fallback-model: claude-haiku-4-5
    ollama:
      rpm-limit: 0        # 0 = unlimited
      tpm-limit: 0
      fallback-model: llama3.2

  # ── Model context windows ─────────────────────────────────────────────────
  model-context-windows:
    "gpt-4o":             128000
    "gpt-4o-mini":        128000
    "claude-opus-4-5":    200000
    "claude-sonnet-4-5":  200000
    "claude-haiku-4-5":   200000
    "llama3.2":           128000
    "mistral":             32768

  # ── Model costs (shared by cost-based strategy + budget controls) ─────────
  model-costs:
    "gpt-4o":           { input: 0.005,   output: 0.015 }
    "gpt-4o-mini":      { input: 0.00015, output: 0.0006 }
    "claude-opus-4-5":  { input: 0.015,   output: 0.075 }
    "claude-sonnet-4-5":{ input: 0.003,   output: 0.015 }
    "claude-haiku-4-5": { input: 0.001,   output: 0.005 }
    "llama3.2":         { input: 0.0,     output: 0.0 }
```

---

## 9. Strategy Comparison

| Strategy | I/O at routing time | Latency overhead | Best for |
|---|---|---|---|
| `weighted-random` | None | ~0 ms | Production default; when no specific problem to solve |
| `latency-based` | Redis GET (batched) | 2–5 ms | When providers have meaningfully different latency profiles |
| `cost-based` | None (in-memory table) | ~0 ms | Batch workloads; background processing; cost-sensitive tenants |
| `least-busy` | None (in-memory counter) | ~0 ms | When concurrency, not quota, is the bottleneck |
| `rate-limit-aware` | Redis MGET (reuses Layer 2) | 2–10 ms | When managing tight provider quota windows precisely |
| `bandit` | HTTP to policy service | 10–50 ms | Production with enough traffic to learn (~1000+ requests/day) |

**Latency budget:** All static strategies add < 10 ms to the routing decision.
The bandit adds 10–50 ms (policy service round-trip) but the 50 ms timeout means
it never adds more than that — it degrades to `weighted-random` under timeouts.

---

## 10. Implementation Timeline

### Week 7 (alongside Auth + Budget)
- `ModelContextWindowTable` — context window YAML config + estimation
- `ModelCostTable` — shared by `cost-based` strategy and budget controls
- `WeightedRandomStrategy` — replaces current hardcoded fallback order
- `CostBasedStrategy` — reuses `ModelCostTable` already being built
- Evolve `RouterStrategy` interface to accept `RoutingContext`
- Refactor `StaticRulesRouter` to implement new interface

### Week 8 (alongside Thompson Sampling bandit)
- `CooldownCache` — Redis TTL, triggered from `ModelRouter` catch blocks
- `ProviderHealthRegistry` — outbound RPM/TPM (already designed in `gateway-controls.md`)
- `LatencyTracker` — rolling 10-sample average per provider, Redis-backed
- `InFlightTracker` — in-memory `AtomicInteger` per provider
- `LeastBusyStrategy` — uses `InFlightTracker`
- `RateLimitAwareStrategy` — uses `ProviderHealthRegistry.getCurrentTpm()`
- `BanditStrategy` — calls policy service (Thompson Sampling)
- Update `ModelRouter` to full three-layer pipeline (replaces current loop)

### Week 9 (alongside LinUCB)
- `LatencyBasedStrategy` — uses `LatencyTracker` + buffer multiplier
- LinUCB upgrade to `BanditStrategy` (policy service side only)
- `RouterStrategyFactory` — selects strategy from config, with hot-reload via Actuator

---

## 11. Migration Path: Static → Bandit

The design deliberately makes switching strategies a one-line config change:

```yaml
# Start with zero overhead (recommended for first deployment)
pointsman.routing.strategy: weighted-random

# Add latency awareness once you observe latency variance between providers
pointsman.routing.strategy: latency-based

# Enable bandit once traffic volume is sufficient to learn from
# (rule of thumb: ~1,000+ requests/day so arms get meaningful signal)
pointsman.routing.strategy: bandit
```

No code changes, no restart required (hot-reload via Spring Actuator `@RefreshScope`
on `RoutingProperties` + `RouterStrategyFactory`).

**Recommendation:** Start with `weighted-random`. Move to `bandit` once you can
observe the reward signal (quality feedback) being populated. The common infrastructure
(latency tracking, health registry, cost table) is always running and immediately
available to the bandit as reward signal components the moment you switch.

---

## 12. What LiteLLM Does That We Do Not (v0.1 Scope Boundaries)

| LiteLTM feature | Our status |
|---|---|
| Multiple deployments per provider (multiple API keys for same provider) | Not in v0.1. We have one key per provider. v0.2 extension point: `LlmProvider` list per name |
| `allowed_fails` policy (N failures/minute before cooldown) | Simplified to failure-rate threshold. LiteLTM's per-minute window is a v0.2 refinement |
| Redis-backed Resilience4j circuit breaker state (shared across replicas) | In-memory CB per instance for v0.1. Redis-backed state is a v0.2 hardening item |
| `max_parallel_requests` enforcement per deployment | `InFlightTracker` counts but does not enforce a hard ceiling. Enforcement is a v0.2 add |
| `routing_strategy_args` per-deployment override | Global strategy in v0.1. Per-tenant strategy override is a v0.2 feature |
| TTFT (time-to-first-token) for streaming latency tracking | `LatencyTracker` records end-to-end. TTFT for streaming is a v0.2 improvement |
