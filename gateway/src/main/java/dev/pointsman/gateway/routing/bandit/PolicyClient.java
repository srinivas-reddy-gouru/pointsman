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
public class PolicyClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(PolicyClient.class);

    private final WebClient      webClient;
    private final WebClient      rewardWebClient;
    private final reactor.netty.resources.LoopResources rewardLoops;
    private final reactor.netty.resources.ConnectionProvider rewardConnections;
    private final reactor.core.scheduler.Scheduler rewardCancellationScheduler;
    private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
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
                // a typed refusal means the learner is UP and answered: never a failure toward opening the breaker
                .ignoreExceptions(RewardRefused.class)
                .failureRateThreshold(breakerFailureRatePercent)
                .slidingWindowSize(breakerWindowSize)
                .waitDurationInOpenState(Duration.ofSeconds(breakerOpenSeconds))
                .permittedNumberOfCallsInHalfOpenState(halfOpenCalls)
                .build();
        this.circuitBreaker = CircuitBreaker.of("policy-service", config);
        this.breakerConfig = config;

        // A timeout can otherwise cancel while Spring is subscribing to a just-arrived response body.
        // Serialize reward cancellation with that body's HTTP event loop, including caller interruption.
        // A private pool ensures every reward connection uses this one loop; parameter polling is unchanged.
        this.rewardLoops = reactor.netty.resources.LoopResources.create("policy-reward-http", -1, 1, true, false);
        this.rewardConnections = reactor.netty.resources.ConnectionProvider.builder("policy-reward")
                .maxConnections(2).pendingAcquireMaxCount(8).pendingAcquireTimeout(rewardTimeout).build();
        this.rewardCancellationScheduler = reactor.core.scheduler.Schedulers.fromExecutor(rewardLoops.onClient(false).next());
        try {
            var transport = reactor.netty.http.client.HttpClient.create(rewardConnections).runOn(rewardLoops, false);
            this.rewardWebClient = webClientBuilder.clone()
                    .clientConnector(new org.springframework.http.client.reactive.ReactorClientHttpConnector(transport))
                    .baseUrl(baseUrl)
                    .defaultHeader("Content-Type", "application/json")
                    .build();
        } catch (RuntimeException failure) {
            close();
            throw failure;
        }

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
            ParametersDoc.HistoryDto h = doc.history();
            lastHistory = h == null ? null : new LearnerHistory(h.windowMs(), h.skewMs(), h.envelopeTtlMs(),
                    h.watermarkMs(), h.ts2Events(), h.ts2Limit(), h.utilization());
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
                         Map<String, LinTSKeyDto> lintsKeys,
                         HistoryDto history) {
        record HistoryDto(@com.fasterxml.jackson.annotation.JsonProperty("window_ms") long windowMs,
                          @com.fasterxml.jackson.annotation.JsonProperty("skew_ms") long skewMs,
                          @com.fasterxml.jackson.annotation.JsonProperty("envelope_ttl_ms") long envelopeTtlMs,
                          @com.fasterxml.jackson.annotation.JsonProperty("watermark_ms") long watermarkMs,
                          @com.fasterxml.jackson.annotation.JsonProperty("ts2_events") long ts2Events,
                          @com.fasterxml.jackson.annotation.JsonProperty("ts2_limit") long ts2Limit,
                          double utilization) { }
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
        if (closed.get()) throw new IllegalStateException("Policy reward client is closed");
        circuitBreaker.executeRunnable(() ->
                rewardWebClient.post()
                        .uri("/policy/reward")
                        .bodyValue(request)
                        .retrieve()
                        .onStatus(status -> REFUSALS.contains(status.value()),
                                response -> response.bodyToMono(String.class).defaultIfEmpty("")
                                        .map(body -> new RewardRefused(response.statusCode().value(),
                                                refusalReason(response.statusCode().value(), body))))
                        .toBodilessEntity()
                        // Carry terminal HTTP outcomes as values across the asynchronous timeout. A response
                        // that loses to timeout is already cancelled; it must not become an unhandled error.
                        // Restore the signal immediately afterward: timely refusals/errors still reach the caller.
                        .materialize()
                        .cancelOn(rewardCancellationScheduler)
                        .timeout(rewardTimeout)
                        .dematerialize()
                        .block());
    }

    /** The reward consumer drains as a SmartLifecycle before this bean is destroyed. Never wait indefinitely
     * for a peer that stopped responding; callers that construct this client directly must close it as well. */
    @Override @jakarta.annotation.PreDestroy
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try {
            // Initiate both disposals even if one fails, and bound shutdown for an unresponsive peer.
            reactor.core.publisher.Mono.whenDelayError(rewardConnections.disposeLater(),
                    rewardLoops.disposeLater(Duration.ZERO, Duration.ofSeconds(1)))
                    .block(Duration.ofSeconds(3));
        } finally {
            rewardCancellationScheduler.dispose();
        }
    }

    /** The learner's DEFINITIVE answers: a conflict, a decision outside its history, an event it will not apply, a
     *  history full inside its window. Retrying any of them cannot succeed. */
    private static final java.util.Set<Integer> REFUSALS = java.util.Set.of(409, 410, 422, 507);

    /**
     * A reward the learner refused definitively (accountable-learning contract, sections 9-10). Not retried, not a
     * breaker failure, and dropped under its own reason - a closed vocabulary, never the learner's message text:
     * {@code conflict}, {@code outside_history_window}, {@code history_full_within_window}, {@code composition_mismatch},
     * {@code decision_time_in_future}, {@code invalid}.
     */
    public static final class RewardRefused extends RuntimeException {
        private final int status;
        private final String reason;

        public RewardRefused(int status, String reason) {
            super("learner refused the reward: " + status + " " + reason, null, false, false);
            this.status = status;
            this.reason = reason;
        }

        public int status() {
            return status;
        }

        public String reason() {
            return reason;
        }
    }

    static String refusalReason(int status, String body) {
        return switch (status) {
            case 409 -> "conflict";
            case 410 -> "outside_history_window";
            case 507 -> "history_full_within_window";
            default -> body != null && body.contains("composition_mismatch") ? "composition_mismatch"
                    : body != null && body.contains("decision_time_in_future") ? "decision_time_in_future"
                    : "invalid";
        };
    }

    /**
     * The learner's published learning-history lifecycle (Phase 4): its supported window and the envelope validity it
     * assumes, retained ts2 events against their budget, the committed watermark. Absent from an older learner.
     */
    public record LearnerHistory(long windowMs, long skewMs, long envelopeTtlMs, long watermarkMs, long ts2Events,
                                 long ts2Limit, double utilization) { }

    private volatile LearnerHistory lastHistory;

    /** The history block of the last successful parameter fetch, or empty (none yet, or an older learner). */
    public Optional<LearnerHistory> lastHistory() {
        return Optional.ofNullable(lastHistory);
    }
}
