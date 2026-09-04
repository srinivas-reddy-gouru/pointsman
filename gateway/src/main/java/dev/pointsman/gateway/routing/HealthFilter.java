package dev.pointsman.gateway.routing;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Health filter: drops candidates that are currently unavailable due to either a tripped circuit
 * breaker or an active rate-limit cooldown, so the strategy only picks — and the fallback chain
 * only contains — providers that are ready to accept traffic.
 *
 * <h2>Arc G: the question changed meaning, not just key</h2>
 * This used to ask "is this deployment cooled". Since the cooldown write re-keys to the MEMBER
 * that served, it asks {@link ProviderCredentialPool#available} - "does this deployment have any
 * live outbound key". One 429 on one key no longer removes a provider whose other key is fresh;
 * a deployment whose every key is cooled still leaves the candidate set, exactly as before. A
 * provider that expresses no credentials at all falls through to the deployment-keyed cooldown
 * byte for byte.
 *
 * <h2>Two independent signals</h2>
 * <ul>
 *   <li><b>Circuit breaker OPEN</b> — provider has failed repeatedly over the CB window
 *       (sustained degradation, minutes-scale). HALF_OPEN passes so the CB probe can fire.</li>
 *   <li><b>Rate-limit cooldown</b> — provider returned HTTP 429 within the last
 *       {@code pointsman.routing.cooldown-seconds} seconds (seconds-scale). Suppresses the
 *       thundering-herd of retries that follow a single rate-limit response. See
 *       {@link CooldownCache} for multi-instance Redis vs. local-fallback design.</li>
 * </ul>
 *
 * <p>If <em>every</em> candidate is unavailable the filter degrades gracefully to the full set
 * rather than failing the request with zero candidates — the strategy picks one, the provider
 * returns an error, and the existing fallback chain handles it.
 */
@Component
public class HealthFilter implements RouteFilter {

    private static final Logger log = LoggerFactory.getLogger(HealthFilter.class);

    private final CircuitBreakerRegistry cbRegistry;
    private final CooldownCache cooldownCache;
    private final ProviderCredentialPool credentials;

    /** REQUIRED, not optional: with the cooldown write re-keyed to the member that served, a
     *  filter still asking "is this deployment cooled" would never exclude anything. Wiring the
     *  pool in cannot be forgotten, because there is no constructor without it. */
    /** Bare fixtures: nothing counts. */
    public HealthFilter(CircuitBreakerRegistry cbRegistry, CooldownCache cooldownCache,
                        ProviderCredentialPool credentials) {
        this(cbRegistry, cooldownCache, credentials, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public HealthFilter(CircuitBreakerRegistry cbRegistry, CooldownCache cooldownCache,
                        ProviderCredentialPool credentials,
                        io.micrometer.core.instrument.MeterRegistry meters) {
        this.cbRegistry   = cbRegistry;
        this.cooldownCache = cooldownCache;
        this.credentials  = credentials;
        this.meters       = meters;
    }

    private final io.micrometer.core.instrument.MeterRegistry meters;

    /**
     * A dropped candidate is a counted candidate, by CAUSE. Until 2026-09-03 the drop was an
     * unnamed "x/y healthy" INFO line, so on every aggregate surface an arm excluded for hours
     * looked identical to an arm the sampler never favoured (the wedged-breaker incident read
     * as under-exploration for nine hours). The information boundary is unchanged: this is an
     * operator meter, never a response header.
     */
    private void countExcluded(RouteCandidate c, String cause) {
        if (meters == null) return;
        io.micrometer.core.instrument.Counter.builder("pointsman.routing.health_excluded")
                .description("Candidates dropped before selection, by cause (breaker or cooldown)")
                .tag("provider", c.providerName()).tag("model", c.model()).tag("cause", cause)
                .register(meters)
                .increment();
    }

    @Override
    public String name() {
        return "health";
    }

    @Override
    public int order() {
        return 30;
    }

    @Override
    public List<RouteCandidate> apply(List<RouteCandidate> candidates, RouteContext context) {
        // The pre-attempt half of REQ-S9-03: under X-Route-Mode: consistency the PINNED model's
        // candidates are exempt from health dropping. Cooldown and breaker state are ADVISORY -
        // a 5s heuristic and a latch the wedged-breaker finding proved can be stale for hours -
        // and the caller's header says "this model or an error", so advisory state must never
        // substitute a different model. The attempt itself is the probe: an open breaker still
        // rejects locally (CallNotPermitted, no provider contact) and the ladder's consistency
        // exhaustion turns the REAL outcome into the typed refusal. Measured before this exemption:
        // 537 of 600 requests to a pinned model were silently served by the fallback tail.
        String pinned = consistencyPinnedModel(context);
        List<RouteCandidate> healthy = new java.util.ArrayList<>(candidates.size());
        for (RouteCandidate c : candidates) {
            if (pinned != null && pinned.equals(c.model())) {
                healthy.add(c);
            } else if (isBreakerOpen(c.providerName())) {                  // breaker stays per-PROVIDER (5xx)
                countExcluded(c, "breaker");
            } else if (!credentials.available(c)) {                         // ANY live outbound key (Arc G)
                countExcluded(c, "cooldown");
            } else {
                healthy.add(c);
            }
        }

        if (healthy.isEmpty()) {
            log.warn("[group '{}'] health filter: all {} candidates unavailable "
                            + "(circuit-open or rate-limit cooldown) — using full list as fallback",
                    context.groupName(), candidates.size());
            return candidates;
        }
        if (healthy.size() < candidates.size()) {
            log.info("[group '{}'] health filter: {}/{} candidates healthy",
                    context.groupName(), healthy.size(), candidates.size());
        }
        return healthy;
    }

    /** The model a consistency-mode request pinned (Gate-1 Target), or null when this request
     *  carries no such promise - group requests have no pinned model pre-choice, and legacy/unit
     *  callers carry no directives (both behave exactly as before). */
    private static String consistencyPinnedModel(RouteContext context) {
        if (context == null || context.directives() == null || !context.directives().consistency()
                || context.pipeline() == null) {
            return null;
        }
        return context.pipeline().outcome() instanceof
                dev.pointsman.gateway.routing.ResolutionOutcome.Target(String modelId, var r, var d)
                ? modelId : null;
    }

    /** True when the provider's breaker is OPEN / FORCED_OPEN; HALF_OPEN passes so recovery can be tried. */
    private boolean isBreakerOpen(String providerName) {
        // Through the one derivation: this filter looks FIRST on every request, and a by-name
        // lookup created a row-backed breaker without the recording rule (ProviderBreakers).
        CircuitBreaker.State state = ProviderBreakers.forProvider(cbRegistry, providerName).getState();
        return state == CircuitBreaker.State.OPEN || state == CircuitBreaker.State.FORCED_OPEN;
    }
}
