package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import java.util.ArrayList;
import java.util.List;

/**
 * Request body for {@code POST /v1/embeddings}, in the OpenAI wire shape - and, as with
 * {@link ChatCompletionRequest}, the one DTO that also travels to the provider adapter: there is
 * no second internal shape to keep in step.
 *
 * <p>{@code input} is held as a raw {@link JsonNode} because the wire allows a string OR an array
 * of strings (OpenAI also allows token arrays, which the gateway does not serve - the estimator
 * and the guardrails need text). {@link #inputs()} is the one normalisation: a string becomes a
 * one-element list, so every consumer sees a list and the provider call is the same for both
 * shapes. The provider receives an array either way, which OpenAI's API treats identically to a
 * bare string (the response indices line up: a single input is index 0).
 *
 * <p>The validation annotations fire only at a controller boundary, which does not exist yet.
 */
public record EmbeddingsRequest(
        String model,

        @NotNull(message = "input is required")
        JsonNode input,

        /** A response ENCODING, not a provider capability: the adapter always asks the provider
         *  for floats; rendering base64 is the endpoint's concern, ruled out of the adapter. */
        @JsonProperty("encoding_format")
        String encodingFormat,

        /** Passed through to the provider when the caller set it. Refusing it for a model that
         *  does not support it needs a registry field that does not exist yet. */
        @Min(value = 1, message = "dimensions must be positive")
        Integer dimensions,

        String user
) {
    /** Whether the caller sent an array (the response shape does not change, but a later slice
     *  may want to know). */
    public boolean isBatch() {
        return input != null && input.isArray();
    }

    /**
     * The texts to embed, in wire order. A string is one text; an array of strings is the batch.
     * Anything else - a token array, a nested array, a number - is refused here rather than
     * forwarded as a shape the gateway cannot count or inspect.
     */
    public List<String> inputs() {
        if (input == null || input.isNull()) {
            return List.of();
        }
        if (input.isTextual()) {
            return List.of(input.asText());
        }
        if (input.isArray()) {
            List<String> texts = new ArrayList<>(input.size());
            for (JsonNode element : input) {
                if (!element.isTextual()) {
                    throw new IllegalArgumentException(
                            "input array elements must be strings - token arrays are not supported");
                }
                texts.add(element.asText());
            }
            return List.copyOf(texts);
        }
        throw new IllegalArgumentException("input must be a string or an array of strings");
    }

    /** A copy with the model replaced - the boundary adapter's move, every other field verbatim. */
    public EmbeddingsRequest withModel(String newModel) {
        return new EmbeddingsRequest(newModel, input, encodingFormat, dimensions, user);
    }
}
