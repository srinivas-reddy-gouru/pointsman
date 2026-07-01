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
 * organizations, issuing and revoking {@link io.illg.gateway.identity.ApiKey API keys}, and managing
 * other accounts. Maps to the {@code admin_accounts} table (renamed from the legacy {@code users}
 * table, which the new limit-bearing {@code io.illg.gateway.identity.User} entity now owns).
 *
 * <p>Deliberately separate from an API key, which authenticates <em>data-plane</em> traffic
 * ({@code /v1/**} LLM calls). The two are different trust domains with different credential shapes:
 * <ul>
 *   <li><b>AdminAccount</b> — a username + a <em>human-chosen</em> password, hashed with <b>bcrypt</b>
 *       (deliberately slow, salted) because passwords are low-entropy.</li>
 *   <li><b>ApiKey</b> — a long, <em>high-entropy random</em> token, hashed with a single fast SHA-256;
 *       bcrypt's slowness buys nothing against a 128-bit-random secret and would tax the hot path.</li>
 * </ul>
 *
 * <h2>Roles and scope</h2>
 * <ul>
 *   <li>{@link Role#ADMIN} — global account; {@code tenantId} is {@code null}. Manages everything.</li>
 *   <li>{@link Role#TENANT_ADMIN} — scoped to one org; {@code tenantId} identifies it.</li>
 *   <li>{@link Role#VIEWER} — read-only within their org; {@code tenantId} identifies it.</li>
 * </ul>
 *
 * <p>Note: the {@code tenant_id} column / {@link #getTenantId()} accessor are renamed to {@code org_id}
 * at the Tenant→Organization cutover; kept as {@code tenantId} this slice to avoid cascading the
 * {@code @PreAuthorize} SpEL ({@code authentication.principal.tenantId}) prematurely.
 */
@Entity
@Table(name = "admin_accounts")
public class AdminAccount {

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
     * For {@link Role#TENANT_ADMIN} and {@link Role#VIEWER}: the org this account is scoped to.
     * {@code null} for {@link Role#ADMIN} (global access).
     */
    @Column(name = "tenant_id")
    private UUID tenantId;

    /** A disabled account exists but cannot authenticate (soft-deactivation without deletion). */
    @Column(nullable = false)
    private boolean enabled;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /** JPA-only no-arg constructor. */
    protected AdminAccount() {
    }

    /** Creates a global account (ADMIN role; no org scope). */
    public AdminAccount(String username, String passwordHash, Role role) {
        this(username, passwordHash, role, null);
    }

    /** Creates an org-scoped account (TENANT_ADMIN or VIEWER). Pass {@code null} tenantId for ADMIN. */
    public AdminAccount(String username, String passwordHash, Role role, UUID tenantId) {
        this.username = username;
        this.passwordHash = passwordHash;
        this.role = role;
        this.tenantId = tenantId;
        this.enabled = true;
        this.createdAt = Instant.now();
    }

    public UUID getId() { return id; }
    public String getUsername() { return username; }
    public String getPasswordHash() { return passwordHash; }
    public void setPasswordHash(String passwordHash) { this.passwordHash = passwordHash; }
    public Role getRole() { return role; }
    public void setRole(Role role) { this.role = role; }
    public UUID getTenantId() { return tenantId; }
    public void setTenantId(UUID tenantId) { this.tenantId = tenantId; }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public Instant getCreatedAt() { return createdAt; }
}
