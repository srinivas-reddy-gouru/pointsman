package io.illg.gateway.tenancy;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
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

    public AdminAccountService(AdminAccountRepository users, PasswordEncoder passwordEncoder) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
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
        return users.save(new AdminAccount(
                username,
                passwordEncoder.encode(rawPassword),
                effectiveRole,
                orgId));
    }

    @Transactional(readOnly = true)
    public List<AdminAccount> listUsers() {
        return users.findAll();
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
