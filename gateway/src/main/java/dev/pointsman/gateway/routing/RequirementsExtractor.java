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
 * {@code CapabilityVector.satisfies}, but the v0.1 wire DTO carries neither field (tool
 * pass-through is v0.2 — ROADMAP), so both extract as {@code false} until the DTO grows them.
 * Flagged in the slice traceability table, not silently skipped.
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
                false,   // tools[]: no wire input in v0.1 (v0.2 tool pass-through) — see javadoc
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
