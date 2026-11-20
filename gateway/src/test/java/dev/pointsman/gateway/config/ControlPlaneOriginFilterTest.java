package dev.pointsman.gateway.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The {@code Origin}-versus-{@code Host} fallback in {@link ControlPlaneOriginFilter}, which
 * exists for browsers that predate Fetch Metadata (Safari before 16.4 sends {@code Origin} on a
 * cross-origin POST and no {@code Sec-Fetch-*}).
 *
 * <p><b>Why this class exists.</b> The HTTP-level tests all set {@code Sec-Fetch-Site}, which
 * short-circuits before this branch, so the branch shipped unexercised in the first draft and a
 * review pass found three defects in it by reading: an opaque {@code Origin: null} was allowed, a
 * proxy that drops the port refused the project's own dashboard, and an IPv6 host with a port
 * could never match. Every one of those is a line below now.
 */
class ControlPlaneOriginFilterTest {

    private final ControlPlaneOriginFilter filter =
            new ControlPlaneOriginFilter(new ObjectMapper(), request -> true);

    /** The status a mutating POST gets with these headers; 200 means the chain ran. */
    private int status(String method, String secFetchSite, String origin, String host,
                       String forwardedHost) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/admin/organizations");
        request.setServletPath("/admin/organizations");
        if (secFetchSite != null) {
            request.addHeader("Sec-Fetch-Site", secFetchSite);
        }
        if (origin != null) {
            request.addHeader("Origin", origin);
        }
        if (host != null) {
            request.addHeader("Host", host);
        }
        if (forwardedHost != null) {
            request.addHeader("X-Forwarded-Host", forwardedHost);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        return response.getStatus();
    }

    private int post(String origin, String host) throws Exception {
        return status("POST", null, origin, host, null);
    }

    @Test
    @DisplayName("an opaque Origin is refused: it is definitely a browser and definitely not this host")
    void opaqueOriginIsRefused() throws Exception {
        assertThat(post("null", "gateway.example.com"))
                .as("a sandboxed iframe or a data: document sends exactly this, with its ambient credential")
                .isEqualTo(403);
    }

    @Test
    @DisplayName("no Origin and no Sec-Fetch-Site is allowed: curl, CI and the harness")
    void noBrowserHeadersIsAllowed() throws Exception {
        assertThat(post(null, "gateway.example.com")).isEqualTo(200);
    }

    @ParameterizedTest(name = "Origin {0} against Host {1} -> {2}")
    @CsvSource({
            // same host, both sides stating the same port
            "http://app.example.com:3001, app.example.com:3001, 200",
            // same host, neither side stating a port
            "http://app.example.com,      app.example.com,      200",
            // THE SHIPPED DASHBOARD: nginx's $host dropped the port the browser used
            "http://localhost:3001,       localhost,            200",
            // the mirror image: the Host states a port the Origin did not
            "http://localhost,            localhost:8080,       200",
            // a genuinely foreign origin is refused however the ports line up
            "http://attacker.example,     app.example.com:3001, 403",
            "http://attacker.example:3001,app.example.com:3001, 403",
            // a subdomain is a different host, and is refused by this branch
            "http://evil.app.example.com, app.example.com,      403",
            // both sides state a port and they DIFFER: a different origin, and refused. Stricter
            // than the Sec-Fetch-Site branch, which allows same-site - deliberate, because here
            // the information to be strict with actually arrived
            "http://app.example.com:9999, app.example.com:3001, 403",
            // IPv6, with and without a port on either side
            "http://[::1]:8080,           [::1]:8080,           200",
            "http://[::1]:8080,           [::1],                200",
            "http://[::1],                [::1]:8080,           200",
            "http://[fe80::1]:8080,       [::1]:8080,           403",
            // not an absolute origin at all
            "not-a-url,                   app.example.com,      403",
    })
    void originAgainstHost(String origin, String host, int expected) throws Exception {
        assertThat(post(origin.trim(), host.trim())).isEqualTo(expected);
    }

    @Test
    @DisplayName("X-Forwarded-Host wins over Host, because that is what the browser addressed")
    void forwardedHostIsPreferred() throws Exception {
        assertThat(status("POST", null, "http://app.example.com:3001", "gateway:8080",
                "app.example.com:3001")).isEqualTo(200);
        assertThat(status("POST", null, "http://attacker.example", "gateway:8080",
                "app.example.com:3001")).isEqualTo(403);
        assertThat(status("POST", null, "http://app.example.com", "gateway:8080",
                "app.example.com, edge-1.internal")).as("a chain of proxies: the client-facing one")
                .isEqualTo(200);
    }

    @Test
    @DisplayName("a missing Host with an Origin present is refused: nothing to compare against")
    void aMissingHostCannotBeMatched() throws Exception {
        assertThat(post("http://app.example.com", null)).isEqualTo(403);
    }

    @ParameterizedTest(name = "Sec-Fetch-Site {0} -> {1}")
    @CsvSource({"cross-site, 403", "same-site, 200", "same-origin, 200", "none, 200"})
    void fetchMetadataShortCircuitsTheFallback(String site, int expected) throws Exception {
        // the Origin is deliberately foreign: when Sec-Fetch-Site is present it decides alone
        assertThat(status("POST", site, "http://attacker.example", "app.example.com", null))
                .isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0} is a mutation and is checked")
    @CsvSource({"POST", "PUT", "PATCH", "DELETE"})
    void everyMutatingMethodIsChecked(String method) throws Exception {
        assertThat(status(method, "cross-site", null, "app.example.com", null)).isEqualTo(403);
    }

    @ParameterizedTest(name = "{0} is safe and is not checked")
    @CsvSource({"GET", "HEAD", "OPTIONS", "TRACE"})
    void safeMethodsAreNeverRefused(String method) throws Exception {
        assertThat(status(method, "cross-site", "http://attacker.example", "app.example.com", null))
                .as("this refuses mutations, not reads")
                .isEqualTo(200);
    }

    @Test
    @DisplayName("a refusal is the project's JSON envelope, written directly so /error cannot overwrite it")
    void theRefusalIsTheStandardEnvelope() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/admin/organizations");
        request.setServletPath("/admin/organizations");
        request.addHeader("Sec-Fetch-Site", "cross-site");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentType()).isEqualTo("application/json");
        assertThat(response.getContentAsString())
                .contains("\"type\":\"forbidden_error\"")
                .contains("\"code\":\"cross_origin_refused\"");
        assertThat(response.getErrorMessage()).as("sendError was not used").isNull();
    }

    @Test
    @DisplayName("the predicate decides what is guarded: an unguarded path is untouched")
    void anUnguardedPathIsNotChecked() throws Exception {
        ControlPlaneOriginFilter dataPlane =
                new ControlPlaneOriginFilter(new ObjectMapper(), r -> !r.getServletPath().startsWith("/v1/"));
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/chat/completions");
        request.setServletPath("/v1/chat/completions");
        request.addHeader("Sec-Fetch-Site", "cross-site");
        MockHttpServletResponse response = new MockHttpServletResponse();
        dataPlane.doFilter(request, response, new MockFilterChain());
        assertThat(response.getStatus()).as("a bearer key is not ambient; cross-origin /v1 is ordinary")
                .isEqualTo(200);
    }
}
