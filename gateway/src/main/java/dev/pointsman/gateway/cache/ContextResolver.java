package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.cache.content.ContentExtractor;
import dev.pointsman.gateway.cache.content.ContentPart;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;

/**
 * Turns a request + its {@link ContextMode} into the two things the L2 layer needs: the text to embed
 * for similarity and the extra scope key that partitions the namespace. This is the one place the
 * multi-turn strategy is decided, so {@link CacheService} stays mode-agnostic.
 *
 * <table>
 *   <tr><th>mode</th><th>embedded</th><th>scope key</th></tr>
 *   <tr><td>{@code LAST_TURN}</td><td>latest user turn</td><td>(none)</td></tr>
 *   <tr><td>{@code EXACT_PREFIX}</td><td>latest user turn</td><td>exact prior turns</td></tr>
 *   <tr><td>{@code RECENT_WINDOW}</td><td>latest user turn</td><td>last N prior turns</td></tr>
 *   <tr><td>{@code SUMMARIZE}/{@code SELECTIVE}</td><td>model-condensed whole conversation</td><td>(none)</td></tr>
 * </table>
 *
 * <p>Model-backed modes call the policy-service ({@link CacheContextClient}); a single-turn request
 * skips the model (nothing to condense) and any failure falls open to {@code EXACT_PREFIX}.
 */
@Component
public class ContextResolver {

    private static final Logger log = LoggerFactory.getLogger(ContextResolver.class);

    private final ContentExtractor extractor;
    private final ContextCachePolicy policy;
    private final CacheContextClient client;
    private final MeterRegistry metrics;

    public ContextResolver(ContentExtractor extractor, ContextCachePolicy policy,
                           CacheContextClient client, MeterRegistry metrics) {
        this.extractor = extractor;
        this.policy = policy;
        this.client = client;
        this.metrics = metrics;
    }

    /** The embed text + scope key for this request under the effective (override → global) mode. */
    public ResolvedContext resolve(ChatCompletionRequest request, ContextMode override) {
        ContextMode mode = policy.effectiveMode(override);
        List<ContentPart> lastTurn = extractor.extractQuery(request);
        return switch (mode) {
            case LAST_TURN -> new ResolvedContext(lastTurn, "");
            case EXACT_PREFIX -> new ResolvedContext(lastTurn, extractor.conversationPrefix(request));
            case RECENT_WINDOW -> new ResolvedContext(lastTurn,
                    extractor.recentTurns(request, policy.recentWindowTurns()));
            case SUMMARIZE, SELECTIVE -> resolveModelBacked(request, mode, lastTurn);
        };
    }

    private ResolvedContext resolveModelBacked(ChatCompletionRequest request, ContextMode mode,
                                               List<ContentPart> lastTurn) {
        String prefix = extractor.conversationPrefix(request);
        if (prefix.isEmpty()) {
            // Single-turn: nothing to condense — embed the only turn, no model call.
            return new ResolvedContext(lastTurn, "");
        }
        String tag = mode.name().toLowerCase(Locale.ROOT);
        try {
            String condensed = client.process(request, mode);
            metrics.counter("gateway.cache.context_processed", "mode", tag).increment();
            return new ResolvedContext(List.of(new ContentPart.TextPart(condensed)), "");
        } catch (RuntimeException e) {
            // Fail open to the safe, free EXACT_PREFIX behaviour — never serve a wrong answer because
            // the summariser was slow or down. Hit-rate for this mode degrades, correctness does not.
            metrics.counter("gateway.cache.context_fallback", "mode", tag).increment();
            log.debug("context {} via policy-service failed; falling back to exact-prefix: {}", mode, e.toString());
            return new ResolvedContext(lastTurn, prefix);
        }
    }

    /** The latest-user-turn (or condensed) parts to embed, plus the prior-context scope key (may be empty). */
    public record ResolvedContext(List<ContentPart> embedParts, String scopeKey) { }
}
