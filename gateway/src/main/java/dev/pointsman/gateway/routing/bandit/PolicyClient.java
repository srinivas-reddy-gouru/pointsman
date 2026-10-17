package dev.pointsman.gateway.routing.bandit;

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
 * <p>The two calls are guarded differently, on purpose:
 * <ul>
 *   <li>{@link #fetchParameters} (the background poll) runs with NO circuit breaker and a configurable
 *       parameter-fetch budget (default 2 seconds): a failed poll is an expected, counted condition the registry's
 *       fail-static semantics absorb, not a fault to trip on.</li>
 *   <li>{@link #rewardOrThrow} runs inside a Resilience4j {@link CircuitBreaker} - opens at
 *       {@code pointsman.bandit.breaker.failure-rate-percent} (default 50) over the last 5 calls,
 *       stays open for {@code pointsman.bandit.breaker.open-seconds} (default 10), then probes 3
 *       half-open calls - with a budget of {@code pointsman.bandit.timeout-ms} times the configured reward multiplier (default 4), so a
 *       definitively-down learner fails fast and the reward queue drains by counted drops.</li>
 * </ul>
 *
 * <p>All calls use {@link WebClient#block()} under virtual threads — virtual threads
 * park efficiently during the await so there is no platform-thread starvation.
 *
 * <h2>Configuration</h2>
 * <pre>
 * pointsman.bandit.policy-service-url: http://localhost:8081
 * pointsman.bandit.timeout-ms:         50
 * </pre>
 */
@Component
@ConditionalOnProperty(name = "pointsman.bandit.enabled", havingValue = "true")
public class PolicyClient {

    private static final Logger log = LoggerFactory.getLogger(PolicyClient.class);

    private final WebClient      webClient;
    private final CircuitBreaker circuitBreaker;
    private final Duration parameterTimeout;
    private final Duration rewardTimeout;
    private final CircuitBreakerConfig breakerConfig;

    public PolicyClient(WebClient.Builder builder, dev.pointsman.gateway.config.PolicyServiceEndpoint endpoint,
            long timeoutMs, float failureRate, long openSeconds) {
        this(builder, endpoint, timeoutMs, failureRate, openSeconds, 2000, 4, 5, 3);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PolicyClient(
            WebClient.Builder webClientBuilder,
            // The address resolves in ONE place now - see PolicyServiceEndpoint, which carries
            // the reasoning about why the bandit override falls back to the shared base-url.
            dev.pointsman.gateway.config.PolicyServiceEndpoint endpoint,
            @Value("${pointsman.bandit.timeout-ms:50}") long timeoutMs,
            @Value("${pointsman.bandit.breaker.failure-rate-percent:50}") float breakerFailureRatePercent,
            @Value("${pointsman.bandit.breaker.open-seconds:10}") long breakerOpenSeconds,
            @Value("${pointsman.bandit.params-timeout-ms:2000}") long paramsTimeoutMs,
            @Value("${pointsman.bandit.reward-timeout-multiplier:4}") int rewardTimeoutMultiplier,
            @Value("${pointsman.bandit.breaker.window-size:5}") int breakerWindowSize,
            @Value("${pointsman.bandit.breaker.half-open-calls:3}") int halfOpenCalls) {
        if (timeoutMs < 1 || paramsTimeoutMs < 1 || rewardTimeoutMultiplier < 1
                || breakerWindowSize < 1 || halfOpenCalls < 1 || breakerOpenSeconds < 1)
            throw new IllegalArgumentException("pointsman.bandit timeouts, multiplier and breaker sizes must be positive");
        this.parameterTimeout = Duration.ofMillis(paramsTimeoutMs);
        this.rewardTimeout = Duration.ofMillis(Math.multiplyExact(timeoutMs, rewardTimeoutMultiplier));
        String baseUrl = endpoint.banditUrl();

        this.webClient = webClientBuilder
                .baseUrl(baseUrl)
                .defaultHeader("Content-Type", "application/json")
                .build();

        // The full breaker window is operator-configurable; defaults preserve the shipped behavior.
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .failureRateThreshold(breakerFailureRatePercent)
                .slidingWindowSize(breakerWindowSize)
                .waitDurationInOpenState(Duration.ofSeconds(breakerOpenSeconds))
                .permittedNumberOfCallsInHalfOpenState(halfOpenCalls)
                .build();
        this.circuitBreaker = CircuitBreaker.of("policy-service", config);
        this.breakerConfig = config;

        log.info("PolicyClient configured: url={} params-timeout={}ms reward-timeout={}ms breaker={}%/{}s window={} half-open={}",
                baseUrl, parameterTimeout.toMillis(), rewardTimeout.toMillis(),
                breakerFailureRatePercent, breakerOpenSeconds, breakerWindowSize, halfOpenCalls);
    }

    /** The learner breaker's configuration as built, so the lifted parameters are pinned. */
    public CircuitBreakerConfig breakerConfig() {
        return breakerConfig;
    }

    /**
     * Fetches the published bandit parameters (WP3 1b). Configurable background-poll budget (default 2s), no circuit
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
                    .timeout(parameterTimeout)
                    .block();
            if (doc == null) {
                return Optional.empty();
            }
            Map<String, Map<String, ThompsonSampling.Beta>> keys = new HashMap<>();
            // R7: the original seed strength rides ALONGSIDE the posterior, never inside it - the
            // sampler draws from Beta(α,β) whatever produced them, and nothing on the sampling
            // path branches on how an arm was seeded.
            Map<String, Map<String, Double>> originalSeedStrength = new HashMap<>();
            Map<String, Map<String, BanditParameters.Coverage>> coverage = new HashMap<>();
            doc.keys().forEach((key, arms) -> {
                Map<String, ThompsonSampling.Beta> byArm = new HashMap<>();
                Map<String, Double> strengthByArm = new HashMap<>();
                Map<String, BanditParameters.Coverage> coverageByArm = new HashMap<>();
                arms.arms().forEach((arm, b) -> {
                    byArm.put(arm, new ThompsonSampling.Beta(b.alpha(), b.beta()));
                    if (b.originalSeedStrength() > 0) {
                        strengthByArm.put(arm, b.originalSeedStrength());
                    }
                    if (b.observed() != null) {
                        coverageByArm.put(arm, new BanditParameters.Coverage(b.observed(),
                                b.rated() == null ? 0L : b.rated()));
                    }
                });
                keys.put(key, Map.copyOf(byArm));
                if (!strengthByArm.isEmpty()) {
                    originalSeedStrength.put(key, Map.copyOf(strengthByArm));
                }
                if (!coverageByArm.isEmpty()) {
                    coverage.put(key, Map.copyOf(coverageByArm));
                }
            });
            Map<String, Map<String, LinTSSampling.Arm>> lints = new HashMap<>();
            if (doc.lintsKeys() != null) {
                doc.lintsKeys().forEach((key, arms) -> {
                    Map<String, LinTSSampling.Arm> byArm = new HashMap<>();
                    arms.arms().forEach((arm, a) -> {
                        double[] theta = a.theta().stream().mapToDouble(Double::doubleValue).toArray();
                        double[][] chol = a.chol().stream()
                                .map(row -> row.stream().mapToDouble(Double::doubleValue).toArray())
                                .toArray(double[][]::new);
                        byArm.put(arm, new LinTSSampling.Arm(theta, chol));
                    });
                    lints.put(key, Map.copyOf(byArm));
                });
            }
            return Optional.of(new BanditParameters(doc.version(), Map.copyOf(keys),
                    System.currentTimeMillis(), Map.copyOf(lints), Map.copyOf(originalSeedStrength),
                    Map.copyOf(coverage)));
        } catch (Exception e) {
            log.debug("PolicyClient.fetchParameters failed (registry stays on last snapshot): {}",
                    e.getMessage());
            return Optional.empty();
        }
    }

    /** Wire shape of GET /policy/parameters. */
    record ParametersDoc(long version, String sampler, Map<String, KeyArms> keys,
                         @com.fasterxml.jackson.annotation.JsonProperty("lints_keys")
                         Map<String, LinTSKeyDto> lintsKeys) {
        record KeyArms(Map<String, BetaDto> arms) { }
        // `original_seed_strength` (the learner's name since R8; it was `seeded` until the
        // September 2026 review) is ADDITIVE and defaults to 0 when a learner does not publish
        // it (Jackson leaves a missing primitive at 0, and unknown-property failure is off), so
        // an older learner and a newer gateway keep working - the same posture as `change_points`.
        // ts2: `observed` and `rated` are published for ts2 keys only (null otherwise, and from an older learner)
        record BetaDto(double alpha, double beta,
                       @com.fasterxml.jackson.annotation.JsonProperty("original_seed_strength")
                       double originalSeedStrength,
                       Long observed, Long rated) { }
        record LinTSKeyDto(Map<String, LinTSArmDto> arms) { }
        record LinTSArmDto(java.util.List<Double> theta, java.util.List<java.util.List<Double>> chol) { }
    }

    /**
     * Sends one reward update, PROPAGATING failure — the bounded retry in {@code RewardReporter}
     * owns the retry/drop decision (WP3 1d), so this must not swallow. The circuit breaker still
     * wraps the call: a definitively-down learner fails fast, letting the reward queue drain by
     * counted drops instead of waiting out timeouts item by item.
     */
    public void rewardOrThrow(PolicyRewardRequest request) {
        circuitBreaker.executeRunnable(() ->
                webClient.post()
                        .uri("/policy/reward")
                        .bodyValue(request)
                        .retrieve()
                        .toBodilessEntity()
                        .timeout(rewardTimeout)
                        .block());
    }
}
