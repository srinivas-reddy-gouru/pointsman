package dev.pointsman.gateway.api;

import java.io.IOException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Translate the emitter's closed-client state at the write boundary only. */
final class SseEmitterWrites {
    private SseEmitterWrites() {}

    static void send(SseEmitter emitter, SseEmitter.SseEventBuilder event) throws IOException {
        try {
            emitter.send(event);
        } catch (IllegalStateException closed) {
            // Spring's ResponseBodyEmitter may have received the container error before
            // this callback writes. Do not turn unrelated programming errors into disconnects.
            String message = closed.getMessage();
            if (message == null || !message.startsWith("ResponseBodyEmitter has already completed")) throw closed;
            throw new IOException("SSE emitter already completed", closed);
        }
    }
}
