package io.illg.gateway.tenancy;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * Control-plane operations behind the {@code /admin/**} API: provisioning tenants, issuing and
 * revoking virtual keys, and managing user accounts. Holds all the transactional boundaries and
 * the invariants the REST layer must not bypass (tenant-must-exist, username-must-be-unique), and
 * is the single place a raw virtual key is ever produced.
 */
@Service
public class AdminService {

    private final TenantRepository tenants;
    private final VirtualKeyRepository keys;
    private final AdminAccountRepository users;
    private final VirtualKeyFactory keyFactory;
    private final PasswordEncoder passwordEncoder;
    private final VirtualKeyAuthenticator authenticator;
    private final SpendCounter spendCounter;

    public AdminService(TenantRepository tenants, VirtualKeyRepository keys, AdminAccountRepository users,
                        VirtualKeyFactory keyFactory, PasswordEncoder passwordEncoder,
                        VirtualKeyAuthenticator authenticator, SpendCounter spendCounter) {
        this.tenants = tenants;
        this.keys = keys;
        this.users = users;
        this.keyFactory = keyFactory;
        this.passwordEncoder = passwordEncoder;
        this.authenticator = authenticator;
        this.spendCounter = spendCounter;
    }

    /** Per-key scope supplied at issuance. Any field may be {@code null} (= "no limit"/default). */
    public record KeySpec(String label, List<String> allowedModels, BigDecimal budgetUsd,
                          BudgetReset budgetReset, Integer rateLimitRpm, Integer rateLimitTpm,
                          Instant expiresAt) {
    }

    /** The result of issuing a key: the persisted row plus the raw secret, returned to the caller once. */
    public record IssuedKey(VirtualKey key, String rawKey) {
    }

    /** Spend vs. budget for a tenant in the current calendar month (UTC). */
    public record UsageSummary(UUID tenantId, String tenantName,
                               BigDecimal spentUsd, BigDecimal limitUsd,
                               String period) {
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
        key.setBudgetReset(spec.budgetReset());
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
        // Drop the key from the auth cache so revocation is effective immediately.
        authenticator.evict(key.getKeyHash());
    }

    // ── User accounts ──────────────────────────────────────────────────────────

    /**
     * Creates a new control-plane account.
     *
     * @param tenantId the tenant to scope this account to; {@code null} for a global ADMIN account.
     *                 Must be non-null for {@link Role#TENANT_ADMIN} and {@link Role#VIEWER}.
     */
    @Transactional
    public AdminAccount createUser(String username, String rawPassword, Role role, UUID tenantId) {
        if (users.existsByUsername(username)) {
            throw AdminException.conflict("An account named '" + username + "' already exists");
        }
        Role effectiveRole = role == null ? Role.ADMIN : role;
        return users.save(new AdminAccount(
                username,
                passwordEncoder.encode(rawPassword),
                effectiveRole,
                tenantId));
    }

    @Transactional(readOnly = true)
    public List<AdminAccount> listUsers() {
        return users.findAll();
    }

    // ── Usage ─────────────────────────────────────────────────────────────────

    /** Current-month spend vs. budget for a tenant. */
    @Transactional(readOnly = true)
    public UsageSummary usageSummary(UUID tenantId) {
        Tenant tenant = tenants.findById(tenantId)
                .orElseThrow(() -> AdminException.notFound("No tenant with id " + tenantId));
        Instant windowStart = YearMonth.now(ZoneOffset.UTC).atDay(1)
                .atStartOfDay().toInstant(ZoneOffset.UTC);
        BigDecimal spent = spendCounter.spent(SpendScope.tenant(tenantId, windowStart));
        String period = YearMonth.now(ZoneOffset.UTC).toString();   // e.g. "2026-06"
        return new UsageSummary(tenantId, tenant.getName(), spent, tenant.getMonthlyBudgetUsd(), period);
    }

    /**
     * Updates mutable account fields. A {@code null} argument leaves that field unchanged, so this
     * serves both "enable/disable" and "reset password" without separate endpoints.
     */
    @Transactional
    public AdminAccount updateUser(UUID userId, Boolean enabled, String newRawPassword) {
        AdminAccount account = users.findById(userId)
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
