package dev.pointsman.gateway.tenancy;

import org.springframework.security.authentication.LockedException;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Bridges the {@link AdminAccount} table to Spring Security: given a login name, it returns a
 * {@link GatewayUserPrincipal} the framework's {@code DaoAuthenticationProvider} uses to verify
 * the bcrypt password and authorise the request.
 *
 * <p>The presence of this bean (plus the {@code PasswordEncoder} bean) is what makes Spring Boot
 * wire a {@code DaoAuthenticationProvider} for HTTP Basic and stop generating a random default
 * password. The {@code role} becomes a {@code ROLE_<role>} authority; the returned
 * {@link GatewayUserPrincipal} additionally exposes {@code orgId} and {@code role} so that
 * {@code @PreAuthorize} SpEL on {@code /admin/**} endpoints can reference them.
 */
@Service
public class AdminUserDetailsService implements UserDetailsService {

    private final AdminAccountRepository users;
    private final LoginThrottle throttle;

    public AdminUserDetailsService(AdminAccountRepository users, LoginThrottle throttle) {
        this.users = users;
        this.throttle = throttle;
    }

    @Override
    @Transactional(readOnly = true)
    public UserDetails loadUserByUsername(String username) {
        // BEFORE the account lookup and before DaoAuthenticationProvider's bcrypt verification: a locked
        // identity is rejected here, so brute-force attempts against it cost no password hashing at all
        // (bcrypt's deliberate slowness would otherwise make unthrottled attempts a CPU-DoS vector).
        if (throttle.isLocked(username)) {
            throw new LockedException("Too many failed login attempts - try again later");
        }
        AdminAccount account = users.findByUsername(username)
                .orElseThrow(() -> new UsernameNotFoundException("No account: " + username));
        return GatewayUserPrincipal.from(account);
    }
}
