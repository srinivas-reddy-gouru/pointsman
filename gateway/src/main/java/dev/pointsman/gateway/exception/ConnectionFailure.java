package dev.pointsman.gateway.exception;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;

/**
 * A failure in the CONNECT phase, proven by a typed transport exception: the request never left the gateway, so
 * nothing reached the provider and nothing could have been generated or billed.
 *
 * <p>Typed evidence only (review of revision 4, 14 September 2026). A message that merely reads like a connection
 * failure is not proof that nothing was sent, so it never counts here. The exception mapper still reads messages to
 * choose its 503 classification; that is a best-effort label, not a delivery fact. Netty's
 * {@code AbstractChannel$AnnotatedConnectException} extends {@link ConnectException}, so the streaming client's
 * refused connection is covered as well as the JDK client's.
 *
 * <p>Two readers: the router's sync retry repeats only these (decided 2026-09-14), and a send failing this way is
 * recorded {@code NOT_SENT}, carrying no billable exposure, live or in recovery.
 */
public final class ConnectionFailure {

    private ConnectionFailure() {
    }

    /** Whether {@code failure}'s cause chain holds a typed connect-phase failure. */
    public static boolean nothingWasSent(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof ConnectException || t instanceof UnknownHostException || t instanceof NoRouteToHostException
                    || t instanceof dev.pointsman.gateway.routing.SingleAttemptDispatch.NotDispatchedException) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }
}
