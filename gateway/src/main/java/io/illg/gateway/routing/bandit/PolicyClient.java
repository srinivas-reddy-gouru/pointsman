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
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * HTTP client for the Python policy service ({@code GET /policy/parameters} and
 * {@code POST /policy/reward}) — since WP3 1b the service is a background learner, never a
 * per-request dependency.
 *
 * <p>A Resilience4j {@link CircuitBreaker} wraps every call:
 * <ul>
 *   <li>Opens after 50 % failure rate over the last 5 calls.</li>
 *   <li>Stays open for 10 seconds, then enters half-open to probe 3 calls.</li>
 * </ul>
 * The breaker guards the reward path; parameter polls are plain best-effort fetches.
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
     * Fetches the published bandit parameters (WP3 1b). Background-poll budget (2s), no circuit
     * breaker — a failed poll is an expected, counted condition handled by the registry's
     * fail-static semantics, not a fault to trip on. The per-request decide() call this client
     * used to make — and its 50ms hot-path budget — no longer exist: sampling is in-process.
     */
    public Optional<BanditParameters> fetchParameters() {
        try {
            ParametersDoc doc = webClient.get()
                    .uri("/policy/parameters")
                    .retrieve()
                    .bodyToMono(ParametersDoc.class)
                    .timeout(Duration.ofSeconds(2))
                    .block();
            if (doc == null) {
                return Optional.empty();
            }
            Map<String, Map<String, ThompsonSampling.Beta>> keys = new HashMap<>();
            doc.keys().forEach((key, arms) -> {
                Map<String, ThompsonSampling.Beta> byArm = new HashMap<>();
                arms.arms().forEach((arm, b) -> byArm.put(arm, new ThompsonSampling.Beta(b.alpha(), b.beta())));
                keys.put(key, Map.copyOf(byArm));
            });
            return Optional.of(new BanditParameters(doc.version(), Map.copyOf(keys), System.currentTimeMillis()));
        } catch (Exception e) {
            log.debug("PolicyClient.fetchParameters failed (registry stays on last snapshot): {}",
                    e.getMessage());
            return Optional.empty();
        }
    }

    /** Wire shape of GET /policy/parameters. */
    record ParametersDoc(long version, String sampler, Map<String, KeyArms> keys) {
        record KeyArms(Map<String, BetaDto> arms) { }
        record BetaDto(double alpha, double beta) { }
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
