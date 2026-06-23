package io.illg.gateway.routing;

import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.exception.ModelCapabilityException;
import io.illg.gateway.routing.strategy.RouteCandidate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * Correctness gate (always on, runs before budget/health/strategy): keeps only candidates that can
 * actually satisfy the request's hard input requirements — today, the input <em>modality</em>. An image
 * request must never reach a text-only model, which would silently drop the image and answer from the
 * text alone (see {@code docs/routing-model.md} §R3.5, rule R2.1).
 *
 * <p><b>Unknown beats wrong.</b> A candidate with no declared {@code modality} in the catalog is treated
 * as <em>unspecified</em> and kept — never excluded on a guess. Only an explicit, mismatching modality
 * removes a candidate.
 */
@Component
public class ConstraintFilter implements RouteFilter {

    private static final Logger log = LoggerFactory.getLogger(ConstraintFilter.class);

    private final ModelCatalog catalog;

    public ConstraintFilter(ModelCatalog catalog) {
        this.catalog = catalog;
    }

    @Override
    public String name() {
        return "constraint";
    }

    @Override
    public int order() {
        return 10;   // correctness first — before budget and health
    }

    /**
     * Returns the candidates that satisfy the request's required input modalities. A no-op for a plain
     * text request (no special requirement). Throws {@link ModelCapabilityException} (422) when a
     * requirement exists but no candidate can meet it.
     */
    @Override
    public List<RouteCandidate> apply(List<RouteCandidate> candidates, RouteContext context) {
        Set<String> required = requiredModalities(context.request());
        if (required.isEmpty()) {
            return candidates;
        }
        List<RouteCandidate> capable = candidates.stream()
                .filter(c -> supportsAll(c.model(), required))
                .toList();
        if (capable.isEmpty()) {
            throw new ModelCapabilityException(String.join(", ", required), context.groupName());
        }
        if (capable.size() < candidates.size()) {
            log.info("[group '{}'] constraint filter: {}/{} candidates support {}",
                    context.groupName(), capable.size(), candidates.size(), required);
        }
        return capable;
    }

    private boolean supportsAll(String model, Set<String> required) {
        var meta = catalog.metadata(model);
        if (meta.isEmpty() || !meta.get().hasModality()) {
            return true;   // unspecified modality → unknown; keep it (never wrongly exclude)
        }
        return required.stream().allMatch(meta.get()::supportsModality);
    }

    /** The non-text input modalities the request requires. Today: {@code image}, when any message carries one. */
    public static Set<String> requiredModalities(ChatCompletionRequest request) {
        if (request == null || request.messages() == null) {
            return Set.of();
        }
        boolean hasImage = request.messages().stream().anyMatch(ChatMessage::hasImage);
        return hasImage ? Set.of("image") : Set.of();
    }
}
