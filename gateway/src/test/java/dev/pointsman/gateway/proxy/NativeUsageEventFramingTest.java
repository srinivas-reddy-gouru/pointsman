package dev.pointsman.gateway.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import reactor.core.publisher.Flux;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AO-R3 (trust completion, 20 Oct 2026): the native usage check audits what the SDK will parse - one SSE EVENT, its
 * {@code data:} lines joined with a newline (Spring Web 6.2's {@code ServerSentEventHttpMessageReader}) - not one line
 * at a time. The expected events below are assembled by this test's own reader ({@link #springEvents}), which follows
 * Spring's framing rules independently of the scanner under test.
 */
class NativeUsageEventFramingTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** The review's example: 13 reasoning tokens inside an 8-token completion, split across two data lines. */
    static final String MULTILINE_CONTRADICTION =
            "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"m\",\"choices\":[],\"usage\":\n"
            + "data: {\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":48,\"completion_tokens_details\":{\"reasoning_tokens\":13}}}\n"
            + "\n";
    static final String MULTILINE_VALID =
            "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"m\",\"choices\":[],\"usage\":\n"
            + "data: {\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":48}}\n"
            + "\n";
    static final String CONTENT =
            "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"model\":\"m\",\"choices\":[{\"index\":0,"
            + "\"delta\":{\"content\":\"Answer: 7\"},\"finish_reason\":null}]}\n\n";
    static final String DONE = "data: [DONE]\n\n";

    static NativeUsageCapture.Holder chat() {
        return new NativeUsageCapture.Holder(NativeUsageCapture.Dialect.CHAT_REASONING_INCLUDED);
    }

    /** Runs the scanner over {@code chunks} (each one network buffer) and returns the bytes the SDK would receive. */
    static String scan(NativeUsageCapture.Holder holder, List<String> chunks) {
        Flux<DataBuffer> body = Flux.fromIterable(chunks)
                .map(c -> DefaultDataBufferFactory.sharedInstance.wrap(c.getBytes(StandardCharsets.UTF_8)));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        NativeUsageCapture.scanEvents(body, holder).doOnNext(b -> {
            byte[] bytes = new byte[b.readableByteCount()];
            b.read(bytes);
            out.writeBytes(bytes);
            DataBufferUtils.release(b);
        }).blockLast();
        return out.toString(StandardCharsets.UTF_8);
    }

    static String scan(NativeUsageCapture.Holder holder, String whole) {
        return scan(holder, List.of(whole));
    }

    /** Spring's framing, written here independently: lines end at LF (a CR before it is dropped), an empty line ends an
     *  event, an event's data lines are joined with LF (one space after the colon removed), the last unterminated event
     *  is still delivered. Returns the data payload of each event that has one. */
    static List<String> springEvents(String stream) {
        List<String> events = new ArrayList<>();
        StringBuilder data = null;
        for (String raw : stream.split("\n", -1)) {
            String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
            if (line.isEmpty()) {
                if (data != null) {
                    events.add(data.substring(0, data.length() - 1));
                }
                data = null;
                continue;
            }
            if (line.startsWith("data:")) {
                int i = line.length() > 5 && line.charAt(5) == ' ' ? 6 : 5;
                data = data == null ? new StringBuilder() : data;
                data.append(line, i, line.length()).append('\n');
            }
        }
        if (data != null) {
            events.add(data.substring(0, data.length() - 1));
        }
        return events;
    }

    static JsonNode usageOf(String sdkBytes) throws Exception {
        for (String e : springEvents(sdkBytes)) {
            if (!e.equals("[DONE]")) {
                JsonNode n = JSON.readTree(e);
                if (n.has("usage")) {
                    return n.get("usage");
                }
            }
        }
        return null;
    }

    @Test
    void aMultilineContradictionIsUntrustedAndTheSdkSeesOnlyTheConservativeUsage() throws Exception {
        NativeUsageCapture.Holder h = chat();
        String out = scan(h, CONTENT + MULTILINE_CONTRADICTION + DONE);
        assertThat(h.unverifiedReason()).as("the assembled event is audited").startsWith("reasoning_exceeds_completion");
        JsonNode usage = usageOf(out);
        assertThat(usage.get("prompt_tokens").asInt()).isEqualTo(40);
        assertThat(usage.get("completion_tokens").asInt()).as("8 + the 13 that did not fit").isEqualTo(21);
        assertThat(usage.has("completion_tokens_details")).as("the contradiction does not reach the SDK").isFalse();
        assertThat(springEvents(out)).as("every other event untouched, in order")
                .hasSize(3).first().isEqualTo(springEvents(CONTENT).get(0));
        assertThat(springEvents(out).get(2)).isEqualTo("[DONE]");
    }

    @Test
    void theValidMultilineTwinIsTrustedAndForwardedByteForByte() {
        NativeUsageCapture.Holder h = chat();
        String in = CONTENT + MULTILINE_VALID + DONE;
        assertThat(scan(h, in)).isEqualTo(in);
        assertThat(h.unverifiedReason()).isNull();
    }

    @Test
    void everyNetworkSplitPointGivesTheSameVerdictAndTheSameEvents() throws Exception {
        String in = CONTENT + MULTILINE_CONTRADICTION + DONE;
        NativeUsageCapture.Holder whole = chat();
        List<String> expected = springEvents(scan(whole, in));
        for (int cut = 1; cut < in.length(); cut++) {
            NativeUsageCapture.Holder h = chat();
            String out = scan(h, List.of(in.substring(0, cut), in.substring(cut)));
            assertThat(h.unverifiedReason()).as("split at %d", cut).startsWith("reasoning_exceeds_completion");
            assertThat(springEvents(out)).as("split at %d", cut).isEqualTo(expected);
        }
    }

    @Test
    void crlfFramingIsAuditedLikeLf() throws Exception {
        NativeUsageCapture.Holder h = chat();
        String crlf = (CONTENT + MULTILINE_CONTRADICTION + DONE).replace("\n", "\r\n");
        String out = scan(h, crlf);
        assertThat(h.unverifiedReason()).startsWith("reasoning_exceeds_completion");
        assertThat(usageOf(out).get("completion_tokens").asInt()).isEqualTo(21);
    }

    @Test
    void commentsAndFieldLinesAreKeptAndAValidEventIsUntouched() {
        NativeUsageCapture.Holder h = chat();
        String in = ": keep-alive\n\n" + "event: chunk\nid: 7\n" + MULTILINE_VALID + DONE;
        assertThat(scan(h, in)).isEqualTo(in);
        assertThat(h.unverifiedReason()).isNull();
    }

    @Test
    void severalEventsInOneBufferAreEachAudited() {
        NativeUsageCapture.Holder h = chat();
        scan(h, CONTENT + CONTENT + MULTILINE_CONTRADICTION + CONTENT + DONE);
        assertThat(h.unverifiedReason()).startsWith("reasoning_exceeds_completion");
    }

    @Test
    void theUnterminatedLastEventIsAuditedAsSpringDeliversIt() {
        NativeUsageCapture.Holder h = chat();
        String unterminated = CONTENT + MULTILINE_CONTRADICTION.substring(0, MULTILINE_CONTRADICTION.length() - 1);
        scan(h, unterminated);
        assertThat(h.unverifiedReason()).startsWith("reasoning_exceeds_completion");
    }

    @Test
    void anEventOverTheBoundIsUnauditedEvenWhenEveryLineIsShort() {
        NativeUsageCapture.Holder h = chat();
        String filler = "x".repeat(600 * 1024);
        String in = CONTENT + "data: {\"id\":\"x\",\"pad\":\"" + filler + "\n" + "data: " + filler + "\","
                + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}\n\n" + DONE;
        String out = scan(h, in);
        assertThat(h.unverifiedReason()).as("the whole event is bounded, not each line").startsWith("native_usage_unaudited");
        assertThat(out).as("forwarded untouched").isEqualTo(in);
    }

    @Test
    void aDataPayloadThatIsNotJsonIsNeverReadAsTrustedUsage() {
        NativeUsageCapture.Holder h = chat();
        scan(h, CONTENT + "data: {\"usage\":{\"prompt_tokens\":40\n\n" + DONE);
        assertThat(h.unverifiedReason()).startsWith("native_usage_unaudited");
    }

    @Test
    void aMultilineMessagesStartIsAuditedToo() {
        NativeUsageCapture.Holder h = new NativeUsageCapture.Holder(NativeUsageCapture.Dialect.MESSAGES);
        String in = "event: message_start\n"
                + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\n"
                + "data: \"model\":\"m\",\"content\":[],\"usage\":{\"input_tokens\":40,\"output_tokens\":1,\"cache_creation_input_tokens\":3,\n"
                + "data: \"cache_creation\":{\"ephemeral_5m_input_tokens\":7,\"ephemeral_1h_input_tokens\":7}}}}\n\n"
                + "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
        scan(h, in);
        assertThat(h.unverifiedReason()).startsWith("cache_creation_split_mismatch");
    }
}
