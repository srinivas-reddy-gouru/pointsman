package dev.pointsman.gateway.config;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The policy service's address, resolved once.
 *
 * <p>This exists because the placeholder expression below used to be written out four times: in
 * {@code PolicyClient}, in {@code PolicyServiceHealthIndicator}, in {@code CacheContextClient}
 * (the base half only), and a fourth time as a hand-nested pair of {@code Environment} lookups
 * inside the admin projection that displays it. Four copies of one default is four chances to
 * disagree, and one of those disagreements has already shipped: a bandit-specific property that
 * silently defaulted to localhost meant the container dialed itself and weighted-random served
 * every request, with nothing saying so.
 *
 * <p>The two-level shape is deliberate and stays. The compose stack sets only
 * {@code POLICY_SERVICE_URL} ({@code pointsman.policy.base-url}); {@code
 * pointsman.bandit.policy-service-url} is the narrower override for a deployment that runs the
 * bandit sidecar somewhere else. Everything that talks to the sidecar reads {@link #banditUrl()};
 * only the cache-context caller, which is not part of the bandit at all, reads {@link #baseUrl()}.
 */
@Component
public class PolicyServiceEndpoint {

    /** The shipped default, written once. */
    public static final String DEFAULT_BASE_URL = "http://localhost:8081";

    private final String baseUrl;
    private final String banditUrl;

    @Autowired
    public PolicyServiceEndpoint(
            @Value("${pointsman.policy.base-url:" + DEFAULT_BASE_URL + "}") String baseUrl,
            @Value("${pointsman.bandit.policy-service-url:${pointsman.policy.base-url:"
                    + DEFAULT_BASE_URL + "}}") String banditUrl) {
        this.baseUrl = baseUrl;
        this.banditUrl = banditUrl;
    }

    /** Test seam: one URL for both halves. */
    public PolicyServiceEndpoint(String url) {
        this(url, url);
    }

    /** The shared policy service, what the compose stack sets. */
    public String baseUrl() {
        return baseUrl;
    }

    /** The bandit sidecar: the narrower override if set, else {@link #baseUrl()}. */
    public String banditUrl() {
        return banditUrl;
    }
}
