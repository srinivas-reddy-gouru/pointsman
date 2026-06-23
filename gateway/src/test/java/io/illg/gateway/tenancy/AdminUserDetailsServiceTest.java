package io.illg.gateway.tenancy;

import org.junit.jupiter.api.Test;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Unit tests for {@link AdminUserDetailsService} — the AdminUser → Spring Security adapter. */
class AdminUserDetailsServiceTest {

    private final AdminUserRepository repo = mock(AdminUserRepository.class);
    private final AdminUserDetailsService service = new AdminUserDetailsService(repo);

    @Test
    void mapsEnabledAdminToUserDetailsWithRoleAuthority() {
        AdminUser admin = new AdminUser("root", "$2a$hash", Role.ADMIN);
        when(repo.findByUsername("root")).thenReturn(Optional.of(admin));

        UserDetails details = service.loadUserByUsername("root");

        assertThat(details.getUsername()).isEqualTo("root");
        assertThat(details.getPassword()).isEqualTo("$2a$hash");
        assertThat(details.isEnabled()).isTrue();
        assertThat(details.getAuthorities()).extracting("authority").contains("ROLE_ADMIN");
    }

    @Test
    void marksDisabledAccountAsDisabled() {
        AdminUser admin = new AdminUser("root", "$2a$hash", Role.ADMIN);
        admin.setEnabled(false);
        when(repo.findByUsername("root")).thenReturn(Optional.of(admin));

        assertThat(service.loadUserByUsername("root").isEnabled()).isFalse();
    }

    @Test
    void throwsWhenAccountMissing() {
        when(repo.findByUsername("ghost")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.loadUserByUsername("ghost"))
                .isInstanceOf(UsernameNotFoundException.class);
    }
}
