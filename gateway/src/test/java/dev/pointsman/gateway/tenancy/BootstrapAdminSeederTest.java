package dev.pointsman.gateway.tenancy;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link BootstrapAdminSeeder} — the first-run admin provisioning rules. Uses a
 * mocked repository (no database) and a real {@link BCryptPasswordEncoder} so the hashing contract
 * is exercised for real.
 */
class BootstrapAdminSeederTest {

    private final PasswordEncoder encoder = new BCryptPasswordEncoder();

    private BootstrapAdminSeeder seeder(AdminAccountRepository repo, String username, String password) {
        AuthProperties props = new AuthProperties(new AuthProperties.Bootstrap(username, password));
        return new BootstrapAdminSeeder(repo, encoder, props);
    }

    @Test
    void seedsBcryptHashedAdminWhenTableEmptyAndConfigured() {
        AdminAccountRepository repo = mock(AdminAccountRepository.class);
        when(repo.count()).thenReturn(0L);
        when(repo.existsByUsername("root")).thenReturn(false);

        seeder(repo, "root", "Fixture-secret-password").run(new DefaultApplicationArguments());

        ArgumentCaptor<AdminAccount> captor = ArgumentCaptor.forClass(AdminAccount.class);
        verify(repo).save(captor.capture());
        AdminAccount saved = captor.getValue();
        assertThat(saved.getUsername()).isEqualTo("root");
        assertThat(saved.getRole()).isEqualTo(Role.ADMIN);
        assertThat(saved.getOrgId()).isNull();   // global ADMIN — no org scope
        assertThat(saved.isEnabled()).isTrue();
        // The raw password is never stored; the stored value is a bcrypt hash that verifies.
        assertThat(saved.getPasswordHash()).isNotEqualTo("Fixture-secret-password");
        assertThat(encoder.matches("Fixture-secret-password", saved.getPasswordHash())).isTrue();
    }

    @Test
    void doesNothingWhenNoBootstrapCredentialsConfigured() {
        AdminAccountRepository repo = mock(AdminAccountRepository.class);
        when(repo.count()).thenReturn(0L);

        seeder(repo, null, null).run(new DefaultApplicationArguments());

        verify(repo, never()).save(any());
    }

    @Test
    void doesNothingWhenAnAccountAlreadyExists() {
        AdminAccountRepository repo = mock(AdminAccountRepository.class);
        when(repo.count()).thenReturn(1L);   // table not empty

        seeder(repo, "root", "Fixture-secret-password").run(new DefaultApplicationArguments());

        verify(repo, never()).save(any());
    }

    @Test
    void skipsWhenUsernameAlreadyTakenDespiteEmptyCountRace() {
        AdminAccountRepository repo = mock(AdminAccountRepository.class);
        when(repo.count()).thenReturn(0L);
        when(repo.existsByUsername("root")).thenReturn(true);   // won the race

        seeder(repo, "root", "Fixture-secret-password").run(new DefaultApplicationArguments());

        verify(repo, never()).save(any());
    }
    @Test
    void refusesWeakConfiguredBootstrapPassword() {
        AdminAccountRepository repo = mock(AdminAccountRepository.class);
        when(repo.count()).thenReturn(0L);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> seeder(repo, "root", "a")
                .run(new DefaultApplicationArguments())).isInstanceOf(AdminException.class);
        verify(repo, never()).save(any());
    }
}
