package dev.pointsman.gateway.guardrail;

/**
 * GR-4 — the outbound seam every external check calls through. An interface for the same reason
 * {@code ValidUrlsRule.HostResolver} is one (the LinTS-RNG / RpmBurn-clock / DNS lineage): the pins
 * drive a deterministic fake, and the estate performs no real outbound HTTP except where a test
 * deliberately stands up a WireMock endpoint through the REAL transport.
 *
 * <p>Contract: POST {@code jsonBody} to {@code url}; the optional auth header is attached when both
 * name and value are non-blank. Returns the response body on 2xx. THROWS on timeout, connect
 * failure, or non-2xx — and every throwable's message must be CLASS-NAME-SAFE: never the response
 * body, never the credential (external bodies can carry anything, including reflected secrets —
 * the KI-1 exhaustion-logging lesson). {@code timeoutMs} bounds connect AND read at the socket
 * level, so cancellation is real and the caller's wall time is bounded including the throw path.
 */
public interface ExternalCallTransport {

    String post(String url, String authHeaderName, String authHeaderValue, String jsonBody, int timeoutMs);
}
