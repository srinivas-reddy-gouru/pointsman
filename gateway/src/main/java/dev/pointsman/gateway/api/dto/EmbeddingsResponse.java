package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/**
 * Response body for {@code POST /v1/embeddings}, in the OpenAI wire shape: {@code object} is
 * {@code "list"}, {@code data} carries one {@link Embedding} per input in index order, then the
 * model and the usage.
 *
 * <p>{@code usage} is {@code null} when the provider reported none - the same tolerance the chat
 * path extends ({@code UsageRecorder} reads a null usage as zero tokens WITHOUT inventing a
 * number). The adapter never fabricates {@code Usage(0, 0, 0)} for a silent provider: a
 * fabricated zero would price the call at nothing and pass a budget silently. When usage IS
 * present its completion count is a real zero, because an embeddings call has no output.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record EmbeddingsResponse(
        String object,
        List<Embedding> data,
        String model,
        Usage usage
) {
    /** One vector: {@code object} is {@code "embedding"}, {@code index} is the input's position. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Embedding(String object, float[] embedding, int index) {
        public static Embedding of(float[] vector, int index) {
            return new Embedding("embedding", vector, index);
        }
    }

    /** The canonical builder: vectors in input order, the served model, and the usage or null. */
    public static EmbeddingsResponse of(String model, List<float[]> vectors, Usage usage) {
        List<Embedding> data = new ArrayList<>(vectors.size());
        for (int i = 0; i < vectors.size(); i++) {
            data.add(Embedding.of(vectors.get(i), i));
        }
        return new EmbeddingsResponse("list", List.copyOf(data), model, usage);
    }
}
