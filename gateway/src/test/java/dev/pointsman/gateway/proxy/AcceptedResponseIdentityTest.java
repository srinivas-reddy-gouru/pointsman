package dev.pointsman.gateway.proxy;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PF-AO-1 (trust completion, 20 Oct 2026), the native half: a holder created while the router's expectation is bound
 * checks the provider's reported identity against the attempt's accepted ids - exactly, never by prefix - in the sync
 * body and in the first event of a stream, and records the reported id sanitized.
 */
class AcceptedResponseIdentityTest {

    static final String VALID_USAGE = "\"usage\":{\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":48}";

    static NativeUsageCapture.Holder holder(NativeUsageCapture.Expectation e, NativeUsageCapture.Dialect d) {
        return NativeUsageCapture.expecting(e, () -> new NativeUsageCapture.Holder(d));
    }

    static NativeUsageCapture.Expectation accept(String... ids) {
        return new NativeUsageCapture.Expectation(Set.of(ids));
    }

    static byte[] body(String model) {
        return ("{\"id\":\"c\",\"object\":\"chat.completion\"," + (model == null ? "" : "\"model\":\"" + model + "\",")
                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"Answer: 7\"}}]," + VALID_USAGE + "}")
                .getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void theExactCanonicalIdIsAccepted() {
        var e = accept("gpt-x");
        var h = holder(e, NativeUsageCapture.Dialect.CHAT_REASONING_INCLUDED);
        NativeUsageCapture.inspectBody(body("gpt-x"), h);
        assertThat(h.unverifiedReason()).isNull();
        assertThat(e.reported()).isEqualTo("gpt-x");
    }

    @Test
    void aDeclaredDatedSnapshotIsAcceptedAndAnUndeclaredOneIsNot() {
        var declared = holder(accept("gpt-x", "gpt-x-2026-10-01"), NativeUsageCapture.Dialect.CHAT_REASONING_INCLUDED);
        NativeUsageCapture.inspectBody(body("gpt-x-2026-10-01"), declared);
        assertThat(declared.unverifiedReason()).isNull();
        var e = accept("gpt-x");
        var undeclared = holder(e, NativeUsageCapture.Dialect.CHAT_REASONING_INCLUDED);
        NativeUsageCapture.inspectBody(body("gpt-x-2026-10-01"), undeclared);
        // F-3: the reason is the code alone - it reaches the client's usage object, where the provider's concrete model must
        // never appear; the reported id is kept on the expectation (the dispatch row) and disclosed on X-Provider-Model
        assertThat(undeclared.unverifiedReason()).as("never a prefix match").isEqualTo("native_model_mismatch");
        assertThat(e.reported()).isEqualTo("gpt-x-2026-10-01");
    }

    @Test
    void anUnknownNameAndAKnownDearerNameAreBothMismatches() {
        for (String reported : List.of("gpt-unknown-2099", "claude-opus-expensive-9")) {
            var h = holder(accept("gpt-x"), NativeUsageCapture.Dialect.CHAT_REASONING_INCLUDED);
            NativeUsageCapture.inspectBody(body(reported), h);
            assertThat(h.reasonCode()).isEqualTo("native_model_mismatch");
        }
    }

    @Test
    void noIdentityAtAllIsUnverified() {
        var h = holder(accept("gpt-x"), NativeUsageCapture.Dialect.CHAT_REASONING_INCLUDED);
        NativeUsageCapture.inspectBody(body(null), h);
        assertThat(h.reasonCode()).isEqualTo("native_model_absent");
    }

    @Test
    void withoutAnExpectationNoIdentityIsChecked() {
        var h = new NativeUsageCapture.Holder(NativeUsageCapture.Dialect.CHAT_REASONING_INCLUDED);
        NativeUsageCapture.inspectBody(body("anything"), h);
        assertThat(h.unverifiedReason()).isNull();
    }

    @Test
    void anIdentityReasonOutranksAnEarlierUsageReason() {
        var h = holder(accept("gpt-x"), NativeUsageCapture.Dialect.CHAT_REASONING_INCLUDED);
        h.untrusted("total_mismatch", "x");
        h.reportedModel("gpt-other");
        assertThat(h.reasonCode()).isEqualTo("native_model_mismatch");
    }

    @Test
    void aReportedIdIsSanitizedAndBounded() {
        // CR, LF, space and '=' are outside the alphabet (':' is inside it): no header or log line can be forged
        assertThat(NativeUsageCapture.sanitizeModelId("gpt-x\r\nSet-Cookie: a=b")).isEqualTo("gpt-x__Set-Cookie:_a_b");
        String longId = "m".repeat(200);
        assertThat(NativeUsageCapture.sanitizeModelId(longId)).hasSize(97).endsWith("~");
        var e = accept("gpt-x");
        var h = holder(e, NativeUsageCapture.Dialect.CHAT_REASONING_INCLUDED);
        NativeUsageCapture.inspectBody(body("evil\\u0000name"), h);
        assertThat(e.reported()).doesNotContain("\u0000");
    }

    // ── streams ──────────────────────────────────────────────────────────────────────────────────────

    static String scan(NativeUsageCapture.Holder h, String sse) {
        Flux<DataBuffer> in = Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(sse.getBytes(StandardCharsets.UTF_8)));
        StringBuilder out = new StringBuilder();
        NativeUsageCapture.scanEvents(in, h).doOnNext(b -> {
            byte[] bytes = new byte[b.readableByteCount()];
            b.read(bytes);
            out.append(new String(bytes, StandardCharsets.UTF_8));
            DataBufferUtils.release(b);
        }).blockLast();
        return out.toString();
    }

    static String chunk(String model, String extra) {
        return "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\"," + (model == null ? "" : "\"model\":\"" + model + "\",")
                + "\"choices\":[]" + extra + "}\n\n";
    }

    @Test
    void aStreamEstablishesItsIdentityInTheFirstEventAndNeedNotRepeatIt() {
        var e = accept("gpt-x");
        var h = holder(e, NativeUsageCapture.Dialect.CHAT_REASONING_INCLUDED);
        scan(h, chunk("gpt-x", "") + chunk(null, "," + VALID_USAGE) + "data: [DONE]\n\n");
        assertThat(h.unverifiedReason()).isNull();
        assertThat(e.reported()).isEqualTo("gpt-x");
    }

    @Test
    void aBlankModelNamesNothingInAStreamAndInABody() {
        var e = accept("gpt-x");
        var h = holder(e, NativeUsageCapture.Dialect.CHAT_REASONING_INCLUDED);
        scan(h, chunk("", "") + chunk("gpt-x", "") + chunk("gpt-x", "," + VALID_USAGE) + "data: [DONE]\n\n");
        assertThat(h.unverifiedReason()).as("an empty first-chunk model is neither the identity nor a conflict").isNull();
        assertThat(e.reported()).isEqualTo("gpt-x");
        var b = holder(accept("gpt-x"), NativeUsageCapture.Dialect.CHAT_REASONING_INCLUDED);
        NativeUsageCapture.inspectBody(body(""), b);
        assertThat(b.reasonCode()).as("a body naming only a blank model names none").isEqualTo("native_model_absent");
    }

    @Test
    void aLaterDifferentIdentityInTheSameStreamIsAConflict() {
        var h = holder(accept("gpt-x", "gpt-y"), NativeUsageCapture.Dialect.CHAT_REASONING_INCLUDED);
        scan(h, chunk("gpt-x", "") + chunk("gpt-y", "," + VALID_USAGE) + "data: [DONE]\n\n");
        assertThat(h.reasonCode()).as("both accepted, but not the same serving identity").isEqualTo("native_model_conflict");
        assertThat(h.unverifiedReason()).as("F-3: no model id in a reason the client receives").isEqualTo("native_model_conflict");
    }

    @Test
    void aStreamWhoseUsageArrivesBeforeAnyIdentityIsUnverified() {
        var h = holder(accept("gpt-x"), NativeUsageCapture.Dialect.CHAT_REASONING_INCLUDED);
        scan(h, chunk(null, "") + chunk(null, "," + VALID_USAGE) + "data: [DONE]\n\n");
        assertThat(h.reasonCode()).isEqualTo("native_model_absent");
    }

    @Test
    void aMessagesStreamNamesItsModelInMessageStart() {
        var h = holder(accept("claude-x"), NativeUsageCapture.Dialect.MESSAGES);
        scan(h, "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"model\":\"claude-y\","
                + "\"content\":[],\"usage\":{\"input_tokens\":4,\"output_tokens\":1}}}\n\n"
                + "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{},\"usage\":{\"output_tokens\":3}}\n\n");
        assertThat(h.reasonCode()).isEqualTo("native_model_mismatch");
    }

    @Test
    void anOllamaStreamIsNewlineDelimitedJsonAndIsCheckedLineByLine() {
        var ok = holder(accept("llama-x"), NativeUsageCapture.Dialect.OLLAMA);
        String nd = "{\"model\":\"llama-x\",\"message\":{\"role\":\"assistant\",\"content\":\"Ans\"},\"done\":false}\n"
                + "{\"model\":\"llama-x\",\"message\":{\"role\":\"assistant\",\"content\":\"wer\"},\"done\":true,"
                + "\"prompt_eval_count\":40,\"eval_count\":8}\n";
        assertThat(scan(ok, nd)).isEqualTo(nd);
        assertThat(ok.unverifiedReason()).isNull();
        var bad = holder(accept("llama-x"), NativeUsageCapture.Dialect.OLLAMA);
        scan(bad, nd.replace("\"eval_count\":8", "\"eval_count\":-8"));
        assertThat(bad.reasonCode()).isEqualTo("negative_count");
        var other = holder(accept("llama-x"), NativeUsageCapture.Dialect.OLLAMA);
        scan(other, nd.replace("llama-x", "llama-other"));
        assertThat(other.reasonCode()).isEqualTo("native_model_mismatch");
    }
}
