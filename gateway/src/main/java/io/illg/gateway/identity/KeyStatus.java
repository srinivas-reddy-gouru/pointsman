package io.illg.gateway.identity;

/**
 * Lifecycle state of an {@link ApiKey}. {@code REVOKED} is a soft flag (the row is retained so usage
 * history and audit references stay intact); {@code EXPIRED} is derived from {@code expires_at} but may
 * also be set explicitly. Only {@code ACTIVE} keys authenticate.
 */
public enum KeyStatus {
    ACTIVE,
    REVOKED,
    EXPIRED
}
