package dev.pointsman.gateway.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpResponse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * SYNC-path {@code reasoning_content} capture. Spring AI 1.1.0 attaches reasoning to generation
 * metadata on the STREAMING path only (the attach lives in {@code lambda$internalStream$5};
 * verified in the 1.1.0 bytecode — sync {@code buildGeneration} lacks it), so for sync responses
 * the wire is the only place the value exists. The cache-owned RestClient runs this interceptor
 * when the row has the {@code reasoningField} quirk: it buffers the response, lifts
 * {@code choices[0].message.reasoning_content}, and hands it to the adapter through a ThreadLocal.
 *
 * <p><b>Thread contract:</b> the blocking RestClient executes interceptors ON the calling thread —
 * the request's virtual thread — so the ThreadLocal set here is read by the same thread in
 * {@code OpenAiCompatibleProvider.complete()} and cleared in its finally. Virtual threads are
 * per-request and die after it, so a missed clear cannot cross requests.
 */
final class ReasoningWireCapture {

    private static final ThreadLocal<String> CAPTURED = new ThreadLocal<>();

    private ReasoningWireCapture() { }

    /** Reads and clears the capture for this thread (null when the provider sent no reasoning). */
    static String take() {
        String value = CAPTURED.get();
        CAPTURED.remove();
        return value;
    }

    static void clear() {
        CAPTURED.remove();
    }

    /**
     * Buffers a successful JSON response, stashes its reasoning (if any), and returns a replayable
     * response so Spring AI's own deserialization proceeds untouched. Non-2xx responses pass
     * through unbuffered — error handling must see the original.
     */
    static ClientHttpResponse capture(ClientHttpResponse response, ObjectMapper mapper) throws IOException {
        if (!response.getStatusCode().is2xxSuccessful()) {
            return response;
        }
        byte[] body = response.getBody().readAllBytes();
        try {
            JsonNode reasoning = mapper.readTree(body).at("/choices/0/message/reasoning_content");
            if (reasoning.isTextual() && !reasoning.asText().isEmpty()) {
                CAPTURED.set(reasoning.asText());
            }
        } catch (Exception notJson) {
            // Not a chat completion body — nothing to capture; forward unchanged.
        }
        return new BufferedResponse(response, body);
    }

    /** The original response with its body replayable from the buffered bytes. */
    private record BufferedResponse(ClientHttpResponse original, byte[] body) implements ClientHttpResponse {
        @Override public HttpStatusCode getStatusCode() throws IOException { return original.getStatusCode(); }
        @Override public String getStatusText() throws IOException { return original.getStatusText(); }
        @Override public HttpHeaders getHeaders() { return original.getHeaders(); }
        @Override public InputStream getBody() { return new ByteArrayInputStream(body); }
        @Override public void close() { original.close(); }
    }
}
