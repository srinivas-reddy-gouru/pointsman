package dev.pointsman.gateway.security;

import dev.pointsman.gateway.config.SecurityConfig;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.ErrorPage;
import org.springframework.boot.web.server.WebServer;
import org.springframework.boot.web.servlet.ServletRegistrationBean;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WHAT TOMCAT ACTUALLY HANDS THE SECURITY CHAIN ON AN ERROR DISPATCH. The MockMvc test set the request URI to the
 * error path by hand and proved the rule against a shape the container need not produce: when the response is
 * already committed - a stream whose client left mid-body, the KI-8 case - Tomcat's host valve serves the error page
 * with an INCLUDE, and an include keeps the original request URI. The cancellation smoke of 18 September still
 * logged 2,252 denials per replica after the first rule. This test records what the error page's request looks like
 * in both cases and asserts the production matcher against those live requests.
 */
class ErrorDispatchInTomcatTest {

    static final Map<String, Map<String, Object>> SEEN = new ConcurrentHashMap<>();
    static WebServer server;
    static int port;

    /** Fails after committing (headers and a body chunk flushed) or before, chosen by the query. */
    static class FailingServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            if ("committed".equals(req.getQueryString())) {
                resp.setStatus(200);
                resp.setContentType("text/event-stream");
                resp.getWriter().write("data: first\n\n");
                resp.flushBuffer();
            }
            throw new IllegalStateException("provider stream broke");
        }
    }

    /** The error page: records what it was handed, keyed by the case, and whether the production rule matched. */
    static class ErrorPageServlet extends HttpServlet {
        @Override
        protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            String key = String.valueOf(req.getAttribute(RequestDispatcher.ERROR_REQUEST_URI))
                    + "?" + (req.getAttribute("jakarta.servlet.error.query_string") == null ? req.getQueryString() : req.getAttribute("jakarta.servlet.error.query_string"));
            Map<String, Object> seen = new ConcurrentHashMap<>();
            seen.put("dispatcherType", req.getDispatcherType());
            seen.put("requestURI", req.getRequestURI());
            seen.put("include.request_uri", String.valueOf(req.getAttribute(RequestDispatcher.INCLUDE_REQUEST_URI)));
            seen.put("forward.request_uri", String.valueOf(req.getAttribute(RequestDispatcher.FORWARD_REQUEST_URI)));
            seen.put("error.request_uri", String.valueOf(req.getAttribute(RequestDispatcher.ERROR_REQUEST_URI)));
            seen.put("error.status_code", String.valueOf(req.getAttribute(RequestDispatcher.ERROR_STATUS_CODE)));
            seen.put("committed", resp.isCommitted());
            seen.put("ruleMatches", SecurityConfig.errorPageDispatch("/error").matches(req));
            SEEN.put(key, seen);
            if (!resp.isCommitted()) {
                resp.setStatus(500);
                resp.getWriter().write("error page");
            }
        }
    }

    @BeforeAll
    static void startTomcat() {
        TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory(0);
        factory.addErrorPages(new ErrorPage("/error"));
        server = factory.getWebServer(context -> {
            new ServletRegistrationBean<>(new FailingServlet(), "/v1/stream").onStartup(context);
            new ServletRegistrationBean<>(new ErrorPageServlet(), "/error").onStartup(context);
        });
        server.start();
        port = server.getPort();
    }

    @AfterAll
    static void stopTomcat() {
        if (server != null) server.stop();
    }

    private static void call(String query) throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        try {
            client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/stream?" + query)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
        } catch (IOException truncated) {
            // a committed response cut by the error is an incomplete body to the client; the dispatch still ran
        }
        Thread.sleep(200);
    }

    @Test
    void theErrorPageDispatchOfACommittedResponseMatchesTheRule() throws Exception {
        call("committed");
        Map<String, Object> seen = SEEN.get("/v1/stream?committed");
        assertThat(seen).as("the error page ran for the committed case; seen=" + SEEN).isNotNull();
        // Observed 18 September (Tomcat 10.1): the committed case is served by an INCLUDE that keeps the original URI.
        assertThat(seen.get("dispatcherType")).as("seen=" + seen).isEqualTo(DispatcherType.INCLUDE);
        assertThat(seen.get("requestURI")).isEqualTo("/v1/stream");
        assertThat(seen.get("include.request_uri")).isEqualTo("/error");
        assertThat(seen.get("error.request_uri")).isEqualTo("/v1/stream");
        assertThat(seen.get("ruleMatches")).as("the production rule must match what Tomcat hands the chain: " + seen).isEqualTo(true);
    }

    @Test
    void theErrorPageDispatchOfAnUncommittedResponseMatchesTheRule() throws Exception {
        call("uncommitted");
        Map<String, Object> seen = SEEN.get("/v1/stream?uncommitted");
        assertThat(seen).as("the error page ran for the uncommitted case; seen=" + SEEN).isNotNull();
        assertThat(seen.get("dispatcherType")).as("seen=" + seen).isEqualTo(DispatcherType.ERROR);
        assertThat(seen.get("requestURI")).isEqualTo("/error");
        assertThat(seen.get("ruleMatches")).as("the production rule must match what Tomcat hands the chain: " + seen).isEqualTo(true);
    }
}
