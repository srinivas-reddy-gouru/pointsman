package io.illg.gateway.tenancy;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * A <b>control-plane account</b>: a human (or CI principal) who administers the gateway — creating
 * tenants, issuing and revoking {@link VirtualKey virtual keys}, and managing other users.
 *
 * <p>This is deliberately separate from a {@link VirtualKey}, which authenticates <em>data-plane</em>
 * traffic ({@code /v1/**} LLM calls). The two are different trust domains with different credential
 * shapes:
 * <ul>
 *   <li><b>User</b> — a username + a <em>human-chosen</em> password. Because passwords are
 *       low-entropy, they are hashed with <b>bcrypt</b> (deliberately slow, salted) so an offline
 *       crack of a stolen hash is expensive.</li>
 *   <li><b>VirtualKey</b> — a long, <em>high-entropy random</em> token. Those are hashed with a
 *       single fast SHA-256 (see {@link VirtualKey}); bcrypt's slowness buys nothing against a
 *       128-bit-random secret and would only tax the request hot path.</li>
 * </ul>
 *
 * <h2>Roles and tenant scoping</h2>
 * <ul>
 *   <li>{@link Role#ADMIN} — global account; {@code tenantId} is {@code null}. Can manage all tenants.</li>
 *   <li>{@link Role#TENANT_ADMIN} — scoped to one tenant; {@code tenantId} identifies their tenant.</li>
 *   <li>{@link Role#VIEWER} — read-only within their tenant; {@code tenantId} identifies their tenant.</li>
 * </ul>
 *
 * <p>Maps to the {@code users} table.
 */
@Entity
@Table(name = "users")
public class User {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    /** Login name. Unique across all accounts. */
    @Column(nullable = false, unique = true)
    private String username;

    /** Bcrypt hash of the password. The raw password is never stored. */
    @Column(name = "password_hash", nullable = false)
    private String passwordHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Role role;

    /**
     * For {@link Role#TENANT_ADMIN} and {@link Role#VIEWER}: the tenant this account is scoped to.
     * {@code null} for {@link Role#ADMIN} (global access — not scoped to any tenant).
     */
    @Column(name = "tenant_id")
    private UUID tenantId;

    /** A disabled account exists but cannot authenticate (soft-deactivation without deletion). */
    @Column(nullable = false)
    private boolean enabled;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /** JPA-only no-arg constructor. */
    protected User() {
    }

    /** Creates a global account (ADMIN role; no tenant scope). */
    public User(String username, String passwordHash, Role role) {
        this(username, passwordHash, role, null);
    }

    /** Creates a tenant-scoped account (TENANT_ADMIN or VIEWER). Pass {@code null} tenantId for ADMIN. */
    public User(String username, String passwordHash, Role role, UUID tenantId) {
        this.username = username;
        this.passwordHash = passwordHash;
        this.role = role;
        this.tenantId = tenantId;
        this.enabled = true;
        this.createdAt = Instant.now();
    }

    public UUID getId() {
        return id;
    }

    public String getUsername() {
        return username;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    /** Replaces the stored hash — used by an admin password reset. Pass an already-encoded value. */
    public void setPasswordHash(String passwordHash) {
        this.passwordHash = passwordHash;
    }

    public Role getRole() {
        return role;
    }

    public void setRole(Role role) {
        this.role = role;
    }

    /**
     * The tenant this account is scoped to. {@code null} for global {@link Role#ADMIN} accounts.
     * Used by {@link GatewayUserPrincipal} to expose {@code tenantId} into Spring Security's
     * {@code @PreAuthorize} SpEL — {@code authentication.principal.tenantId}.
     */
    public UUID getTenantId() {
        return tenantId;
    }

    public void setTenantId(UUID tenantId) {
        this.tenantId = tenantId;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
