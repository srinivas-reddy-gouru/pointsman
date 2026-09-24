package dev.pointsman.gateway.routing.jev;

/**
 * A transport failure already classified into the closed vocabulary. Carries NO cause on purpose:
 * an HTTP client's cause chain can name the endpoint host, and the one thing every Jev failure
 * path promises is that nothing about the exchange is logged. The reason is the whole diagnosis.
 */
public final class JevTransportException extends Exception {

    private final JevReason reason;

    public JevTransportException(JevReason reason) {
        super(reason.label(), null, false, false);
        if (reason.category() != JevReason.Category.FAILED) {
            throw new IllegalArgumentException("a transport exception carries a FAILED reason, not " + reason);
        }
        this.reason = reason;
    }

    public JevReason reason() { return reason; }
}
