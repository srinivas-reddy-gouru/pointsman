package dev.pointsman.gateway.api;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Client mistakes must not wear provider failures. Found live 2026-08-31:
 * {@code GET /admin/observe/requests} without its required {@code org} parameter returned
 * <b>502 provider_error</b> ("The upstream provider returned an error: Required request
 * parameter 'org' ..."), because Spring MVC's binding exceptions fell through to the
 * {@link Exception} catch-all. A censused class, five members wide, all reproduced against the
 * running gateway before this test was written: missing parameter, parameter type mismatch,
 * unreadable JSON body, wrong HTTP method, wrong content type. Each is the caller's mistake and
 * each was billed to the provider's error rate - the same signal pollution the unknown-path
 * handler was added to stop.
 *
 * <p>These tests drive Spring's real exception DISPATCH (standalone MockMvc with the advice
 * registered), not the handler methods directly - the failure mode being pinned is precisely
 * "the specific handler is missing, so dispatch falls to the catch-all", which a direct method
 * call cannot detect. The stub controller stands in for any parameter-taking endpoint; the
 * mapping under test lives entirely in {@link GatewayExceptionHandler}.
 */
class GatewayClientErrorMappingTest {

    @RestController
    static class StubController {
        @GetMapping("/stub/by-org")
        public Map<String, Object> byOrg(@RequestParam("org") UUID org) {
            return Map.of("org", org.toString());
        }

        @PostMapping("/stub/body")
        public Map<String, Object> body(@RequestBody Map<String, Object> body) {
            return Map.of("ok", true);
        }

        @GetMapping("/stub/boom")
        public Map<String, Object> boom() {
            throw new IllegalStateException("genuinely unexpected");
        }

        @GetMapping("/stub/db-down")
        public Map<String, Object> dbDown() {
            throw new org.springframework.jdbc.CannotGetJdbcConnectionException("Failed to obtain JDBC Connection",
                    new java.sql.SQLTransientConnectionException("HikariPool-1 - Connection is not available"));
        }

        @GetMapping("/stub/db-tx-down")
        public Map<String, Object> dbTransactionDown() {
            throw new org.springframework.transaction.CannotCreateTransactionException("Could not open JPA EntityManager",
                    new java.sql.SQLException("The connection attempt failed.", "08001"));
        }

        @GetMapping("/stub/db-defect")
        public Map<String, Object> dbDefect() {
            throw new org.springframework.jdbc.BadSqlGrammarException("load", "select nope",
                    new java.sql.SQLException("syntax error", "42601"));
        }
    }

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new StubController())
                .setControllerAdvice(new GatewayExceptionHandler(null, null))
                .build();
    }

    @Test
    void missingRequiredParameterIs400NamingTheParameter() throws Exception {
        mvc.perform(get("/stub/by-org"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"))
                .andExpect(jsonPath("$.error.param").value("org"));
    }

    @Test
    void parameterTypeMismatchIs400NamingTheParameter() throws Exception {
        mvc.perform(get("/stub/by-org").param("org", "not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"))
                .andExpect(jsonPath("$.error.param").value("org"));
    }

    @Test
    void unreadableJsonBodyIs400() throws Exception {
        mvc.perform(post("/stub/body").contentType(MediaType.APPLICATION_JSON).content("{not json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"));
    }

    @Test
    void wrongHttpMethodIs405NotAProviderError() throws Exception {
        mvc.perform(post("/stub/by-org").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"));
    }

    @Test
    void wrongContentTypeIs415NotAProviderError() throws Exception {
        mvc.perform(post("/stub/body").contentType(MediaType.TEXT_PLAIN).content("hello"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"));
    }

    /**
     * An unavailable database dispatches to its own handler, not the catch-all. Found live by the
     * dependency-outage drill (2026-09-14): a pool timeout reached clients as 502 provider_error.
     */
    @Test
    void unavailableDatabaseIs503NotAProviderError() throws Exception {
        for (String path : new String[]{"/stub/db-down", "/stub/db-tx-down"}) {
            mvc.perform(get(path))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.error.type").value("service_unavailable"))
                    .andExpect(jsonPath("$.error.code").value("database_unavailable"));
        }
    }

    /** A database defect is not an outage: it keeps the catch-all rather than becoming a retryable 503. */
    @Test
    void databaseDefectIsNotARetryable503() throws Exception {
        mvc.perform(get("/stub/db-defect"))
                .andExpect(status().isBadGateway());
    }

    /** The catch-all keeps its job: a genuinely unexpected exception is still the 502 it was. */
    @Test
    void unexpectedExceptionStillMapsTo502ProviderError() throws Exception {
        mvc.perform(get("/stub/boom"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error.type").value("provider_error"));
    }
}
