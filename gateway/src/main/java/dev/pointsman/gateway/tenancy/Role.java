package dev.pointsman.gateway.tenancy;

/**
 * Control-plane authorisation role for a {@link User}.
 *
 * <ul>
 *   <li>{@link #ADMIN} — global; can manage everything: tenants, all keys, all users.</li>
 *   <li>{@link #TENANT_ADMIN} — scoped to one tenant; can issue / revoke their own tenant's keys
 *       and invite VIEWERs. Cannot touch other tenants.</li>
 *   <li>{@link #VIEWER} — read-only within their tenant: dashboards, usage, key prefixes, budget.</li>
 * </ul>
 *
 * <p>Stored as a string enum column so adding future roles is an additive DB change.
 */
public enum Role {
    /** Full control-plane access — global (tenant_id = null). */
    ADMIN,
    /** Tenant-scoped management: issue/rotate/revoke own keys, invite VIEWERs. */
    TENANT_ADMIN,
    /** Tenant-scoped read-only: usage, budget, key prefixes. */
    VIEWER
}
