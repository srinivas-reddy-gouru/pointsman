package io.illg.gateway.tenancy;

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
 * {@link GatewayUserPrincipal} additionally exposes {@code tenantId} and {@code role} so that
 * {@code @PreAuthorize} SpEL on {@code /admin/**} endpoints can reference them.
 */
@Service
public class AdminUserDetailsService implements UserDetailsService {

    private final AdminAccountRepository users;

    public AdminUserDetailsService(AdminAccountRepository users) {
        this.users = users;
    }

    @Override
    @Transactional(readOnly = true)
    public UserDetails loadUserByUsername(String username) {
        AdminAccount account = users.findByUsername(username)
                .orElseThrow(() -> new UsernameNotFoundException("No account: " + username));
        return GatewayUserPrincipal.from(account);
    }
}
