package io.illg.gateway.ratelimit;

import io.illg.gateway.identity.IdentityBundle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Tokens-per-minute — estimate-before / reconcile-after. {@link #reserve} acquires an <em>estimated</em>
 * token cost before the provider call; the caller {@link TpmReservation#reconcile}s with the real count
 * afterwards (even on a partial/error/streaming completion). <b>Fails OPEN</b>: a Redis outage admits and
 * the reservation reconciles to nothing.
 */
@Component
@ConditionalOnProperty(name = "illg.redis.enabled", havingValue = "true")
public class TpmDimension {

    private static final Logger log = LoggerFactory.getLogger(TpmDimension.class);

    private final RateLimiter limiter;
    private final RateLimitStrategyRegistry strategies;
    private final RateLimitProperties props;

    public TpmDimension(RateLimiter limiter, RateLimitStrategyRegistry strategies, RateLimitProperties props) {
        this.limiter = limiter;
        this.strategies = strategies;
        this.props = props;
    }

    public TpmReservation reserve(IdentityBundle bundle, String model, String requestType, long estimatedTokens) {
        List<ScopeRule> scopes = limiter.scopesFor(bundle, "tpm", model, requestType,
                RateLimiter.TPM, props.getGlobalTpm(), props.getTpmWindowMillis(),
                strategies.get(props.getStrategy()));
        try {
            return TpmReservation.of(limiter, limiter.acquireReserving(scopes, estimatedTokens));
        } catch (RateLimitStoreException storeDown) {
            log.warn("TPM store unavailable — failing OPEN (admitting): {}", storeDown.toString());
            return TpmReservation.failedOpen();
        }
    }
}
