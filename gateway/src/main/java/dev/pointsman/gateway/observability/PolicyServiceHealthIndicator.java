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
 * service is unreachable, routing FAILS STATIC by design (invariant #1: the learner's crash must
 * never break gateway traffic): the gateway keeps sampling in-process from the last published
 * posterior snapshot, or from uniform Beta(1,1) priors if none was ever received. Learning is
 * stalled - routing itself does not change - so the adaptive learning that distinguishes this
 * gateway is off until the service returns. Serving continues, so this must NOT make the
 * instance unready - traffic sent here is no worse than traffic sent anywhere, since every
 * instance loses the same brain.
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
            // The same address PolicyClient dials, resolved in one place.
            dev.pointsman.gateway.config.PolicyServiceEndpoint endpoint,
            @Value("${pointsman.health.policy-probe-timeout-ms:400}") long timeoutMs) {
        this(endpoint.banditUrl(), timeoutMs);
    }

    /** Test seam: an explicit URL, bypassing the endpoint bean. */
    public PolicyServiceHealthIndicator(String baseUrl, long timeoutMs) {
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
                    log.info("policy service REACHABLE again at {} - learning resumes: fresh "
                            + "posteriors will be polled and published", healthUri);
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
            log.warn("policy service UNREACHABLE at {} ({}) - learning is STALLED: routing "
                    + "continues unchanged from the last published posterior snapshot (uniform "
                    + "priors if none was ever fetched). Serving continues; the instance stays "
                    + "ready.", healthUri, cause);
        }
        return Health.status(DEGRADED)
                .withDetail("url", healthUri.toString())
                .withDetail("cause", cause)
                .withDetail("consequence", "learning is STALLED - routing continues unchanged, "
                        + "sampling in-process from the last published posterior snapshot "
                        + "(uniform priors if none was ever fetched); posteriors stop adapting "
                        + "until the learner returns")
                .build();
    }
}
