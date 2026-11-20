package dev.pointsman.gateway.observability;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link RequestCorrelationFilter}.
 *
 * <p>Covers:
 * <ul>
 *   <li>Caller-supplied {@code X-Request-ID} is echoed back and stored in MDC</li>
 *   <li>Missing header triggers generated ID (format {@code req-XXXXXXXX})</li>
 *   <li>Generated IDs are unique across requests</li>
 *   <li>MDC is populated during filter chain execution</li>
 *   <li>MDC is cleared after the filter chain completes (normal path)</li>
 *   <li>MDC is cleared even when the filter chain throws</li>
 *   <li>Tenant ID placeholder is initialised to empty string</li>
 *   <li>Filter is registered at {@link Ordered#HIGHEST_PRECEDENCE}</li>
 * </ul>
 */
class RequestCorrelationFilterTest {

    private final RequestCorrelationFilter filter = new RequestCorrelationFilter();

    /** Ensure MDC is clean before and after every test. */
    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    // ── X-Request-ID present: echo back and store in MDC ─────────────────────

    @Test
    void callerSuppliedRequestIdIsEchoedAndStoredInMdc() throws Exception {
        MockHttpServletRequest  request  = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        request.addHeader(RequestCorrelationFilter.REQUEST_ID_HEADER, "my-trace-id");

        AtomicReference<String> mdcDuringChain = new AtomicReference<>();
        FilterChain chain = (req, res) -> mdcDuringChain.set(MDC.get(RequestCorrelationFilter.MDC_REQUEST_ID));

        filter.doFilter(request, response, chain);

        assertThat(response.getHeader(RequestCorrelationFilter.REQUEST_ID_HEADER))
                .isEqualTo("my-trace-id");
        assertThat(mdcDuringChain.get())
                .isEqualTo("my-trace-id");
    }

    // ── V52: the gateway request identity (physical-attempt accounting, slice A2) ──

    @Test
    void everyRequestGetsItsOwnGatewayRequestIdEvenWhenTheCallerReusesItsCorrelationId() throws Exception {
        Set<Object> seen = new HashSet<>();
        for (int i = 0; i < 3; i++) {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader(RequestCorrelationFilter.REQUEST_ID_HEADER, "same-caller-id");
            filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> { });
            Object id = request.getAttribute(RequestCorrelationFilter.GATEWAY_REQUEST_ID);
            assertThat(id).isInstanceOf(java.util.UUID.class);
            seen.add(id);
        }
        assertThat(seen).as("a reused X-Request-ID must never make two requests share a ledger identity")
                .hasSize(3);
    }

    @Test
    void theClientRequestIdAttributeHoldsOnlyAnAcceptedCallerSuppliedValue() throws Exception {
        MockHttpServletRequest supplied = new MockHttpServletRequest();
        supplied.addHeader(RequestCorrelationFilter.REQUEST_ID_HEADER, "caller-trace-1");
        filter.doFilter(supplied, new MockHttpServletResponse(), (req, res) -> { });
        assertThat(supplied.getAttribute(RequestCorrelationFilter.CLIENT_REQUEST_ID)).isEqualTo("caller-trace-1");

        MockHttpServletRequest generated = new MockHttpServletRequest();
        filter.doFilter(generated, new MockHttpServletResponse(), (req, res) -> { });
        assertThat(generated.getAttribute(RequestCorrelationFilter.CLIENT_REQUEST_ID))
                .as("a gateway-generated correlation id is not the caller's").isNull();

        MockHttpServletRequest malformed = new MockHttpServletRequest();
        malformed.addHeader(RequestCorrelationFilter.REQUEST_ID_HEADER, "id with spaces");
        filter.doFilter(malformed, new MockHttpServletResponse(), (req, res) -> { });
        assertThat(malformed.getAttribute(RequestCorrelationFilter.CLIENT_REQUEST_ID))
                .as("a refused caller value is not stored").isNull();
    }

    // ── X-Request-ID absent: generate and echo ────────────────────────────────

    /**
     * Review finding 8.15. The caller's id rode verbatim into MDC (every log line) and the
     * response, with no length or character bound: arbitrary text into the log stream, or a
     * megabyte per request. Accepting an upstream correlation id stays; it is bounded to 128
     * characters of [A-Za-z0-9._-] and REGENERATED otherwise - nothing downstream parses the value
     * (the span tag and the OTLP log attribute carry whatever MDC holds), and the caller receives
     * the id that was actually used, so a malformed id costs the caller its correlation and never
     * the request.
     */
    @Test
    void anOverlongOrIllFormedRequestIdIsRegeneratedNotEchoed() throws Exception {
        for (String bad : new String[] {
                "x".repeat(129),
                "inject me into the log\u001b[31m",
                "id with spaces",
                "quote\"and<angle>"}) {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/chat/completions");
            request.addHeader(RequestCorrelationFilter.REQUEST_ID_HEADER, bad);
            MockHttpServletResponse response = new MockHttpServletResponse();
            java.util.concurrent.atomic.AtomicReference<String> seenInMdc = new java.util.concurrent.atomic.AtomicReference<>();

            filter.doFilter(request, response, (req, res) -> seenInMdc.set(MDC.get(RequestCorrelationFilter.MDC_REQUEST_ID)));

            String echoed = response.getHeader(RequestCorrelationFilter.REQUEST_ID_HEADER);
            assertThat(echoed).as("regenerated, never the caller's: %s", bad).isNotEqualTo(bad).startsWith("req-");
            assertThat(seenInMdc.get()).as("MDC carries the regenerated id").isEqualTo(echoed);
        }
        // and the bound is a bound, not a rejection of long ids: 128 legal characters pass verbatim
        String longest = "a".repeat(128);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/chat/completions");
        request.addHeader(RequestCorrelationFilter.REQUEST_ID_HEADER, longest);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> { });
        assertThat(response.getHeader(RequestCorrelationFilter.REQUEST_ID_HEADER)).isEqualTo(longest);
    }

    @Test
    void missingRequestIdIsGeneratedAndEchoed() throws Exception {
        MockHttpServletRequest  request  = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, noopChain());

        String id = response.getHeader(RequestCorrelationFilter.REQUEST_ID_HEADER);
        assertThat(id)
                .isNotNull()
                .matches("req-[0-9a-f]{8}");
    }

    @Test
    void blankRequestIdHeaderIsReplacedWithGeneratedId() throws Exception {
        MockHttpServletRequest  request  = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        request.addHeader(RequestCorrelationFilter.REQUEST_ID_HEADER, "   ");  // blank

        filter.doFilter(request, response, noopChain());

        String id = response.getHeader(RequestCorrelationFilter.REQUEST_ID_HEADER);
        assertThat(id).matches("req-[0-9a-f]{8}");
    }

    // ── Generated IDs are unique ──────────────────────────────────────────────

    @Test
    void eachRequestReceivesAUniqueCorrelationId() throws Exception {
        Set<String> ids = new HashSet<>();

        for (int i = 0; i < 50; i++) {
            MockHttpServletRequest  request  = new MockHttpServletRequest();
            MockHttpServletResponse response = new MockHttpServletResponse();
            AtomicReference<String> captured = new AtomicReference<>();
            filter.doFilter(request, response,
                    (req, res) -> captured.set(MDC.get(RequestCorrelationFilter.MDC_REQUEST_ID)));
            ids.add(captured.get());
        }

        assertThat(ids).hasSize(50);
    }

    // ── MDC populated during the filter chain ─────────────────────────────────

    @Test
    void requestIdIsPresentInMdcDuringFilterChainExecution() throws Exception {
        MockHttpServletRequest  request  = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        request.addHeader(RequestCorrelationFilter.REQUEST_ID_HEADER, "abc-123");

        AtomicReference<String> captured = new AtomicReference<>();
        filter.doFilter(request, response,
                (req, res) -> captured.set(MDC.get(RequestCorrelationFilter.MDC_REQUEST_ID)));

        assertThat(captured.get()).isEqualTo("abc-123");
    }

    @Test
    void tenantIdPlaceholderIsEmptyStringDuringFilterChain() throws Exception {
        MockHttpServletRequest  request  = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<String> captured = new AtomicReference<>();
        filter.doFilter(request, response,
                (req, res) -> captured.set(MDC.get(RequestCorrelationFilter.MDC_TENANT_ID)));

        assertThat(captured.get()).isEqualTo("");
    }

    // ── MDC cleared after the filter chain ────────────────────────────────────

    @Test
    void mdcIsCleanAfterFilterChainCompletes() throws Exception {
        MockHttpServletRequest  request  = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, noopChain());

        assertThat(MDC.get(RequestCorrelationFilter.MDC_REQUEST_ID)).isNull();
        assertThat(MDC.get(RequestCorrelationFilter.MDC_TENANT_ID)).isNull();
    }

    @Test
    void mdcIsClearedEvenWhenFilterChainThrowsServletException() {
        MockHttpServletRequest  request  = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, res) -> { throw new ServletException("simulated error"); };

        assertThatThrownBy(() -> filter.doFilter(request, response, chain))
                .isInstanceOf(ServletException.class)
                .hasMessage("simulated error");

        assertThat(MDC.get(RequestCorrelationFilter.MDC_REQUEST_ID)).isNull();
        assertThat(MDC.get(RequestCorrelationFilter.MDC_TENANT_ID)).isNull();
    }

    @Test
    void mdcIsClearedEvenWhenFilterChainThrowsIoException() {
        MockHttpServletRequest  request  = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, res) -> { throw new IOException("simulated io error"); };

        assertThatThrownBy(() -> filter.doFilter(request, response, chain))
                .isInstanceOf(IOException.class)
                .hasMessage("simulated io error");

        assertThat(MDC.get(RequestCorrelationFilter.MDC_REQUEST_ID)).isNull();
        assertThat(MDC.get(RequestCorrelationFilter.MDC_TENANT_ID)).isNull();
    }

    // ── X-Pointsman-Request-ID: the gateway-minted identity, response-only ────────────────────────────

    @Test
    void theGatewayRequestIdHeaderCarriesTheSameUuidAsTheRequestAttribute() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> headerDuringChain = new AtomicReference<>();
        // Set BEFORE the chain runs, so a downstream filter that refuses (intake, auth) still returns it.
        filter.doFilter(request, response, (req, res) -> headerDuringChain.set(
                ((MockHttpServletResponse) res).getHeader(RequestCorrelationFilter.GATEWAY_REQUEST_ID_HEADER)));

        Object attribute = request.getAttribute(RequestCorrelationFilter.GATEWAY_REQUEST_ID);
        assertThat(attribute).isInstanceOf(java.util.UUID.class);
        assertThat(response.getHeader(RequestCorrelationFilter.GATEWAY_REQUEST_ID_HEADER)).isEqualTo(attribute.toString());
        assertThat(headerDuringChain.get()).as("set before downstream filters run").isEqualTo(attribute.toString());
        assertThat(response.getHeaders(RequestCorrelationFilter.GATEWAY_REQUEST_ID_HEADER)).hasSize(1);
    }

    @Test
    void anIncomingGatewayRequestIdHeaderIsIgnoredNeverAdopted() throws Exception {
        String forged = "11111111-2222-3333-4444-555555555555";
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(RequestCorrelationFilter.GATEWAY_REQUEST_ID_HEADER, forged);
        request.addHeader(RequestCorrelationFilter.REQUEST_ID_HEADER, forged);   // even as the correlation id
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, noopChain());

        String returned = response.getHeader(RequestCorrelationFilter.GATEWAY_REQUEST_ID_HEADER);
        assertThat(returned).isNotEqualTo(forged);
        assertThat(request.getAttribute(RequestCorrelationFilter.GATEWAY_REQUEST_ID).toString()).isEqualTo(returned);
        assertThat(response.getHeader(RequestCorrelationFilter.REQUEST_ID_HEADER))
                .as("X-Request-ID behaviour unchanged: an accepted caller value is echoed").isEqualTo(forged);
    }

    @Test
    void aReusedCorrelationIdStillGetsADistinctGatewayRequestIdPerRequest() throws Exception {
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < 3; i++) {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader(RequestCorrelationFilter.REQUEST_ID_HEADER, "reused-id");
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request, response, noopChain());
            assertThat(response.getHeader(RequestCorrelationFilter.REQUEST_ID_HEADER)).isEqualTo("reused-id");
            ids.add(response.getHeader(RequestCorrelationFilter.GATEWAY_REQUEST_ID_HEADER));
        }
        assertThat(ids).hasSize(3);
    }

    @Test
    void theGatewayRequestIdHeaderSurvivesAChainThatThrows() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThatThrownBy(() -> filter.doFilter(request, response, (req, res) -> { throw new ServletException("refused"); }))
                .isInstanceOf(ServletException.class);
        assertThat(response.getHeader(RequestCorrelationFilter.GATEWAY_REQUEST_ID_HEADER))
                .isEqualTo(request.getAttribute(RequestCorrelationFilter.GATEWAY_REQUEST_ID).toString());
    }

    // ── Filter order ──────────────────────────────────────────────────────────

    @Test
    void filterIsRegisteredAtHighestPrecedence() {
        var annotation = filter.getClass().getAnnotation(org.springframework.core.annotation.Order.class);
        assertThat(annotation).isNotNull();
        assertThat(annotation.value()).isEqualTo(Ordered.HIGHEST_PRECEDENCE);
    }

    // ── generateRequestId() format ────────────────────────────────────────────

    @Test
    void generatedRequestIdHasExpectedFormat() {
        for (int i = 0; i < 20; i++) {
            String id = RequestCorrelationFilter.generateRequestId();
            assertThat(id)
                    .describedAs("ID should match 'req-' + 8 hex chars")
                    .matches("req-[0-9a-f]{8}");
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static FilterChain noopChain() {
        return (req, res) -> {};
    }

    // ── fast-refusal v6: the deadline clock ─────────────────────────────────────

    @Test
    void theFilterStampsTheMonotonicArrivalBesideTheWallClockReceipt() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        long before = System.nanoTime();
        filter.doFilter(request, new MockHttpServletResponse(), noopChain());
        long after = System.nanoTime();
        assertThat(request.getAttribute(RequestCorrelationFilter.REQUEST_START_MS)).isInstanceOf(Long.class);
        assertThat(request.getAttribute(RequestCorrelationFilter.REQUEST_START_NANOS))
                .as("the first filter stamps the monotonic arrival").isInstanceOf(Long.class);
        assertThat((Long) request.getAttribute(RequestCorrelationFilter.REQUEST_START_NANOS)).isBetween(before, after);
    }

    @Test
    void theArrivalIsReadFromTheCurrentRequestAndFallsBackOffARequestThread() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        AtomicReference<Long> seen = new AtomicReference<>();
        FilterChain chain = (req, res) -> {
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                    new org.springframework.web.context.request.ServletRequestAttributes((jakarta.servlet.http.HttpServletRequest) req));
            try {
                seen.set(RequestCorrelationFilter.ingressNanos(-1L));
            } finally {
                org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
            }
        };
        filter.doFilter(request, new MockHttpServletResponse(), chain);
        assertThat(seen.get()).isEqualTo(request.getAttribute(RequestCorrelationFilter.REQUEST_START_NANOS));
        assertThat(RequestCorrelationFilter.ingressNanos(-7L)).as("no request in reach").isEqualTo(-7L);
    }
}
