package dev.pointsman.gateway.observability;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.actuate.health.Status;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The policy service's health - the degradation this slice was told to surface by name. When the
 * service is unreachable, routing falls back to weighted random by DESIGN (invariant #1: a policy
 * crash must never break gateway traffic), which means the bandit learning that distinguishes
 * this gateway is off. Serving continues, so this must NOT make the instance unready - traffic
 * sent here is no worse than traffic sent anywhere, since every instance loses the same brain.
 *
 * <p>So the status is {@code DEGRADED}, a real status this surface maps to HTTP 200: visible on
 * the aggregate (a component that is down never reads as up), excluded from the readiness group
 * (capacity is not removed), and the TRANSITION is logged once per state change so the
 * differentiator going quiet is a log line, not an inference from reward-metric silence.
 */
@Component("policyServiceHealthIndicator")
public class PolicyServiceHealthIndicator implements HealthIndicator {

    private static final Logger log = LoggerFactory.getLogger(PolicyServiceHealthIndicator.class);

    static final Status DEGRADED = new Status("DEGRADED", "reachable=false; serving continues degraded");

    private final HttpClient client;
    private final URI healthUri;
    private final Duration timeout;
    private final AtomicBoolean lastUp = new AtomicBoolean(true);

    @Autowired
    public PolicyServiceHealthIndicator(
            // The same fallback chain as PolicyClient: bandit-specific override, else the shared
            // policy base-url the compose stack actually sets.
            @Value("${pointsman.bandit.policy-service-url:${pointsman.policy.base-url:http://localhost:8081}}") String baseUrl,
            @Value("${pointsman.health.policy-probe-timeout-ms:400}") long timeoutMs) {
        this.healthUri = URI.create(baseUrl.replaceAll("/$", "") + "/health");
        this.timeout = Duration.ofMillis(timeoutMs);
        this.client = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    @Override
    public Health health() {
        try {
            HttpResponse<Void> response = client.send(
                    HttpRequest.newBuilder(healthUri).timeout(timeout).GET().build(),
                    HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                if (!lastUp.getAndSet(true)) {
                    log.info("policy service REACHABLE again at {} - bandit routing resumes", healthUri);
                }
                return Health.up().withDetail("url", healthUri.toString()).build();
            }
            return degraded("status " + response.statusCode());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return degraded("interrupted");
        } catch (Exception e) {
            return degraded(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private Health degraded(String cause) {
        if (lastUp.getAndSet(false)) {
            log.warn("policy service UNREACHABLE at {} ({}) - routing falls back to weighted random: "
                    + "the bandit's learning is OFF until it returns. Serving continues; the instance "
                    + "stays ready.", healthUri, cause);
        }
        return Health.status(DEGRADED)
                .withDetail("url", healthUri.toString())
                .withDetail("cause", cause)
                .withDetail("consequence", "routing degrades to weighted random - the adaptive "
                        + "routing this gateway ships is not happening")
                .build();
    }
}
