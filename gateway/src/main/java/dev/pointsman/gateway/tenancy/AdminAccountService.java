package dev.pointsman.gateway.tenancy;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Control-plane <b>account</b> management behind {@code /admin/users}: creating, listing, and updating
 * the {@link AdminAccount} logins that operate the gateway. Extracted verbatim from the legacy
 * {@code AdminService} at the cutover — accounts are orthogonal to the identity hierarchy (they
 * <em>administer</em> it), so they survived the Tenant/VirtualKey demolition unchanged.
 */
@Service
public class AdminAccountService {

    private final AdminAccountRepository users;
    private final PasswordEncoder passwordEncoder;
    private final AdminAuditor auditor;
    private final dev.pointsman.gateway.identity.IdentityAdminService identityAdmin;   // owner fan-out (V34 enforcement)

    public AdminAccountService(AdminAccountRepository users, PasswordEncoder passwordEncoder,
                               AdminAuditor auditor,
                               dev.pointsman.gateway.identity.IdentityAdminService identityAdmin) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.auditor = auditor;
        this.identityAdmin = identityAdmin;
    }

    /**
     * Creates a new control-plane account.
     *
     * @param orgId the org to scope this account to; {@code null} for a global ADMIN account.
     *              Must be non-null for {@link Role#TENANT_ADMIN} and {@link Role#VIEWER}.
     */
    @Transactional
    public AdminAccount createUser(String username, String rawPassword, Role role, UUID orgId) {
        if (users.existsByUsername(username)) {
            throw AdminException.conflict("An account named '" + username + "' already exists");
        }
        Role effectiveRole = role == null ? Role.ADMIN : role;
        AdminAccount saved = users.save(new AdminAccount(
                username,
                passwordEncoder.encode(rawPassword),
                effectiveRole,
                orgId));
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("username", username);
        detail.put("role", effectiveRole.name());
        if (orgId != null) {
            detail.put("org_id", orgId.toString());
        }
        auditor.record("account.create", "ADMIN_ACCOUNT", saved.getId(), detail);
        return saved;
    }

    @Transactional(readOnly = true)
    public List<AdminAccount> listUsers() {
        return users.findAll();
    }

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public org.springframework.data.domain.Page<AdminAccount> pageUsers(int page, int size, String search) {
        var request = dev.pointsman.gateway.api.admin.AdminPaging.browse(page, size, search,
                org.springframework.data.domain.Sort.by("username", "id"));
        return users.browse(search.strip().toLowerCase(java.util.Locale.ROOT), request);
    }

    /** V34 surface: usernames for a page of owner ids, ONE batched read (the O(page) rule). */
    @Transactional(readOnly = true)
    public Map<UUID, String> usernamesOf(java.util.Collection<UUID> accountIds) {
        java.util.List<UUID> distinct = accountIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        // HashMap, never Map.of(): callers look up with the row's owner id, which is NULL for
        // every non-personal key, and an immutable map throws on get(null) instead of answering it.
        java.util.Map<UUID, String> byId = new java.util.HashMap<>();
        if (!distinct.isEmpty()) {
            users.findAllById(distinct).forEach(a -> byId.put(a.getId(), a.getUsername()));
        }
        return byId;
    }

    /**
     * Updates mutable account fields. A {@code null} argument leaves that field unchanged, so this
     * serves both "enable/disable" and "reset password" without separate endpoints.
     */
    @Transactional
    public AdminAccount updateUser(UUID userId, Boolean enabled, String newRawPassword) {
        // Acquire the shared administrator locks BEFORE loading the target: concurrent disables
        // must decide from committed state, not a previously loaded entity or an unlocked count.
        List<AdminAccount> globalAdmins = Boolean.FALSE.equals(enabled)
                ? users.lockGlobalAdministrators() : List.of();
        AdminAccount account = users.findById(userId)
                .orElseThrow(() -> AdminException.notFound("No account with id " + userId));
        if (Boolean.FALSE.equals(enabled) && account.isEnabled()) {
            var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated() && account.getUsername().equals(auth.getName())) {
                throw AdminException.conflict("You cannot disable your own signed-in account");
            }
            if (account.getRole() == Role.ADMIN && account.getOrgId() == null
                    && globalAdmins.stream().filter(AdminAccount::isEnabled).count() <= 1) {
                throw AdminException.conflict("At least one enabled global administrator must remain");
            }
        }
        if (newRawPassword != null && (newRawPassword.isBlank() || newRawPassword.length() < 12
                || newRawPassword.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72)) {
            throw AdminException.badRequest("Password must have at least 12 characters and at most 72 UTF-8 bytes");
        }
        boolean enabledChanged = enabled != null && account.isEnabled() != enabled;
        if (enabled != null) {
            account.setEnabled(enabled);
        }
        boolean passwordChanged = newRawPassword != null && !newRawPassword.isBlank();
        if (passwordChanged) {
            account.setPasswordHash(passwordEncoder.encode(newRawPassword));
        }
        AdminAccount saved = users.save(account);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("username", saved.getUsername());
        if (enabled != null) {
            detail.put("enabled", enabled);
        }
        detail.put("password_changed", passwordChanged);
        auditor.record("account.update", "ADMIN_ACCOUNT", userId, detail);
        if (enabledChanged) {
            // The flag is a fourth parent now: fan out so the account's personal keys stop (or
            // resume) on the NEXT request. Idempotent re-sends of the same flag fan out nothing.
            identityAdmin.invalidateKeysOwnedBy(userId);
        }
        return saved;
    }
}
