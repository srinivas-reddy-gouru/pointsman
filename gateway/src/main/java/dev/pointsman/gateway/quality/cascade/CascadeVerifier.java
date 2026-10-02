package dev.pointsman.gateway.quality.cascade;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;

import java.util.Arrays;
import java.util.List;

/**
 * A DETERMINISTIC FORMAT check for the bounded cascade (S7): local, pure, no network, no model. The same answer gives
 * the same verdict every time, which is what makes it a release rule rather than an opinion. A model judge is
 * deliberately not a verifier: it is uncalibrated here and a cascade must never judge recursively.
 *
 * <p><b>Scope (review 07, R7): FORMAT, not correctness.</b> These verifiers decide whether an answer has the shape a
 * task needs (a JSON object, required fields, one of the allowed labels). A well-formed WRONG answer - the wrong total,
 * the wrong label - passes. Acceptance is therefore never quality evidence: it writes no quality event, feeds no
 * success count and is disclosed as {@code check=format}. Semantic verification (request-specific trusted context and
 * a versioned rubric) is NOT IMPLEMENTED; a {@code semantic:} spec refuses startup by name.
 *
 * <p>ABSTAIN means there was no text to check (a tool call, an empty choice list, content above the bound); REJECT
 * means text was present and failed. Neither releases the answer. A verifier that throws is FAILED, decided by the
 * caller, and never treated as an accept.
 */
public interface CascadeVerifier {

    enum Verdict { ACCEPT, REJECT, ABSTAIN }

    /** The longest answer a verifier reads, characters. Longer is ABSTAIN, not a truncated check. */
    int MAX_CHARS = 65_536;

    /** What an acceptance means. Only FORMAT exists. */
    String CHECK = "format";

    /** The configured spec, verbatim, for disclosure and logs (it carries no request content). */
    String spec();

    Verdict verify(ChatCompletionResponse response);

    /**
     * {@code json-object}, {@code json-fields:a,b,c} (an object whose named top-level fields are all present and not
     * null) or {@code exact-choice:A|B|C} (the trimmed answer is exactly one of the labels). Anything else refuses
     * startup by name.
     */
    static CascadeVerifier parse(String spec) {
        if (spec == null || spec.isBlank()) {
            throw new IllegalArgumentException("pointsman.quality.cascade.verifier is required when the cascade is enabled");
        }
        String s = spec.trim();
        if (s.startsWith("semantic:") || s.startsWith("judge:") || s.startsWith("llm")) {
            throw new IllegalArgumentException("pointsman.quality.cascade.verifier '" + s + "': semantic verification is "
                    + "NOT IMPLEMENTED (it needs trusted request-specific context and a versioned rubric); the "
                    + "cascade's verifiers check FORMAT only (json-object, json-fields:<f,...>, exact-choice:<A|B|...>)");
        }
        if (s.equals("json-object")) {
            return new JsonFields(s, List.of());
        }
        if (s.startsWith("json-fields:")) {
            List<String> fields = split(s.substring("json-fields:".length()), ",");
            if (fields.isEmpty()) {
                throw new IllegalArgumentException("pointsman.quality.cascade.verifier json-fields: names no field");
            }
            return new JsonFields(s, fields);
        }
        if (s.startsWith("exact-choice:")) {
            List<String> labels = split(s.substring("exact-choice:".length()), "\\|");
            if (labels.isEmpty()) {
                throw new IllegalArgumentException("pointsman.quality.cascade.verifier exact-choice: names no label");
            }
            return new ExactChoice(s, labels);
        }
        throw new IllegalArgumentException("pointsman.quality.cascade.verifier '" + s + "' is not a deterministic "
                + "verifier this gateway has (json-object, json-fields:<f,...>, exact-choice:<A|B|...>)");
    }

    private static List<String> split(String raw, String sep) {
        return Arrays.stream(raw.split(sep)).map(String::trim).filter(x -> !x.isEmpty()).toList();
    }

    /** The first choice's text, or null when there is none to check (tool calls, no choices, over the bound, an answer
     *  the provider cut off or filtered - finish_reason length or content_filter is not a complete answer to judge). */
    static String text(ChatCompletionResponse response) {
        if (response == null || response.choices() == null || response.choices().isEmpty()
                || response.choices().get(0).message() == null) {
            return null;
        }
        String finish = response.choices().get(0).finishReason();
        if ("length".equals(finish) || "content_filter".equals(finish)) {
            return null;
        }
        var message = response.choices().get(0).message();
        if (message.toolCalls() != null && !message.toolCalls().isEmpty()) {
            return null;
        }
        String content = message.content();
        return content == null || content.length() > MAX_CHARS ? null : content;
    }

    record JsonFields(String spec, List<String> fields) implements CascadeVerifier {
        private static final ObjectMapper STRICT = new ObjectMapper()
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

        @Override
        public Verdict verify(ChatCompletionResponse response) {
            String text = text(response);
            if (text == null) {
                return Verdict.ABSTAIN;
            }
            JsonNode node;
            try {
                node = STRICT.readTree(text.trim());
            } catch (java.io.IOException e) {
                return Verdict.REJECT;
            }
            if (node == null || !node.isObject()) {
                return Verdict.REJECT;
            }
            for (String f : fields) {
                JsonNode v = node.get(f);
                if (v == null || v.isNull()) {
                    return Verdict.REJECT;
                }
            }
            return Verdict.ACCEPT;
        }
    }

    record ExactChoice(String spec, List<String> labels) implements CascadeVerifier {
        @Override
        public Verdict verify(ChatCompletionResponse response) {
            String text = text(response);
            if (text == null) {
                return Verdict.ABSTAIN;
            }
            return labels.contains(text.trim()) ? Verdict.ACCEPT : Verdict.REJECT;
        }
    }
}
