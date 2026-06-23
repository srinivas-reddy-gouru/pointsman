package io.illg.gateway.tenancy;

/**
 * Control-plane authorisation role for an {@link AdminUser}.
 *
 * <p>v0.1 ships a single role — {@link #ADMIN} — which grants full control-plane access
 * (create tenants, issue/revoke virtual keys, manage users). The column exists as an enum,
 * rather than a boolean, so finer-grained roles (e.g. a read-only {@code VIEWER} for the
 * dashboard) are an additive change in a later milestone, with no schema migration of the
 * authentication path.
 */
public enum Role {
    /** Full control-plane access. The only role in v0.1. */
    ADMIN
}
