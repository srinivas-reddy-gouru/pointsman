package dev.pointsman.gateway.identity;

/**
 * Lifecycle state of an {@link ApiKey}. {@code SUSPENDED} is a reversible administrative hold (may return
 * to {@code ACTIVE}); {@code REVOKED} is a terminal soft flag (the row is retained so usage history and
 * audit references stay intact, and it can never be reactivated); {@code EXPIRED} is derived from
 * {@code expires_at} but may also be set explicitly. Only {@code ACTIVE} keys authenticate.
 */
public enum KeyStatus {
    ACTIVE,
    SUSPENDED,
    REVOKED,
    EXPIRED
}
