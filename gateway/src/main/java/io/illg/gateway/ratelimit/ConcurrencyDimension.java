package io.illg.gateway.ratelimit;

import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.identity.IdentityBundle.Limits;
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
@ConditionalOnProperty(name = "illg.redis.enabled", havingValue = "true")
public class ConcurrencyDimension {

    private static final Logger log = LoggerFactory.getLogger(ConcurrencyDimension.class);

    private final ConcurrencyGauge gauge;

    public ConcurrencyDimension(ConcurrencyGauge gauge) {
        this.gauge = gauge;
    }

    public ConcurrencySlot admit(IdentityBundle bundle, String model, String requestType, String requestId) {
        List<ConcScope> scopes = concurrencyScopes(bundle);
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

    private static List<ConcScope> concurrencyScopes(IdentityBundle bundle) {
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
        return scopes;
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
