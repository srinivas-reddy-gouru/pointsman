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
 * <p><b>THIS LIMIT AND THE QUALITY PREFERENCE ARE ONE CONTROL IN TWO PROPERTIES.</b> Each
 * accepted rating is delivered to the learner as {@code p/(1-p)} OBSERVATIONS, where p is the
 * task's {@code pointsman.bandit.reward.quality-preference} (the knob that replaced the raw
 * explicit weight, 2026-09-01) - so the real per-key ceiling is
 * {@code feedback-rpm-limit x p/(1-p)} observations a minute: at the 0.3 default, 5 x 0.43;
 * at a knowledge preference of 0.9, 5 x 9. Raising EITHER property raises the poisoning
 * ceiling multiplicatively, and a high per-task preference deserves a correspondingly
 * suspicious look at that task's feedback volume. The arithmetic lives here so whoever
 * changes one prices the other.
 */
@RestController
@RequestMapping("/v1")
public class FeedbackController {

    private static final Logger log = LoggerFactory.getLogger(FeedbackController.class);

    /** Max feedback submissions per virtual key per minute (default 5). Configurable because a
     *  legitimate integration can rate every answer (an agent loop, the learning demo) - but the
     *  DEFAULT stays the anti-poisoning floor, so raising it is a deliberate operator act. */
    private final int feedbackRpmLimit;

    /** Null when {@code pointsman.bandit.enabled != true}. Dispatch is WP3 1d's bounded reward queue —
     *  this controller's own mini bounded writer (and its awaitRewards seam) is retired in favor of
     *  {@link RewardReporter}'s: one queue for request rewards and feedback, one drain discipline. */
    private final RewardReporter rewardReporter;

    /** The window the per-key limit counts over, and the Retry-After a refused caller is told.
     *  One number for both (a literal minute and a literal "60" until 2026-09-02). */
    private final int feedbackWindowSeconds;

    private final Cache<UUID, AtomicInteger> feedbackWindows;

    public FeedbackController(Optional<RewardReporter> rewardReporter,
                              @org.springframework.beans.factory.annotation.Value("${pointsman.bandit.feedback-rpm-limit:5}") int feedbackRpmLimit,
                              @org.springframework.beans.factory.annotation.Value("${pointsman.bandit.feedback-window-seconds:60}") int feedbackWindowSeconds) {
        if (feedbackWindowSeconds < 1) {
            throw new IllegalArgumentException("pointsman.bandit.feedback-window-seconds must be positive, was " + feedbackWindowSeconds);
        }
        this.feedbackWindowSeconds = feedbackWindowSeconds;
        this.feedbackWindows = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofSeconds(feedbackWindowSeconds))
                .maximumSize(100_000)
                .build();
        this.rewardReporter = rewardReporter.orElse(null);
        this.feedbackRpmLimit = feedbackRpmLimit;
    }

    @PostMapping("/feedback")
    public ResponseEntity<Map<String, Object>> feedback(@Valid @RequestBody FeedbackRequest req) {

        if (req.rating() == 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "rating must be 1 or -1");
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

        double score     = req.rating() > 0 ? 1.0 : 0.0;
        String decisionId = req.decisionId();

        // WP3 1d: feedback correlates through the reporter's decision memory and dispatches on
        // the same bounded reward queue as request rewards — self-describing (tenant, task_type,
        // arm, provenance) on the wire, so the learner can attribute it despite gateway-minted
        // ids. Unknown/expired ids are counted (gateway.bandit.feedback.uncorrelated), and the
        // response contract stays fire-and-forget 202 either way.
        // NEW-1: the reward is applied ONLY if this decision was made by the SUBMITTING key (ownership) —
        // reportFeedback rejects a decisionId the caller didn't make, and anonymous feedback (null key)
        // never influences learning. Closes targeted reward poisoning. Response stays fire-and-forget 202.
        boolean applied = rewardReporter.reportFeedback(decisionId, score, submitterKeyId());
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

    private boolean tryAcquire(UUID keyId) {
        AtomicInteger counter = feedbackWindows.get(keyId, k -> new AtomicInteger(0));
        return counter.incrementAndGet() <= feedbackRpmLimit;
    }
}
