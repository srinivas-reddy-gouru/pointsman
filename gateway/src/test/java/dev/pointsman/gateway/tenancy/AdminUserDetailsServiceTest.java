package dev.pointsman.gateway.tenancy;

import org.junit.jupiter.api.Test;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Unit tests for {@link AdminUserDetailsService} — the User → Spring Security adapter. */
class AdminUserDetailsServiceTest {

    private final AdminAccountRepository repo = mock(AdminAccountRepository.class);
    private final AdminUserDetailsService service =
            new AdminUserDetailsService(repo, new LoginThrottle(10, 15));

    @Test
    void mapsEnabledAdminToGatewayPrincipalWithRoleAuthority() {
        AdminAccount admin = new AdminAccount("root", "$2a$hash", Role.ADMIN);
        when(repo.findByUsername("root")).thenReturn(Optional.of(admin));

        UserDetails details = service.loadUserByUsername("root");

        assertThat(details).isInstanceOf(GatewayUserPrincipal.class);
        assertThat(details.getUsername()).isEqualTo("root");
        assertThat(details.getPassword()).isEqualTo("$2a$hash");
        assertThat(details.isEnabled()).isTrue();
        assertThat(details.getAuthorities()).extracting("authority").contains("ROLE_ADMIN");
    }

    @Test
    void exposesNullOrgIdForGlobalAdmin() {
        AdminAccount admin = new AdminAccount("root", "$2a$hash", Role.ADMIN);
        when(repo.findByUsername("root")).thenReturn(Optional.of(admin));

        GatewayUserPrincipal principal = (GatewayUserPrincipal) service.loadUserByUsername("root");

        assertThat(principal.getOrgId()).isNull();
        assertThat(principal.getRole()).isEqualTo(Role.ADMIN);
    }

    @Test
    void exposesOrgIdForTenantAdmin() {
        java.util.UUID orgId = java.util.UUID.randomUUID();
        AdminAccount ta = new AdminAccount("alice", "$2a$hash", Role.TENANT_ADMIN, orgId);
        when(repo.findByUsername("alice")).thenReturn(Optional.of(ta));

        GatewayUserPrincipal principal = (GatewayUserPrincipal) service.loadUserByUsername("alice");

        assertThat(principal.getOrgId()).isEqualTo(orgId);
        assertThat(principal.getRole()).isEqualTo(Role.TENANT_ADMIN);
        assertThat(principal.getAuthorities()).extracting("authority").contains("ROLE_TENANT_ADMIN");
    }

    @Test
    void marksDisabledAccountAsDisabled() {
        AdminAccount admin = new AdminAccount("root", "$2a$hash", Role.ADMIN);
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
