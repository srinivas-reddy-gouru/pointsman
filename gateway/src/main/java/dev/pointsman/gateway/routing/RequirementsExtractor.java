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
 * {@code structuredOutput}: still {@code false}. Since ruling R5 (September 2026 review) the
 * wire DTO DOES carry {@code response_format}, but only so the door can refuse it with a 400
 * naming the field; a request carrying it never reaches this extractor. When structured output
 * is implemented, this is where it becomes a requirement; its registry audit is still owed.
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
        return extract(request, estimator.promptEstimate(request));
    }

    /**
     * requires(r) with the prompt NOT yet counted (floor zero), for exact-tokenizer mode: there the count depends on
     * which authorised model or group the request resolves to, so admission resolves first and counts that route
     * ({@code RequestAdmission}, the design note above {@code admit}). Never tokenizes; never reads the model name.
     */
    public Requirements extractUncounted(ChatCompletionRequest request) {
        return extract(request, 0L);
    }

    private Requirements extract(ChatCompletionRequest request, long contextFloor) {
        EnumSet<Modality> input = EnumSet.noneOf(Modality.class);
        if (request.messages() != null) {
            for (ChatMessage message : request.messages()) {
                for (ContentPart part : message.contentParts()) {
                    classify(part, input);
                }
            }
        }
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
                // feature with its own capability and its own registry audit still owed. Since
                // ruling R5 the DTO carries the field ONLY so the door refuses it with a 400
                // naming it (RequestControls); a request that reaches this line never has one,
                // so this stays false and is not read from the request. Left explicit rather than
                // in the original wording, which read as "neither is possible yet".
                false,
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
