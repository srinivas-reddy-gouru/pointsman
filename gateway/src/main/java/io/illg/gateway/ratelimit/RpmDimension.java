package io.illg.gateway.ratelimit;

import io.illg.gateway.identity.IdentityBundle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Requests-per-minute — the clean happy path: {@code cost = 1}, hard, pre-call, straight through the
 * orchestrator's {@link RateLimiter#acquire}. No reconcile (a request is one request). <b>Fails OPEN</b>:
 * a Redis outage must not throttle valid traffic, so a store failure admits.
 */
@Component
@ConditionalOnProperty(name = "illg.redis.enabled", havingValue = "true")
public class RpmDimension {

    private static final Logger log = LoggerFactory.getLogger(RpmDimension.class);

    private final RateLimiter limiter;
    private final RateLimitStrategyRegistry strategies;
    private final RateLimitProperties props;

    public RpmDimension(RateLimiter limiter, RateLimitStrategyRegistry strategies, RateLimitProperties props) {
        this.limiter = limiter;
        this.strategies = strategies;
        this.props = props;
    }

    /**
     * Acquire an RPM slot (cost 1) and return a releasable {@link RpmHold}, so the gateway can roll the
     * increment back if a later dimension denies. Fails OPEN on a store outage.
     */
    public RpmHold acquire(IdentityBundle bundle, String model, String requestType) {
        List<ScopeRule> scopes = limiter.scopesFor(bundle, "rpm", model, requestType,
                RateLimiter.RPM, props.getGlobalRpm(), props.getRpmWindowMillis(),
                strategies.get(props.getStrategy()));
        try {
            return RpmHold.of(limiter, limiter.acquireReserving(scopes, 1));
        } catch (RateLimitStoreException storeDown) {
            log.warn("RPM store unavailable — failing OPEN (admitting): {}", storeDown.toString());
            return RpmHold.failedOpen();
        }
    }

    /** Convenience hard check (no rollback handle), where the increment always sticks. */
    public LimitResult check(IdentityBundle bundle, String model, String requestType) {
        RpmHold hold = acquire(bundle, model, requestType);
        return hold.allowed() ? LimitResult.allow() : LimitResult.deny(hold.rejectedScope(), "rpm");
    }
}
