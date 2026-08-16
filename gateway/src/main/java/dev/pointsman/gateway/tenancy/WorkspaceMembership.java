package dev.pointsman.gateway.tenancy;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;
import java.util.UUID;

/**
 * A workspace-level role grant: this human ({@code account_id} → {@code admin_accounts} — the
 * control-plane "user" who logs in, NOT the identity {@code users} table) holds
 * {@link WorkspaceRole} inside this workspace ({@code workspace_id} → {@code apps}).
 *
 * <p>Both FKs are plain UUID columns, not JPA associations — the same denormalised style
 * {@link dev.pointsman.gateway.identity.App} uses for {@code org_id}, so scope checks resolve by id
 * without lazy-loading entity graphs. One row per (account, workspace) pair, enforced by the
 * unique constraint (schema-of-record: {@code V13__workspace_memberships.sql}).
 */
@Entity
@Table(name = "workspace_memberships",
        uniqueConstraints = @UniqueConstraint(columnNames = {"account_id", "workspace_id"}))
@EntityListeners(CoreDualWriteListener.class)   // CORE-3a: dual-write into the tenancy core
public class WorkspaceMembership {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(name = "account_id", nullable = false)
    private UUID accountId;

    @Column(name = "workspace_id", nullable = false)
    private UUID workspaceId;

    @Enumerated(EnumType.STRING)
    @Column(name = "workspace_role", nullable = false)
    private WorkspaceRole workspaceRole;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected WorkspaceMembership() {
    }

    public WorkspaceMembership(UUID accountId, UUID workspaceId, WorkspaceRole workspaceRole) {
        this.accountId = accountId;
        this.workspaceId = workspaceId;
        this.workspaceRole = workspaceRole;
        this.createdAt = Instant.now();
    }

    public UUID getId() { return id; }
    public UUID getAccountId() { return accountId; }
    public UUID getWorkspaceId() { return workspaceId; }
    public WorkspaceRole getWorkspaceRole() { return workspaceRole; }
    public void setWorkspaceRole(WorkspaceRole workspaceRole) { this.workspaceRole = workspaceRole; }
    public Instant getCreatedAt() { return createdAt; }
}
