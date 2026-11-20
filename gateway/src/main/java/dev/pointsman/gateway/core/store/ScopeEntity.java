package dev.pointsman.gateway.core.store;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * One row of the scope tree (V24). Mirrors the table; carries no JPA associations (the house
 * convention - parent is a UUID column, never a mapped relation), and maps to the domain's
 * {@code ScopeRef} through {@link CoreStore} explicitly.
 */
@Entity
@Table(name = "scopes")
public class ScopeEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "parent_id")
    private UUID parentId;

    @Column(name = "kind", nullable = false)
    private String kind;

    @Column(name = "name", nullable = false)
    private String name;

    @Column(name = "slug", nullable = false)
    private String slug;

    @Column(name = "path", nullable = false)
    private String path;

    @Column(name = "depth", nullable = false)
    private int depth;

    @Column(name = "status", nullable = false)
    private String status;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "created_by")
    private UUID createdBy;

    protected ScopeEntity() {
    }

    ScopeEntity(UUID id, UUID parentId, String kind, String name, String slug,
                String path, int depth, String status, Instant createdAt, UUID createdBy) {
        this.id = id;
        this.parentId = parentId;
        this.kind = kind;
        this.name = name;
        this.slug = slug;
        this.path = path;
        this.depth = depth;
        this.status = status;
        this.createdAt = createdAt;
        this.createdBy = createdBy;
    }

    public UUID getId() { return id; }
    public UUID getParentId() { return parentId; }
    public String getKind() { return kind; }
    public String getName() { return name; }
    public String getSlug() { return slug; }
    public String getPath() { return path; }
    public int getDepth() { return depth; }
    public String getStatus() { return status; }
    public Instant getCreatedAt() { return createdAt; }
    public UUID getCreatedBy() { return createdBy; }
}
