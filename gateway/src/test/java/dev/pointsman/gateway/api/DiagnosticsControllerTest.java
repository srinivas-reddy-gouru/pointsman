package dev.pointsman.gateway.api;

import dev.pointsman.gateway.identity.IdentityResolver;
import dev.pointsman.gateway.tenancy.AuthProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Slice test for {@link DiagnosticsController} using Spring MVC's {@link MockMvc}.
 *
 * <p>Exercises {@code GET /internal/thread-info} and asserts:
 * <ul>
 *   <li>HTTP 200 (the endpoint is open - no auth required).</li>
 *   <li>Response contains the four required keys.</li>
 *   <li>Thread state is {@code "RUNNABLE"} during the test execution.</li>
 * </ul>
 */
@org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability   // the intake gate (a Filter component in this slice) needs a MeterRegistry
// KeyFormat is imported as a bean below and this slice does not load the test profile, so the
// key environment has to arrive here the way the pepper does elsewhere: as a property. Without
// it the format refuses to start, which is the behaviour a deployment that forgot it gets.
@WebMvcTest(value = DiagnosticsController.class, properties = "pointsman.auth.key-environment=test")
@Import({dev.pointsman.gateway.config.SecurityConfig.class, dev.pointsman.gateway.identity.KeyFormat.class})
class DiagnosticsControllerTest {

    // V37 semantics: SecurityConfig wires the recorder; the slice has no DataSource, so mock it.
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    dev.pointsman.gateway.identity.LastUsedRecorder lastUsedRecorder;

    @Autowired
    MockMvc mockMvc;

    // SecurityConfig's filter chain depends on the IdentityResolver + AuthProperties; the slice
    // doesn't load those beans, so supply mocks. /internal/** is skipped by the filter anyway.
    @MockitoBean
    IdentityResolver identityResolver;
    @MockitoBean
    AuthProperties authProperties;

    @Test
    void threadInfoRequiresAdmin() throws Exception {
        mockMvc.perform(get("/internal/thread-info"))
               .andExpect(status().isUnauthorized());
    }

    @Test
    void threadInfoReturns200() throws Exception {
        mockMvc.perform(get("/internal/thread-info").with(user("ops").roles("ADMIN")))
               .andExpect(status().isOk());
    }

    @Test
    void threadInfoResponseContainsAllRequiredFields() throws Exception {
        mockMvc.perform(get("/internal/thread-info").with(user("ops").roles("ADMIN")))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$.name").exists())
               .andExpect(jsonPath("$.isVirtual").exists())
               .andExpect(jsonPath("$.threadId").exists())
               .andExpect(jsonPath("$.state").exists());
    }

    @Test
    void threadInfoStateIsRunnable() throws Exception {
        mockMvc.perform(get("/internal/thread-info").with(user("ops").roles("ADMIN")))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$.state").value("RUNNABLE"));
    }

    @Test
    void threadInfoResponseIsJson() throws Exception {
        mockMvc.perform(get("/internal/thread-info").with(user("ops").roles("ADMIN")))
               .andExpect(status().isOk())
               .andExpect(content().contentTypeCompatibleWith("application/json"));
    }

    @Test
    void threadInfoThreadIdIsPositive() throws Exception {
        mockMvc.perform(get("/internal/thread-info").with(user("ops").roles("ADMIN")))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$.threadId").value(greaterThan(0)));
    }

    @Test
    void threadInfoNameIsNotBlank() throws Exception {
        mockMvc.perform(get("/internal/thread-info").with(user("ops").roles("ADMIN")))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$.name").value(not(emptyString())));
    }
}
