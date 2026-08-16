package dev.pointsman.gateway.tenancy;

/**
 * Workspace-level authorisation role — the second level of the two-level model. Granted to a
 * human ({@link AdminAccount}) inside ONE workspace via {@link WorkspaceMembership}; it augments
 * (never replaces) the account's org-level {@link Role}.
 *
 * <ul>
 *   <li>{@link #WORKSPACE_ADMIN} — manages access <em>within their workspace</em>: invite/remove
 *       members, create keys, configure the workspace. Cannot see or touch other workspaces or
 *       org settings.</li>
 *   <li>{@link #MEMBER} — <em>uses</em> the workspace: create keys, view its logs. Cannot manage
 *       who else is in it (the documented workspace-leak vector — plain members never invite).</li>
 * </ul>
 *
 * <p>Stored as a string enum column so adding future roles is an additive DB change (same
 * convention as {@link Role}).
 */
public enum WorkspaceRole {
    /** Manages one workspace's members, keys, and config — scoped to that workspace only. */
    WORKSPACE_ADMIN,
    /** Uses one workspace: create keys, view logs. Never manages members. */
    MEMBER
}
