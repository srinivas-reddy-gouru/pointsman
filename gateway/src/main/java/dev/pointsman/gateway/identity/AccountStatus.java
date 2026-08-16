package dev.pointsman.gateway.identity;

/**
 * Lifecycle state of a limit-bearing identity entity ({@link Organization}, {@link App}, {@code User}).
 * A {@code SUSPENDED} entity exists but cannot authenticate or route — checked alongside the per-request
 * scope resolution.
 */
public enum AccountStatus {
    ACTIVE,
    SUSPENDED
}
