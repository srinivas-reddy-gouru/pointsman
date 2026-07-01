package io.illg.gateway.api;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.illg.gateway.api.dto.FeedbackRequest;
import io.illg.gateway.routing.bandit.PolicyClient;
import io.illg.gateway.routing.bandit.PolicyRewardRequest;
import io.illg.gateway.identity.ApiKeyAuthentication;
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
 * and forwards it to the policy service as a quality signal for the bandit update.
 *
 * <p>Only meaningful when the bandit is enabled ({@code illg.bandit.enabled=true}). Returns
 * 503 when the {@link PolicyClient} bean is absent so callers can detect misconfiguration.
 *
 * <p>Rate-limited to {@value #FEEDBACK_RPM_LIMIT} feedback calls per key per minute using a
 * separate Caffeine window — independent of the per-key request RPM configured on the virtual key
 * — to prevent reward poisoning via bulk feedback injection.
 */
@RestController
@RequestMapping("/v1")
public class FeedbackController {

    private static final Logger log = LoggerFactory.getLogger(FeedbackController.class);

    /** Max feedback submissions per virtual key per minute. */
    static final int FEEDBACK_RPM_LIMIT = 5;

    private final PolicyClient policyClient;  // null when illg.bandit.enabled != true

    private final Cache<UUID, AtomicInteger> feedbackWindows = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(1))
            .maximumSize(100_000)
            .build();

    public FeedbackController(Optional<PolicyClient> policyClient) {
        this.policyClient = policyClient.orElse(null);
    }

    @PostMapping("/feedback")
    public ResponseEntity<Map<String, Object>> feedback(@Valid @RequestBody FeedbackRequest req) {

        if (req.rating() == 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "rating must be 1 or -1");
        }

        if (policyClient == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "bandit routing is not enabled — set illg.bandit.enabled=true");
        }

        UUID keyId = resolveKeyId();
        if (!tryAcquire(keyId)) {
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.RETRY_AFTER, "60");
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .headers(headers)
                    .body(Map.of("error", Map.of(
                            "message", "feedback rate limit exceeded: max " + FEEDBACK_RPM_LIMIT + " per minute",
                            "type", "rate_limit_error")));
        }

        double score     = req.rating() > 0 ? 1.0 : 0.0;
        String decisionId = req.decisionId();

        Thread.ofVirtual().start(() -> {
            try {
                policyClient.reward(new PolicyRewardRequest(decisionId, score, 0L, 0.0, score));
                log.debug("[feedback] reward sent: decisionId={} score={}", decisionId, score);
            } catch (Exception e) {
                log.debug("[feedback] reward failed (non-fatal): {}", e.getMessage());
            }
        });

        return ResponseEntity.accepted().body(Map.of("accepted", true));
    }

    /** Shared bucket id for anonymous callers (no key id on the bundle). */
    private static final UUID ANON_KEY_ID = UUID.fromString("00000000-0000-0000-0000-0000000a0001");

    private UUID resolveKeyId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof ApiKeyAuthentication aka && aka.identity().keyId() != null) {
            return aka.identity().keyId();
        }
        return ANON_KEY_ID;
    }

    private boolean tryAcquire(UUID keyId) {
        AtomicInteger counter = feedbackWindows.get(keyId, k -> new AtomicInteger(0));
        return counter.incrementAndGet() <= FEEDBACK_RPM_LIMIT;
    }
}
