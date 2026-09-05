package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.ContentPart;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import dev.pointsman.gateway.registry.CapabilityVector.Modality;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.EnumSet;
import java.util.Set;

/**
 * Builds requires(r) from the parsed body BEFORE any name matching (REQ-S3-01), wrapping the
 * existing signals: {@code ContentPart} types for input modalities, {@code stream} for streaming,
 * the existing {@link TokenEstimator} (V-12) for the context floor, {@code max_tokens} for the
 * output floor.
 *
 * <p><b>Defensive by contract:</b> an unknown content-part type contributes NO requirement (never
 * throws) and is counted on the drift metric — a new OpenAI part type degrades to "unrecognized,
 * unrequired" instead of failing requests, and the counter tells the operator the schema moved.
 *
 * <p>{@code tools}: LIVE. A request carrying a non-empty {@code tools} array requires
 * {@code Feature.TOOLS}, and {@code CapabilityFilter} drops models that do not declare it — see
 * the note at that line for why the resulting refusal is correct behaviour rather than a bug.
 * {@code structuredOutput}: still {@code false}, because the wire DTO carries no
 * {@code response_format} field; same shape, separate feature, its own registry audit still owed.
 */
@Component
public class RequirementsExtractor {

    private final TokenEstimator estimator;
    private final Counter unknownPartTypes;

    public RequirementsExtractor(TokenEstimator estimator, MeterRegistry meters) {
        this.estimator = estimator;
        this.unknownPartTypes = Counter.builder("gateway.requirements.unknown_part_types")
                .description("content-part types the extractor did not recognize — contributed no "
                        + "requirement (defensive), but the wire schema may have moved")
                .register(meters);
    }

    public Requirements extract(ChatCompletionRequest request) {
        EnumSet<Modality> input = EnumSet.noneOf(Modality.class);
        if (request.messages() != null) {
            for (ChatMessage message : request.messages()) {
                for (ContentPart part : message.contentParts()) {
                    classify(part, input);
                }
            }
        }
        long contextFloor = estimator.promptEstimate(request);
        return new Requirements(
                Set.copyOf(input),
                // ─── THE FLIP HAPPENED HERE ──────────────────────────────────────────────
                // If you arrived because a tools request returned no_capable_model_allowed:
                // THAT IS THE SYSTEM WORKING, not a regression. A tools-bearing request now
                // requires Feature.TOOLS, so CapabilityFilter drops every model whose row does
                // not declare it. The capability machinery was built, pinned and load-bearing for
                // nothing until this line changed; this is its first real input. A model that
                // cannot serve a tools request refuses it instead of silently answering without
                // the tools - which is the whole point, because the silent answer is the
                // dangerous outcome and the refusal is the safe one.
                //
                // The fix is to declare the capability on the model's row, not to revert this.
                // docs/project/record/tools-t1-registry-audit.md carries the full corollary, including why a
                // yaml-seeded deployment could not declare TOOLS by any means available to it
                // until CapabilityVector.parse learned to read the catalog's `params` list.
                request.tools() != null && !request.tools().isEmpty(),
                // response_format: SAME SHAPE, NOT YET DONE. Structured output is a separate
                // feature with its own capability and its own registry audit still owed - the
                // wire DTO carries no response_format field, so this stays false. Left explicit
                // rather than in the original wording, which read as "neither is possible yet"
                // and would now be misleading sitting next to a flipped sibling.
                false,
                request.isStreaming(),
                contextFloor,
                request.maxTokens(),
                // A chat body never requires vectors. The embeddings endpoint does not come
                // through this extractor; it builds Requirements.embeddings(contextFloor) itself.
                false);
    }

    private void classify(ContentPart part, EnumSet<Modality> input) {
        if (part == null || part.type() == null || part.isText()) {
            return;   // text is implicit — never a requirement
        }
        switch (part.type()) {
            case "image_url", "input_image" -> input.add(Modality.IMAGE);
            case "input_audio", "audio" -> input.add(Modality.AUDIO);
            case "file", "document", "input_file" -> input.add(Modality.PDF);
            default -> unknownPartTypes.increment();   // unknown ⇒ no requirement, counted
        }
    }
}
