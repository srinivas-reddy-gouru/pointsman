package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.tenancy.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import java.util.Map;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class AdminSessionRevocationTest {
    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired AdminAccountService service;
    @Autowired PasswordEncoder encoder;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    private AdminAccount account;
    private String username;
    private static final String PASSWORD = "Fixture-password-123!";
    private String url(String p) { return "http://localhost:" + port + p; }
    @BeforeEach void seed() {
        if (!accounts.existsByUsername("session-safety-admin"))
            accounts.saveAndFlush(new AdminAccount("session-safety-admin", encoder.encode(PASSWORD), Role.ADMIN));
        username = "session-" + UUID.randomUUID();
        account = accounts.saveAndFlush(new AdminAccount(username, encoder.encode(PASSWORD), Role.ADMIN));
    }
    private String login(String password) {
        var r = rest.postForEntity(url("/admin/auth/login"), Map.of("username", username, "password", password), String.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r.getHeaders().getOrEmpty(HttpHeaders.SET_COOKIE).stream().filter(c -> c.startsWith("JSESSIONID="))
                .findFirst().orElseThrow().split(";", 2)[0];
    }
    private HttpStatusCode me(String cookie) {
        var h = new HttpHeaders(); h.add(HttpHeaders.COOKIE, cookie);
        return rest.exchange(url("/admin/auth/me"), HttpMethod.GET, new HttpEntity<>(h), String.class).getStatusCode();
    }
    @Test void passwordResetRevokesOldCookieButNewLoginWorks() {
        String cookie = login(PASSWORD);
        assertThat(me(cookie)).isEqualTo(HttpStatus.OK);
        service.updateUser(account.getId(), null, "Replacement-password-456!");
        assertThat(me(cookie)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(me(login("Replacement-password-456!"))).isEqualTo(HttpStatus.OK);
    }
    @Test void disabledThenReenabledAccountCannotReviveAnOldCookie() {
        String cookie = login(PASSWORD);
        service.updateUser(account.getId(), false, null);
        service.updateUser(account.getId(), true, null);
        assertThat(me(cookie)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(me(login(PASSWORD))).isEqualTo(HttpStatus.OK);
    }
    @Test void disabledAccountCannotEvenReadItsOldIdentity() {
        String cookie = login(PASSWORD);
        service.updateUser(account.getId(), false, null);
        assertThat(me(cookie)).isEqualTo(HttpStatus.UNAUTHORIZED);
    }
    @Test void accountRoleChangeInvalidatesCachedAuthorities() {
        String cookie = login(PASSWORD);
        var changed = accounts.findById(account.getId()).orElseThrow();
        changed.setRole(Role.VIEWER); accounts.saveAndFlush(changed);
        assertThat(me(cookie)).isEqualTo(HttpStatus.UNAUTHORIZED);
    }
    @Test void unrelatedAccountUpdateDoesNotSignThisUserOut() {
        String cookie = login(PASSWORD);
        var other = accounts.saveAndFlush(new AdminAccount("other-" + UUID.randomUUID(), encoder.encode(PASSWORD), Role.ADMIN));
        service.updateUser(other.getId(), null, "Replacement-password-456!");
        assertThat(me(cookie)).isEqualTo(HttpStatus.OK);
    }
    @Test void committedGrantRevocationInvalidatesOldCookie() {
        String cookie = login(PASSWORD);
        assertThat(jdbc.update("update grants set revoked_at = CURRENT_TIMESTAMP where principal_id = ? and revoked_at is null",
                account.getId())).isPositive();
        assertThat(me(cookie)).isEqualTo(HttpStatus.UNAUTHORIZED);
    }
    @Test void weakAccountCreationIsRejected() {
        var response = rest.withBasicAuth(username, PASSWORD).postForEntity(url("/admin/users"),
                Map.of("username", "weak-" + UUID.randomUUID(), "password", "a", "role", "ADMIN"), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }
}
