package dev.pointsman.gateway.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Direct unit tests of {@link ApiKeyAuthFilter}'s outcome mapping — no Spring context, a mocked
 * {@link IdentityResolver}. Covers the three-way mapping (503 vs 401 distinction), no-credential vs
 * bad-credential handling, single-resolve-per-request, and what is attached to the SecurityContext.
 */
class ApiKeyAuthFilterTest {

    private final IdentityResolver resolver = mock(IdentityResolver.class);
    private final LastUsedRecorder lastUsed = mock(LastUsedRecorder.class);
    private final ObjectMapper json = new ObjectMapper();

    // V35: the filter parses the FORMAT before any lookup, so bearer fixtures must be REAL
    // tokens of the filter's environment - a mock resolver never sees a malformed one.
    private static final KeyFormat FORMAT = new KeyFormat("test");
    private static final ApiKeyFactory FACTORY = new ApiKeyFactory("test-pepper", FORMAT);
    private static final String VALID_KEY = FACTORY.newKey().rawKey();
    private static final String OTHER_VALID_KEY = FACTORY.newKey().rawKey();

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
        // The filter writes the tenant namespace into the MDC; in production the outer
        // RequestCorrelationFilter clears the MDC in its finally, but a direct doFilter has no
        // outer filter — without this, the tenant UUID survives on the shared surefire worker
        // thread and any later class in the JVM that reads the MDC tenant sees it.
        org.slf4j.MDC.clear();
        // THE PIN: the worker thread leaves every test with an EMPTY context map, asserted here
        // rather than inferred from the next class passing. The victim now sets its own tenant,
        // so without this assertion nothing reddens if the clear above quietly goes away — the
        // leak would return silently for whichever class finds it next.
        // Mutation: delete the clear() and this reddens on every test where the filter attached.
        assertThat(org.slf4j.MDC.getCopyOfContextMap())
                .as("MDC must be empty when this class releases the worker thread")
                .isNullOrEmpty();
    }

    private ApiKeyAuthFilter filter(boolean requireKey, IdentityBundle anon) {
        return new ApiKeyAuthFilter(resolver, json, requireKey, anon,
                dev.pointsman.gateway.observability.GatewayTracing.disabled(), new KeyFormat("test"), lastUsed);
    }

    private MockHttpServletResponse run(ApiKeyAuthFilter filter, String bearer, MockFilterChain chain)
            throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/v1/chat/completions");
        if (bearer != null) {
            req.addHeader("Authorization", "Bearer " + bearer);
        }
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(req, res, chain);
        return res;
    }

    // ── Three-way mapping (the availability-critical part) ──────────────────────

    @Test
    void resolverThrowsMapsTo503NotUnauthorized() throws Exception {
        when(resolver.resolve(any())).thenThrow(new DataAccessResourceFailureException("Postgres down"));
        MockFilterChain chain = new MockFilterChain();

        MockHttpServletResponse res = run(filter(true, null), VALID_KEY, chain);

        assertThat(res.getStatus()).isEqualTo(503);            // infra down → 503, genuinely NOT 401
        assertThat(res.getContentAsString()).contains("service_unavailable");
        assertThat(chain.getRequest()).isNull();               // request did not proceed
    }

    @Test
    void resolverEmptyMapsTo401() throws Exception {
        when(resolver.resolve(any())).thenReturn(Optional.empty());
        MockFilterChain chain = new MockFilterChain();

        MockHttpServletResponse res = run(filter(true, null), VALID_KEY, chain);

        assertThat(res.getStatus()).isEqualTo(401);
        assertThat(res.getContentAsString()).contains("authentication_error");
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void inactiveBundleMapsTo401() throws Exception {
        when(resolver.resolve(any())).thenReturn(Optional.of(bundle(false)));
        MockFilterChain chain = new MockFilterChain();

        MockHttpServletResponse res = run(filter(true, null), VALID_KEY, chain);

        assertThat(res.getStatus()).isEqualTo(401);
        assertThat(chain.getRequest()).isNull();
    }

    // ── Attach + single resolve ─────────────────────────────────────────────────

    @Test
    void activeBundleProceedsAndAttachesApiKeyAuthentication() throws Exception {
        IdentityBundle active = bundle(true);
        when(resolver.resolve(any())).thenReturn(Optional.of(active));
        MockFilterChain chain = new MockFilterChain();

        run(filter(true, null), VALID_KEY, chain);

        assertThat(chain.getRequest()).isNotNull();            // proceeded
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        assertThat(auth).isInstanceOf(ApiKeyAuthentication.class);
        // The SAME bundle is attached — downstream reads it, never re-resolves.
        assertThat(((ApiKeyAuthentication) auth).identity()).isSameAs(active);
    }

    @Test
    void resolvesExactlyOncePerRequest() throws Exception {
        when(resolver.resolve(any())).thenReturn(Optional.of(bundle(true)));
        run(filter(true, null), VALID_KEY, new MockFilterChain());
        verify(resolver, times(1)).resolve(any());
    }

    // ── No credential vs bad credential ─────────────────────────────────────────

    @Test
    void missingKeyWithRequireTrueIs401AndNeverResolves() throws Exception {
        MockFilterChain chain = new MockFilterChain();

        MockHttpServletResponse res = run(filter(true, null), null, chain);

        assertThat(res.getStatus()).isEqualTo(401);
        assertThat(chain.getRequest()).isNull();
        verifyNoInteractions(resolver);
    }

    @Test
    void missingKeyWithRequireFalseFallsThroughToAnon() throws Exception {
        IdentityBundle anon = anonBundle();
        MockFilterChain chain = new MockFilterChain();

        run(filter(false, anon), null, chain);

        assertThat(chain.getRequest()).isNotNull();            // proceeded anonymously
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        assertThat(((ApiKeyAuthentication) auth).identity()).isSameAs(anon);
        verifyNoInteractions(resolver);                        // anon path does not resolve
    }

    @Test
    void presentButInvalidKeyIsAlways401NeverSilentlyAnon() throws Exception {
        // require=false with an anon available, but a PRESENT invalid key must still 401 — never anon.
        when(resolver.resolve(any())).thenReturn(Optional.empty());
        MockFilterChain chain = new MockFilterChain();

        MockHttpServletResponse res = run(filter(false, anonBundle()), OTHER_VALID_KEY, chain);

        assertThat(res.getStatus()).isEqualTo(401);
        assertThat(chain.getRequest()).isNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    // ── V37 semantics: an ACCEPTED request records the key's use; a refusal is not a use ──

    @Test
    void anAcceptedRequestRecordsUse_aRefusalNever() throws Exception {
        IdentityBundle active = bundle(true);
        when(resolver.resolve(any())).thenReturn(Optional.of(active));
        run(filter(true, null), VALID_KEY, new MockFilterChain());
        verify(lastUsed, times(1)).record(active.keyId());

        org.mockito.Mockito.reset(lastUsed);
        when(resolver.resolve(any())).thenReturn(Optional.empty());
        run(filter(true, null), OTHER_VALID_KEY, new MockFilterChain());   // unknown -> 401
        run(filter(true, null), "not-even-a-key", new MockFilterChain());  // malformed -> 401
        verifyNoInteractions(lastUsed);
    }

    // ── V36: the rotation window says so (mutation M-NO-ROTATION-WARNING: drop the
    // header inside the window -> the carries-the-warning pin reddens) ─────────────

    @Test
    void aRequestInsideTheRotationWindowCarriesTheWarningWithTimeRemaining() throws Exception {
        IdentityBundle rotating = rotatingBundle(java.time.Instant.now().plusSeconds(3600));
        when(resolver.resolve(any())).thenReturn(Optional.of(rotating));
        MockFilterChain chain = new MockFilterChain();

        MockHttpServletResponse res = run(filter(true, null), VALID_KEY, chain);

        assertThat(chain.getRequest()).isNotNull();            // the old key still WORKS - that is the window
        String remaining = res.getHeader("X-Key-Rotation-Remaining-Seconds");
        assertThat(remaining).as("the warning carries how long remains - actionable, not just alarming").isNotNull();
        assertThat(Long.parseLong(remaining)).isPositive().isLessThanOrEqualTo(3600);
        assertThat(res.getHeader("X-Key-Rotation")).contains("switch to the new key");
    }

    @Test
    void aRequestOutsideAnyRotationCarriesNothing() throws Exception {
        when(resolver.resolve(any())).thenReturn(Optional.of(bundle(true)));   // no rotation
        MockHttpServletResponse res = run(filter(true, null), VALID_KEY, new MockFilterChain());

        assertThat(res.getHeader("X-Key-Rotation-Remaining-Seconds")).isNull();
        assertThat(res.getHeader("X-Key-Rotation")).isNull();
    }

    // ── G09 (September 2026 review): expiry is judged on every authentication ───────────
    // The resolver hands back a bundle whose load-time verdict says ACTIVE (that is what a warm
    // cache returns); the filter compares the bundle's own expires_at against ITS clock.

    private ApiKeyAuthFilter filter(java.time.Clock clock) {
        return new ApiKeyAuthFilter(resolver, json, true, null,
                dev.pointsman.gateway.observability.GatewayTracing.disabled(), new KeyFormat("test"),
                lastUsed, clock);
    }

    @Test
    void anExpiredBundleIs401EvenThoughItsCachedVerdictSaysActive() throws Exception {
        dev.pointsman.gateway.testkit.TestClock clock = dev.pointsman.gateway.testkit.TestClock.atDefault();
        when(resolver.resolve(VALID_KEY)).thenReturn(Optional.of(
                TestBundles.expiringAt(clock.instant().plusSeconds(2))));   // warmed 2s before expiry
        MockFilterChain chain = new MockFilterChain();

        assertThat(run(filter(clock), VALID_KEY, chain).getStatus())
                .as("before the deadline: the chain runs").isEqualTo(200);

        clock.advanceSeconds(3);                                               // the review's 2.3s, as time

        MockHttpServletResponse res = run(filter(clock), VALID_KEY, new MockFilterChain());
        assertThat(res.getStatus()).as("past the deadline, same cached bundle: 401").isEqualTo(401);
        assertThat(res.getContentAsString()).contains("expired");
        verify(lastUsed, org.mockito.Mockito.times(1)).record(any());          // a refusal is not a use
    }

    @Test
    void aBundleWithNoDeadlineIsJudgedOnItsVerdictAlone() throws Exception {
        when(resolver.resolve(VALID_KEY)).thenReturn(Optional.of(TestBundles.expiringAt(null)));
        assertThat(run(filter(java.time.Clock.systemUTC()), VALID_KEY, new MockFilterChain()).getStatus())
                .isEqualTo(200);
    }

    private static IdentityBundle rotatingBundle(java.time.Instant windowEnd) {
        return new IdentityBundle(UUID.randomUUID(), true, null, null, null,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                null, null, null, null, null, null, null, null, null, null, windowEnd);
    }

    // ── V35: the format speaks first, before any lookup ─────────────────────────

    @Test
    void corruptedChecksumIsRefusedBeforeAnyLookup() throws Exception {
        // flip the last checksum character - shape survives, checksum does not
        char last = VALID_KEY.charAt(VALID_KEY.length() - 1);
        String corrupted = VALID_KEY.substring(0, VALID_KEY.length() - 1) + (last == '0' ? '1' : '0');
        MockFilterChain chain = new MockFilterChain();

        MockHttpServletResponse res = run(filter(true, null), corrupted, chain);

        assertThat(res.getStatus()).isEqualTo(401);
        assertThat(chain.getRequest()).isNull();
        verifyNoInteractions(resolver);                        // refused BEFORE any lookup
    }

    @Test
    void malformedTokenIsRefusedBeforeAnyLookup() throws Exception {
        MockHttpServletResponse res = run(filter(true, null), "sk-pointsman-oldformat", new MockFilterChain());
        assertThat(res.getStatus()).isEqualTo(401);
        verifyNoInteractions(resolver);
    }

    @Test
    void wrongEnvironmentKeyIsRefusedAndTheRefusalSaysWhy() throws Exception {
        String liveKey = new ApiKeyFactory("test-pepper", new KeyFormat("live")).newKey().rawKey();
        MockFilterChain chain = new MockFilterChain();

        MockHttpServletResponse res = run(filter(true, null), liveKey, chain);

        assertThat(res.getStatus()).isEqualTo(401);
        assertThat(res.getContentAsString())
                .as("the holder of a real key in the wrong configuration deserves the diagnosis")
                .contains("live").contains("test");
        verifyNoInteractions(resolver);
    }

    private static IdentityBundle bundle(boolean active) {
        return dev.pointsman.gateway.identity.TestBundles.bundle(UUID.randomUUID(), active, null, null, null, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, null);
    }

    private static IdentityBundle anonBundle() {
        return dev.pointsman.gateway.identity.TestBundles.bundle(null, true, null, null, null, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, null);
    }
}
