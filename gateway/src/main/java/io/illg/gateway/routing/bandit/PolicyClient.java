package io.illg.gateway.routing.bandit;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.Optional;

/**
 * HTTP client for the Python policy service ({@code POST /policy/decide} and
 * {@code POST /policy/reward}).
 *
 * <p>A Resilience4j {@link CircuitBreaker} wraps every call:
 * <ul>
 *   <li>Opens after 50 % failure rate over the last 5 calls.</li>
 *   <li>Stays open for 10 seconds, then enters half-open to probe 3 calls.</li>
 * </ul>
 * When the breaker is open (or a call times out) the caller receives
 * {@link Optional#empty()} and falls back to {@code weighted-random}.
 *
 * <p>All calls use {@link WebClient#block()} under virtual threads — virtual threads
 * park efficiently during the await so there is no platform-thread starvation.
 *
 * <h2>Configuration</h2>
 * <pre>
 * illg.bandit.policy-service-url: http://localhost:8081
 * illg.bandit.timeout-ms:         50
 * </pre>
 */
@Component
@ConditionalOnProperty(name = "illg.bandit.enabled", havingValue = "true")
public class PolicyClient {

    private static final Logger log = LoggerFactory.getLogger(PolicyClient.class);

    private final WebClient      webClient;
    private final CircuitBreaker circuitBreaker;
    private final Duration       timeout;

    public PolicyClient(
            WebClient.Builder webClientBuilder,
            @Value("${illg.bandit.policy-service-url:http://localhost:8081}") String baseUrl,
            @Value("${illg.bandit.timeout-ms:50}") long timeoutMs) {

        this.webClient = webClientBuilder
                .baseUrl(baseUrl)
                .defaultHeader("Content-Type", "application/json")
                .build();
        this.timeout = Duration.ofMillis(timeoutMs);

        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .failureRateThreshold(50f)
                .slidingWindowSize(5)
                .waitDurationInOpenState(Duration.ofSeconds(10))
                .permittedNumberOfCallsInHalfOpenState(3)
                .build();
        this.circuitBreaker = CircuitBreaker.of("policy-service", config);

        log.info("PolicyClient configured: url={} timeout={}ms", baseUrl, timeoutMs);
    }

    /**
     * Asks the policy service to pick an arm.
     *
     * @return the decision, or {@link Optional#empty()} on timeout / CB open
     */
    public Optional<PolicyDecideResponse> decide(PolicyDecideRequest request) {
        try {
            PolicyDecideResponse response = circuitBreaker.executeCallable(() ->
                    webClient.post()
                            .uri("/policy/decide")
                            .bodyValue(request)
                            .retrieve()
                            .bodyToMono(PolicyDecideResponse.class)
                            .timeout(timeout)
                            .block());
            return Optional.ofNullable(response);
        } catch (Exception e) {
            log.warn("PolicyClient.decide failed (falling back to weighted-random): {}",
                    e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Sends a reward update to the policy service (fire-and-forget, best-effort).
     * Callers should invoke this from an {@code @Async} context so it's off the hot path.
     */
    public void reward(PolicyRewardRequest request) {
        try {
            circuitBreaker.executeRunnable(() ->
                    webClient.post()
                            .uri("/policy/reward")
                            .bodyValue(request)
                            .retrieve()
                            .toBodilessEntity()
                            .timeout(timeout.multipliedBy(4))  // reward has more time than decide
                            .block());
        } catch (Exception e) {
            log.debug("PolicyClient.reward failed (non-fatal): {}", e.getMessage());
        }
    }
}
