package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.cache.content.ContentPart;
import dev.pointsman.gateway.cache.embed.ContentEmbedder;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Semantic routing: selects a model group by computing the cosine similarity between the user's
 * prompt and each group's {@code description:} text (embedded at startup).
 *
 * <h2>How it works</h2>
 * <ol>
 *   <li>At startup ({@link #init}): embed each configured group description via {@link ContentEmbedder}.
 *       Groups without a {@code description:} field are excluded from semantic routing.</li>
 *   <li>At request time ({@link #resolveGroup}): extract the last user message from the conversation,
 *       embed it, compute cosine similarity against all stored group vectors, and return the group name
 *       with the highest score — provided it exceeds {@code pointsman.routing.semantic-threshold}.</li>
 * </ol>
 *
 * <h2>Integration</h2>
 * <p>Called by {@link dev.pointsman.gateway.api.ChatCompletionsController} on the blank-model path
 * (smart routing enabled, no model specified). If this router returns a result, the controller
 * routes to that group and sets the {@code X-Semantic-Group} and {@code X-Semantic-Score}
 * response headers (the score was promised here and discarded at the controller until 2026-09-01).
 *
 * <h2>Embedder quality</h2>
 * <p>Uses the gateway's existing {@link ContentEmbedder} bean (shared with the semantic cache).
 * With {@code pointsman.cache.embedder=hashing} (dev/test), similarity will be near zero and semantic
 * routing will rarely fire. With {@code pointsman.cache.embedder=minilm} (production), quality is as
 * good as the MiniLM model.
 */
@Component
public class SemanticGroupRouter {

    private static final Logger log = LoggerFactory.getLogger(SemanticGroupRouter.class);

    /**
     * The group name and cosine similarity score returned by {@link #resolveGroup}.
     *
     * @param groupName  name of the matched model group
     * @param score      cosine similarity (0.0–1.0)
     */
    public record SemanticMatch(String groupName, double score) {}

    private final CandidateResolver candidateResolver;
    private final ContentEmbedder embedder;
    private final double minSimilarityThreshold;
    private final io.micrometer.core.instrument.MeterRegistry meters;

    /**
     * Every way a blank-model request leaves this router has a name and a count. Until
     * 2026-09-03 the four fallthroughs were log.debug lines: a group whose description quietly
     * stopped matching after a traffic shift looked identical to a group that never matched.
     */
    private Optional<SemanticMatch> outcome(String outcome, Optional<SemanticMatch> result) {
        io.micrometer.core.instrument.Counter.builder("pointsman.routing.semantic")
                .description("Semantic routing outcomes per blank-model request: matched, or the "
                        + "reason it fell through to the mode tiers")
                .tag("outcome", outcome)
                .register(meters)
                .increment();
        return result;
    }

    /** Indexed at startup: groupName → L2-normalised description embedding. */
    private Map<String, float[]> groupVectors = Map.of();

    public SemanticGroupRouter(CandidateResolver candidateResolver,
                               ContentEmbedder embedder,
                               @Value("${pointsman.routing.semantic-threshold:0.75}") double minSimilarityThreshold,
                               io.micrometer.core.instrument.MeterRegistry meters) {
        this.candidateResolver      = candidateResolver;
        this.embedder               = embedder;
        this.minSimilarityThreshold = minSimilarityThreshold;
        this.meters                 = meters;
    }

    /**
     * Embeds all group descriptions at startup. Called after the Spring context is fully wired so
     * that {@link CandidateResolver} has finished building its group map.
     */
    @PostConstruct
    void init() {
        Map<String, String> descriptions = candidateResolver.groupDescriptions();
        if (descriptions.isEmpty()) {
            log.debug("SemanticGroupRouter: no groups have descriptions — semantic routing disabled");
            return;
        }
        Map<String, float[]> vectors = new HashMap<>();
        descriptions.forEach((name, text) -> {
            try {
                float[] v = embedder.embed(new ContentPart.TextPart(text));
                vectors.put(name, v);
                log.debug("Embedded description for group '{}' (dim={})", name, v.length);
            } catch (Exception ex) {
                log.warn("Failed to embed description for group '{}': {} — group excluded from semantic routing",
                        name, ex.getMessage());
            }
        });
        this.groupVectors = Map.copyOf(vectors);
        log.info("SemanticGroupRouter: indexed {} group description(s) via {}", vectors.size(), embedder.id());
    }

    /**
     * Returns the best-matching group for the given chat messages, or empty when:
     * <ul>
     *   <li>no groups have descriptions (semantic routing not configured), or</li>
     *   <li>no user message is found in the conversation, or</li>
     *   <li>the best similarity score is below the configured threshold.</li>
     * </ul>
     */
    public Optional<SemanticMatch> resolveGroup(List<ChatMessage> messages) {
        if (groupVectors.isEmpty()) {
            return outcome("unconfigured", Optional.empty());
        }
        String prompt = lastUserMessage(messages);
        if (prompt == null || prompt.isBlank()) {
            return outcome("no_prompt", Optional.empty());
        }
        if (!embedder.ready()) {
            return outcome("warming", Optional.empty()); // embedder still warming (ContentEmbedder#ready)
        }
        float[] queryVector;
        try {
            queryVector = embedder.embed(new ContentPart.TextPart(prompt));
        } catch (Exception ex) {
            log.warn("SemanticGroupRouter: failed to embed user prompt: {}", ex.getMessage());
            return outcome("embed_failed", Optional.empty());
        }

        String bestGroup = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (Map.Entry<String, float[]> entry : groupVectors.entrySet()) {
            double score = cosine(queryVector, entry.getValue());
            if (score > bestScore) {
                bestScore = score;
                bestGroup = entry.getKey();
            }
        }
        if (bestGroup == null || bestScore < minSimilarityThreshold) {
            log.debug("SemanticGroupRouter: best score {} below threshold {} - no semantic match",
                    bestScore, minSimilarityThreshold);
            return outcome("below_threshold", Optional.empty());
        }
        log.info("SemanticGroupRouter: matched group '{}' (score={})", bestGroup, bestScore);
        return outcome("matched", Optional.of(new SemanticMatch(bestGroup, bestScore)));
    }

    // ── Internal ─────────────────────────────────────────────────────────────────

    /** Dot product of two L2-normalised vectors = cosine similarity. */
    private static double cosine(float[] a, float[] b) {
        double dot = 0.0;
        int len = Math.min(a.length, b.length);
        for (int i = 0; i < len; i++) {
            dot += (double) a[i] * b[i];
        }
        return dot;
    }

    private static String lastUserMessage(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return null;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessage msg = messages.get(i);
            if ("user".equals(msg.role()) && msg.content() != null) {
                return msg.content();
            }
        }
        return null;
    }
}
