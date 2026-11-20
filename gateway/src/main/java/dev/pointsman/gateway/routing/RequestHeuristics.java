package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.routing.RequestProfile.Heuristics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Binds the request heuristics from configuration and installs them in {@link RequestProfile}
 * at boot. The five values are scalars on purpose: an environment variable can override a
 * scalar the way it cannot create a map entry, and each is settable at exactly its shipped
 * default.
 *
 * <ul>
 *   <li>{@code pointsman.estimate.chars-per-token} (4): the divisor behind every character-based
 *       token estimate - the routing profile, TPM admission's prompt count and its
 *       tool-definition twin, the LinTS prompt-length feature, the streamed-completion charge.
 *       Raising it shrinks every estimate; lowering it inflates them. Admission reserves with the
 *       estimate and reconciles against the provider's real usage afterwards, so the divisor
 *       decides how often a request is refused up front, not what it is billed.</li>
 *   <li>{@code pointsman.routing.smart.quality-token-threshold} (2000) and
 *       {@code ...quality-message-threshold} (6): the quality line. A blank-model request at or
 *       above either coordinate routes to the quality tier.</li>
 *   <li>{@code pointsman.routing.smart.balanced-token-threshold} (500) and
 *       {@code ...balanced-message-threshold} (3): the balanced line. At or above either
 *       coordinate (or carrying a system prompt) routes to the balanced tier; below both is the
 *       cost tier. Images always route quality, and no threshold changes that.</li>
 * </ul>
 *
 * <p>The lines only matter when {@code pointsman.routing.smart-routing-enabled} is on and the
 * caller sent no model; the divisor matters on every request.
 */
@Component
public class RequestHeuristics {

    private static final Logger log = LoggerFactory.getLogger(RequestHeuristics.class);

    private final Heuristics heuristics;

    public RequestHeuristics(
            @Value("${pointsman.estimate.chars-per-token:4}") int charsPerToken,
            @Value("${pointsman.routing.smart.quality-token-threshold:2000}") int qualityTokenThreshold,
            @Value("${pointsman.routing.smart.quality-message-threshold:6}") int qualityMessageThreshold,
            @Value("${pointsman.routing.smart.balanced-token-threshold:500}") int balancedTokenThreshold,
            @Value("${pointsman.routing.smart.balanced-message-threshold:3}") int balancedMessageThreshold) {
        this.heuristics = new Heuristics(charsPerToken, qualityTokenThreshold, qualityMessageThreshold,
                balancedTokenThreshold, balancedMessageThreshold);
        RequestProfile.configure(heuristics);
        if (!heuristics.equals(Heuristics.DEFAULTS)) {
            log.info("Request heuristics configured: chars-per-token={} quality>={}tok|{}msg "
                            + "balanced>={}tok|{}msg (shipped {})",
                    heuristics.charsPerToken(), heuristics.qualityTokenThreshold(),
                    heuristics.qualityMessageThreshold(), heuristics.balancedTokenThreshold(),
                    heuristics.balancedMessageThreshold(), Heuristics.DEFAULTS);
        }
    }

    public Heuristics heuristics() {
        return heuristics;
    }
}
