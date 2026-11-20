package dev.pointsman.gateway.routing.jev;

import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/**
 * Normalises a failure into one {@link JevReason}, unwrapping the asynchronous envelopes first.
 *
 * <p>Why this exists: {@code future.get(timeout)} raises {@link TimeoutException} directly, but
 * the HTTP client's own deadline arrives as an {@link ExecutionException} WRAPPING an
 * {@link HttpTimeoutException} - and with a 250 ms connect timeout under a 750 ms exchange
 * deadline the client's timeout always wins the race, so before this class every real timeout
 * was reported as a generic invalid response and the {@code timeout} label was reachable only
 * from a mocked transport. Interruption is preserved as its own reason so the caller can keep the
 * thread's flag; the cause is never retained or logged.
 */
final class JevFailures {

    private JevFailures() { }

    static JevReason classify(Throwable failure) {
        Throwable cause = failure;
        for (int depth = 0; depth < 8 && cause != null
                && (cause instanceof ExecutionException || cause instanceof CompletionException)
                && cause.getCause() != null; depth++) {
            cause = cause.getCause();
        }
        if (cause instanceof JevTransportException typed) return typed.reason();
        if (cause instanceof InterruptedException) return JevReason.INTERRUPTED;
        if (cause instanceof HttpConnectTimeoutException || cause instanceof ConnectException) {
            return JevReason.CONNECT_FAILED;
        }
        if (cause instanceof HttpTimeoutException || cause instanceof TimeoutException) return JevReason.TIMEOUT;
        return JevReason.TRANSPORT_FAILED;
    }
}
