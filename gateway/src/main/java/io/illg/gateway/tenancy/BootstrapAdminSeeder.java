package io.illg.gateway.tenancy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * Seeds the first control-plane admin on startup so a fresh deployment is never locked out of its
 * own admin API.
 *
 * <h2>Rules</h2>
 * <ol>
 *   <li><b>Only when empty.</b> The account is created solely if the {@code users} table has zero
 *       rows. Once any account exists — including one an operator created and then renamed or whose
 *       password they changed — the seeder never runs again and never overwrites anything.</li>
 *   <li><b>Only when configured.</b> If {@code illg.auth.bootstrap.username/password} are unset, the
 *       seeder creates nothing and logs a prominent warning describing the resulting lock-out and how
 *       to resolve it. This keeps test/CI contexts (which set no credentials) free of a phantom admin
 *       while making the misconfiguration obvious in a real deployment.</li>
 *   <li><b>Password is hashed, never logged.</b> The raw password (from the environment, per
 *       invariant&nbsp;#5) is bcrypt-encoded before storage; only the username is logged.</li>
 * </ol>
 *
 * <p>A failure to seed is logged but never aborts startup: a missing bootstrap admin is recoverable
 * (an operator can create one), whereas a gateway that refuses to boot is not.
 */
@Component
public class BootstrapAdminSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BootstrapAdminSeeder.class);

    private final AdminUserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final AuthProperties.Bootstrap bootstrap;

    public BootstrapAdminSeeder(AdminUserRepository users,
                                PasswordEncoder passwordEncoder,
                                AuthProperties authProperties) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.bootstrap = authProperties.bootstrap();
    }

    @Override
    public void run(ApplicationArguments args) {
        if (users.count() > 0) {
            log.debug("Bootstrap admin seeder: {} account(s) already present, nothing to seed", users.count());
            return;
        }

        if (!bootstrap.isConfigured()) {
            log.warn("No control-plane admin accounts exist and no bootstrap credentials are "
                    + "configured. The admin API will be unreachable. Set ILLG_ADMIN_USERNAME and "
                    + "ILLG_ADMIN_PASSWORD (illg.auth.bootstrap.*) and restart to seed the first admin.");
            return;
        }

        try {
            // Belt-and-braces against a race on parallel startup: count()==0 was checked above, but
            // the unique username constraint is the real guarantee. Skip if it somehow now exists.
            if (users.existsByUsername(bootstrap.username())) {
                log.debug("Bootstrap admin '{}' already exists, skipping", bootstrap.username());
                return;
            }
            AdminUser admin = new AdminUser(
                    bootstrap.username(),
                    passwordEncoder.encode(bootstrap.password()),
                    Role.ADMIN);
            users.save(admin);
            log.info("Seeded bootstrap admin account '{}' (role ADMIN). "
                    + "Change its password after first login.", admin.getUsername());
        } catch (RuntimeException e) {
            // Never let a seeding failure (e.g. a concurrent insert winning the unique constraint)
            // stop the gateway from starting — the admin can be provisioned manually.
            log.warn("Failed to seed bootstrap admin '{}': {}. Continuing startup.",
                    bootstrap.username(), e.getMessage());
        }
    }
}
