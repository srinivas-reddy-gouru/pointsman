package dev.pointsman.gateway.api;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import dev.pointsman.gateway.api.dto.FeedbackRequest;
import dev.pointsman.gateway.routing.bandit.RewardReporter;
import dev.pointsman.gateway.identity.ApiKeyAuthentication;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@code POST /v1/feedback} — accepts a thumbs-up or thumbs-down rating from API clients
 * and forwards it to the policy service as a quality signal for the bandit update. The caller
 * correlates by the {@code X-Decision-Id} header its own chat response carried.
 *
 * <p>Only meaningful when the bandit is enabled ({@code pointsman.bandit.enabled=true}). Returns
 * 503 when the {@link RewardReporter} bean is absent so callers can detect misconfiguration.
 *
 * <p>Rate-limited per key per minute ({@code pointsman.bandit.feedback-rpm-limit}, default 5) using a
 * separate Caffeine window — independent of the per-key request RPM configured on the virtual key
 * — to prevent reward poisoning via bulk feedback injection.
 *
 * <p><b>What one rating can move (ts2, accountable-learning contract, 17 Oct 2026).</b> A rating no longer arrives as
 * {@code p/(1-p)} observations: it REVISES the target of the one decision it names, which the learner recomposes from
 * that decision's immutable context with the rating as its explicit component, and the decision stays ONE unit of
 * evidence at every preference. So the per-key ceiling is {@code feedback-rpm-limit} decisions revised a minute, each
 * bounded to the unit it already contributed, and the quality preference changes how far a rating moves that unit's
 * target - never how many observations it is worth. (Under ts1, still read for decisions sealed before the change, the
 * old multiplicative ceiling {@code feedback-rpm-limit x p/(1-p)} applies to those decisions only.)
 */
@RestController
@RequestMapping("/v1")
public class FeedbackController {

    private static final Logger log = LoggerFactory.getLogger(FeedbackController.class);

    /** Max feedback submissions per virtual key per minute (default 5). Configurable because a
     *  legitimate integration can rate every answer (an agent loop, the learning demo) - but the
     *  DEFAULT stays the anti-poisoning floor, so raising it is a deliberate operator act.
     *
     *  <p>FLEET-WIDE since multi-instance slice C (M-7). It used to be a per-JVM Caffeine window,
     *  which meant running ten instances raised the anti-poisoning floor tenfold without any
     *  deliberate act - and paired perversely with M-2: a legitimate rating had a 1/N chance of
     *  being counted while an attacker spraying the fleet got N times the budget. The counter is
     *  now the shared one every other limit uses. */
    private final int feedbackRpmLimit;

    /** Null when {@code pointsman.bandit.enabled != true}. Dispatch is WP3 1d's bounded reward queue —
     *  this controller's own mini bounded writer (and its awaitRewards seam) is retired in favor of
     *  {@link RewardReporter}'s: one queue for request rewards and feedback, one drain discipline. */
    private final RewardReporter rewardReporter;

    /** The window the per-key limit counts over, and the Retry-After a refused caller is told.
     *  One number for both (a literal minute and a literal "60" until 2026-09-02). */
    private final int feedbackWindowSeconds;

    private final Cache<UUID, AtomicInteger> feedbackWindows;

    /** The shared counter, absent when Redis is off (then the window below is the whole bound). */
    private final org.springframework.beans.factory.ObjectProvider<
            dev.pointsman.gateway.ratelimit.RateLimitStrategyRegistry> strategies;
    private final io.micrometer.core.instrument.MeterRegistry meters;

    /** The fixture constructor: no shared counter, so the per-instance window is the whole bound. */
    public FeedbackController(Optional<RewardReporter> rewardReporter, int feedbackRpmLimit, int feedbackWindowSeconds) {
        this(rewardReporter, (org.springframework.beans.factory.ObjectProvider<
                dev.pointsman.gateway.ratelimit.RateLimitStrategyRegistry>) null,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
                feedbackRpmLimit, feedbackWindowSeconds);
    }

    /** The multi-instance scene's constructor: one concrete shared counter, no bean factory. */
    FeedbackController(Optional<RewardReporter> rewardReporter,
                       dev.pointsman.gateway.ratelimit.RateLimitStrategyRegistry shared,
                       io.micrometer.core.instrument.MeterRegistry meters,
                       int feedbackRpmLimit, int feedbackWindowSeconds) {
        this(rewardReporter, new FixedProvider<>(shared), meters, feedbackRpmLimit, feedbackWindowSeconds);
    }

    /** An ObjectProvider over one already-resolved bean - the only thing this class asks of one. */
    private record FixedProvider<T>(T value)
            implements org.springframework.beans.factory.ObjectProvider<T> {
        @Override public T getObject() { return value; }
        @Override public T getObject(Object... args) { return value; }
        @Override public T getIfAvailable() { return value; }
        @Override public T getIfUnique() { return value; }
    }

    public FeedbackController(Optional<RewardReporter> reporter,
            org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.ratelimit.RateLimitStrategyRegistry> strategies,
            io.micrometer.core.instrument.MeterRegistry meters, int limit, int windowSeconds) {
        this(reporter, strategies, meters, limit, windowSeconds, 100000);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public FeedbackController(Optional<RewardReporter> rewardReporter,
                              org.springframework.beans.factory.ObjectProvider<
                                      dev.pointsman.gateway.ratelimit.RateLimitStrategyRegistry> strategies,
                              io.micrometer.core.instrument.MeterRegistry meters,
                              @org.springframework.beans.factory.annotation.Value("${pointsman.bandit.feedback-rpm-limit:5}") int feedbackRpmLimit,
                              @org.springframework.beans.factory.annotation.Value("${pointsman.bandit.feedback-window-seconds:60}") int feedbackWindowSeconds,
                              @org.springframework.beans.factory.annotation.Value("${pointsman.bandit.feedback-window-max-entries:100000}") long maxEntries) {
        if (maxEntries < 1) throw new IllegalArgumentException("pointsman.bandit.feedback-window-max-entries must be positive");
        if (feedbackWindowSeconds < 1) {
            throw new IllegalArgumentException("pointsman.bandit.feedback-window-seconds must be positive, was " + feedbackWindowSeconds);
        }
        this.strategies = strategies;
        this.meters = meters;
        this.feedbackWindowSeconds = feedbackWindowSeconds;
        this.feedbackWindows = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofSeconds(feedbackWindowSeconds))
                .maximumSize(maxEntries)
                .build();
        this.rewardReporter = rewardReporter.orElse(null);
        this.feedbackRpmLimit = feedbackRpmLimit;
    }

    @PostMapping("/feedback")
    public ResponseEntity<Map<String, Object>> feedback(@Valid @RequestBody FeedbackRequest req) {

        if (req.retracts() ? req.rating() != null : req.rating() == null || req.rating() == 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    req.retracts() ? "a retraction carries no rating" : "rating must be 1 or -1");
        }
        if (req.retracts() && (req.revision() == null || req.revision() < 1)) {
            // a retraction revises an earlier rating, which is revision 0 at the least: without a higher revision it
            // would share revision 0's identity at the learner and be refused there as a conflict, after a 202 here
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "a retraction needs a revision of at least 1, higher than the rating it withdraws");
        }

        if (rewardReporter == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "bandit routing is not enabled - set pointsman.bandit.enabled=true");
        }

        UUID keyId = resolveKeyId();
        if (!tryAcquire(keyId)) {
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.RETRY_AFTER, retryAfterHeaderValue());
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .headers(headers)
                    .body(Map.of("error", Map.of(
                            "message", "feedback rate limit exceeded: max " + feedbackRpmLimit + " per " + feedbackWindowSeconds + "s",
                            "type", "rate_limit_error")));
        }

        double score     = !req.retracts() && req.rating() > 0 ? 1.0 : 0.0;
        String decisionId = req.decisionId();

        // WP3 1d: feedback correlates through the reporter's decision memory and dispatches on
        // the same bounded reward queue as request rewards — self-describing (tenant, task_type,
        // arm, provenance) on the wire, so the learner can attribute it despite gateway-minted
        // ids. Unknown/expired ids are counted (gateway.bandit.feedback.uncorrelated), and the
        // response contract stays fire-and-forget 202 either way.
        // NEW-1: the reward is applied ONLY if this decision was made by the SUBMITTING key (ownership) —
        // reportFeedback rejects a decisionId the caller didn't make, and anonymous feedback (null key)
        // never influences learning. Closes targeted reward poisoning. Response stays fire-and-forget 202.
        boolean applied = rewardReporter.reportFeedback(decisionId, score, submitterKeyId(),
                req.revision() == null ? 0L : req.revision(), req.retracts());
        log.debug("[feedback] decisionId={} score={} applied={}", decisionId, score, applied);

        return ResponseEntity.accepted().body(Map.of("accepted", true));
    }

    /** Shared bucket id for anonymous callers (no key id on the bundle) — the rate-limit bucket only. */
    private static final UUID ANON_KEY_ID = UUID.fromString("00000000-0000-0000-0000-0000000a0001");

    /** The rate-limit bucket id: the real key, else the shared anonymous bucket. */
    private UUID resolveKeyId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof ApiKeyAuthentication aka && aka.identity().keyId() != null) {
            return aka.identity().keyId();
        }
        return ANON_KEY_ID;
    }

    /** NEW-1: the REAL submitter key id for the ownership check — {@code null} for anonymous (never the
     *  shared bucket sentinel), so anonymous feedback can never claim ownership of any decision. */
    private static UUID submitterKeyId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth instanceof ApiKeyAuthentication aka ? aka.identity().keyId() : null;
    }

    /** The window the per-key limit counts over, in seconds. */
    public int feedbackWindowSeconds() {
        return feedbackWindowSeconds;
    }

    /** What a refused caller is told to wait: the whole window, the same number the cache expires on. */
    public String retryAfterHeaderValue() {
        return String.valueOf(feedbackWindowSeconds);
    }

    /**
     * The anti-poisoning bound, FLEET-WIDE when the counter endpoint is reachable (M-7).
     *
     * <p>One atomic Redis round trip on a path that is already off the critical route: the rating
     * has been submitted, the response is a fire-and-forget 202, and the reward itself rides a
     * bounded queue to a background dispatcher. MEASURED on the demo stack rather than assumed:
     * the feedback-shaped script costs 0.398 ms per call from a host process and 0.055 ms
     * container-to-container, against a bare round trip of 0.394 ms - which is to say the cost is
     * the network hop and the script is free. Immaterial beside the provider call the rated
     * request already made.
     *
     * <p>On a counter-store failure it falls back to the per-instance window and COUNTS that: an
     * anti-poisoning control must never fail open, so the degraded state is the old bound (a real
     * bound, just per instance) rather than no bound at all.
     */
    boolean tryAcquire(UUID keyId) {
        var registry = strategies == null ? null : strategies.getIfAvailable();
        if (registry != null) {
            try {
                var acquisition = registry.getDefault().tryAcquire(
                        new dev.pointsman.gateway.ratelimit.CounterKey(
                                dev.pointsman.gateway.ratelimit.CounterSlot.tagged("fb", keyId.toString()),
                                dev.pointsman.gateway.ratelimit.CounterKey.UNQUALIFIED,
                                dev.pointsman.gateway.ratelimit.CounterKey.UNQUALIFIED),
                        1L,
                        new dev.pointsman.gateway.ratelimit.Limit(feedbackRpmLimit,
                                feedbackWindowSeconds * 1000L));
                return acquisition.allowed();
            } catch (RuntimeException degraded) {
                io.micrometer.core.instrument.Counter.builder("gateway.bandit.feedback.limit_degraded")
                        .description("feedback rate-limit decisions taken on the per-instance window "
                                + "because the shared counter was unreachable (M-7): the bound holds, "
                                + "but it is per instance for these")
                        .register(meters)
                        .increment();
                log.debug("[feedback] shared limiter unavailable, falling back to the per-instance "
                        + "window: {}", degraded.toString());
            }
        }
        return perInstanceWindow(keyId);
    }

    /** The pre-M-7 bound, now the degraded path and the no-Redis deployment's whole bound. */
    private boolean perInstanceWindow(UUID keyId) {
        AtomicInteger counter = feedbackWindows.get(keyId, k -> new AtomicInteger(0));
        return counter.incrementAndGet() <= feedbackRpmLimit;
    }
}
