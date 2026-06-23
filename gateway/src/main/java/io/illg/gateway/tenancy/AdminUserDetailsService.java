package io.illg.gateway.tenancy;

import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Bridges the {@link AdminUser} table to Spring Security: given a login name, it returns a
 * {@link UserDetails} the framework's {@code DaoAuthenticationProvider} uses to verify the bcrypt
 * password and authorise the request.
 *
 * <p>The presence of this bean (plus the {@code PasswordEncoder} bean) is what makes Spring Boot
 * wire a {@code DaoAuthenticationProvider} for HTTP Basic and stop generating a random default
 * password. The {@code role} becomes a {@code ROLE_<role>} authority, so
 * {@code SecurityConfig}'s {@code .hasRole("ADMIN")} on {@code /admin/**} maps straight onto the
 * {@link Role} enum — adding a future read-only role needs no change here.
 */
@Service
public class AdminUserDetailsService implements UserDetailsService {

    private final AdminUserRepository users;

    public AdminUserDetailsService(AdminUserRepository users) {
        this.users = users;
    }

    @Override
    @Transactional(readOnly = true)
    public UserDetails loadUserByUsername(String username) {
        AdminUser account = users.findByUsername(username)
                .orElseThrow(() -> new UsernameNotFoundException("No admin account: " + username));

        return User.withUsername(account.getUsername())
                .password(account.getPasswordHash())
                .authorities(new SimpleGrantedAuthority("ROLE_" + account.getRole().name()))
                .disabled(!account.isEnabled())   // a disabled account is rejected with 401
                .build();
    }
}
