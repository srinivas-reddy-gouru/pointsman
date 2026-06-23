package io.illg.gateway.tenancy;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Control-plane operations behind the {@code /admin/**} API: provisioning tenants, issuing and
 * revoking virtual keys, and managing admin accounts. Holds all the transactional boundaries and
 * the invariants the REST layer must not bypass (tenant-must-exist, username-must-be-unique), and
 * is the single place a raw virtual key is ever produced.
 */
@Service
public class AdminService {

    private final TenantRepository tenants;
    private final VirtualKeyRepository keys;
    private final AdminUserRepository users;
    private final VirtualKeyFactory keyFactory;
    private final PasswordEncoder passwordEncoder;
    private final VirtualKeyAuthenticator authenticator;

    public AdminService(TenantRepository tenants, VirtualKeyRepository keys, AdminUserRepository users,
                        VirtualKeyFactory keyFactory, PasswordEncoder passwordEncoder,
                        VirtualKeyAuthenticator authenticator) {
        this.tenants = tenants;
        this.keys = keys;
        this.users = users;
        this.keyFactory = keyFactory;
        this.passwordEncoder = passwordEncoder;
        this.authenticator = authenticator;
    }

    /** Per-key scope supplied at issuance. Any field may be {@code null} (= "no limit"/default). */
    public record KeySpec(String label, List<String> allowedModels, BigDecimal budgetUsd,
                          BudgetReset budgetReset, Integer rateLimitRpm, Integer rateLimitTpm,
                          Instant expiresAt) {
    }

    /** The result of issuing a key: the persisted row plus the raw secret, returned to the caller once. */
    public record IssuedKey(VirtualKey key, String rawKey) {
    }

    // ── Tenants ─────────────────────────────────────────────────────────────────

    @Transactional
    public Tenant createTenant(String name, BigDecimal monthlyBudgetUsd) {
        return tenants.save(new Tenant(name, monthlyBudgetUsd));
    }

    @Transactional(readOnly = true)
    public List<Tenant> listTenants() {
        return tenants.findAll();
    }

    // ── Virtual keys ──────────────────────────────────────────────────────────────

    @Transactional
    public IssuedKey issueKey(UUID tenantId, KeySpec spec) {
        Tenant tenant = tenants.findById(tenantId)
                .orElseThrow(() -> AdminException.notFound("No tenant with id " + tenantId));

        VirtualKeyFactory.GeneratedKey generated = keyFactory.newKey();
        VirtualKey key = new VirtualKey(tenant.getId(), generated.keyHash(), generated.keyPrefix(), spec.label());
        key.setAllowedModels(spec.allowedModels());
        key.setBudgetUsd(spec.budgetUsd());
        key.setBudgetReset(spec.budgetReset());          // null → defaults to MONTHLY in the setter
        key.setRateLimitRpm(spec.rateLimitRpm());
        key.setRateLimitTpm(spec.rateLimitTpm());
        key.setExpiresAt(spec.expiresAt());
        keys.save(key);

        return new IssuedKey(key, generated.rawKey());
    }

    @Transactional(readOnly = true)
    public List<VirtualKey> listKeys(UUID tenantId) {
        if (!tenants.existsById(tenantId)) {
            throw AdminException.notFound("No tenant with id " + tenantId);
        }
        return keys.findByTenantId(tenantId);
    }

    @Transactional
    public void revokeKey(UUID keyId) {
        VirtualKey key = keys.findById(keyId)
                .orElseThrow(() -> AdminException.notFound("No virtual key with id " + keyId));
        key.setRevoked(true);
        keys.save(key);
        // Drop the key from the auth cache so the revocation is effective immediately, rather than
        // lingering until the 30s lookup-cache TTL expires.
        authenticator.evict(key.getKeyHash());
    }

    // ── Admin accounts ──────────────────────────────────────────────────────────

    @Transactional
    public AdminUser createUser(String username, String rawPassword, Role role) {
        if (users.existsByUsername(username)) {
            throw AdminException.conflict("An account named '" + username + "' already exists");
        }
        return users.save(new AdminUser(
                username,
                passwordEncoder.encode(rawPassword),
                role == null ? Role.ADMIN : role));
    }

    @Transactional(readOnly = true)
    public List<AdminUser> listUsers() {
        return users.findAll();
    }

    /**
     * Updates mutable account fields. A {@code null} argument leaves that field unchanged, so this
     * serves both "enable/disable" and "reset password" without separate endpoints.
     */
    @Transactional
    public AdminUser updateUser(UUID userId, Boolean enabled, String newRawPassword) {
        AdminUser account = users.findById(userId)
                .orElseThrow(() -> AdminException.notFound("No account with id " + userId));
        if (enabled != null) {
            account.setEnabled(enabled);
        }
        if (newRawPassword != null && !newRawPassword.isBlank()) {
            account.setPasswordHash(passwordEncoder.encode(newRawPassword));
        }
        return users.save(account);
    }
}
