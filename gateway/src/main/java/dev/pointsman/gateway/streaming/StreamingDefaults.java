package dev.pointsman.gateway.streaming;

/** The one place the shipped SSE timeout is written down, so the controller's live emitter and
 *  the cache replayer's emitter cannot restate it differently. */
public final class StreamingDefaults {
    /** Default {@code pointsman.streaming.sse-timeout-ms}: 5 minutes. */
    public static final long SSE_TIMEOUT_MS = 5 * 60 * 1_000L;

    private StreamingDefaults() { }
}
