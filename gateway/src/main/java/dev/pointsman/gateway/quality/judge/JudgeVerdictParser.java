package dev.pointsman.gateway.quality.judge;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import dev.pointsman.gateway.quality.QualityOutcome;

import java.util.Iterator;
import java.util.Optional;
import java.util.Set;

/**
 * The ONE allowed judge output: {@code {"verdict": "pass"|"fail"|"abstain", "severe": boolean}} and nothing else -
 * no prose around it, no extra keys, no other types, {@code severe} only with {@code fail}. Anything else is empty,
 * which the caller records as UNKNOWN with reason {@code malformed}: an unparseable answer is not a verdict, and is
 * never coerced into one.
 */
public final class JudgeVerdictParser {

    public record Verdict(QualityOutcome outcome, boolean severe) {
    }

    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final Set<String> KEYS = Set.of("verdict", "severe");
    private static final int MAX_RAW = 512;

    private JudgeVerdictParser() {
    }

    public static Optional<Verdict> parse(String raw) {
        if (raw == null || raw.length() > MAX_RAW) {
            return Optional.empty();
        }
        String t = raw.strip();
        if (!t.startsWith("{") || !t.endsWith("}")) {
            return Optional.empty();
        }
        JsonNode n;
        try {
            n = JSON.readTree(t);
        } catch (Exception e) {
            return Optional.empty();
        }
        if (n == null || !n.isObject() || n.size() != 2) {
            return Optional.empty();
        }
        for (Iterator<String> it = n.fieldNames(); it.hasNext(); ) {
            if (!KEYS.contains(it.next())) {
                return Optional.empty();
            }
        }
        JsonNode v = n.get("verdict");
        JsonNode s = n.get("severe");
        if (v == null || !v.isTextual() || s == null || !s.isBoolean()) {
            return Optional.empty();
        }
        QualityOutcome outcome = switch (v.asText()) {
            case "pass" -> QualityOutcome.SUCCESS;
            case "fail" -> QualityOutcome.FAILURE;
            case "abstain" -> QualityOutcome.UNKNOWN;
            default -> null;
        };
        if (outcome == null || (s.asBoolean() && outcome != QualityOutcome.FAILURE)) {
            return Optional.empty();
        }
        return Optional.of(new Verdict(outcome, s.asBoolean()));
    }
}
