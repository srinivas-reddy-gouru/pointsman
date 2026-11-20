package dev.pointsman.gateway.core.store;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/** One principal row (V24). No associations; maps to {@code PrincipalRef} via {@link CoreStore}. */
@Entity
@Table(name = "principals")
public class PrincipalEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "kind", nullable = false)
    private String kind;

    @Column(name = "tenant_id")
    private UUID tenantId;

    @Column(name = "display_name", nullable = false)
    private String displayName;

    @Column(name = "email")
    private String email;

    @Column(name = "status", nullable = false)
    private String status;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected PrincipalEntity() {
    }

    PrincipalEntity(UUID id, String kind, UUID tenantId, String displayName,
                    String email, String status, Instant createdAt) {
        this.id = id;
        this.kind = kind;
        this.tenantId = tenantId;
        this.displayName = displayName;
        this.email = email;
        this.status = status;
        this.createdAt = createdAt;
    }

    public UUID getId() { return id; }
    public String getKind() { return kind; }
    public UUID getTenantId() { return tenantId; }
    public String getDisplayName() { return displayName; }
    public String getEmail() { return email; }
    public String getStatus() { return status; }
    public Instant getCreatedAt() { return createdAt; }
}
