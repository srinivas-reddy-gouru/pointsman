package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.exception.RateLimitException;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.slf4j.MDC;

import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * ONE governed provider attempt for callers outside the router's ladder (review 10, C4): the quality cascade's
 * escalation, the judge and alternative-answer generation. Exactly one send, never a retry or a failover, and under
 * the same controls a routed attempt gets:
 * <ul>
 *   <li>breaker ADMISSION - {@code tryAcquirePermission}, so an OPEN breaker refuses and a HALF_OPEN breaker's probe
 *       permits are counted - and the OUTCOME recorded (success or the error, through the breaker's own recording
 *       rule), so repeated failures open it;</li>
 *   <li>provider capacity ({@link ProviderHealthRegistry#isAvailable}) and the outbound KEY selected through the
 *       credential pool exactly as {@code ModelRouter} selects it, carried to the adapter on this thread; a pool whose
 *       every key is cooling refuses rather than letting the adapter default to its first member;</li>
 *   <li>the outbound tally under the provider and the key that served, and a 429 cools that key.</li>
 * </ul>
 * A refusal throws {@link NotDispatchedException} BEFORE anything is sent, so the caller can release its reservation as
 * proven unsent. Billing ownership is the caller's: nothing here touches a tenant budget or ledger.
 *
 * <p>Must run on the thread that calls the adapter: the selected key rides MDC, which is thread-local.
 */
public class SingleAttemptDispatch {

    /** Thrown before any send: the attempt was refused by the dispatch controls and nothing left the gateway. */
    public static final class NotDispatchedException extends RuntimeException {
        private final String reason;

        public NotDispatchedException(String reason) {
            super("auxiliary attempt not dispatched: " + reason);
            this.reason = reason;
        }

        public String reason() {
            return reason;
        }
    }

    private final ProviderCredentialPool credentials;
    private final CircuitBreakerRegistry breakers;
    private final ProviderHealthRegistry health;

    public SingleAttemptDispatch(ProviderCredentialPool credentials, CircuitBreakerRegistry breakers,
                                 ProviderHealthRegistry health) {
        this.credentials = credentials;
        this.breakers = breakers;
        this.health = health;
    }

    public ChatCompletionResponse complete(LlmProvider provider, RouteCandidate candidate, ChatCompletionRequest request) {
        int estimated = RequestProfile.of(request).estimatedTokens();
        if (health != null && !health.isAvailable(provider.name(), estimated)) {
            throw new NotDispatchedException("provider_at_capacity");
        }
        if (!credentials.available(candidate)) {
            throw new NotDispatchedException("no_live_credential");
        }
        CircuitBreaker breaker = ProviderBreakers.forProvider(breakers, provider.name());
        if (!breaker.tryAcquirePermission()) {
            throw new NotDispatchedException("breaker_not_permitted");
        }
        Optional<RegistrySnapshot.ProviderCredential> member = credentials.select(candidate, estimated);
        String prior = MDC.get(ModelRouter.PROVIDER_CREDENTIAL);
        member.ifPresentOrElse(m -> MDC.put(ModelRouter.PROVIDER_CREDENTIAL, m.id().toString()),
                () -> MDC.remove(ModelRouter.PROVIDER_CREDENTIAL));
        long start = System.nanoTime();
        try {
            ChatCompletionResponse response = provider.complete(request);
            breaker.onSuccess(System.nanoTime() - start, TimeUnit.NANOSECONDS);
            if (health != null && response != null && response.usage() != null) {
                health.recordOutbound(provider.name(), member.map(ProviderCredentialPool::tallyKey).orElse(null),
                        response.usage().promptTokens(), response.usage().completionTokens());
            }
            return response;
        } catch (RuntimeException | Error failure) {
            breaker.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, failure);
            if (failure instanceof RateLimitException && member.isPresent()) {
                credentials.cooldown(candidate.id(), member.get());
            }
            throw failure;
        } finally {
            if (prior == null) {
                MDC.remove(ModelRouter.PROVIDER_CREDENTIAL);
            } else {
                MDC.put(ModelRouter.PROVIDER_CREDENTIAL, prior);
            }
        }
    }
}
