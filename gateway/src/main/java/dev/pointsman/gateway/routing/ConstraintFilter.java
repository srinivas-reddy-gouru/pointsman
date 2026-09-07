package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.exception.ContextWindowExceededException;
import dev.pointsman.gateway.exception.ModelCapabilityException;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * Correctness gate (always on, runs before budget/health/strategy): keeps only candidates that can
 * actually satisfy the request's hard input requirements.
 *
 * <p>Two checks are applied in order:
 * <ol>
 *   <li><b>Modality</b> — an image request must never reach a text-only model, which would silently
 *       drop the image and answer from the text alone.</li>
 *   <li><b>Context window</b> — a request whose estimated token count exceeds a candidate's declared
 *       {@code context} is filtered out pre-flight, before any provider call is attempted.</li>
 * </ol>
 *
 * <p><b>Unknown beats wrong.</b> A candidate with no declared field in the catalog is treated as
 * <em>unspecified</em> and kept — never excluded on a guess. Only an explicit, mismatching value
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
     * Applies the modality gate then the context window gate in order. Throws a 422 when a gate
     * eliminates every candidate; otherwise returns the survivors.
     */
    @Override
    public List<RouteCandidate> apply(List<RouteCandidate> candidates, RouteContext context) {

        // ── Gate 1: modality ──────────────────────────────────────────────────
        Set<String> required = requiredModalities(context.request());
        List<RouteCandidate> capable;
        if (required.isEmpty()) {
            capable = candidates;
        } else {
            capable = candidates.stream()
                    .filter(c -> supportsAll(c.model(), required))
                    .toList();
            if (capable.isEmpty()) {
                throw new ModelCapabilityException(String.join(", ", required), context.groupName());
            }
            if (capable.size() < candidates.size()) {
                log.info("[group '{}'] modality filter: {}/{} candidates support {}",
                        context.groupName(), capable.size(), candidates.size(), required);
            }
        }

        // ── Gate 2: context window ────────────────────────────────────────────
        // A null request is the EMBED path, which has no chat body to measure. Its context floor
        // is not unenforced: requires(r) carries the estimate and CapabilityFilter (and Gate 2)
        // refuse a model whose declared max_input is smaller - the same check, one layer up,
        // against the declared window rather than the yaml catalog's.
        int estimated = context.request() == null ? 0 : RequestProfile.of(context.request()).estimatedTokens();
        List<RouteCandidate> withinWindow = capable.stream()
                .filter(c -> fitsContextWindow(c.model(), estimated))
                .toList();
        if (withinWindow.size() < capable.size()) {
            if (withinWindow.isEmpty()) {
                int maxWindow = capable.stream()
                        .mapToInt(c -> catalog.metadata(c.model())
                                .map(m -> m.context() != null ? m.context() : 0)
                                .orElse(0))
                        .max()
                        .orElse(0);
                throw new ContextWindowExceededException(context.groupName(), estimated, maxWindow);
            }
            log.info("[group '{}'] context window filter: {}/{} candidates fit {} estimated tokens",
                    context.groupName(), withinWindow.size(), capable.size(), estimated);
        }
        return withinWindow;
    }

    private boolean supportsAll(String model, Set<String> required) {
        var meta = catalog.metadata(model);
        if (meta.isEmpty() || !meta.get().hasModality()) {
            return true;   // unspecified modality → unknown; keep it (never wrongly exclude)
        }
        return required.stream().allMatch(meta.get()::supportsModality);
    }

    /**
     * Returns true when the candidate's declared context window is sufficient for the request, or
     * when the window is unspecified (unknown beats wrong — never exclude on a guess).
     */
    private boolean fitsContextWindow(String model, int estimated) {
        return catalog.metadata(model)
                .map(m -> m.context() == null || estimated <= m.context())
                .orElse(true);   // uncatalogued → unknown; keep it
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
