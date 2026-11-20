package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.identity.OrganizationRepository;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import dev.pointsman.gateway.tenancy.WorkspaceMembershipRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
 * G11 (September 2026 review): the admin chain exempted HTTP Basic from CSRF on the premise that
 * a browser never attaches a Basic credential. The default entry point made that false the first
 * time an administrator opened an {@code /admin} URL directly - the 401 carried
 * {@code WWW-Authenticate: Basic}, the browser cached the credential, and thereafter attached it
 * to same-origin requests, where SameSite does not apply and {@code ridesOnSession} does not fire
 * because a Basic request has no session id. Spring Security's own reference manual states that
 * applications using basic authentication are vulnerable to CSRF; the javadoc's premise
 * contradicted it.
 *
 * <p>Two layers, and the second is the load-bearing one. The chain no longer CHALLENGES, so no
 * browser newly caches a credential - but suppression alone would not help a credential already
 * cached, a {@code user:pass@host} URL, or credentials supplied by script. So a cross-origin check
 * runs on every mutating admin request REGARDLESS of how it authenticated: {@code Sec-Fetch-Site}
 * first, {@code Origin} against {@code Host} as the fallback for browsers that predate Fetch
 * Metadata, and both absent means allow, which is what keeps curl, CI and the load-test harness
 * working and is the standard rule rather than a concession.
 *
 * <p>{@link AdminSessionAuthTest#theSameMutationOverHttpBasicNeedsNoCsrfToken} still passes and is
 * deliberately untouched: the token exemption for Basic remains correct, and now rests on a fact
 * the code enforces instead of a claim about browsers.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.auth.require-virtual-key=true")
@ActiveProfiles("test")
class AdminCrossOriginAuthTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired OrganizationRepository orgs;
    @Autowired WorkspaceMembershipRepository memberships;
    @Autowired PasswordEncoder passwordEncoder;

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

    private static String cookie(ResponseEntity<?> response, String name) {
        return response.getHeaders().getOrEmpty(HttpHeaders.SET_COOKIE).stream()
                .filter(c -> c.startsWith(name + "="))
                .map(c -> c.substring(0, c.indexOf(';') < 0 ? c.length() : c.indexOf(';')))
                .findFirst().orElse(null);
    }

    /** A mutation that would create real state, so a false pass is visible. */
    private ResponseEntity<String> createOrg(HttpHeaders headers, String name) {
        return rest.exchange(url("/admin/organizations"), HttpMethod.POST,
                new HttpEntity<>(Map.of("name", name), headers), String.class);
    }

    // ── layer 1: the chain must not teach a browser the credential ──────────────

    @Test
    @DisplayName("a 401 from the admin chain does not challenge, so no browser caches a Basic credential")
    void theAdminChainNeverSendsABasicChallenge() {
        ResponseEntity<String> resp = rest.getForEntity(url("/admin/organizations"), String.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(resp.getHeaders().get(HttpHeaders.WWW_AUTHENTICATE))
                .as("WWW-Authenticate: Basic is what makes the browser prompt and then remember")
                .isNull();
    }

    @Test
    @DisplayName("the actuator chain does not challenge either: POST /actuator/refresh takes no body at all")
    void theActuatorChainNeverSendsABasicChallenge() {
        ResponseEntity<String> resp = rest.postForEntity(url("/actuator/refresh"), null, String.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(resp.getHeaders().get(HttpHeaders.WWW_AUTHENTICATE)).isNull();
    }

    // ── layer 2: the cross-origin check, whatever the credential ────────────────

    @Test
    @DisplayName("a cross-site mutation is refused with a valid Basic credential, which is the whole finding")
    void aCrossSiteMutationOverBasicIsRefused() {
        HttpHeaders h = json();
        h.setBasicAuth("admin", "pw");
        h.set("Sec-Fetch-Site", "cross-site");
        assertThat(createOrg(h, "Forged Co").getStatusCode())
                .as("an attacker's page, a cached Basic credential, and no session id to trigger the token check")
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(orgs.count()).as("nothing was created").isZero();
    }

    @Test
    @DisplayName("a cross-site mutation is refused with no credential too: the check does not depend on auth")
    void aCrossSiteMutationWithoutCredentialsIsRefused() {
        HttpHeaders h = json();
        h.set("Sec-Fetch-Site", "cross-site");
        assertThat(createOrg(h, "Anon Forged Co").getStatusCode())
                .as("the origin check runs BEFORE authentication, so this is the check's 403 and not "
                        + "the chain's 401 - which is what makes it independent of credential type")
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(orgs.count()).isZero();
    }

    @Test
    @DisplayName("a foreign Origin is refused when Sec-Fetch-Site is absent, for browsers that predate it")
    void aForeignOriginIsRefusedWhenFetchMetadataIsAbsent() {
        HttpHeaders h = json();
        h.setBasicAuth("admin", "pw");
        h.set(HttpHeaders.ORIGIN, "https://attacker.example");
        assertThat(createOrg(h, "Origin Forged Co").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(orgs.count()).isZero();
    }

    @Test
    @DisplayName("the same-origin browser path still works: session, token and Sec-Fetch-Site same-origin")
    void aSameOriginSessionMutationStillSucceeds() {
        ResponseEntity<Map> loggedIn = rest.postForEntity(url("/admin/auth/login"),
                new HttpEntity<>(Map.of("username", "admin", "password", "pw"), json()), Map.class);
        assertThat(loggedIn.getStatusCode()).isEqualTo(HttpStatus.OK);
        String session = cookie(loggedIn, "JSESSIONID");
        String xsrf = cookie(loggedIn, "XSRF-TOKEN");

        HttpHeaders h = json();
        h.set(HttpHeaders.COOKIE, session + "; " + xsrf);
        h.set("X-XSRF-TOKEN", xsrf.substring(xsrf.indexOf('=') + 1));
        h.set("Sec-Fetch-Site", "same-origin");
        h.set(HttpHeaders.ORIGIN, url(""));
        assertThat(createOrg(h, "Legit Co").getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    @DisplayName("automation still works: no Sec-Fetch-Site, no Origin, a valid Basic credential")
    void aHeaderlessBasicMutationStillSucceeds() {
        HttpHeaders h = json();
        h.setBasicAuth("admin", "pw");
        assertThat(createOrg(h, "Curl Co").getStatusCode())
                .as("curl, CI and the load-test harness send neither header; absent means allow")
                .isEqualTo(HttpStatus.CREATED);
    }

    @Test
    @DisplayName("login still works from a browser-shaped same-origin request")
    void loginStillWorksFromABrowser() {
        HttpHeaders h = json();
        h.set("Sec-Fetch-Site", "same-origin");
        h.set(HttpHeaders.ORIGIN, url(""));
        ResponseEntity<Map> resp = rest.exchange(url("/admin/auth/login"), HttpMethod.POST,
                new HttpEntity<>(Map.of("username", "admin", "password", "pw"), h), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("the actuator chain gets the same check: a cross-site POST /actuator/refresh is refused")
    void aCrossSiteActuatorRefreshIsRefused() {
        HttpHeaders h = new HttpHeaders();
        h.setBasicAuth("admin", "pw");
        h.set("Sec-Fetch-Site", "cross-site");
        ResponseEntity<String> resp = rest.exchange(url("/actuator/refresh"), HttpMethod.POST,
                new HttpEntity<>(null, h), String.class);
        assertThat(resp.getStatusCode())
                .as("no body, no content type, CSRF disabled on this chain: the cleanest target in the tree")
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("a safe cross-site GET is untouched: this refuses mutations, not reads")
    void aCrossSiteGetIsNotRefusedByThisCheck() {
        HttpHeaders h = new HttpHeaders();
        h.setBasicAuth("admin", "pw");
        h.set("Sec-Fetch-Site", "cross-site");
        ResponseEntity<String> resp = rest.exchange(url("/admin/organizations"), HttpMethod.GET,
                new HttpEntity<>(null, h), String.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
