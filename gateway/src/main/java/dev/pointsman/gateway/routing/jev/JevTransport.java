package dev.pointsman.gateway.routing.jev;

/** Injectable boundary for deterministic dependency-fault tests; no provider call in a unit test. */
public interface JevTransport extends AutoCloseable {
    record Reply(int status, byte[] body) { }
    Reply exchange(byte[] request) throws Exception;
    @Override default void close() { }
}
