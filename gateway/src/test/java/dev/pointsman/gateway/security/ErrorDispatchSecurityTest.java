package dev.pointsman.gateway.security;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * KI-8: the container's ERROR dispatch of an aborted request is not a client request, and denying it produced two
 * ERROR log lines per aborted call with no security value. The correction is narrow, and this pins both edges:
 * the error-page dispatch is permitted; a client's own request to the error path, every other dispatcher type on a
 * protected route, and an ERROR dispatch aimed at a protected route are denied exactly as before.
 *
 * <p>Same context configuration as {@code GatewayApplicationTests}, so the cached context is shared, not added.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ErrorDispatchSecurityTest {

    @Autowired
    MockMvc mockMvc;

    /** What Tomcat does after a client leaves mid-response: the same request, re-dispatched to the error page. */
    private static MockHttpServletRequestBuilder errorDispatch(String path, String originalUri) {
        return get(path).header("X-Request-ID", "req-aborted-1").with(request -> {
            request.setDispatcherType(DispatcherType.ERROR);
            request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, 500);
            request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, originalUri);
            request.setAttribute(RequestDispatcher.ERROR_MESSAGE, "Broken pipe");
            return request;
        });
    }

    @Test
    void theErrorPageDispatchOfAnAbortedRequestIsNotDenied() throws Exception {
        MvcResult result = mockMvc.perform(errorDispatch("/error", "/v1/chat/completions")).andReturn();
        assertThat(result.getResponse().getStatus())
                .as("the container's error dispatch reaches the error page instead of the entry point")
                .isNotIn(401, 403);
    }

    /** The committed-response shape Tomcat produces (ErrorDispatchInTomcatTest): an INCLUDE of the error page that
     *  keeps the original URI and carries the container's error attributes. */
    private static MockHttpServletRequestBuilder committedErrorInclude(String originalPath, String includeTarget,
                                                                        boolean withErrorAttributes) {
        return get(originalPath).header("X-Request-ID", "req-aborted-2").with(request -> {
            request.setDispatcherType(DispatcherType.INCLUDE);
            request.setAttribute(RequestDispatcher.INCLUDE_REQUEST_URI, includeTarget);
            if (withErrorAttributes) {
                request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, 200);
                request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, originalPath);
            }
            return request;
        });
    }

    @Test
    void theErrorPageIncludeOfACommittedResponseIsNotDenied() throws Exception {
        MvcResult result = mockMvc.perform(committedErrorInclude("/v1/chat/completions", "/error", true)).andReturn();
        assertThat(result.getResponse().getStatus()).as("the committed-response error include is permitted").isNotIn(401, 403);
    }

    @Test
    void anIncludeWithoutErrorAttributesOrAimedElsewhereIsStillDenied() throws Exception {
        // On a protected original path, so that a permitted /v1/** path cannot mask the verdict.
        assertThat(mockMvc.perform(committedErrorInclude("/internal/anything", "/error", false)).andReturn().getResponse().getStatus())
                .as("an include of the error path that is not the container's error handling").isEqualTo(401);
        assertThat(mockMvc.perform(committedErrorInclude("/internal/anything", "/internal/other", true)).andReturn().getResponse().getStatus())
                .as("an error-handling include aimed at a protected route").isEqualTo(401);
    }

    @Test
    void aClientsOwnRequestToTheErrorPathIsStillDenied() throws Exception {
        MvcResult result = mockMvc.perform(get("/error")).andReturn();   // DispatcherType.REQUEST, no identity
        assertThat(result.getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void anErrorDispatchAimedAtAProtectedRouteIsStillDenied() throws Exception {
        MvcResult result = mockMvc.perform(errorDispatch("/internal/anything", "/internal/anything")).andReturn();
        assertThat(result.getResponse().getStatus()).as("only the error page is opened to the error dispatch").isEqualTo(401);
    }

    @Test
    void noOtherDispatcherTypeOpensAProtectedRoute() throws Exception {
        for (DispatcherType type : new DispatcherType[] {DispatcherType.REQUEST, DispatcherType.FORWARD,
                DispatcherType.INCLUDE, DispatcherType.ASYNC}) {
            MvcResult result = mockMvc.perform(get("/internal/anything").with(request -> {
                request.setDispatcherType(type);
                return request;
            })).andReturn();
            assertThat(result.getResponse().getStatus()).as(type + " dispatch of a protected route").isEqualTo(401);
            MvcResult actuator = mockMvc.perform(get("/actuator/env").with(request -> {
                request.setDispatcherType(type);
                return request;
            })).andReturn();
            assertThat(actuator.getResponse().getStatus()).as(type + " dispatch of an admin-only actuator").isEqualTo(401);
        }
    }
}
