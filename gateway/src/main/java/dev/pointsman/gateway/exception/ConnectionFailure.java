package dev.pointsman.gateway.exception;

import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;

/**
 * A failure in the CONNECT phase: the request never left the gateway, so nothing reached the provider and nothing
 * could have been generated or billed.
 *
 * <p>One definition, two readers. The exception mapper turns these into {@link ProviderUnavailableException}, and
 * the router's sync retry repeats ONLY these (decided 2026-09-14). A timeout or a reset after the request was sent
 * is never repeated on the same provider, because the first send may already have generated; the fallback ladder
 * takes it instead.
 */
public final class ConnectionFailure {

    private ConnectionFailure() {
    }

    /** Whether {@code failure}'s cause chain shows a connect-phase failure. */
    public static boolean nothingWasSent(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof ConnectException || t instanceof UnknownHostException) {
                return true;
            }
            if (t instanceof IOException io && io.getMessage() != null
                    && (io.getMessage().contains("Connection refused")
                        || io.getMessage().contains("Network is unreachable")
                        || io.getMessage().contains("No route to host"))) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }
}
