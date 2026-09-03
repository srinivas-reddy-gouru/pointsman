package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.IdentityBundle.Limits;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Live concurrency — <b>held for the request lifetime</b>, not charged per request. {@link #admit} takes a
 * sorted-set slot at every scope with a concurrency limit (key → … → org, skipping null parents),
 * first-over-wins with rollback of the already-admitted scopes; the returned {@link ConcurrencySlot} is
 * held until the request ends and its {@code release()} MUST run in a {@code finally} / stream
 * {@code doFinally} (disconnect- and error-safe). <b>Fails OPEN</b>: a store outage admits.
 */
@Component
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class ConcurrencyDimension {

    private static final Logger log = LoggerFactory.getLogger(ConcurrencyDimension.class);

    private final ConcurrencyGauge gauge;
    private final RateLimitProperties properties;

    public ConcurrencyDimension(ConcurrencyGauge gauge, RateLimitProperties properties) {
        this.gauge = gauge;
        this.properties = properties;
    }

    /** Keyed by scope alone since inception - this dimension never took the model/request-type
     *  partition, which is part of why the partition elsewhere was a defect and not a design. */
    public ConcurrencySlot admit(IdentityBundle bundle, String requestId) {
        List<ConcScope> scopes = concurrencyScopes(bundle, properties.getGlobalConcurrency());
        List<ConcScope> held = new ArrayList<>(scopes.size());
        try {
            for (ConcScope scope : scopes) {
                if (gauge.admit(scope.scopeId(), scope.limit(), requestId)) {
                    held.add(scope);
                } else {
                    // first-over-wins: this scope is at capacity → release the slots we already took, deny.
                    releaseAll(held, requestId);
                    return ConcurrencySlot.denied(scope.label());
                }
            }
            return ConcurrencySlot.held(gauge, held, requestId);
        } catch (RuntimeException storeDown) {
            log.warn("Concurrency store unavailable — failing OPEN (admitting): {}", storeDown.toString());
            releaseAll(held, requestId);   // best-effort cleanup of anything admitted before the failure
            return ConcurrencySlot.failedOpen();
        }
    }

    private void releaseAll(List<ConcScope> held, String requestId) {
        for (ConcScope scope : held) {
            try {
                gauge.release(scope.scopeId(), requestId);
            } catch (RuntimeException ignore) {
                // best-effort; the gauge's score-eviction reclaims anything missed
            }
        }
    }

    private static List<ConcScope> concurrencyScopes(IdentityBundle bundle, Long globalLimit) {
        List<ConcScope> scopes = new ArrayList<>(4);
        String keyScope = bundle.keyId() != null ? "key=" + bundle.keyId() : "key=anon";
        addConc(scopes, "key", keyScope, bundle.keyLimits());
        if (bundle.userId() != null) {
            addConc(scopes, "user", "user=" + bundle.userId(), bundle.userLimits());
        }
        if (bundle.appId() != null) {
            addConc(scopes, "app", "app=" + bundle.appId(), bundle.appLimits());
        }
        if (bundle.orgId() != null) {
            addConc(scopes, "org", "org=" + bundle.orgId(), bundle.orgLimits());
        }
        addGlobalConc(scopes, globalLimit);
        return scopes;
    }

    /**
     * Phase-0 lying-control fix: the ENGINE-GLOBAL concurrency ceiling
     * ({@code pointsman.ratelimit.global-concurrency}) was bound, and LimitClamp clamped every tenant
     * write against it, while this dimension built no global scope at all - so the operator set a
     * platform cap, the admin surface enforced it on paper, and the data plane never applied it.
     * Shape copied from the since-retired {@code RateLimiter#scopesFor} (which always added its
     * global scope; {@link LimitRuleEngine} is its successor):
     * present only when configured positive, so an unset ceiling adds no counter.
     */
    private static void addGlobalConc(List<ConcScope> scopes, Long globalLimit) {
        if (globalLimit != null && globalLimit > 0) {
            scopes.add(new ConcScope("global", "global", globalLimit));
        }
    }

    private static void addConc(List<ConcScope> scopes, String label, String scopeId, Limits limits) {
        if (limits == null || limits.concurrency() == null || limits.concurrency() <= 0) {
            return;
        }
        scopes.add(new ConcScope(label, scopeId, limits.concurrency()));
    }

    /** One concurrency scope: its label, the gauge scope id (the gauge namespaces it), and the limit. */
    record ConcScope(String label, String scopeId, long limit) {
    }
}
