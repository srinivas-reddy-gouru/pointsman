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
 *   <li><b>AdminUser</b> — a username + a <em>human-chosen</em> password. Because passwords are
 *       low-entropy, they are hashed with <b>bcrypt</b> (deliberately slow, salted) so an offline
 *       crack of a stolen hash is expensive.</li>
 *   <li><b>VirtualKey</b> — a long, <em>high-entropy random</em> token. Those are hashed with a
 *       single fast SHA-256 (see {@link VirtualKey}); bcrypt's slowness buys nothing against a
 *       128-bit-random secret and would only tax the request hot path.</li>
 * </ul>
 *
 * <p>Maps to the {@code users} table. Named {@code AdminUser} to avoid confusion with Spring
 * Security's {@code org.springframework.security.core.userdetails.User}, which the
 * {@code UserDetailsService} (Week&nbsp;4 step&nbsp;2) adapts this entity into.
 */
@Entity
@Table(name = "users")
public class AdminUser {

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

    /** A disabled account exists but cannot authenticate (soft-deactivation without deletion). */
    @Column(nullable = false)
    private boolean enabled;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /** JPA-only no-arg constructor. */
    protected AdminUser() {
    }

    public AdminUser(String username, String passwordHash, Role role) {
        this.username = username;
        this.passwordHash = passwordHash;
        this.role = role;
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
