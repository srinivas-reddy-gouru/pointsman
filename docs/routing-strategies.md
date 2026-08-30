# Routing Strategies — Static Fallback & Bandit Mode

> **Context:** The gateway ships with bandit-based adaptive routing (Thompson Sampling →
> LinUCB) as its headline feature. This document covers what happens when a user sets
> `pointsman.routing.strategy` to anything other than `bandit` — and how the common
> infrastructure underneath is shared by both modes.

---

## 0. Choosing a strategy

*This section describes what SHIPPED. Sections 1 through 12 below are the original design
document and predate several of the decisions here; where they disagree, this section is
the code.*

### The decision table

| Strategy | Optimises for | Needs configured | Needs feedback | Deterministic | What it does badly |
|---|---|---|---|---|---|
| `priority` | Nothing - first candidate always | candidate order | no | yes | Never spreads load. Candidate two serves only when candidate one fails, so a two-provider group is a one-provider group with a spare. |
| `weighted-random` | An operator's declared split | per-candidate `weight` | no | no | Cannot react to anything. A weight is a belief you typed once; it stays wrong until you retype it. |
| `round-robin` | Even attempt count | candidate order | no | yes | Even over ATTEMPTS, not over load: it counts requests, not the work in them, so it rotates evenly into a slower provider. |
| `random` | Nothing - uniform draw | nothing | no | no | Ignores every signal the gateway has, including price. Useful as a control arm, rarely as a policy. |
| `latency-based` (alias `latency`) | Observed end-to-end latency | nothing | no | yes, given state | Backward-looking: it chases the provider that was fast a minute ago. Every candidate must earn a sample after a restart, so the first N requests are cold-start probes rather than choices. |
| `cost-based` (alias `cost`) | Declared price | `input_per_1k` / `output_per_1k` on every model | no | yes | Ranks on the DECLARED price of a nominal 1k-in / 1k-out call, so it cannot tell a 10-token completion from a 4000-token one. It reads the price list, never your spend. |
| `least-busy` | In-flight concurrency | nothing | no | yes, given state | Degenerates into `priority` at low concurrency: zero in flight everywhere means every candidate ties, and the tie-break keeps candidate zero. It only starts choosing once you are actually loaded. |
| `rate-limit-aware` (alias `usage`) | Remaining TPM headroom | `provider-limits` per provider | no | yes, given state | Silent no-op without declared limits: no ceiling means infinite headroom for everyone, so every candidate ties and it becomes `priority`. |
| `bandit` | Learned reward (latency, relative cost, length sanity, any feedback) | the policy service; `pointsman.bandit.enabled` | **yes, to learn about quality** | no | Learns only from what it can observe. With no quality signal wired it optimises efficiency and calls it reward - see [what the router optimises](../README.md#what-the-router-optimises-exactly). Needs traffic: roughly 1000+ requests/day per arm before a posterior means much. |
| `lints` | The same, conditioned on request features | the policy service; the LinTS flag | **yes** | no | Everything above, plus a feature vector it needs enough traffic to fit. |

**Composable with all of the above:** `session-affinity: true` keeps a multi-turn conversation
on the provider it is already talking to, so the provider's prompt cache can hit. It is a
wrapper, not a rung - it decides whether the strategy above runs at all - so it pairs with any
row in the table. What it costs: a pinned conversation will not move to an arm the strategy
would now prefer, for up to five idle minutes.

### No strategy thinks about availability

This is worth stating plainly because it is the single most common thing to get wrong when
reading the table above, or when writing a strategy of your own.

**The filter chain runs before selection.** By the time a strategy sees a candidate list, every
candidate in it has already passed the capability gate, the context-window check, the budget
and model-rule gate, and the health filter - which excludes anything cooled by a 429, behind an
open circuit breaker, or with no live outbound credential. A strategy therefore never needs to
ask "is this provider up", and it must not try: a strategy that consults health is duplicating
a check that already ran, against staler state, and the two will disagree.

The corollary a strategy author needs: **the candidate list varies in size between requests, for
the same group.** Three candidates on one request and one on the next is normal, not an error.
Index arithmetic must survive it (`Math.floorMod`, not `%`), and per-group state must not assume
a fixed arity.

---

## 0.1 Writing your own strategy

The strategy ladder is an extension point, and it has been one since the first rung. Adding a
rung is one `@Component`; nothing needs to be registered, listed, or configured.

```java
package com.yourcompany.routing;

import dev.pointsman.gateway.routing.strategy.*;
import org.springframework.stereotype.Component;
import java.util.List;

@Component
public class BusinessHoursStrategy implements RoutingStrategy {

    @Override
    public String name() {
        return "business-hours";   // what an operator writes in `strategy:`
    }

    @Override
    public RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates) {
        // candidates is non-empty and ALREADY FILTERED. Never return null, never throw.
        RouteCandidate pick = isBusinessHours() ? candidates.get(0)
                : candidates.get(candidates.size() - 1);
        return RoutingDecision.of(pick, name());
    }
}
```

**What the registry does with it.** `RoutingStrategyRegistry` takes `List<RoutingStrategy>` in
its constructor, so Spring hands it every bean implementing the interface, including yours. It
indexes them by `name()`. A group configured `strategy: business-hours` then resolves to your
bean. There is no registration call and no list to add yourself to.

**The three-way name legality rule.** Your name resolves if any one of these holds:

1. It is in the built-in vocabulary (`RoutingStrategies`), which is the closed set of names this
   gateway ships.
2. **A bean is registered under it** - which is the case for yours. This branch exists precisely
   so that the extension point works: a custom strategy is legal whether or not it appears on any
   list the gateway maintains.
3. It is blank, meaning "use the configured default".

A name matching none of the three is a typo, and the gateway **refuses to start** rather than
silently falling back to the default. That refusal is why the second branch has to exist: without
it, a vocabulary-only check would reject every custom strategy at boot. Note the asymmetry that
makes the refusal safe - a name that IS in the vocabulary but whose bean is absent (a
feature-flagged strategy with its flag off) is legal and degrades to the default. A typo is
neither, and only a typo is refused.

**The contract, in full.** `candidates` is non-empty and already filtered. Return one of them.
Never return null and never throw - on any uncertainty, fall back to `candidates.get(0)`, which
is the highest-priority candidate. Routing must not be able to break a request.

**Two things to know if you keep state.** Key it by `context.groupName()`, which is the RESOLVED
group and is not always `context.requestedModel()` - the semantic path resolves a group from a
blank model, and the tier-downgrade path routes within a group the caller never named. And
remember your bean is a singleton shared by every group that names it: one counter on the bean is
one counter shared across unrelated groups, which is a defect this repo shipped and fixed in
`round-robin`.

**What you get for free.** Your decision flows through the same machinery as a built-in one: it
is logged to the propensity log (deterministic strategies log propensity 1.0), tagged on the
trace span, disclosed in the response headers, and subject to Gate 2 - which refuses the request
rather than silently re-routing if your strategy returns a candidate outside the allowed set.

**What you do not get.** Reward. Only the learning strategies mint a reward-correlatable decision
id; a custom strategy's decisions are logged but never fed back. If you want learning, the arm
you want is `bandit`.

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

> **Superseded by [section 0](#0-choosing-a-strategy).** The design-era table that stood here
> costed the bandit at 10-50 ms for a policy-service round trip per decision. That is not what
> shipped: the gateway samples published posteriors **in process**, so a bandit decision makes no
> network call and costs the same order as a static one. The policy service publishes parameters
> out of band and its absence degrades routing rather than blocking it. The table also predated
> the strategy aliases and `session-affinity`. Section 0 is the shipped behaviour; this section is
> kept for the design reasoning below it.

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
