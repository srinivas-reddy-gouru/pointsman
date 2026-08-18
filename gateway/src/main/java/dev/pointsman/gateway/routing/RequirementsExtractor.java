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
 * <p>{@code tools}/{@code structuredOutput}: fully typed here and enforced end-to-end by
 * {@code CapabilityVector.satisfies}. {@code structuredOutput} still has no wire input.
 * {@code tools} DOES now — {@code ChatCompletionRequest.tools} exists — but this extractor still
 * reports {@code false} deliberately, and flipping it is a scheduled commit with debts attached.
 * See the note at that line below before changing it.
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
                // ─── THE FLIP, AND WHAT IT OWES ──────────────────────────────────────────
                // request.tools() is populated as of the wire-shape commit, so this false is now
                // a CHOICE rather than a limitation. Flipping it to
                // `request.tools() != null && !request.tools().isEmpty()` is the last commit of
                // the tool pass-through arc, and it carries TWO obligations that are easy to lose
                // because each was discovered in a different place:
                //
                //   1. IT WILL LOOK LIKE A REGRESSION. The moment this reports true,
                //      CapabilityFilter starts REQUIRING Feature.TOOLS, so every model whose
                //      record does not declare it drops out of E(r) and tool-bearing requests get
                //      no_capable_model_allowed. That is the system working as designed - a
                //      capability not claimed is a capability not had - but discovered later it
                //      reads as a bug. docs/tools-t1-registry-audit.md has the full corollary,
                //      including why yaml-seeded deployments could not declare TOOLS at all until
                //      CapabilityVector.parse learned to read the catalog's `params` list.
                //
                //   2. THE README MUST NAME KI-5. A streamed tool call has no progressive
                //      delivery through this gateway - Spring AI merges the fragments upstream, so
                //      time-to-first-token tracks the provider's COMPLETION time rather than its
                //      first byte. Measured, with cause and evidence, in docs/known-issues.md.
                //      Shipping tool calling without saying so ships a surprise.
                false,   // tools[]: see the note above - this is the arc's final flip
                false,   // response_format: no wire input in v0.1 — see javadoc
                request.isStreaming(),
                contextFloor,
                request.maxTokens());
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
