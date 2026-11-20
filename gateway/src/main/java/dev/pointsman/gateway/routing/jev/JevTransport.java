package dev.pointsman.gateway.routing.jev;

/**
 * Injectable boundary for deterministic dependency-fault tests; no provider call in a unit test.
 *
 * <p>{@code throws Exception} is deliberate: the classifier normalises whatever arrives through
 * {@link JevFailures}, so a fake may throw the raw {@link java.util.concurrent.TimeoutException}
 * or {@link InterruptedException} a real client would surface, and the production transport
 * throws the already-typed {@link JevTransportException}. Interruption must propagate as
 * {@link InterruptedException}, never be swallowed.
 */
public interface JevTransport extends AutoCloseable {
    record Reply(int status, byte[] body) { }
    Reply exchange(byte[] request) throws Exception;
    @Override default void close() { }
}
