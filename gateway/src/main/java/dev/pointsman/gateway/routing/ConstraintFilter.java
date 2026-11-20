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

    private final dev.pointsman.gateway.ratelimit.TokenEstimator estimator;

    private final ContextAdmissionPolicy admissionPolicy;

    /** Pre-review shape, FIXTURES ONLY: the shipped default policy, and an estimator carrying the
     *  shipped default reservation. Package-private so no production path can build one and
     *  quietly disagree with the configured pointsman.ratelimit.tpm.default-output-estimate. */
    ConstraintFilter(ModelCatalog catalog) {
        this(catalog, new dev.pointsman.gateway.ratelimit.TokenEstimator(4096),
                ContextAdmissionPolicy.PROVIDER_COMPATIBLE);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ConstraintFilter(ModelCatalog catalog,
                     dev.pointsman.gateway.ratelimit.TokenEstimator estimator,
                     ContextAdmissionPolicy admissionPolicy) {
        this.catalog = catalog;
        this.estimator = estimator;
        this.admissionPolicy = admissionPolicy == null
                ? ContextAdmissionPolicy.PROVIDER_COMPATIBLE : admissionPolicy;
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
        // ONE accounting result, the same one the budget reserves against (September 2026
        // review). This used to call RequestProfile directly, which counts message text and not
        // tool definitions, so a tool-heavy request was measured here at a third of what it was
        // charged for at reservation and could be admitted by one and refused by the other.
        dev.pointsman.gateway.ratelimit.TokenAccount account = estimator.account(context.request());
        int estimated = (int) Math.min(Integer.MAX_VALUE, account.promptTokens());
        List<RouteCandidate> withinWindow = capable.stream()
                .filter(c -> fitsContextWindow(c.model(), account))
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
    /**
     * Whether this model can hold the request AND the output it reserved.
     *
     * <h2>The defect this replaces</h2>
     * Input was compared against the window and the output cap was checked separately against the
     * model's output ceiling, so 120,000 input tokens with a 16,384 cap passed both halves of a
     * 128,000 window and the provider refused what the gateway had admitted. The window is shared:
     * input and output are drawn from it together, which is what V49 makes the column say.
     *
     * <h2>Two ceilings, not one</h2>
     * Some providers publish a maximum input BELOW the shared window (GPT-5.6 Sol: 922,000 inside
     * 1,050,000). Where a row declares one it is checked on its own, because a request can satisfy
     * the shared sum and still exceed it. Where a row declares none, {@code effectiveMaxInput}
     * falls back to the window rather than inventing a ceiling by subtraction.
     *
     * <h2>Where the policy bites</h2>
     * {@code PROVIDER_COMPATIBLE} skips the combined check for a model whose row declares that its
     * provider TRUNCATES at the boundary, because there the over-ask is documented behaviour and
     * refusing it would be the gateway inventing a limit its provider does not have.
     * {@code RESERVE_OUTPUT} requires the room regardless. Neither shrinks the caller's cap.
     *
     * <p>An uncatalogued model, or one with no declared window, is UNKNOWN and is kept: refusing
     * on a limit nobody declared would be inventing one.
     */
    private boolean fitsContextWindow(String model,
                                      dev.pointsman.gateway.ratelimit.TokenAccount account) {
        var meta = catalog.metadata(model);
        if (meta.isEmpty()) {
            return true;                                   // uncatalogued → unknown, keep it
        }
        return ContextFit.violation(account.promptTokens(),
                account.outputExplicit() ? (int) account.reservedOutput() : null,
                account.reservedOutput(), meta.get().context(), meta.get().maxInput(),
                meta.get().contextOverflow(), admissionPolicy) == null;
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
