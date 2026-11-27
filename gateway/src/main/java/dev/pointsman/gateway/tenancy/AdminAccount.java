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

import java.time.Instant;
import java.util.UUID;

/**
 * A <b>control-plane account</b>: a human (or CI principal) who administers the gateway — creating
 * organizations, issuing and revoking {@link dev.pointsman.gateway.identity.ApiKey API keys}, and managing
 * other accounts. Maps to the {@code admin_accounts} table (renamed from the legacy {@code users}
 * table, which the new limit-bearing {@code dev.pointsman.gateway.identity.User} entity now owns).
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
 *   <li>{@link Role#ADMIN} — global account; {@code orgId} is {@code null}. Manages everything.</li>
 *   <li>{@link Role#TENANT_ADMIN} — scoped to one org; {@code orgId} identifies it.</li>
 *   <li>{@link Role#VIEWER} — read-only within their org; {@code orgId} identifies it.</li>
 * </ul>
 */
@Entity
@Table(name = "admin_accounts")
@EntityListeners(CoreDualWriteListener.class)   // CORE-3a: dual-write into the tenancy core
public class AdminAccount {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    @jakarta.persistence.Version
    @Column(name = "session_version", nullable = false)
    private long sessionVersion;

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
    @Column(name = "org_id")
    private UUID orgId;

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

    /** Creates an org-scoped account (TENANT_ADMIN or VIEWER). Pass {@code null} orgId for ADMIN. */
    public AdminAccount(String username, String passwordHash, Role role, UUID orgId) {
        this.username = username;
        this.passwordHash = passwordHash;
        this.role = role;
        this.orgId = orgId;
        this.enabled = true;
        this.createdAt = Instant.now();
    }

    public long getSessionVersion() { return sessionVersion; }
    public UUID getId() { return id; }
    public String getUsername() { return username; }
    public String getPasswordHash() { return passwordHash; }
    public void setPasswordHash(String passwordHash) { this.passwordHash = passwordHash; }
    public Role getRole() { return role; }
    public void setRole(Role role) { this.role = role; }
    public UUID getOrgId() { return orgId; }
    public void setOrgId(UUID orgId) { this.orgId = orgId; }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public Instant getCreatedAt() { return createdAt; }
}
