package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.EmbeddingsRequest;
import dev.pointsman.gateway.api.dto.EmbeddingsResponse;
import dev.pointsman.gateway.api.dto.Usage;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The embeddings twin of {@link OpenAiDtoMapper}: gateway DTO in, Spring AI request out; Spring
 * AI response in, gateway DTO out. Shared by every adapter that carries the verb, so the usage
 * ruling below is implemented once.
 *
 * <h2>The usage ruling: a real zero, and a null that stays null</h2>
 * <p>An embeddings call has no output, so a reported usage maps to {@code Usage(prompt, 0, total)}
 * - the completion count is a fact, not a placeholder. A provider that reports NO usage object
 * maps to a {@code null} usage, exactly as the chat path tolerates one, and never to
 * {@code Usage(0, 0, 0)}: a fabricated zero prices the call at nothing and passes a budget
 * silently, which is the defect two competing gateways ship today. The two cases are kept apart
 * structurally rather than by their numbers, because their numbers are identical:
 * <ul>
 *   <li>Spring AI's OpenAI dialect substitutes {@link EmptyUsage} when the wire carried no
 *       {@code usage} object, and wraps the wire record in a {@code DefaultUsage} whose native
 *       usage is that record when it did - so a provider that SAID zero arrives with a native
 *       record of zeros and maps to {@code Usage(0, 0, 0)}, while one that said nothing arrives
 *       as {@link EmptyUsage} and maps to null.</li>
 *   <li>Spring AI's {@code /api/embed} dialect coalesces an absent {@code prompt_eval_count} to zero BEFORE
 *       this mapper sees it, in a {@code DefaultUsage} with no native record. The honest reading
 *       of "no native record and nothing counted" is that nothing was reported: null. The cost is
 *       that a server genuinely reporting zero prompt tokens for a non-empty input (which
 *       no real server does) would read as silent; the alternative cost is billing a silent
 *       server as free, which is the defect this ruling exists to refuse.</li>
 * </ul>
 */
final class EmbeddingDtoMapper {

    private EmbeddingDtoMapper() { }

    /** The Spring AI request: the normalised texts plus the dialect's options. */
    static EmbeddingRequest springAiRequest(EmbeddingsRequest request, EmbeddingOptions options) {
        return new EmbeddingRequest(request.inputs(), options);
    }

    /**
     * OpenAI-dialect options. {@code encoding_format} is pinned to {@code float}: the wire's
     * encoding is a response-rendering concern for the endpoint, never something the provider is
     * asked to vary. {@code dimensions} and {@code user} pass through when set and are absent
     * from the wire when not (the record serialises non-null fields only).
     */
    static OpenAiEmbeddingOptions openAiOptions(EmbeddingsRequest request) {
        return OpenAiEmbeddingOptions.builder()
                .model(request.model())
                .encodingFormat("float")
                .dimensions(request.dimensions())
                .user(request.user())
                .build();
    }

    /** Spring AI response to the wire DTO: vectors in INDEX order (the provider may answer out of
     *  order; a null index falls back to arrival position), the requested model, the usage ruling. */
    static EmbeddingsResponse mapResponse(EmbeddingResponse response, String model) {
        List<Embedding> results = response.getResults() == null ? List.of() : response.getResults();
        List<Embedding> ordered = new ArrayList<>(results);
        for (int i = 0; i < ordered.size(); i++) {
            if (ordered.get(i).getIndex() == null) {
                ordered.set(i, new Embedding(ordered.get(i).getOutput(), i));
            }
        }
        ordered.sort(Comparator.comparingInt(Embedding::getIndex));
        List<float[]> vectors = new ArrayList<>(ordered.size());
        for (Embedding e : ordered) {
            vectors.add(e.getOutput());
        }
        org.springframework.ai.chat.metadata.Usage usage =
                response.getMetadata() == null ? null : response.getMetadata().getUsage();
        return EmbeddingsResponse.of(model, vectors, usageOf(usage));
    }

    /** The usage ruling (class javadoc). Package-private static so the pin can drive it directly. */
    static Usage usageOf(org.springframework.ai.chat.metadata.Usage u) {
        if (u == null || u instanceof EmptyUsage) {
            return null;                                   // the wire carried no usage object
        }
        int prompt = u.getPromptTokens() != null ? u.getPromptTokens() : 0;
        Integer reportedTotal = u.getTotalTokens();
        if (u.getNativeUsage() == null && prompt == 0 && (reportedTotal == null || reportedTotal == 0)) {
            return null;                                   // coalesced absence (the /api/embed dialect)
        }
        int total = reportedTotal != null ? reportedTotal : prompt;
        return new Usage(prompt, 0, total);                // a REAL zero: embeddings have no output
    }
}
