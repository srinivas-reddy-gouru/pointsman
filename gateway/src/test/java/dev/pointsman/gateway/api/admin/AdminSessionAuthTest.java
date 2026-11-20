package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.identity.OrganizationRepository;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import dev.pointsman.gateway.tenancy.WorkspaceMembershipRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * G-2 (the human-session chain) + the CSRF asymmetry, end-to-end against the booted app:
 *
 * <ul>
 *   <li>login mints an HttpOnly session cookie + a readable XSRF-TOKEN cookie and returns the
 *       {@code /me} payload; every failure mode is one indistinguishable 401;</li>
 *   <li>the session authenticates {@code /me}; logout revokes it server-side instantly;</li>
 *   <li><b>the CSRF asymmetry, asserted explicitly</b>: a session-riding mutation without
 *       {@code X-XSRF-TOKEN} → 403; with it → accepted; the SAME mutation over HTTP Basic needs
 *       no token (no browser-attached credential → nothing to forge); {@code /v1/**} keeps CSRF
 *       off entirely (chain 2);</li>
 *   <li><b>the two auth worlds never cross</b>: a data-plane virtual key on {@code /admin/**} →
 *       401; a control-plane session cookie on {@code /v1/**} (key required) → 401. Chain-merge
 *       mutation (neuter chain 1's securityMatcher) → the session tests here go red.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.auth.require-virtual-key=true")
@ActiveProfiles("test")
class AdminSessionAuthTest {

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    AdminAccountRepository accounts;
    @Autowired
    OrganizationRepository orgs;
    @Autowired
    WorkspaceMembershipRepository memberships;
    @Autowired
    PasswordEncoder passwordEncoder;

    @BeforeEach
    void seed() {
        memberships.deleteAll();
        orgs.deleteAll();
        accounts.deleteAll();
        accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private static HttpHeaders json() {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }

    private ResponseEntity<Map> login(String username, String password) {
        return rest.postForEntity(url("/admin/auth/login"),
                new HttpEntity<>(Map.of("username", username, "password", password), json()),
                Map.class);
    }

    /** Cookie-jar helper: pulls {@code name=value} out of the response's Set-Cookie headers. */
    private static String cookie(ResponseEntity<?> response, String name) {
        List<String> setCookies = response.getHeaders().getOrEmpty(HttpHeaders.SET_COOKIE);
        return setCookies.stream()
                .filter(c -> c.startsWith(name + "="))
                .map(c -> c.substring(0, c.indexOf(';') < 0 ? c.length() : c.indexOf(';')))
                .findFirst().orElse(null);
    }

    private static String rawSetCookie(ResponseEntity<?> response, String name) {
        return response.getHeaders().getOrEmpty(HttpHeaders.SET_COOKIE).stream()
                .filter(c -> c.startsWith(name + "="))
                .findFirst().orElse(null);
    }

    // ── login / me / logout ─────────────────────────────────────────────────────

    @Test
    void loginMintsAnHttpOnlySessionAndReturnsTheMePayload() {
        ResponseEntity<Map> resp = login("admin", "pw");
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);

        String sessionSetCookie = rawSetCookie(resp, "JSESSIONID");
        assertThat(sessionSetCookie).as("login must mint a session cookie").isNotNull();
        assertThat(sessionSetCookie).as("the session id must be unreadable from JS").contains("HttpOnly");
        assertThat(cookie(resp, "XSRF-TOKEN")).as("the SPA needs the CSRF token in hand").isNotNull();

        assertThat(resp.getBody().get("username")).isEqualTo("admin");
        assertThat(resp.getBody().get("role")).isEqualTo("ADMIN");
        assertThat(resp.getBody().get("orgId")).isNull();
        assertThat((List<?>) resp.getBody().get("workspaces")).isEmpty();
    }

    @Test
    void everyLoginFailureModeIsTheSameIndistinguishable401() {
        // wrong password / unknown user / disabled account — one envelope, no username oracle
        AdminAccount off = new AdminAccount("disabled", passwordEncoder.encode("pw"), Role.ADMIN);
        off.setEnabled(false);
        accounts.save(off);

        for (ResponseEntity<Map> failure : List.of(
                login("admin", "WRONG"), login("no-such-user", "pw"), login("disabled", "pw"))) {
            assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
            Map<?, ?> error = (Map<?, ?>) failure.getBody().get("error");
            assertThat(error.get("code")).isEqualTo("invalid_credentials");
            assertThat(error.get("message")).isEqualTo("Invalid username or password.");
        }
    }

    @Test
    void theSessionAuthenticatesMeAndLogoutRevokesItInstantly() {
        String session = cookie(login("admin", "pw"), "JSESSIONID");

        HttpHeaders withSession = new HttpHeaders();
        withSession.add(HttpHeaders.COOKIE, session);
        ResponseEntity<Map> me = rest.exchange(url("/admin/auth/me"), HttpMethod.GET,
                new HttpEntity<>(withSession), Map.class);
        assertThat(me.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(me.getBody().get("username")).isEqualTo("admin");

        // logout is a session-riding mutation → it needs the CSRF token (the asymmetry, applied
        // to our own endpoint). Re-login to also grab the token.
        ResponseEntity<Map> fresh = login("admin", "pw");
        String session2 = cookie(fresh, "JSESSIONID");
        String xsrf = cookie(fresh, "XSRF-TOKEN");
        HttpHeaders logoutHeaders = new HttpHeaders();
        logoutHeaders.add(HttpHeaders.COOKIE, session2 + "; " + xsrf);
        logoutHeaders.add("X-XSRF-TOKEN", xsrf.substring("XSRF-TOKEN=".length()));
        assertThat(rest.exchange(url("/admin/auth/logout"), HttpMethod.POST,
                new HttpEntity<>(logoutHeaders), Void.class).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);

        // the revoked session is dead SERVER-side — same cookie, immediate 401
        HttpHeaders replay = new HttpHeaders();
        replay.add(HttpHeaders.COOKIE, session2);
        assertThat(rest.exchange(url("/admin/auth/me"), HttpMethod.GET,
                new HttpEntity<>(replay), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void unauthenticatedMeIs401() {
        assertThat(rest.getForEntity(url("/admin/auth/me"), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void throttleLocksTheLoginEndpointAfterRepeatedFailures() {
        accounts.save(new AdminAccount("locky", passwordEncoder.encode("right"), Role.ADMIN));
        for (int i = 0; i < 10; i++) {                       // pointsman.auth.login-throttle.max-attempts default
            assertThat(login("locky", "wrong-" + i).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        // locked: even the CORRECT password is rejected, with the same indistinguishable envelope
        ResponseEntity<Map> locked = login("locky", "right");
        assertThat(locked.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        Map<?, ?> error = (Map<?, ?>) locked.getBody().get("error");
        assertThat(error.get("code")).isEqualTo("invalid_credentials");
    }

    // ── the CSRF asymmetry ──────────────────────────────────────────────────────

    @Test
    void aSessionRidingMutationWithoutTheCsrfTokenIs403AndWithItSucceeds() {
        ResponseEntity<Map> logged = login("admin", "pw");
        String session = cookie(logged, "JSESSIONID");
        String xsrf = cookie(logged, "XSRF-TOKEN");

        // no X-XSRF-TOKEN header → the CSRF filter rejects BEFORE authorization
        HttpHeaders noToken = json();
        noToken.add(HttpHeaders.COOKIE, session + "; " + xsrf);
        assertThat(rest.exchange(url("/admin/organizations"), HttpMethod.POST,
                new HttpEntity<>(Map.of("name", "Csrf Co"), noToken), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        // token echoed from the readable cookie → accepted
        HttpHeaders withToken = json();
        withToken.add(HttpHeaders.COOKIE, session + "; " + xsrf);
        withToken.add("X-XSRF-TOKEN", xsrf.substring("XSRF-TOKEN=".length()));
        assertThat(rest.exchange(url("/admin/organizations"), HttpMethod.POST,
                new HttpEntity<>(Map.of("name", "Csrf Co"), withToken), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void theSameMutationOverHttpBasicNeedsNoCsrfToken() {
        // No token demanded of a Basic request (the asymmetry). The REASON changed in September
        // 2026 (review finding G11) and the assertion did not: it used to be "a browser never
        // attaches a Basic credential", which Spring Security's own manual contradicts. It now
        // rests on two things SecurityConfig enforces - the chain does not challenge, so no
        // browser acquires the credential, and ControlPlaneOriginFilter refuses a cross-origin
        // mutation whatever it authenticated with. This request is same-process, sends neither
        // Sec-Fetch-Site nor Origin, and is therefore the automation path that must keep working.
        // See AdminCrossOriginAuthTest for the cases that pin the new reason.
        assertThat(rest.withBasicAuth("admin", "pw")
                .postForEntity(url("/admin/organizations"), Map.of("name", "Basic Co"), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    /**
     * THE lockout fix (P1a follow-up, found in P2 live verification): a stale JSESSIONID — a
     * gateway restart, an expired session, any old cookie — used to make the login POST "ride a
     * session" and 403 on the CSRF check BEFORE credentials were even read; the user couldn't
     * log back in without manually clearing cookies. Login is never CSRF-gated: with ANY cookie
     * state and NO token, it proceeds to authentication.
     *
     * <p>Mutation: remove the login early-return from {@code ridesOnSession} → this reddens
     * (the stale-cookie login 403s again).
     */
    @Test
    void aStaleSessionCookieNeverBlocksLogin() {
        // A JSESSIONID no live session backs (exactly what a client holds after a restart).
        HttpHeaders staleCookie = json();
        staleCookie.add(HttpHeaders.COOKIE, "JSESSIONID=DEADBEEFDEADBEEFDEADBEEFDEADBEEF");
        ResponseEntity<Map> resp = rest.exchange(url("/admin/auth/login"), HttpMethod.POST,
                new HttpEntity<>(Map.of("username", "admin", "password", "pw"), staleCookie),
                Map.class);

        assertThat(resp.getStatusCode())
                .as("a stale session cookie must never 403 the login itself")
                .isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody().get("username")).isEqualTo("admin");
        // and the response minted a FRESH session + CSRF cookie, so later mutations are covered
        assertThat(cookie(resp, "JSESSIONID")).isNotNull();
        assertThat(cookie(resp, "XSRF-TOKEN")).isNotNull();
    }

    /**
     * The guardrail twin: the exclusion is login-ONLY. Logout — the nearest neighbour, also under
     * /admin/auth/** — still demands the token when riding a session.
     *
     * <p>Mutation: widen the exclusion to {@code /admin/auth/**} (or broader) → this reddens
     * (the token-less logout slips through as 204).
     */
    @Test
    void logoutStillDemandsTheCsrfToken() {
        ResponseEntity<Map> logged = login("admin", "pw");
        String session = cookie(logged, "JSESSIONID");
        String xsrf = cookie(logged, "XSRF-TOKEN");

        HttpHeaders noToken = new HttpHeaders();
        noToken.add(HttpHeaders.COOKIE, session + "; " + xsrf);
        assertThat(rest.exchange(url("/admin/auth/logout"), HttpMethod.POST,
                new HttpEntity<>(noToken), Map.class).getStatusCode())
                .as("logout rides the session → the CSRF token is still required")
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ── the two auth worlds never cross ─────────────────────────────────────────

    @Test
    void aDataPlaneVirtualKeyNeverAuthenticatesTheControlPlane() {
        HttpHeaders bearer = new HttpHeaders();
        bearer.setBearerAuth("sk-pointsman-deadbeefdeadbeefdeadbeefdeadbeef");
        for (String path : List.of("/admin/auth/me", "/admin/organizations")) {
            ResponseEntity<String> r = rest.exchange(url(path), HttpMethod.GET,
                    new HttpEntity<>(bearer), String.class);
            assertThat(r.getStatusCode().value())
                    .as("a virtual key on %s must be rejected, never authenticated", path)
                    .isEqualTo(401);
        }
    }

    @Test
    void aControlPlaneSessionNeverAuthenticatesTheDataPlane() {
        String session = cookie(login("admin", "pw"), "JSESSIONID");
        HttpHeaders withSession = json();
        withSession.add(HttpHeaders.COOKIE, session);
        ResponseEntity<String> r = rest.exchange(url("/v1/chat/completions"), HttpMethod.POST,
                new HttpEntity<>(Map.of("model", "gpt-4o", "messages", List.of()), withSession),
                String.class);
        // 401 (missing API key — require-virtual-key=true), NOT 403: chain 2 has no CSRF and no
        // session reader; the admin session simply does not exist for the data plane.
        assertThat(r.getStatusCode().value()).isEqualTo(401);
    }
}
