package dev.pointsman.gateway.core.store;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * One grant row (V24; table named "grants" because the singular GRANT is a reserved word).
 * Revocation lives here as a timestamp; the domain {@code Grant} record deliberately does not
 * carry it - a revoked grant is filtered at load and never reaches the decision.
 */
@Entity
@Table(name = "grants")
public class GrantEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "principal_id", nullable = false)
    private UUID principalId;

    @Column(name = "scope_id", nullable = false)
    private UUID scopeId;

    @Column(name = "role", nullable = false)
    private String role;

    @Column(name = "source", nullable = false)
    private String source;

    @Column(name = "expires_at")
    private Instant expiresAt;

    @Column(name = "granted_by")
    private UUID grantedBy;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    protected GrantEntity() {
    }

    GrantEntity(UUID id, UUID principalId, UUID scopeId, String role, String source,
                Instant expiresAt, UUID grantedBy, Instant createdAt, Instant revokedAt) {
        this.id = id;
        this.principalId = principalId;
        this.scopeId = scopeId;
        this.role = role;
        this.source = source;
        this.expiresAt = expiresAt;
        this.grantedBy = grantedBy;
        this.createdAt = createdAt;
        this.revokedAt = revokedAt;
    }

    void revoke(Instant at) {
        this.revokedAt = at;
    }

    public UUID getId() { return id; }
    public UUID getPrincipalId() { return principalId; }
    public UUID getScopeId() { return scopeId; }
    public String getRole() { return role; }
    public String getSource() { return source; }
    public Instant getExpiresAt() { return expiresAt; }
    public UUID getGrantedBy() { return grantedBy; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getRevokedAt() { return revokedAt; }
}
