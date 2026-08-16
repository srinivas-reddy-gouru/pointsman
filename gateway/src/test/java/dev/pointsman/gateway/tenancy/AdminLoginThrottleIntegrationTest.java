package dev.pointsman.gateway.tenancy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * The admin login throttle end to end over HTTP Basic (threshold lowered to 3 for the test): a locked
 * username is rejected <b>even with the correct password</b>, a success before the threshold resets the
 * counter, and — the CPU-DoS half — a locked identity's attempt never reaches bcrypt (verified via a spy
 * on the {@link PasswordEncoder}: no {@code matches()} call for the locked request).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.auth.login-throttle.max-attempts=3")
@ActiveProfiles("test")
class AdminLoginThrottleIntegrationTest {

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    AdminAccountRepository accounts;

    @MockitoSpyBean
    PasswordEncoder passwordEncoder;

    private String user;

    @BeforeEach
    void seed() {
        // A fresh username per test → a fresh throttle window (the counter is in-process state).
        user = "adm-" + UUID.randomUUID().toString().substring(0, 8);
        accounts.save(new AdminAccount(user, passwordEncoder.encode("right-pw"), Role.ADMIN));
    }

    private org.springframework.http.HttpStatusCode attempt(String password) {
        return rest.withBasicAuth(user, password)
                .getForEntity("http://localhost:" + port + "/admin/organizations", String.class)
                .getStatusCode();
    }

    @Test
    void lockedEvenWithTheCorrectPasswordAndWithoutReachingBcrypt() {
        assertThat(attempt("wrong")).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(attempt("wrong")).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(attempt("wrong")).isEqualTo(HttpStatus.UNAUTHORIZED);   // 3rd failure → locked

        clearInvocations(passwordEncoder);
        assertThat(attempt("right-pw")).isEqualTo(HttpStatus.UNAUTHORIZED);   // correct password: still 401
        // The lock fired in loadUserByUsername, BEFORE DaoAuthenticationProvider verifies the password —
        // the whole point: a locked identity costs no bcrypt work per attempt.
        verify(passwordEncoder, never()).matches(any(), anyString());
    }

    @Test
    void successBeforeTheThresholdResetsTheCounter() {
        assertThat(attempt("wrong")).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(attempt("wrong")).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(attempt("right-pw")).isEqualTo(HttpStatus.OK);          // success under the threshold

        // The counter reset: two more failures are again under the threshold, and the account still works.
        assertThat(attempt("wrong")).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(attempt("wrong")).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(attempt("right-pw")).isEqualTo(HttpStatus.OK);
    }
}
