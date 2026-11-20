package dev.pointsman.gateway.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.Usage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static dev.pointsman.gateway.proxy.NativeUsageCapture.Dialect.CHAT_REASONING_EXCLUDED;
import static dev.pointsman.gateway.proxy.NativeUsageCapture.Dialect.CHAT_REASONING_INCLUDED;
import static dev.pointsman.gateway.proxy.NativeUsageCapture.Dialect.MESSAGES;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Native usage trust (20 October 2026), the pure half: which raw usage objects the gateway trusts, what the documented
 * relationships are per dialect, what an untrusted one is rewritten to, and that a trusted body or event is forwarded
 * byte for byte. The three required reproductions are the first three tests; the HTTP and settlement halves are
 * {@code NativeUsageTrustAdapterTest} and {@code NativeUsageTrustAccountingTest}.
 */
class NativeUsageCaptureTest {

    /** Parsed as the capture parses: exact numbers, so a fraction or an oversized count is seen as written. */
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_INTEGER_FOR_INTS);

    private static JsonNode json(String s) throws Exception {
        return JSON.readTree(s);
    }

    private static NativeUsageCapture.Verdict chat(String usage) throws Exception {
        return NativeUsageCapture.validate(CHAT_REASONING_INCLUDED, json(usage), null);
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true"})
    void finalAttemptVerdictTaintsTheAccumulatedUsageInEitherOrder(boolean conflictFirst, boolean unaudited) {
        var expectation = new NativeUsageCapture.Expectation(java.util.Set.of("canonical"));
        var holder = NativeUsageCapture.expecting(expectation, () -> new NativeUsageCapture.Holder(CHAT_REASONING_INCLUDED));
        holder.reportedModel("canonical");
        var accumulator = new dev.pointsman.gateway.streaming.StreamAccumulator();
        if (conflictFirst) holder.reportedModel("unexpected");
        var chunk = new dev.pointsman.gateway.api.dto.ChatChunk("id", "chat.completion.chunk", 1, "canonical",
                List.of(new dev.pointsman.gateway.api.dto.ChatChoiceDelta(0,
                        new dev.pointsman.gateway.api.dto.ChatMessage("assistant", "Answer"), "stop")), new Usage(40, 8, 48));
        accumulator.add(NativeUsageCapture.mark(chunk, holder, "test"));
        if (unaudited) holder.untrusted("native_usage_unaudited", "late event");
        else holder.reportedModel("unexpected");
        var assembled = accumulator.toResponse();
        var finalized = NativeUsageCapture.finalizeResponse(assembled, expectation, 100, 100);
        assertThat(finalized.usage().untrusted()).isTrue();
        assertThat(finalized.usage().unverified()).startsWith(unaudited ? "native_usage_unaudited" : "native_model_conflict");
        assertThat(finalized.usage().promptTokens()).isEqualTo(40);
        assertThat(finalized.usage().completionTokens()).isEqualTo(8);
        assertThat(finalized.usage().bookingFloorUsd()).isNull();
        assertThat(dev.pointsman.gateway.tenancy.UsageCosts.costEvidenceProblem(finalized.usage())).isNotNull();
        holder.reportedModel("canonical");
        assertThat(NativeUsageCapture.finalizeResponse(finalized, expectation, 100, 100).usage().untrusted()).isTrue();
    }

    @Test
    void finalizationLeavesTrustedCountsAndMissingUsageUntouched() {
        var expectation = new NativeUsageCapture.Expectation(java.util.Set.of("canonical"));
        var holder = NativeUsageCapture.expecting(expectation, () -> new NativeUsageCapture.Holder(CHAT_REASONING_INCLUDED));
        holder.reportedModel("canonical");
        var response = new dev.pointsman.gateway.api.dto.ChatCompletionResponse("id", "chat.completion", 1,
                "canonical", List.of(), new Usage(40, 8, 48));
        assertThat(NativeUsageCapture.finalizeResponse(response, expectation, 100, 100)).isSameAs(response);
        var noUsage = response.withUsage(null);
        assertThat(NativeUsageCapture.finalizeResponse(noUsage, expectation, 100, 100)).isSameAs(noUsage);
    }

    @Test
    void finalizationCarriesAnUnauditedVerdictWhenTheSdkDroppedUsage() {
        var expectation = new NativeUsageCapture.Expectation(java.util.Set.of("canonical"));
        var holder = NativeUsageCapture.expecting(expectation, () -> new NativeUsageCapture.Holder(CHAT_REASONING_INCLUDED));
        holder.untrusted("native_usage_unaudited", "late event");
        var response = new dev.pointsman.gateway.api.dto.ChatCompletionResponse("id", "chat.completion", 1,
                "canonical", List.of(), null);
        var finalized = NativeUsageCapture.finalizeResponse(response, expectation, 12, 3);
        assertThat(finalized.usage().untrusted()).isTrue();
        assertThat(finalized.usage().promptTokens()).isEqualTo(12);
        assertThat(finalized.usage().completionTokens()).isEqualTo(3);
        assertThat(finalized.usage().bookingFloorUsd()).isNull();
    }

    // ── the three required reproductions (U01, U02, U03) ─────────────────────────────────────────────────

    @Test
    @DisplayName("U01: 13 reasoning tokens inside 8 completion tokens is not trusted; booked as 40 / 21")
    void reasoningInsideASmallerCompletionIsUntrusted() throws Exception {
        var v = chat("{\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":48,"
                + "\"completion_tokens_details\":{\"reasoning_tokens\":13}}");
        assertThat(v.valid()).isFalse();
        assertThat(v.code()).isEqualTo("reasoning_exceeds_completion");
        assertThat(v.detail()).isEqualTo("completion_tokens=8 reasoning_tokens=13");
        assertThat(v.sanitized().get("prompt_tokens").asInt()).isEqualTo(40);
        assertThat(v.sanitized().get("completion_tokens").asInt()).isEqualTo(21);
        assertThat(v.sanitized().get("total_tokens").asInt()).isEqualTo(61);
    }

    @Test
    @DisplayName("U02: a 43-token cache miss inside a 40-token prompt is not trusted; booked as 43 uncached / 38")
    void aCacheSplitLargerThanThePromptIsUntrusted() throws Exception {
        var v = chat("{\"prompt_tokens\":40,\"completion_tokens\":38,\"total_tokens\":78,"
                + "\"prompt_cache_hit_tokens\":0,\"prompt_cache_miss_tokens\":43}");
        assertThat(v.valid()).isFalse();
        assertThat(v.code()).isEqualTo("cache_split_mismatch");
        assertThat(v.detail()).contains("prompt_tokens=40").contains("prompt_cache_hit_tokens=0")
                .contains("prompt_cache_miss_tokens=43");
        assertThat(v.sanitized().get("prompt_tokens").asInt()).isEqualTo(43);
        assertThat(v.sanitized().get("completion_tokens").asInt()).isEqualTo(38);
        assertThat(v.sanitized().has("prompt_cache_miss_tokens")).as("the contradictory split is not forwarded").isFalse();
    }

    @Test
    @DisplayName("U03: cache creation 3 with 5-minute and 1-hour parts 7 + 7 is not trusted; booked as 14 written")
    void aCacheCreationSplitThatDoesNotSumIsUntrusted() throws Exception {
        var v = NativeUsageCapture.validate(MESSAGES, json("{\"input_tokens\":40,\"output_tokens\":33,"
                + "\"cache_creation_input_tokens\":3,\"cache_creation\":{\"ephemeral_5m_input_tokens\":7,"
                + "\"ephemeral_1h_input_tokens\":7}}"), null);
        assertThat(v.valid()).isFalse();
        assertThat(v.code()).isEqualTo("cache_creation_split_mismatch");
        assertThat(v.detail()).isEqualTo("cache_creation_input_tokens=3 ephemeral_5m_input_tokens=7 ephemeral_1h_input_tokens=7");
        assertThat(v.sanitized().get("cache_creation_input_tokens").asInt()).isEqualTo(14);
        assertThat(v.sanitized().get("input_tokens").asInt()).isEqualTo(40);
        assertThat(v.sanitized().get("output_tokens").asInt()).isEqualTo(33);
        assertThat(v.sanitized().has("cache_creation")).isFalse();
    }

    // ── U04: valid dialect boundaries stay trusted ──────────────────────────────────────────────────────

    @ParameterizedTest(name = "[{index}] {0} {1}")
    @CsvSource(delimiter = '|', value = {
        "CHAT_REASONING_INCLUDED|{\"prompt_tokens\":0,\"completion_tokens\":0,\"total_tokens\":0}",
        "CHAT_REASONING_INCLUDED|{\"prompt_tokens\":40,\"completion_tokens\":8}",
        "CHAT_REASONING_INCLUDED|{\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":48,\"completion_tokens_details\":{\"reasoning_tokens\":8},\"prompt_tokens_details\":{\"cached_tokens\":40}}",
        "CHAT_REASONING_INCLUDED|{\"prompt_tokens\":40,\"completion_tokens\":38,\"total_tokens\":78,\"prompt_cache_hit_tokens\":32,\"prompt_cache_miss_tokens\":8}",
        "CHAT_REASONING_INCLUDED|{\"prompt_tokens\":40.0,\"completion_tokens\":8,\"total_tokens\":48}",
        "CHAT_REASONING_INCLUDED|{\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":48,\"prompt_tokens_details\":null,\"completion_tokens_details\":null}",
        "CHAT_REASONING_EXCLUDED|{\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":61,\"completion_tokens_details\":{\"reasoning_tokens\":13}}",
        "CHAT_REASONING_EXCLUDED|{\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":60}",
        "MESSAGES|{\"input_tokens\":40,\"output_tokens\":33}",
        "MESSAGES|{\"input_tokens\":0,\"output_tokens\":0,\"cache_creation_input_tokens\":0,\"cache_read_input_tokens\":0}",
        "MESSAGES|{\"input_tokens\":40,\"output_tokens\":33,\"cache_creation_input_tokens\":14,\"cache_creation\":{\"ephemeral_5m_input_tokens\":7,\"ephemeral_1h_input_tokens\":7}}",
        "MESSAGES|{\"input_tokens\":40,\"output_tokens\":33,\"cache_read_input_tokens\":800,\"cache_creation_input_tokens\":3}",
    })
    void validBoundariesStayTrusted(NativeUsageCapture.Dialect dialect, String usage) throws Exception {
        assertThat(NativeUsageCapture.validate(dialect, json(usage), null).valid())
                .as("%s %s", dialect, usage).isTrue();
    }

    @Test
    void aMessageDeltaCarryingOnlyOutputTokensIsTheDocumentedStreamShape() throws Exception {
        assertThat(NativeUsageCapture.validate(MESSAGES, json("{\"output_tokens\":33}"), "message_delta").valid()).isTrue();
        assertThat(NativeUsageCapture.validate(MESSAGES, json("{\"output_tokens\":33}"), "message_start").valid())
                .as("message_start and a sync body must carry input_tokens").isFalse();
    }

    // ── U05: numeric validity, partial usage, relationships that do not hold ─────────────────────────────

    @ParameterizedTest(name = "[{index}] {2}")
    @CsvSource(delimiter = '|', value = {
        "CHAT_REASONING_INCLUDED|{\"prompt_tokens\":-5,\"completion_tokens\":8}|negative_count",
        "CHAT_REASONING_INCLUDED|{\"prompt_tokens\":40.5,\"completion_tokens\":8}|non_integral_count",
        "CHAT_REASONING_INCLUDED|{\"prompt_tokens\":\"40\",\"completion_tokens\":8}|non_numeric_count",
        "CHAT_REASONING_INCLUDED|{\"prompt_tokens\":true,\"completion_tokens\":8}|non_numeric_count",
        "CHAT_REASONING_INCLUDED|{\"prompt_tokens\":3000000000,\"completion_tokens\":8}|count_overflow",
        "CHAT_REASONING_INCLUDED|{\"prompt_tokens\":1e400,\"completion_tokens\":8}|count_overflow",
        "CHAT_REASONING_INCLUDED|{\"prompt_tokens\":40}|partial_usage",
        "CHAT_REASONING_INCLUDED|{\"prompt_tokens\":40,\"completion_tokens\":null}|partial_usage",
        "CHAT_REASONING_INCLUDED|{\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":50}|total_mismatch",
        "CHAT_REASONING_INCLUDED|{\"prompt_tokens\":40,\"completion_tokens\":8,\"prompt_tokens_details\":{\"cached_tokens\":41}}|cached_exceeds_prompt",
        "CHAT_REASONING_EXCLUDED|{\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":48,\"completion_tokens_details\":{\"reasoning_tokens\":13}}|total_mismatch",
        "CHAT_REASONING_EXCLUDED|{\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":47}|total_mismatch",
        "MESSAGES|{\"input_tokens\":40}|partial_usage",
        "MESSAGES|{\"input_tokens\":40,\"output_tokens\":-1}|negative_count",
        "MESSAGES|{\"input_tokens\":40,\"output_tokens\":33,\"cache_creation_input_tokens\":2.5}|non_integral_count",
    })
    void invalidUsageIsNamedByItsFirstReason(NativeUsageCapture.Dialect dialect, String usage, String code) throws Exception {
        var v = NativeUsageCapture.validate(dialect, json(usage), null);
        assertThat(v.valid()).as(usage).isFalse();
        assertThat(v.code()).isEqualTo(code);
        assertThat(v.detail()).as("numbers and kinds only, never the provider's text").doesNotContain("\"");
        assertThat(v.sanitized()).as("an untrusted usage is always rewritten to integers the SDK can parse").isNotNull();
        v.sanitized().fields().forEachRemaining(f -> assertThat(f.getValue().isInt()).as(f.getKey()).isTrue());
    }

    @Test
    void aFractionalCountIsRoundedUpAndANonNumericOneContributesNothing() throws Exception {
        assertThat(chat("{\"prompt_tokens\":40.5,\"completion_tokens\":8}").sanitized().get("prompt_tokens").asInt()).isEqualTo(41);
        assertThat(chat("{\"prompt_tokens\":\"40\",\"completion_tokens\":8}").sanitized().get("prompt_tokens").asInt()).isZero();
        assertThat(chat("{\"prompt_tokens\":3000000000,\"completion_tokens\":8}").sanitized().get("prompt_tokens").asInt()).isZero();
    }

    // ── the body and the event stream: only an invalid usage object is rewritten ─────────────────────────

    @Test
    void aTrustedBodyIsForwardedByteForByte() {
        byte[] body = ("{\"id\":\"x\",\"choices\":[{\"message\":{\"content\":\"Answer: 7\"},\"logprobs\":{\"v\":-0.10000000000000001}}],"
                + "\"usage\":{\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":48}}").getBytes(StandardCharsets.UTF_8);
        var holder = new NativeUsageCapture.Holder(CHAT_REASONING_INCLUDED);
        assertThat(NativeUsageCapture.inspectBody(body, holder)).isSameAs(body);
        assertThat(holder.unverifiedReason()).isNull();
    }

    @Test
    void anUntrustedBodyKeepsItsAnswerAndOnlyItsUsageChanges() throws Exception {
        String in = "{\"id\":\"x\",\"choices\":[{\"message\":{\"content\":\"Answer: 7\"},\"logprobs\":{\"v\":-0.10000000000000001}}],"
                + "\"usage\":{\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":48,"
                + "\"completion_tokens_details\":{\"reasoning_tokens\":13}}}";
        var holder = new NativeUsageCapture.Holder(CHAT_REASONING_INCLUDED);
        JsonNode out = JSON.readTree(NativeUsageCapture.inspectBody(in.getBytes(StandardCharsets.UTF_8), holder));
        JsonNode original = JSON.readTree(in);
        assertThat(out.get("choices")).isEqualTo(original.get("choices"));
        assertThat(out.at("/choices/0/logprobs/v").decimalValue()).isEqualByComparingTo("-0.10000000000000001");
        assertThat(out.get("usage").get("completion_tokens").asInt()).isEqualTo(21);
        assertThat(holder.unverifiedReason()).isEqualTo("reasoning_exceeds_completion: completion_tokens=8 reasoning_tokens=13");
        assertThat(holder.reasonCode()).isEqualTo("reasoning_exceeds_completion");
    }

    @Test
    void aBodyWithNoUsageIsTheAbsentPathAndIsNotMarked() {
        byte[] body = "{\"id\":\"x\",\"choices\":[]}".getBytes(StandardCharsets.UTF_8);
        var holder = new NativeUsageCapture.Holder(CHAT_REASONING_INCLUDED);
        assertThat(NativeUsageCapture.inspectBody(body, holder)).isSameAs(body);
        assertThat(holder.unverifiedReason()).as("missing usage is the ABSENT path, never an invented reason").isNull();
    }

    @Test
    void aTrustedStreamIsReassembledByteForByteWhateverItsChunking() {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"Ans\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"wer: 7\"}}],\"usage\":null}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":48}}\n\n"
                + "data: [DONE]\n\n";
        var holder = new NativeUsageCapture.Holder(CHAT_REASONING_INCLUDED);
        assertThat(reassemble(sse, 7, holder)).isEqualTo(sse);
        assertThat(holder.unverifiedReason()).isNull();
    }

    @Test
    void anUntrustedStreamEventIsRewrittenAndEveryOtherLineIsUntouched() throws Exception {
        String head = "event: message_start\r\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"content\":[],"
                + "\"usage\":{\"input_tokens\":40,\"output_tokens\":1,\"cache_creation_input_tokens\":3,"
                + "\"cache_creation\":{\"ephemeral_5m_input_tokens\":7,\"ephemeral_1h_input_tokens\":7}}}}\r\n\r\n";
        String rest = "event: content_block_delta\r\ndata: {\"type\":\"content_block_delta\",\"index\":0,"
                + "\"delta\":{\"type\":\"text_delta\",\"text\":\"Answer: 7\"}}\r\n\r\n"
                + "event: message_delta\r\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
                + "\"usage\":{\"output_tokens\":33}}\r\n\r\n";
        var holder = new NativeUsageCapture.Holder(MESSAGES);
        String out = reassemble(head + rest, 5, holder);
        assertThat(out).endsWith(rest);
        assertThat(holder.reasonCode()).isEqualTo("cache_creation_split_mismatch");
        String data = out.substring(out.indexOf("data: ") + 6, out.indexOf("\r\n", out.indexOf("data: ")));
        assertThat(JSON.readTree(data).at("/message/usage/cache_creation_input_tokens").asInt()).isEqualTo(14);
        assertThat(out).startsWith("event: message_start\r\ndata: ");
    }

    @Test
    void anOverlongLineSwitchesTheStreamToPassThroughAndIsNotTrusted() {
        String huge = "data: " + "x".repeat(NativeUsageCapture.MAX_LINE + 10);   // no newline within the bound
        String sse = huge + "\n\ndata: [DONE]\n\n";
        var holder = new NativeUsageCapture.Holder(CHAT_REASONING_INCLUDED);
        assertThat(reassemble(sse, 64 * 1024, holder)).isEqualTo(sse);
        assertThat(holder.reasonCode()).isEqualTo("native_usage_unaudited");
    }

    // ── the booking floor ───────────────────────────────────────────────────────────────────────────────

    @Test
    void anUntrustedUsageIsBookedAtNoLessThanAdmissionReserved() {
        Usage marked = new Usage(40, 21, 61).unverifiedBecause("reasoning_exceeds_completion: completion_tokens=8 reasoning_tokens=13");
        Usage booked = NativeUsageCapture.floorToAdmitted(marked, 55L, 256L);
        assertThat(booked.promptTokens()).isEqualTo(55);
        assertThat(booked.completionTokens()).isEqualTo(256);
        assertThat(booked.totalTokens()).isEqualTo(311);
        assertThat(booked.estimated()).isTrue();
        assertThat(booked.unverified()).isEqualTo(marked.unverified());
        assertThat(NativeUsageCapture.floorToAdmitted(marked, 10L, 5L).completionTokens())
                .as("the reinterpretation stands when it is above the reservation").isEqualTo(21);
    }

    @Test
    void aTrustedUsageIsNeverFlooredOrClamped() {
        Usage observed = new Usage(4000, 9000, 13000);   // a valid overrun above any reservation
        assertThat(NativeUsageCapture.floorToAdmitted(observed, 55L, 256L)).isSameAs(observed);
        Usage small = new Usage(3, 2, 5);
        assertThat(NativeUsageCapture.floorToAdmitted(small, 55L, 256L)).as("valid small usage is the bill").isSameAs(small);
    }

    @Test
    void theFloorKeepsACacheSplitConsistent() {
        Usage marked = new Usage(54, 33, 87, 40, 0, 14).unverifiedBecause("cache_creation_split_mismatch: x");
        Usage booked = NativeUsageCapture.floorToAdmitted(marked, 60L, 10L);
        assertThat(booked.uncachedPromptTokens() + booked.cacheReadTokens() + booked.cacheWriteTokens())
                .isEqualTo(booked.promptTokens());
    }

    private static String reassemble(String sse, int chunk, NativeUsageCapture.Holder holder) {
        byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
        List<DataBuffer> parts = new ArrayList<>();
        for (int i = 0; i < bytes.length; i += chunk) {
            byte[] part = java.util.Arrays.copyOfRange(bytes, i, Math.min(bytes.length, i + chunk));
            parts.add(DefaultDataBufferFactory.sharedInstance.wrap(part));
        }
        StringBuilder out = new StringBuilder();
        NativeUsageCapture.scanEvents(Flux.fromIterable(parts), holder).toIterable().forEach(b -> {
            byte[] read = new byte[b.readableByteCount()];
            b.read(read);
            out.append(new String(read, StandardCharsets.UTF_8));
        });
        return out.toString();
    }
}
