package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * The 1-TOKEN health probe for row-backed providers: builds (or reuses) the row's ChatModel through
 * the same cache the data plane uses — same credential resolution, same quirks, same wire transforms
 * — and asks for a single token, in the COMMONEST REAL SHAPE: no temperature. Test A's Finding 1
 * taught the shape lesson: the probe used to send an explicit temperature 0.0, which the clamp
 * could fix, while real temperature-less traffic passed the clamp as null and got Spring AI's
 * default on the wire — so the probe passed where every real request failed. A probe proves the
 * request shape it sends and nothing more; this one now sends the shape most callers do. If it
 * fails, the row is misconfigured (bad base_url, bad key, unknown quirk) and the reason says which.
 *
 * <p>Lives on the proxy side so the ADMIN plane (which orchestrates probing and persists
 * {@code probe_status}) never touches adapter machinery directly. The probe is ADVISORY: enabling a
 * provider never requires a passing probe (force-enable is just… enabling), because a probe can
 * fail for reasons traffic wouldn't (e.g. the probe model is retired while others work).
 */
@Component
public class ProviderProbe {

    private static final Logger log = LoggerFactory.getLogger(ProviderProbe.class);

    private final DynamicChatModelCache chatModels;

    public ProviderProbe(DynamicChatModelCache chatModels) {
        this.chatModels = chatModels;
    }

    /**
     * Probes {@code provider} with a 1-token request against {@code modelId}.
     *
     * @return null on success, otherwise a short human-readable failure reason
     */
    public String probe(RegistrySnapshot.ProviderEntry provider, String modelId) {
        try {
            DynamicChatModelCache.Entry entry = chatModels.ensureEntry(provider);
            // no temperature ON PURPOSE - the commonest real shape (see the class javadoc)
            ChatCompletionRequest oneToken = new ChatCompletionRequest(modelId,
                    List.of(new ChatMessage("user", "ping")), 1, null, false);
            entry.chatModel().call(OpenAiDtoMapper.buildPrompt(oneToken, entry.quirks(), false));
            return null;
        } catch (Exception failure) {
            String reason = failure.getClass().getSimpleName()
                    + (failure.getMessage() == null ? "" : ": " + abbreviate(failure.getMessage()));
            // The admin caller gets the reason; the LOG gets the allowlisted summary only (inv. 5).
            log.warn("provider probe failed name={} model={} reason={}", provider.name(), modelId,
                    dev.pointsman.gateway.exception.ProviderErrorSummary.of(failure));
            return reason;
        } finally {
            ReasoningWireCapture.clear();    // a reasoning-quirked probe must not leak a capture
        }
    }

    private static String abbreviate(String message) {
        return message.length() <= 200 ? message : message.substring(0, 200) + "…";
    }
}
