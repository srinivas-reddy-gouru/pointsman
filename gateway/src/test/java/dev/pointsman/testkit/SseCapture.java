package dev.pointsman.testkit;

import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * Reads the SSE text a CLIENT actually receives from an {@link SseEmitter}.
 *
 * <p><b>Why this fixture exists.</b> Every test of the streaming path sat on the server side of the
 * seam - on the assembled {@code ChatCompletionResponse}, on the {@code List<ChatChunk>} the
 * replayer builds, or on the {@code usage_events} row. All three were correct while the bytes
 * leaving the process were missing token counts on every streamed request, across five providers,
 * for days. A defect that lives between the last object and the first byte is invisible to every
 * assertion that stops at the object.
 *
 * <p>So this drives the emitter through the real MVC async machinery - the same
 * {@code ResponseBodyEmitterReturnValueHandler} production uses - and hands back the raw text. No
 * hand-rolled serializer: a fixture that formats the SSE itself would be asserting on its own
 * idea of the wire rather than on the gateway's.
 */
public final class SseCapture {

    private SseCapture() { }

    /** The SSE text a client receives, read once the stream has completed (or the deadline passes). */
    public static String textOf(SseEmitter emitter) throws Exception {
        Holder holder = new Holder(emitter);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(holder).build();
        MvcResult result = mvc.perform(get("/sse-capture")).andReturn();

        long deadline = System.currentTimeMillis() + 5_000;
        String text = "";
        while (System.currentTimeMillis() < deadline) {
            text = result.getResponse().getContentAsString();
            if (text.contains("[DONE]")) {
                break;
            }
            Thread.sleep(10);
        }
        return text;
    }

    /** The {@code data:} payloads, in order, with the SSE framing stripped. */
    public static List<String> dataLines(String sseText) {
        List<String> out = new ArrayList<>();
        for (String line : sseText.split("\\R")) {
            if (line.startsWith("data:")) {
                out.add(line.substring(5).trim());
            }
        }
        return out;
    }

    /**
     * The stereotype is REQUIRED - {@code standaloneSetup} does not detect a mapped method
     * without one - which is why this whole class lives in {@code dev.pointsman.testkit} rather
     * than beside the code it tests. Component scanning starts at {@code dev.pointsman.gateway}
     * and reaches test classes on the classpath, so a {@code @RestController} under that package
     * is picked up by every {@code @SpringBootTest} context in the estate. Measured, not feared:
     * 29 context load failures across the streaming and accounting suites the moment this fixture
     * first appeared there.
     */
    @RestController
    static class Holder {
        private final SseEmitter emitter;

        Holder(SseEmitter emitter) {
            this.emitter = emitter;
        }

        @GetMapping("/sse-capture")
        SseEmitter stream() {
            return emitter;
        }
    }
}
